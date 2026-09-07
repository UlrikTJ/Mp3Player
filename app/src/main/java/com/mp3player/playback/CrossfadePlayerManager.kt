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
    private val onPrepareNextSong: (() -> SongEntity?)? = null
) {
    private val httpDataSourceFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
        .setUserAgent("Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
        .setConnectTimeoutMs(15000)
        .setReadTimeoutMs(15000)
        .setAllowCrossProtocolRedirects(true)

    private val mediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
        androidx.media3.datasource.DefaultDataSource.Factory(context, httpDataSourceFactory)
    )

    // Two players for crossfading with WAKE_MODE_LOCAL so CPU stays awake when screen is closed
    private var playerA: ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(mediaSourceFactory)
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .build()
    private var playerB: ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(mediaSourceFactory)
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .build()
    
    private var currentPlayer: ExoPlayer = playerA
    private var nextPlayer: ExoPlayer = playerB

    private var consecutiveErrorCount: Int = 0
    private var lastErrorTimestamp: Long = 0L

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

    private val prefs = context.getSharedPreferences("music_player_prefs", Context.MODE_PRIVATE)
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

    private fun applyCurrentVolume() {
        val mult = getReplayGainMultiplier(currentSong)
        currentPlayer.volume = (userVolume * mult).coerceIn(0f, 1f)
    }

    private fun fetchSponsorBlockSegments(videoId: String?) {
        if (videoId.isNullOrBlank() || !isSponsorBlockEnabled) {
            currentSponsorSegments = emptyList()
            lastSponsorFetchedVideoId = null
            return
        }
        if (videoId == lastSponsorFetchedVideoId) return
        lastSponsorFetchedVideoId = videoId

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
                } else {
                    handler.post { currentSponsorSegments = emptyList() }
                }
            } catch (e: Exception) {
                handler.post { currentSponsorSegments = emptyList() }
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
        isTransitioningSegment = false
        val valid = segments?.filter { it.endMs > it.startMs }
        activeSegments = if (valid.isNullOrEmpty()) null else valid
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

    fun setNextSongSegments(segments: List<SegmentRange>?) {
        val valid = segments?.filter { it.endMs > it.startMs }
        nextSongSegments = if (valid.isNullOrEmpty()) null else valid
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
                cachedDurationMs = songDur
                return songDur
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
                                    onTrackEnded()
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
                    val isRepeatingSameSong = freshNext != null && currentSong != null && freshNext.id == currentSong?.id

                    if (!isCrossfading && !hasActiveSegments && !isRepeatingSameSong && fadeOutDuration > 3000L && effectiveCrossfadeMs > 0 &&
                        (fadeOutDuration - fadeOutPosition) <= effectiveCrossfadeMs && (fadeOutDuration - fadeOutPosition) > 0) {
                        if (freshNext != null) {
                            nextSong = freshNext
                            startCrossfade(effectiveCrossfadeMs)
                        }
                    }
                    
                    // End of track fallback
                    if (!currentPlayer.isPlaying && fadeOutPosition >= fadeOutDuration && fadeOutDuration > 0 && !isCrossfading) {
                        if (hasActiveSegments && !autoAdvanceOnEnd) {
                            pause()
                        } else if (!isCrossfading) {
                            onTrackEnded()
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
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && player === currentPlayer && !isCrossfading) {
                    onTrackEnded()
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                error.printStackTrace()
                val now = System.currentTimeMillis()
                if (now - lastErrorTimestamp < 2000) {
                    consecutiveErrorCount++
                } else {
                    consecutiveErrorCount = 1
                }
                lastErrorTimestamp = now

                if (consecutiveErrorCount >= 3) {
                    consecutiveErrorCount = 0
                    pause()
                    _isPlaying.value = false
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(
                            context,
                            "Playback error: Unable to play track (${error.errorCodeName})",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                    return
                }

                // Post with slight delay so the looper drains pending touch events and avoids synchronous ANR recursion
                handler.postDelayed({
                    if (player === currentPlayer) {
                        onTrackEnded()
                    } else if (player === nextPlayer && isCrossfading) {
                        cancelCrossfade()
                        onTrackEnded()
                    }
                }, 300)
            }
        })
    }

    fun setCrossfadeDuration(seconds: Int) {
        crossfadeDurationMs = seconds * 1000L
    }

    fun play(
        song: SongEntity,
        nextSongToPrepare: SongEntity? = null,
        segments: List<SegmentRange>? = null,
        autoAdvance: Boolean = true
    ) {
        if (isCrossfading) {
            cancelCrossfade()
        }

        if (song.id > 0 && !song.filePath.startsWith("http") && !java.io.File(song.filePath).exists()) {
            onTrackEnded()
            return
        }

        currentSong = song
        cachedDurationMs = 0L // Reset cache for new song
        _currentPlayingSong.value = song
        nextSong = nextSongToPrepare
        autoAdvanceOnEnd = autoAdvance
        isTransitioningSegment = false
        val valid = segments?.filter { it.endMs > it.startMs }
        activeSegments = if (valid.isNullOrEmpty()) null else valid
        currentSegmentIndex = 0
        _currentActiveSegmentIndex.value = if (!activeSegments.isNullOrEmpty()) 0 else null
        val initialSeek = activeSegments?.firstOrNull()?.startMs ?: 0L
        _playbackProgress.value = initialSeek

        val mediaItem = MediaItem.fromUri(Uri.parse(song.filePath))
        currentPlayer.setMediaItem(mediaItem)
        applyCurrentVolume()
        currentPlayer.prepare()
        currentPlayer.seekTo(initialSeek)
        currentPlayer.play()
        _isPlaying.value = true
        fetchSponsorBlockSegments(song.youtubeVideoId)
        onTrackStarted(song)

        if (nextSongToPrepare != null) {
            prepareNextPlayer(nextSongToPrepare)
        }
    }

    fun prepare(
        song: SongEntity,
        nextSongToPrepare: SongEntity? = null,
        segments: List<SegmentRange>? = null,
        autoAdvance: Boolean = true
    ) {
        if (isCrossfading) {
            cancelCrossfade()
        }

        val file = java.io.File(song.filePath)
        if (song.id > 0 && !song.filePath.startsWith("http") && !file.exists()) {
            return
        }

        currentSong = song
        cachedDurationMs = 0L
        _currentPlayingSong.value = song
        nextSong = nextSongToPrepare
        autoAdvanceOnEnd = autoAdvance
        isTransitioningSegment = false

        val valid = segments?.filter { it.endMs > it.startMs }
        activeSegments = if (valid.isNullOrEmpty()) null else valid
        currentSegmentIndex = 0
        _currentActiveSegmentIndex.value = if (!activeSegments.isNullOrEmpty()) 0 else null
        val initialSeek = activeSegments?.firstOrNull()?.startMs ?: 0L
        _playbackProgress.value = initialSeek

        val mediaItem = MediaItem.fromUri(Uri.parse(song.filePath))
        currentPlayer.setMediaItem(mediaItem)
        applyCurrentVolume()
        currentPlayer.prepare()
        currentPlayer.seekTo(initialSeek)
        _isPlaying.value = false
        fetchSponsorBlockSegments(song.youtubeVideoId)

        if (nextSongToPrepare != null) {
            prepareNextPlayer(nextSongToPrepare)
        }
    }

    fun setNextSong(song: SongEntity?) {
        nextSong = song
        if (song != null && !isCrossfading) {
            prepareNextPlayer(song)
        } else if (song == null && !isCrossfading) {
            nextPlayer.stop()
        }
    }

    private fun prepareNextPlayer(song: SongEntity) {
        val file = java.io.File(song.filePath)
        if (song.id > 0 && !song.filePath.startsWith("http") && !file.exists()) return

        nextPlayer.stop()
        val mediaItem = MediaItem.fromUri(Uri.parse(song.filePath))
        nextPlayer.setMediaItem(mediaItem)
        nextPlayer.volume = 0.0f
        nextPlayer.prepare()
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
        if (isCrossfading) {
            nextPlayer.play()
            handler.post(crossfadeRunnable)
        }
        currentPlayer.play()
        _isPlaying.value = true
        handler.post(progressRunnable)
    }

    fun seekTo(positionMs: Long) {
        if (isCrossfading) {
            cancelCrossfade()
        }
        isTransitioningSegment = false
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

        val next = onPrepareNextSong?.invoke() ?: nextSong
        if (next != null) {
            setNextSong(next)
        }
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
            if (!currentPlayer.isPlaying && !nextPlayer.isPlaying) {
                return
            }
            
            currentCrossfadeStep++
            val ratio = (currentCrossfadeStep.toFloat() / fadeSteps).coerceIn(0f, 1f)
            
            val inVolume = equalPowerFadeIn(ratio)
            val outVolume = equalPowerFadeOut(ratio)

            val currentMult = getReplayGainMultiplier(currentSong)
            val nextMult = getReplayGainMultiplier(nextSong)

            currentPlayer.volume = (outVolume * userVolume * currentMult).coerceIn(0f, 1f)
            nextPlayer.volume = (inVolume * userVolume * nextMult).coerceIn(0f, 1f)

            if (currentCrossfadeStep < fadeSteps) {
                handler.postDelayed(this, stepDuration)
            } else {
                // Crossfade complete: switch UI title and active player to incoming song
                val incomingSong = nextSong ?: return
                currentPlayer.stop()

                // Swap player identities
                val tempPlayer = currentPlayer
                currentPlayer = nextPlayer
                nextPlayer = tempPlayer

                currentSong = incomingSong
                cachedDurationMs = 0L
                _currentPlayingSong.value = incomingSong
                nextSong = null
                isCrossfading = false
                _isCrossfadingFlow.value = false
                _isPlaying.value = currentPlayer.isPlaying

                applyCurrentVolume()
                fetchSponsorBlockSegments(incomingSong.youtubeVideoId)

                // Transfer next song segments to active segments
                activeSegments = nextSongSegments
                nextSongSegments = null
                currentSegmentIndex = 0

                onTrackStarted(incomingSong)

                if (onCrossfadeCompleted != null) {
                    onCrossfadeCompleted.invoke(incomingSong)
                } else {
                    onTrackEnded()
                }
            }
        }
    }

    private fun startCrossfade(durationMs: Long = crossfadeDurationMs) {
        val incomingSong = nextSong ?: return

        isCrossfading = true
        _isCrossfadingFlow.value = true
        
        // Prepare & start incoming song underneath
        nextPlayer.stop()
        val mediaItem = MediaItem.fromUri(Uri.parse(incomingSong.filePath))
        nextPlayer.setMediaItem(mediaItem)
        nextPlayer.volume = 0.0f
        nextPlayer.prepare()
        val incomingInitialSeek = nextSongSegments?.firstOrNull()?.startMs ?: 0L
        nextPlayer.seekTo(incomingInitialSeek)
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
        currentPlayer.volume = 1.0f
        nextSong = null
        nextSongSegments = null
    }

    private fun performSmoothSegmentJump(targetMs: Long) {
        val player = currentPlayer
        val steps = 3
        val stepMs = 15L
        
        var step = 0
        val fadeOutRunnable = object : Runnable {
            override fun run() {
                step++
                val ratio = (step.toFloat() / steps).coerceIn(0f, 1f)
                player.volume = equalPowerFadeOut(ratio)
                if (step < steps) {
                    handler.postDelayed(this, stepMs)
                } else {
                    player.seekTo(targetMs)
                    _playbackProgress.value = targetMs
                    
                    var inStep = 0
                    val fadeInRunnable = object : Runnable {
                        override fun run() {
                            inStep++
                            val inRatio = (inStep.toFloat() / steps).coerceIn(0f, 1f)
                            player.volume = equalPowerFadeIn(inRatio)
                            if (inStep < steps) {
                                handler.postDelayed(this, stepMs)
                            } else {
                                player.volume = 1.0f
                            }
                        }
                    }
                    handler.postDelayed(fadeInRunnable, stepMs)
                }
            }
        }
        handler.post(fadeOutRunnable)
    }

    companion object {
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
