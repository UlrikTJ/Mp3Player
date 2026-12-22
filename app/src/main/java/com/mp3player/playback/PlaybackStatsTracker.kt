package com.mp3player.playback

import com.mp3player.data.dao.MusicDao
import com.mp3player.data.entity.ChainSkipEventEntity
import com.mp3player.data.entity.PlaybackEventEntity
import com.mp3player.data.entity.SongEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.UUID

class PlaybackStatsTracker(
    private val musicDao: MusicDao,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO)
) {
    private var currentSong: SongEntity? = null
    private var playedMs: Long = 0L
    private var playingSinceMs: Long? = null
    private var currentPlaylistId: Int? = null
    private var sessionId: String = UUID.randomUUID().toString()

    // Chain skip tracker state
    private val skipBuffer = mutableListOf<Int>() // List of skipped song IDs
    private var chainActive = false

    private val SKIP_THRESHOLD_MS = 10000L // 10 seconds
    private val MIN_CHAIN_LENGTH = 2
    private val MIN_LISTENED_MS = 50L

    private val lock = Any()

    fun onSessionStarted() {
        synchronized(lock) {
            sessionId = UUID.randomUUID().toString()
            skipBuffer.clear()
            chainActive = false
        }
    }

    fun onTrackStarted(song: SongEntity, playlistId: Int?) {
        currentSong = song
        currentPlaylistId = playlistId
        playedMs = 0L
        playingSinceMs = System.currentTimeMillis()
    }

    /** Keeps pauses out of the measured listening time. */
    fun onPlayingChanged(isPlaying: Boolean) {
        val since = playingSinceMs
        if (isPlaying) {
            if (since == null) playingSinceMs = System.currentTimeMillis()
        } else if (since != null) {
            playedMs += System.currentTimeMillis() - since
            playingSinceMs = null
        }
    }

    /** Forgets the current song without logging anything, e.g. because it could not be played. */
    fun discardCurrentTrack() {
        currentSong = null
    }

    fun onTrackEnded(completed: Boolean) {
        val song = currentSong ?: return
        if (song.id <= 0) return // Don't log stats for temporary YouTube streams
        
        // Reset state immediately to prevent double processing if called again quickly
        currentSong = null
        
        val endTimeMs = System.currentTimeMillis()
        val durationPlayed = playedMs + (playingSinceMs?.let { endTimeMs - it } ?: 0L)
        // A restored song that was never started is not a skip
        if (!completed && durationPlayed < MIN_LISTENED_MS) return
        
        val totalDuration = song.durationMs
        val isSkip = !completed && (durationPlayed < SKIP_THRESHOLD_MS)
        val currentSessId = sessionId
        val playlistId = currentPlaylistId

        val snapshotSkips: List<Int>?
        val isChainKeeper: Boolean
        synchronized(lock) {
            if (isSkip) {
                skipBuffer.add(song.id)
                chainActive = true
                snapshotSkips = null
                isChainKeeper = false
            } else {
                isChainKeeper = chainActive && skipBuffer.size >= MIN_CHAIN_LENGTH
                snapshotSkips = if (isChainKeeper) skipBuffer.toList() else null
                skipBuffer.clear()
                chainActive = false
            }
        }

        scope.launch {
            try {
                if (isSkip) {
                    // Log a regular skip event for now (it might get grouped into a chain-skip later)
                    musicDao.insertPlaybackEvent(
                        PlaybackEventEntity(
                            songId = song.id,
                            playlistId = playlistId,
                            durationPlayedMs = durationPlayed,
                            totalDurationMs = totalDuration,
                            outcome = "SKIPPED",
                            sessionId = currentSessId
                        )
                    )
                } else {
                    // User stayed on the song! Check if we just completed a chain-skip
                    if (isChainKeeper && snapshotSkips != null) {
                        // This song is the KEEPER
                        val keeperEvent = ChainSkipEventEntity(
                            keeperSongId = song.id,
                            chainLength = snapshotSkips.size,
                            timestamp = endTimeMs,
                            sessionId = currentSessId
                        )
                        
                        // Save the keeper chain transaction
                        musicDao.logChainSkip(keeperEvent, snapshotSkips)
                        
                        // Mark outcomes in history
                        musicDao.insertPlaybackEvent(
                            PlaybackEventEntity(
                                songId = song.id,
                                playlistId = playlistId,
                                durationPlayedMs = durationPlayed,
                                totalDurationMs = totalDuration,
                                outcome = "COMPLETED",
                                sessionId = currentSessId
                            )
                        )
                    } else {
                        // Simple completion / standard non-chain playback
                        musicDao.insertPlaybackEvent(
                            PlaybackEventEntity(
                                songId = song.id,
                                playlistId = playlistId,
                                durationPlayedMs = durationPlayed,
                                totalDurationMs = totalDuration,
                                outcome = if (completed) "COMPLETED" else "PARTIAL",
                                sessionId = currentSessId
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                // If the song was deleted from DB while playing, the Foreign Key constraint will fail.
                // We catch this and ignore to avoid a crash.
                // android.database.sqlite.SQLiteConstraintException is the typical culprit here.
                e.printStackTrace()
            }
        }
    }
}
