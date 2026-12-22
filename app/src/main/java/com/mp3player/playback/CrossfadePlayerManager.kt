package com.mp3player.playback

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.mp3player.data.entity.SongEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class SegmentRange(
    val startMs: Long,
    val endMs: Long,
    val label: String = ""
)

class CrossfadePlayerManager(
    private val context: Context,
    private val onTrackEnded: () -> Unit,
    private val onTrackStarted: (SongEntity) -> Unit,
    private val onCrossfadeCompleted: ((SongEntity) -> Unit)? = null,
    private val onPrepareNextSong: (() -> SongEntity?)? = null,
    private val onTrackFailed: (() -> Unit)? = null,
    private val onSeeked: (() -> Unit)? = null
) {
    private val httpDataSourceFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
        .setUserAgent("Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
        .setConnectTimeoutMs(15000)
        .setReadTimeoutMs(15000)
        .setAllowCrossProtocolRedirects(true)

    private val mediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
        androidx.media3.datasource.DefaultDataSource.Factory(context, httpDataSourceFactory)
    )

    // Two players for crossfading with WAKE_MODE_NETWORK so CPU and Wi-Fi stay awake when the screen is off
    private var playerA: ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(mediaSourceFactory)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()
    private var playerB: ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(mediaSourceFactory)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()
    
    private var currentPlayer: ExoPlayer = playerA
    private var nextPlayer: ExoPlayer = playerB

    private var consecutiveFailures: Int = 0
    private var playRequestId: Int = 0 // bumped per loaded song so delayed callbacks can detect they are stale
    private var trackEndNotified = false
    private var crossfadeSuppressed = false // set when the next song failed to load mid-fade
    private var preloadedStreamPath: String? = null

    init {
        val audioAttributes = androidx.media3.common.AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        playerA.setAudioAttributes(audioAttributes, false)
        playerB.setAudioAttributes(audioAttributes, false)

        playerA.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onAudioSessionIdChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, audioSessionId: Int) {
                if (audioSessionId != 0) {
                    EqualizerManager.updateSessionA(context, audioSessionId)
                }
            }
        })
        // The initial session ids exist before any listener does, so no change event is guaranteed for them.
        EqualizerManager.updateSessionA(context, playerA.audioSessionId)
        EqualizerManager.updateSessionB(context, playerB.audioSessionId)
        playerB.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onAudioSessionIdChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, audioSessionId: Int) {
                if (audioSessionId != 0) {
                    EqualizerManager.updateSessionB(context, audioSessionId)
                }
            }
        })
    }
    
    private var currentSong: SongEntity? = null
    private var cachedDurationMs: Long = 0L
    var nextSong: SongEntity? = null
        private set

    private var activeSegments: List<SegmentRange>? = null
    private var nextSongSegments: List<SegmentRange>? = null
    private var currentSegmentIndex: Int = 0
    private var autoAdvanceOnEnd: Boolean = true
    private var isTransitioningSegment = false

    val currentActiveSegments: List<SegmentRange>? get() = activeSegments

    private val MAX_SANE_DURATION_MS = 24 * 60 * 60 * 1000L // 24 hours
    
    private var crossfadeDurationMs: Long = 5000L // 5 seconds default
    var isCrossfading = false
        private set

    private val _isCrossfadingFlow = MutableStateFlow(false)
    val isCrossfadingFlow: StateFlow<Boolean> = _isCrossfadingFlow

    val audioSessionId: Int get() = currentPlayer.audioSessionId

    private val prefs = context.getSharedPreferences("Mp3PlayerPrefs", Context.MODE_PRIVATE)
    private var isVolumeNormalizationEnabled = prefs.getBoolean("volume_normalization", true)
    private var isSponsorBlockEnabled = prefs.getBoolean("sponsor_block", true)
    private var currentSponsorSegments: List<Pair<Long, Long>> = emptyList()
    private var lastSponsorFetchedVideoId: String? = null
    private var userVolume: Float = 1.0f

    fun setVolumeNormalizationEnabled(enabled: Boolean) {
        isVolumeNormalizationEnabled = enabled
        applyCurrentVolume()
    }

    fun setSponsorBlockEnabled(enabled: Boolean) {
        isSponsorBlockEnabled = enabled
        if (!enabled) {
            currentSponsorSegments = emptyList()
            lastSponsorFetchedVideoId = null
        } else {
            fetchSponsorBlockSegments(currentSong?.youtubeVideoId)
        }
    }

    private fun getReplayGainMultiplier(song: SongEntity?): Float {
        if (!isVolumeNormalizationEnabled || song == null) return 1.0f
        val gainDb = song.replayGainDb
        if (gainDb == 0.0f) return 1.0f
        val mult = Math.pow(10.0, (gainDb / 20.0).toDouble()).toFloat()
        return mult.coerceIn(0.25f, 2.0f)
    }

    private fun currentTargetVolume(): Float =
        (userVolume * getReplayGainMultiplier(currentSong)).coerceIn(0f, 1f)

    private fun applyCurrentVolume() {
        currentPlayer.volume = currentTargetVolume()
    }

    private fun fetchSponsorBlockSegments(videoId: String?) {
        if (videoId.isNullOrBlank() || !isSponsorBlockEnabled) {
            currentSponsorSegments = emptyList()
            lastSponsorFetchedVideoId = null
            return
        }
        if (videoId == lastSponsorFetchedVideoId) return
        lastSponsorFetchedVideoId = videoId
        currentSponsorSegments = emptyList() // never apply the previous song's skips to this one

        fun onFetchFailed() {
            handler.post { if (lastSponsorFetchedVideoId == videoId) lastSponsorFetchedVideoId = null }
        }

        Thread {
            try {
                val encodedCat = java.net.URLEncoder.encode("[\"music_offtopic\"]", "UTF-8")
                val url = "https://sponsor.ajay.app/api/skipSegments?videoID=${videoId}&categories=${encodedCat}"
                val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                connection.requestMethod = "GET"
                connection.setRequestProperty("User-Agent", "Mp3Player/2.0")
                connection.connectTimeout = 4000
                connection.readTimeout = 4000
                if (connection.responseCode == 200) {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    val jsonArray = org.json.JSONArray(body)
                    val segments = mutableListOf<Pair<Long, Long>>()
                    for (i in 0 until jsonArray.length()) {
                        val item = jsonArray.getJSONObject(i)
                        val segArray = item.getJSONArray("segment")
                        val startMs = (segArray.getDouble(0) * 1000).toLong()
                        val endMs = (segArray.getDouble(1) * 1000).toLong()
                        if (endMs > startMs) {
                            segments.add(Pair(startMs, endMs))
                        }
                    }
                    handler.post {
                        if (currentSong?.youtubeVideoId == videoId) {
                            currentSponsorSegments = segments
                        }
                    }
                } else if (connection.responseCode != 404) { // 404 just means "no segments"
                    onFetchFailed()
                }
            } catch (e: Exception) {
                onFetchFailed()
            }
        }.start()
    }

    private var handler = Handler(Looper.getMainLooper())
    
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying

    private val _playbackProgress = MutableStateFlow(0L)
    val playbackProgress: StateFlow<Long> = _playbackProgress

    private val _currentPlayingSong = MutableStateFlow<SongEntity?>(null)
    val currentPlayingSong: StateFlow<SongEntity?> = _currentPlayingSong

    private val _currentActiveSegmentIndex = MutableStateFlow<Int?>(null)
    val currentActiveSegmentIndex: StateFlow<Int?> = _currentActiveSegmentIndex

    fun setActiveSegments(segments: List<SegmentRange>?, autoAdvance: Boolean = true) {
        autoAdvanceOnEnd = autoAdvance
        cancelSegmentJump()
        trackEndNotified = false
        activeSegments = validSegments(segments)
        currentSegmentIndex = 0
        val segs = activeSegments
        if (!segs.isNullOrEmpty()) {
            val currentPos = currentPlayer.currentPosition
            val idx = segs.indexOfFirst { currentPos in it.startMs..it.endMs }
            if (idx >= 0) {
                currentSegmentIndex = idx
                _currentActiveSegmentIndex.value = idx
            } else {
                val nextSeg = segs.firstOrNull { it.startMs >= currentPos }
                if (nextSeg != null) {
                    currentSegmentIndex = segs.indexOf(nextSeg)
                    _currentActiveSegmentIndex.value = currentSegmentIndex
                    currentPlayer.seekTo(nextSeg.startMs)
                    _playbackProgress.value = nextSeg.startMs
                } else {
                    currentSegmentIndex = 0
                    _currentActiveSegmentIndex.value = 0
                    currentPlayer.seekTo(segs.first().startMs)
                    _playbackProgress.value = segs.first().startMs
                }
            }
        } else {
            _currentActiveSegmentIndex.value = null
        }
    }

    private fun validSegments(segments: List<SegmentRange>?): List<SegmentRange>? =
        segments?.filter { it.endMs > it.startMs }?.takeIf { it.isNotEmpty() }

    /** Reports the end of the loaded song exactly once; the queue may take a moment to load the next one. */
    private fun notifyTrackEnded() {
        if (trackEndNotified) return
        trackEndNotified = true
        onTrackEnded()
    }

    fun getActiveSegments(): List<SegmentRange>? = activeSegments

    private fun extractDurationFromFile(filePath: String): Long {
        if (filePath.startsWith("http://") || filePath.startsWith("https://")) {
            return 0L
        }
        return try {
            val retriever = android.media.MediaMetadataRetriever()
            retriever.setDataSource(filePath)
            val time = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
            retriever.release()
            time?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        }
    }

    private fun getPlayerOrSongDuration(player: ExoPlayer, song: SongEntity?): Long {
        // First priority: Cached duration if valid
        if (cachedDurationMs > 0 && cachedDurationMs <= MAX_SANE_DURATION_MS) {
            return cachedDurationMs
        }
        // Second priority: ExoPlayer reported duration
        val playerDur = player.duration
        if (playerDur > 0 && playerDur <= MAX_SANE_DURATION_MS) {
            cachedDurationMs = playerDur
            return playerDur
        }
        // Third priority: SongEntity duration metadata
        if (song != null) {
            val songDur = song.durationMs
            if (songDur > 0 && songDur <= MAX_SANE_DURATION_MS) {
                return songDur // Not cached: the player's own value is more accurate once it is known
            }
            // File I/O fallback — ONLY for local files on disk (never call MediaMetadataRetriever on network URLs from the main UI thread)
            if (!song.filePath.startsWith("http://") && !song.filePath.startsWith("https://")) {
                val fileDur = extractDurationFromFile(song.filePath)
                if (fileDur > 0 && fileDur <= MAX_SANE_DURATION_MS) {
                    cachedDurationMs = fileDur
                    return fileDur
                }
            }
        }
        return 0L
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            if (currentPlayer.isPlaying || isCrossfading) {
                // UI title and progress remain on current song (currentPlayer) during crossfade
                val currentPosition = currentPlayer.currentPosition
                
                // Clamp to sane values
                val sanePosition = if (currentPosition < 0 || currentPosition > MAX_SANE_DURATION_MS) 0L else currentPosition
                _playbackProgress.value = sanePosition

                if (isSponsorBlockEnabled && currentSponsorSegments.isNotEmpty() && !isCrossfading && activeSegments.isNullOrEmpty()) {
                    val skipSeg = currentSponsorSegments.firstOrNull { sanePosition in it.first until it.second }
                    if (skipSeg != null) {
                        val target = skipSeg.second + 100L
                        val dur = getPlayerOrSongDuration(currentPlayer, currentSong)
                        if (target < dur - 1000L) {
                            currentPlayer.seekTo(target)
                            _playbackProgress.value = target
                        }
                    }
                }
                
                val segs = activeSegments
                var skipToEnd = false
                if (!segs.isNullOrEmpty()) {
                    val currentSeg = segs.getOrNull(currentSegmentIndex)
                    
                    if (isTransitioningSegment) {
                        if (currentSeg != null && sanePosition >= currentSeg.startMs - 250L && sanePosition < currentSeg.endMs) {
                            isTransitioningSegment = false
                        }
                    }

                    _currentActiveSegmentIndex.value = currentSegmentIndex
                    if (!isTransitioningSegment && currentSeg != null && sanePosition >= currentSeg.endMs) {
                        var segIndex = currentSegmentIndex
                        var targetSeg = segs.getOrNull(segIndex)
                        while (targetSeg != null && sanePosition >= targetSeg.endMs) {
                            if (segIndex < segs.size - 1) {
                                val nextSeg = segs[segIndex + 1]
                                val isContiguous = Math.abs(targetSeg.endMs - nextSeg.startMs) <= 150L && nextSeg.startMs >= targetSeg.startMs
                                segIndex++
                                currentSegmentIndex = segIndex
                                _currentActiveSegmentIndex.value = currentSegmentIndex
                                targetSeg = nextSeg
                                if (!isContiguous) {
                                    // Gap or reordered jump: smooth micro-fade to eliminate clicks/buffer pops
                                    isTransitioningSegment = true
                                    performSmoothSegmentJump(nextSeg.startMs)
                                    break
                                } else {
                                    // Contiguous sequence: audio naturally plays through uninterrupted, zero seek needed
                                    isTransitioningSegment = false
                                }
                            } else {
                                // End of last active segment: trigger track end or pause
                                skipToEnd = true
                                _currentActiveSegmentIndex.value = null
                                if (!autoAdvanceOnEnd) {
                                    pause()
                                } else if (!isCrossfading) {
                                    notifyTrackEnded()
                                }
                                break
                            }
                        }
                    }
                } else {
                    _currentActiveSegmentIndex.value = null
                }

                if (!skipToEnd) {
                    // Trigger crossfade logic based on player fading OUT
                    // NOTE: Crossfade must NEVER activate when activeSegments is set (e.g. editing, previewing, or playing custom segments)
                    val hasActiveSegments = !segs.isNullOrEmpty()
                    val fadeOutPosition = currentPlayer.currentPosition
                    val fadeOutDuration = getPlayerOrSongDuration(currentPlayer, currentSong)
                    
                    val effectiveCrossfadeMs = minOf(crossfadeDurationMs, fadeOutDuration / 2)
                    val freshNext = onPrepareNextSong?.invoke() ?: nextSong
                    val isRepeatingSameSong = QueueNavigator.isSameTrack(freshNext, currentSong)
                    val remainingMs = fadeOutDuration - fadeOutPosition

                    // Streams take seconds to start, so buffer the next one shortly before it is needed
                    if (freshNext != null && isStream(freshNext) && !isCrossfading && !crossfadeSuppressed && !isRepeatingSameSong &&
                        fadeOutDuration > 0 && remainingMs <= effectiveCrossfadeMs + STREAM_PRELOAD_MS && preloadedStreamPath != freshNext.filePath) {
                        loadIntoNextPlayer(freshNext)
                    }

                    if (!isCrossfading && !crossfadeSuppressed && !hasActiveSegments && !isRepeatingSameSong && fadeOutDuration > 3000L && effectiveCrossfadeMs > 0 &&
                        (fadeOutDuration - fadeOutPosition) <= effectiveCrossfadeMs && (fadeOutDuration - fadeOutPosition) > 0) {
                        if (freshNext != null) {
                            if (!QueueNavigator.isSameTrack(freshNext, nextSong)) nextSongSegments = null
                            nextSong = freshNext
                            startCrossfade(effectiveCrossfadeMs)
                        }
                    }
                    
                    // End of track fallback
                    if (!currentPlayer.isPlaying && fadeOutPosition >= fadeOutDuration && fadeOutDuration > 0 && !isCrossfading) {
                        if (hasActiveSegments && !autoAdvanceOnEnd) {
                            pause()
                        } else {
                            notifyTrackEnded()
                        }
                    }
                }
            }
            handler.postDelayed(this, 100)
        }
    }

    init {
        setupPlayerListeners(playerA)
        setupPlayerListeners(playerB)
        handler.post(progressRunnable)
    }

    private fun setupPlayerListeners(player: ExoPlayer) {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _isPlaying.value = currentPlayer.isPlaying || (isCrossfading && nextPlayer.isPlaying)
                if (isPlaying && player === currentPlayer) consecutiveFailures = 0
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && player === currentPlayer && !isCrossfading) {
                    if (!activeSegments.isNullOrEmpty() && !autoAdvanceOnEnd) pause() else notifyTrackEnded()
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                error.printStackTrace()
                if (player === currentPlayer) {
                    if (isCrossfading) finishCrossfade() else reportPlaybackFailure(error.errorCodeName)
                } else if (isCrossfading) {
                    // Let the current song finish normally; the queue then handles the broken one
                    cancelCrossfade()
                    crossfadeSuppressed = true
                } else {
                    preloadedStreamPath = null
                    crossfadeSuppressed = true
                }
            }
        })
    }

    /** Skips an unplayable song, but stops after three in a row instead of racing through the queue. */
    private fun reportPlaybackFailure(reason: String) {
        consecutiveFailures++
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            consecutiveFailures = 0
            pause()
            android.widget.Toast.makeText(
                context, "Playback error: Unable to play track ($reason)", android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        val request = playRequestId
        handler.postDelayed({
            if (request == playRequestId) onTrackFailed?.invoke() ?: onTrackEnded()
        }, 300)
    }

    private fun isStream(song: SongEntity) = song.filePath.startsWith("http")

    private fun isMissingFile(song: SongEntity) =
        song.id > 0 && !isStream(song) && !java.io.File(song.filePath).exists()

    fun setCrossfadeDuration(seconds: Int) {
        crossfadeDurationMs = seconds * 1000L
    }

    fun play(
        song: SongEntity,
        nextSongToPrepare: SongEntity? = null,
        segments: List<SegmentRange>? = null,
        autoAdvance: Boolean = true,
        nextSegments: List<SegmentRange>? = null
    ) {
        if (!load(song, segments, autoAdvance)) return
        currentPlayer.play()
        _isPlaying.value = true
        onTrackStarted(song)
        setNextSong(nextSongToPrepare, nextSegments)
    }

    fun prepare(
        song: SongEntity,
        nextSongToPrepare: SongEntity? = null,
        segments: List<SegmentRange>? = null,
        autoAdvance: Boolean = true,
        startPositionMs: Long = 0L,
        nextSegments: List<SegmentRange>? = null
    ) {
        if (isMissingFile(song)) return
        currentPlayer.pause()
        if (!load(song, segments, autoAdvance)) return
        if (startPositionMs > 0) seekTo(startPositionMs)
        _isPlaying.value = false
        setNextSong(nextSongToPrepare, nextSegments)
    }

    private fun load(song: SongEntity, segments: List<SegmentRange>?, autoAdvance: Boolean): Boolean {
        if (isCrossfading) cancelCrossfade()
        cancelSegmentJump()
        playRequestId++
        if (isMissingFile(song)) {
            currentPlayer.pause()
            reportPlaybackFailure("file not found")
            return false
        }

        currentSong = song
        cachedDurationMs = 0L // Reset cache for new song
        trackEndNotified = false
        crossfadeSuppressed = false
        autoAdvanceOnEnd = autoAdvance
        activeSegments = validSegments(segments)
        currentSegmentIndex = 0
        _currentActiveSegmentIndex.value = if (activeSegments != null) 0 else null
        val initialSeek = activeSegments?.firstOrNull()?.startMs ?: 0L

        currentPlayer.setMediaItem(MediaItem.fromUri(Uri.parse(song.filePath)))
        applyCurrentVolume()
        currentPlayer.prepare()
        currentPlayer.seekTo(initialSeek)
        _playbackProgress.value = initialSeek
        _currentPlayingSong.value = song
        fetchSponsorBlockSegments(song.youtubeVideoId)
        return true
    }

    /** Swaps in updated metadata (e.g. the database id after a download) without touching playback. */
    fun updateCurrentSongMetadata(song: SongEntity) {
        currentSong = song
        _currentPlayingSong.value = song
        applyCurrentVolume()
    }

    /** [segments] always belong to [song], so a changed queue can never apply another song's parts. */
    fun setNextSong(song: SongEntity?, segments: List<SegmentRange>? = null) {
        if (isCrossfading) return // The incoming song is already audible; the queue re-syncs when the fade completes
        if (!QueueNavigator.isSameTrack(song, nextSong)) crossfadeSuppressed = false
        nextSong = song
        nextSongSegments = validSegments(segments)
        if (song != null) {
            prepareNextPlayer(song)
        } else {
            nextPlayer.stop()
            preloadedStreamPath = null
        }
    }

    private fun prepareNextPlayer(song: SongEntity) {
        if (isMissingFile(song)) return
        if (isStream(song)) {
            // Opening a stream now would leave it idle for minutes; progressRunnable buffers it near the end
            if (preloadedStreamPath != song.filePath) {
                nextPlayer.stop()
                preloadedStreamPath = null
            }
            return
        }
        loadIntoNextPlayer(song)
    }

    private fun loadIntoNextPlayer(song: SongEntity) {
        nextPlayer.stop()
        nextPlayer.playWhenReady = false
        nextPlayer.setMediaItem(MediaItem.fromUri(Uri.parse(song.filePath)))
        nextPlayer.volume = 0.0f
        nextPlayer.prepare()
        preloadedStreamPath = if (isStream(song)) song.filePath else null
    }

    fun pause() {
        if (isCrossfading) {
            nextPlayer.pause()
        }
        currentPlayer.pause()
        _isPlaying.value = false
    }

    fun setVolume(volume: Float) {
        userVolume = volume.coerceIn(0f, 1f)
        applyCurrentVolume()
        if (isCrossfading) {
            val nextMult = getReplayGainMultiplier(nextSong)
            nextPlayer.volume = (userVolume * nextMult).coerceIn(0f, 1f)
        }
    }

    fun resume() {
        if (currentSong == null) return
        when (currentPlayer.playbackState) {
            Player.STATE_IDLE -> currentPlayer.prepare() // recovers after a playback error
            Player.STATE_ENDED -> restartCurrentTrack()
            else -> if (trackEndNotified) restartCurrentTrack()
        }
        if (isCrossfading) {
            nextPlayer.play()
            handler.removeCallbacks(crossfadeRunnable)
            handler.post(crossfadeRunnable)
        }
        currentPlayer.play()
        _isPlaying.value = true
        handler.removeCallbacks(progressRunnable)
        handler.post(progressRunnable)
    }

    private fun restartCurrentTrack() {
        if (isCrossfading) return
        trackEndNotified = false
        currentSegmentIndex = 0
        val start = activeSegments?.firstOrNull()?.startMs ?: 0L
        currentPlayer.seekTo(start)
        _playbackProgress.value = start
    }

    fun seekTo(positionMs: Long) {
        if (isCrossfading) {
            cancelCrossfade()
        }
        cancelSegmentJump()
        trackEndNotified = false
        val segs = activeSegments
        val targetPosition = if (!segs.isNullOrEmpty()) {
            val inSeg = segs.find { positionMs in it.startMs..it.endMs }
            if (inSeg != null) {
                currentSegmentIndex = segs.indexOf(inSeg)
                _currentActiveSegmentIndex.value = currentSegmentIndex
                positionMs
            } else {
                val nextSeg = segs.firstOrNull { it.startMs > positionMs }
                if (nextSeg != null) {
                    currentSegmentIndex = segs.indexOf(nextSeg)
                    _currentActiveSegmentIndex.value = currentSegmentIndex
                    nextSeg.startMs
                } else {
                    currentSegmentIndex = segs.size - 1
                    _currentActiveSegmentIndex.value = currentSegmentIndex
                    segs.last().endMs
                }
            }
        } else {
            _currentActiveSegmentIndex.value = null
            positionMs
        }

        currentPlayer.seekTo(targetPosition)
        _playbackProgress.value = targetPosition

        onSeeked?.invoke()
    }

    /** Unloads everything, e.g. when the last song in the queue was deleted. */
    fun clear() {
        if (isCrossfading) cancelCrossfade()
        cancelSegmentJump()
        playRequestId++
        playerA.stop()
        playerB.stop()
        preloadedStreamPath = null
        currentSong = null
        nextSong = null
        nextSongSegments = null
        activeSegments = null
        cachedDurationMs = 0L
        currentSponsorSegments = emptyList()
        lastSponsorFetchedVideoId = null
        _currentActiveSegmentIndex.value = null
        _playbackProgress.value = 0L
        _isPlaying.value = false
        _currentPlayingSong.value = null
    }

    fun getDuration(): Long {
        return getPlayerOrSongDuration(currentPlayer, currentSong)
    }

    private val fadeSteps = 50
    private var stepDuration = 100L
    private var currentCrossfadeStep = 0

    private val crossfadeRunnable = object : Runnable {
        override fun run() {
            if (!isCrossfading) return
            
            // If the user paused during the fade, wait for resume() to restart
            if (!currentPlayer.playWhenReady && !nextPlayer.playWhenReady) return

            val outgoingFinished = currentPlayer.playbackState == Player.STATE_ENDED
            if (nextPlayer.playbackState == Player.STATE_BUFFERING && !outgoingFinished) {
                // Incoming song isn't audible yet: hold the fade instead of fading into silence
                handler.postDelayed(this, stepDuration)
                return
            }

            currentCrossfadeStep++
            if (outgoingFinished || currentCrossfadeStep >= fadeSteps) {
                finishCrossfade()
                return
            }

            val ratio = (currentCrossfadeStep.toFloat() / fadeSteps).coerceIn(0f, 1f)
            currentPlayer.volume = (equalPowerFadeOut(ratio) * currentTargetVolume()).coerceIn(0f, 1f)
            nextPlayer.volume = (equalPowerFadeIn(ratio) * userVolume * getReplayGainMultiplier(nextSong)).coerceIn(0f, 1f)
            handler.postDelayed(this, stepDuration)
        }
    }

    /** Makes the incoming song the current one: swaps players, UI title and segments. */
    private fun finishCrossfade() {
        val incomingSong = nextSong ?: return cancelCrossfade()
        handler.removeCallbacks(crossfadeRunnable)
        playRequestId++
        isCrossfading = false
        _isCrossfadingFlow.value = false

        val outgoing = currentPlayer
        currentPlayer = nextPlayer
        nextPlayer = outgoing
        outgoing.stop()

        currentSong = incomingSong
        cachedDurationMs = 0L
        trackEndNotified = false
        crossfadeSuppressed = false
        preloadedStreamPath = null
        nextSong = null
        activeSegments = nextSongSegments
        nextSongSegments = null
        currentSegmentIndex = 0
        autoAdvanceOnEnd = true

        _playbackProgress.value = currentPlayer.currentPosition.coerceAtLeast(0L)
        _currentPlayingSong.value = incomingSong
        _isPlaying.value = currentPlayer.playWhenReady

        applyCurrentVolume()
        fetchSponsorBlockSegments(incomingSong.youtubeVideoId)
        onTrackStarted(incomingSong)
        onCrossfadeCompleted?.invoke(incomingSong) ?: onTrackEnded()
    }

    private fun startCrossfade(durationMs: Long = crossfadeDurationMs) {
        val incomingSong = nextSong ?: return

        isCrossfading = true
        _isCrossfadingFlow.value = true
        
        // Start the incoming song underneath, reusing an already buffered stream
        if (preloadedStreamPath == null || preloadedStreamPath != incomingSong.filePath) {
            loadIntoNextPlayer(incomingSong)
        }
        val incomingInitialSeek = nextSongSegments?.firstOrNull()?.startMs ?: 0L
        if (incomingInitialSeek > 0L) nextPlayer.seekTo(incomingInitialSeek)
        nextPlayer.play()
        _isPlaying.value = true

        stepDuration = (durationMs / fadeSteps).coerceAtLeast(10L)
        currentCrossfadeStep = 0
        handler.removeCallbacks(crossfadeRunnable)
        handler.post(crossfadeRunnable)
    }

    private fun cancelCrossfade() {
        isCrossfading = false
        _isCrossfadingFlow.value = false
        handler.removeCallbacks(crossfadeRunnable)
        nextPlayer.stop()
        nextPlayer.volume = 0.0f
        preloadedStreamPath = null
        applyCurrentVolume()
        // nextSong and its segments stay valid: the queue position hasn't moved
    }

    private var segmentJumpRunnable: Runnable? = null

    private fun cancelSegmentJump() {
        isTransitioningSegment = false
        segmentJumpRunnable?.let {
            handler.removeCallbacks(it)
            segmentJumpRunnable = null
            applyCurrentVolume()
        }
    }

    /** Fades out, seeks and fades back in over a few milliseconds to avoid clicks. */
    private fun performSmoothSegmentJump(targetMs: Long) {
        val player = currentPlayer
        val steps = 3
        var step = 0
        val jump = object : Runnable {
            override fun run() {
                step++
                if (step <= steps) {
                    player.volume = equalPowerFadeOut(step.toFloat() / steps) * currentTargetVolume()
                    if (step == steps) {
                        player.seekTo(targetMs)
                        _playbackProgress.value = targetMs
                    }
                } else {
                    player.volume = equalPowerFadeIn((step - steps).toFloat() / steps) * currentTargetVolume()
                }
                if (step < steps * 2) {
                    handler.postDelayed(this, 15L)
                } else {
                    segmentJumpRunnable = null
                }
            }
        }
        segmentJumpRunnable = jump
        handler.post(jump)
    }

    companion object {
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val STREAM_PRELOAD_MS = 20_000L

        fun equalPowerFadeIn(ratio: Float): Float {
            val clamped = ratio.coerceIn(0f, 1f)
            return Math.sin(clamped * (Math.PI / 2.0)).toFloat()
        }

        fun equalPowerFadeOut(ratio: Float): Float {
            val clamped = ratio.coerceIn(0f, 1f)
            return Math.cos(clamped * (Math.PI / 2.0)).toFloat()
        }
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        playerA.release()
        playerB.release()
    }
}
