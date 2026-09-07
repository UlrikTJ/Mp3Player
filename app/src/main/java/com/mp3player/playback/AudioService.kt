package com.mp3player.playback

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.media.AudioManager
import android.util.Log
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.net.Uri
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.media.MediaBrowserServiceCompat
import coil.ImageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.mp3player.MainActivity
import com.mp3player.R
import com.mp3player.data.entity.SongEntity
import com.mp3player.widget.MusicAppWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AudioService : MediaBrowserServiceCompat() {

    private val binder = AudioBinder()
    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private lateinit var playerManager: CrossfadePlayerManager
    private lateinit var mediaSession: MediaSessionCompat

    private val NOTIFICATION_ID = 1001
    private val CHANNEL_ID = "mp3player_playback_channel"

    private var currentArtworkBitmap: Bitmap? = null
    private var audioManager: AudioManager? = null
    private lateinit var voiceCommandManager: VoiceCommandManager

    private var playbackStateJob: Job? = null
    private var progressUpdateJob: Job? = null
    private var voiceStopJob: Job? = null
    private var activeFocusRequest: android.media.AudioFocusRequest? = null
    private var resumeOnFocusGain = false
    private var isDucked = false

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnFocusGain = false
                isDucked = false
                if (playerManager.isPlaying.value) {
                    playerManager.pause()
                    playerManager.currentPlayingSong.value?.let { song ->
                        updateNotification(song, false)
                        updateWidgetFromService(song, false, playerManager.playbackProgress.value)
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (playerManager.isPlaying.value) {
                    resumeOnFocusGain = true
                    playerManager.pause()
                    playerManager.currentPlayingSong.value?.let { song ->
                        updateNotification(song, false)
                        updateWidgetFromService(song, false, playerManager.playbackProgress.value)
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (playerManager.isPlaying.value) {
                    isDucked = true
                    playerManager.setVolume(0.2f)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (isDucked) {
                    isDucked = false
                    playerManager.setVolume(1.0f)
                } else if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    playerManager.resume()
                    playerManager.currentPlayingSong.value?.let { song ->
                        updateNotification(song, true)
                        updateWidgetFromService(song, true, playerManager.playbackProgress.value)
                    }
                }
            }
        }
    }

    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val focusRequest = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
            activeFocusRequest = focusRequest
            val res = am.requestAudioFocus(focusRequest)
            res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED || res == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        } else {
            @Suppress("DEPRECATION")
            val res = am.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
            res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            activeFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            activeFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(audioFocusChangeListener)
        }
    }

    var onTrackEndedListener: (() -> Unit)? = null
    var onTrackStartedListener: ((SongEntity) -> Unit)? = null
    var onCrossfadeCompletedListener: ((SongEntity) -> Unit)? = null
    var onPrepareNextSongListener: (() -> SongEntity?)? = null
    var onSkipNextListener: (() -> Unit)? = null
    var onSkipPreviousListener: (() -> Unit)? = null
    var onToggleShuffleListener: (() -> Unit)? = null
    var onToggleRepeatListener: (() -> Unit)? = null
    var onRecentlyPlayedListener: (() -> List<SongEntity>)? = null
    var onActivePlaylistSongsListener: (() -> List<SongEntity>)? = null
    var onUpcomingOrTopSongsListener: (() -> List<SongEntity>)? = null
    var onPlaySpecificSongListener: ((Int) -> Unit)? = null
    var onPlayFirstPlaylistListener: (() -> Unit)? = null
    var onActivePlaylistIdListener: (() -> Int?)? = null
    var onPlaylistStatsListener: (() -> List<com.mp3player.data.dao.SongStats>)? = null

    private fun updateWidgetFromService(song: SongEntity?, isPlaying: Boolean, progressMs: Long = 0L) {

        val sharedPrefs = getSharedPreferences("Mp3PlayerPrefs", MODE_PRIVATE)
        val shuffle = sharedPrefs.getBoolean("weighted_shuffle", true)
        val repeat = sharedPrefs.getBoolean("is_looping", false)
        val upcomingSongs = onUpcomingOrTopSongsListener?.invoke() ?: emptyList()
        val playlistSongs = onActivePlaylistSongsListener?.invoke() ?: emptyList()
        val activePlaylistId = onActivePlaylistIdListener?.invoke()
        val stats = onPlaylistStatsListener?.invoke() ?: emptyList()
        MusicAppWidgetProvider.updateWidget(
            context = this,
            song = song,
            isPlaying = isPlaying,
            isShuffleEnabled = shuffle,
            isRepeatEnabled = repeat,
            artworkBitmap = currentArtworkBitmap,
            progressMs = progressMs,
            recentSongs = upcomingSongs,
            playlistSongs = playlistSongs,
            activePlaylistId = activePlaylistId,
            stats = stats
        )
    }


    inner class AudioBinder : Binder() {
        fun getService(): AudioService = this@AudioService
    }

    // Audio becoming noisy receiver (headset disconnect)
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                // Pause playback when headphones are unplugged or Bluetooth disconnects
                if (playerManager.isPlaying.value) {
                    playerManager.pause()
                    playerManager.currentPlayingSong.value?.let { song ->
                        updateNotification(song, false)
                        updateWidgetFromService(song, false, playerManager.playbackProgress.value)
                    }
                }
            }
        }
    }
    private var noisyReceiverRegistered = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        PlaybackStateManager.init(this)

        // Immediate foreground start satisfies Android's 5-second requirement 100% of the time
        val initialNotification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Mp3Player")
            .setContentText("Ready")
            .setSmallIcon(R.drawable.ic_music_note)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(false)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, initialNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        mediaSession = MediaSessionCompat(this, "Mp3PlayerAudioService").apply {

            isActive = true

            // MediaSession Callback for earbud/headset/Bluetooth controls and lock screen
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    if (requestAudioFocus()) {
                        if (playerManager.currentPlayingSong.value != null || restoreAndResumeSavedState()) {
                            playerManager.resume()
                            playerManager.currentPlayingSong.value?.let { song ->
                                updateNotification(song, true)
                                updateWidgetFromService(song, true, playerManager.playbackProgress.value)
                            }
                        }
                    }
                }

                override fun onPause() {
                    playerManager.pause()
                    playerManager.currentPlayingSong.value?.let { song ->
                        updateNotification(song, false)
                        updateWidgetFromService(song, false, playerManager.playbackProgress.value)
                    }
                }

                override fun onSkipToNext() {
                    if (onSkipNextListener != null) {
                        onSkipNextListener?.invoke()
                    } else {
                        onTrackEndedListener?.invoke()
                    }
                }

                override fun onSkipToPrevious() {
                    onSkipPreviousListener?.invoke()
                }

                override fun onStop() {
                    abandonAudioFocus()
                    playerManager.pause()
                    playerManager.currentPlayingSong.value?.let { song ->
                        updateNotification(song, false)
                        updateWidgetFromService(song, false, playerManager.playbackProgress.value)
                    }
                }

                override fun onSeekTo(pos: Long) {
                    playerManager.seekTo(pos)
                }

                override fun onSetShuffleMode(shuffleMode: Int) {
                    toggleShuffleMode()
                }

                override fun onSetRepeatMode(repeatMode: Int) {
                    toggleRepeatMode()
                }

                override fun onCustomAction(action: String?, extras: Bundle?) {
                    when (action) {
                        ACTION_TOGGLE_SHUFFLE -> toggleShuffleMode()
                        ACTION_TOGGLE_REPEAT -> toggleRepeatMode()
                    }
                }

                override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
                    if (mediaId == null) return
                    serviceScope.launch(Dispatchers.IO) {
                        try {
                            val db = com.mp3player.data.database.AppDatabase.getDatabase(this@AudioService)
                            val musicDao = db.musicDao()
                            if (mediaId.startsWith(PREFIX_SONG)) {
                                val songId = mediaId.removePrefix(PREFIX_SONG).toIntOrNull() ?: return@launch
                                val song = musicDao.getSongById(songId) ?: return@launch
                                withContext(Dispatchers.Main) {
                                    if (requestAudioFocus()) {
                                        playerManager.play(song, null)
                                        updateNotification(song, true)
                                        updateWidgetFromService(song, true, 0L)
                                    }
                                }
                            } else if (mediaId.startsWith(PREFIX_PLAYLIST)) {
                                val playlistId = mediaId.removePrefix(PREFIX_PLAYLIST).toIntOrNull() ?: return@launch
                                val songs = musicDao.getSongsForPlaylistSync(playlistId)
                                if (songs.isNotEmpty()) {
                                    val first = songs.first()
                                    val next = songs.getOrNull(1)
                                    withContext(Dispatchers.Main) {
                                        if (requestAudioFocus()) {
                                            playerManager.play(first, next)
                                            updateNotification(first, true)
                                            updateWidgetFromService(first, true, 0L)
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                }
            })
        }

        sessionToken = mediaSession.sessionToken

        playerManager = CrossfadePlayerManager(
            context = this,
            onTrackEnded = { onTrackEndedListener?.invoke() },
            onTrackStarted = { song ->
                currentArtworkBitmap = null
                onTrackStartedListener?.invoke(song)
                updateNotification(song, playerManager.isPlaying.value)
                updateWidgetFromService(song, playerManager.isPlaying.value, playerManager.playbackProgress.value)
            },
            onCrossfadeCompleted = { song ->
                onCrossfadeCompletedListener?.invoke(song)
            },
            onPrepareNextSong = {
                onPrepareNextSongListener?.invoke()
            }
        )

        // Register audio becoming noisy receiver
        try {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(noisyReceiver, filter)
            }
            noisyReceiverRegistered = true
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        voiceCommandManager = VoiceCommandManager(this) { command ->
            mainHandler.post {
                when (command) {
                    VoiceCommand.PLAY -> {
                        if (requestAudioFocus()) {
                            playerManager.resume()
                            playerManager.currentPlayingSong.value?.let { song ->
                                updateNotification(song, true)
                                updateWidgetFromService(song, true, playerManager.playbackProgress.value)
                            }
                        }
                    }
                    VoiceCommand.PAUSE -> {
                        playerManager.pause()
                        playerManager.currentPlayingSong.value?.let { song ->
                            updateNotification(song, false)
                            updateWidgetFromService(song, false, playerManager.playbackProgress.value)
                        }
                    }
                    VoiceCommand.SKIP -> {
                        if (onSkipNextListener != null) {
                            onSkipNextListener?.invoke()
                        } else {
                            onTrackEndedListener?.invoke()
                        }
                    }
                    VoiceCommand.PREVIOUS -> {
                        onSkipPreviousListener?.invoke()
                    }
                    VoiceCommand.UNKNOWN -> {}
                }
            }
        }

        playbackStateJob = CoroutineScope(Dispatchers.Main).launch {
            playerManager.isPlaying.collect { isPlaying ->
                if (isPlaying) requestAudioFocus()

                // Contextual Gating: listen during playback + 5-minute buffer after pause
                val sharedPrefs = getSharedPreferences("Mp3PlayerPrefs", MODE_PRIVATE)
                val isVoiceControlEnabled = sharedPrefs.getBoolean("voice_controls_enabled", false)

                if (isVoiceControlEnabled) {
                    if (isPlaying) {
                        // Playing: cancel any pending stop and ensure we're listening
                        voiceStopJob?.cancel()
                        voiceStopJob = null
                        voiceCommandManager.startListening()
                    } else {
                        // Paused: keep listening for 5 more minutes so the user can
                        // say "play" to resume, then shut off to conserve battery.
                        voiceStopJob?.cancel()
                        voiceStopJob = launch {
                            delay(5 * 60 * 1000L) // 5-minute buffer
                            voiceCommandManager.stopListening()
                        }
                    }
                } else {
                    voiceStopJob?.cancel()
                    voiceStopJob = null
                    voiceCommandManager.stopListening()
                }

                playerManager.currentPlayingSong.value?.let { song ->
                    updateNotification(song, isPlaying)
                    updateWidgetFromService(song, isPlaying, playerManager.playbackProgress.value)
                }
            }
        }

        progressUpdateJob = CoroutineScope(Dispatchers.Main).launch {
            playerManager.playbackProgress.collect { progressMs ->
                playerManager.currentPlayingSong.value?.let { song ->
                    MusicAppWidgetProvider.updateProgressOnly(this@AudioService, playerManager.isPlaying.value, progressMs, song.durationMs)
                }
                // Save seek position periodically for state restoration
                if (progressMs > 0 && progressMs % 5000 < 250) {
                    PlaybackStateManager.saveSeekPosition(progressMs)
                }
            }
        }

    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Intent.ACTION_MEDIA_BUTTON == intent?.action) {
            androidx.media.session.MediaButtonReceiver.handleIntent(mediaSession, intent)
        }

        when (intent?.action) {
            ACTION_PLAY_PAUSE -> {
                if (playerManager.currentPlayingSong.value != null) {
                    val nextState = !playerManager.isPlaying.value
                    if (playerManager.isPlaying.value) {
                        playerManager.pause()
                    } else {
                        playerManager.resume()
                    }
                    playerManager.currentPlayingSong.value?.let { song ->
                        updateNotification(song, nextState)
                        updateWidgetFromService(song, nextState, playerManager.playbackProgress.value)
                    }
                } else {
                    // Try to restore from saved state first (cold start from widget)
                    if (restoreAndResumeSavedState()) {
                        // Successfully restored - state will be playing
                    } else {
                        // Fallback to ViewModel listener (if Activity is alive)
                        onPlayFirstPlaylistListener?.invoke()
                    }
                }
            }

            ACTION_SKIP_NEXT -> {
                if (playerManager.currentPlayingSong.value != null || restoreAndResumeSavedState()) {
                    if (onSkipNextListener != null) {
                        onSkipNextListener?.invoke()
                    } else {
                        onTrackEndedListener?.invoke()
                    }
                }
            }
            ACTION_SKIP_PREVIOUS -> {
                if (playerManager.currentPlayingSong.value != null) {
                    onSkipPreviousListener?.invoke()
                } else if (restoreAndResumeSavedState()) {
                    onSkipPreviousListener?.invoke()
                }
            }
            ACTION_TOGGLE_SHUFFLE -> {
                toggleShuffleMode()
            }
            ACTION_TOGGLE_REPEAT -> {
                toggleRepeatMode()
            }
            ACTION_PLAY_SPECIFIC_SONG -> {
                val songId = intent.getIntExtra(EXTRA_SONG_ID, -1)
                if (songId != -1) {
                    if (onPlaySpecificSongListener != null) {
                        onPlaySpecificSongListener?.invoke(songId)
                    } else {
                        serviceScope.launch(Dispatchers.IO) {
                            try {
                                val db = com.mp3player.data.database.AppDatabase.getDatabase(this@AudioService)
                                val song = db.musicDao().getSongById(songId)
                                if (song != null) {
                                    withContext(Dispatchers.Main) {
                                        playerManager.play(song, null)
                                        updateNotification(song, true)
                                        updateWidgetFromService(song, true, 0L)
                                    }
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                            }
                        }
                    }
                }
            }
        }
        return Service.START_NOT_STICKY
    }

    /**
     * Attempts to restore the last saved playback state and resume playing.
     * Called when the service receives a widget intent but has no active song.
     * Returns true if state was successfully restored.
     */
    private fun restoreAndResumeSavedState(): Boolean {
        val savedState = PlaybackStateManager.getSavedState() ?: return false
        if (savedState.filePath.isBlank()) return false
        
        // Verify the file still exists (for local files)
        if (!savedState.filePath.startsWith("http") && !java.io.File(savedState.filePath).exists()) {
            return false
        }
        
        val restoredSong = com.mp3player.data.entity.SongEntity(
            id = savedState.currentSongId,
            title = savedState.title,
            artist = savedState.artist,
            album = "",
            filePath = savedState.filePath,
            artworkPath = savedState.artworkPath,
            durationMs = savedState.durationMs,
            source = if (savedState.filePath.startsWith("http")) "YOUTUBE" else "LOCAL",
            youtubeVideoId = null
        )
        
        playerManager.play(restoredSong)
        if (savedState.seekPositionMs > 0) {
            playerManager.seekTo(savedState.seekPositionMs)
        }
        return true
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (SERVICE_INTERFACE == intent?.action) {
            return super.onBind(intent)
        }
        return binder
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot {
        return BrowserRoot(MEDIA_ROOT_ID, null)
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>
    ) {
        result.detach()
        serviceScope.launch(Dispatchers.IO) {
            val items = mutableListOf<MediaBrowserCompat.MediaItem>()
            try {
                val db = com.mp3player.data.database.AppDatabase.getDatabase(this@AudioService)
                val musicDao = db.musicDao()

                when (parentId) {
                    MEDIA_ROOT_ID -> {
                        items.add(createBrowsableMediaItem(CATEGORY_PLAYLISTS, "Playlists", "Browse custom playlists", null))
                        items.add(createBrowsableMediaItem(CATEGORY_FAVORITES, "Favorites", "Your starred tracks", null))
                        items.add(createBrowsableMediaItem(CATEGORY_ALL_SONGS, "All Songs", "All library tracks", null))
                    }
                    CATEGORY_PLAYLISTS -> {
                        val playlists = musicDao.getAllPlaylistsSync()
                        for (pl in playlists) {
                            items.add(createBrowsableMediaItem("$PREFIX_PLAYLIST${pl.id}", pl.name, "Playlist", null))
                        }
                    }
                    CATEGORY_FAVORITES -> {
                        val playlists = musicDao.getAllPlaylistsSync()
                        val favPlaylist = playlists.find { it.name.equals("Favorites", ignoreCase = true) }
                        if (favPlaylist != null) {
                            val favorites = musicDao.getSongsForPlaylistSync(favPlaylist.id)
                            for (song in favorites) {
                                items.add(createPlayableMediaItem(song))
                            }
                        }
                    }
                    CATEGORY_ALL_SONGS -> {
                        val all = musicDao.getAllSongsSync()
                        for (song in all.take(100)) {
                            items.add(createPlayableMediaItem(song))
                        }
                    }
                    else -> {
                        if (parentId.startsWith(PREFIX_PLAYLIST)) {
                            val playlistId = parentId.removePrefix(PREFIX_PLAYLIST).toIntOrNull()
                            if (playlistId != null) {
                                val songs = musicDao.getSongsForPlaylistSync(playlistId)
                                for (song in songs) {
                                    items.add(createPlayableMediaItem(song))
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            withContext(Dispatchers.Main) {
                result.sendResult(items)
            }
        }
    }

    private fun createBrowsableMediaItem(
        id: String,
        title: String,
        subtitle: String,
        iconUri: Uri?
    ): MediaBrowserCompat.MediaItem {
        val description = MediaDescriptionCompat.Builder()
            .setMediaId(id)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setIconUri(iconUri)
            .build()
        return MediaBrowserCompat.MediaItem(
            description,
            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
        )
    }

    private fun createPlayableMediaItem(
        song: SongEntity
    ): MediaBrowserCompat.MediaItem {
        val iconUri = song.artworkPath?.let { path ->
            if (path.startsWith("http")) Uri.parse(path) else Uri.fromFile(java.io.File(path))
        }
        val description = MediaDescriptionCompat.Builder()
            .setMediaId("$PREFIX_SONG${song.id}")
            .setTitle(song.title)
            .setSubtitle(song.artist)
            .setDescription(song.album)
            .setIconUri(iconUri)
            .build()
        return MediaBrowserCompat.MediaItem(
            description,
            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
        )
    }

    fun getPlayerManager(): CrossfadePlayerManager = playerManager

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Playback Control",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Music playback notification controls"
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }    private fun getNotificationServicePendingIntent(requestCode: Int, actionStr: String): PendingIntent {
        val intent = Intent(this@AudioService, AudioService::class.java).apply { action = actionStr }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this@AudioService, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this@AudioService, requestCode, intent, flags)
        }
    }

    fun refreshNotification() {
        val song = playerManager.currentPlayingSong.value ?: return
        updateNotification(song, playerManager.isPlaying.value)
    }

    private fun toggleShuffleMode() {
        if (onToggleShuffleListener != null) {
            onToggleShuffleListener?.invoke()
        } else {
            val sharedPrefs = getSharedPreferences("Mp3PlayerPrefs", MODE_PRIVATE)
            val current = sharedPrefs.getBoolean("weighted_shuffle", true)
            val next = !current
            sharedPrefs.edit().putBoolean("weighted_shuffle", next).apply()
            PlaybackStateManager.saveShuffleRepeatState(next, sharedPrefs.getBoolean("is_looping", false))
        }
        refreshNotification()
    }

    private fun toggleRepeatMode() {
        if (onToggleRepeatListener != null) {
            onToggleRepeatListener?.invoke()
        } else {
            val sharedPrefs = getSharedPreferences("Mp3PlayerPrefs", MODE_PRIVATE)
            val current = sharedPrefs.getBoolean("is_looping", false)
            val next = !current
            sharedPrefs.edit().putBoolean("is_looping", next).apply()
            PlaybackStateManager.saveShuffleRepeatState(sharedPrefs.getBoolean("weighted_shuffle", true), next)
        }
        refreshNotification()
    }

    private fun updateNotification(song: SongEntity, isPlaying: Boolean) {
        val notificationIntent = Intent(this@AudioService, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this@AudioService, 100, notificationIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val prevPendingIntent = getNotificationServicePendingIntent(101, ACTION_SKIP_PREVIOUS)
        val playPausePendingIntent = getNotificationServicePendingIntent(102, ACTION_PLAY_PAUSE)
        val nextPendingIntent = getNotificationServicePendingIntent(103, ACTION_SKIP_NEXT)
        val shufflePendingIntent = getNotificationServicePendingIntent(104, ACTION_TOGGLE_SHUFFLE)
        val repeatPendingIntent = getNotificationServicePendingIntent(105, ACTION_TOGGLE_REPEAT)

        val playPauseIcon = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playPauseText = if (isPlaying) "Pause" else "Play"

        val sharedPrefs = getSharedPreferences("Mp3PlayerPrefs", MODE_PRIVATE)
        val isShuffleEnabled = sharedPrefs.getBoolean("weighted_shuffle", true)
        val isRepeatEnabled = sharedPrefs.getBoolean("is_looping", false)

        val shuffleIcon = if (isShuffleEnabled) R.drawable.ic_widget_shuffle_on else R.drawable.ic_widget_shuffle_off
        val repeatIcon = if (isRepeatEnabled) R.drawable.ic_widget_repeat_on else R.drawable.ic_widget_repeat_off

        // Update MediaSession Metadata immediately
        val metadataBuilder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, song.title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, song.artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, song.album)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, song.durationMs)

        if (currentArtworkBitmap != null) {
            metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, currentArtworkBitmap)
            metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, currentArtworkBitmap)
        }
        mediaSession.setMetadata(metadataBuilder.build())

        // Set shuffle and repeat mode on MediaSession
        mediaSession.setShuffleMode(
            if (isShuffleEnabled) PlaybackStateCompat.SHUFFLE_MODE_ALL else PlaybackStateCompat.SHUFFLE_MODE_NONE
        )
        mediaSession.setRepeatMode(
            if (isRepeatEnabled) PlaybackStateCompat.REPEAT_MODE_ALL else PlaybackStateCompat.REPEAT_MODE_NONE
        )

        // Update PlaybackState with transport controls and custom actions
        val stateBuilder = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                PlaybackStateCompat.ACTION_SEEK_TO or
                PlaybackStateCompat.ACTION_SET_SHUFFLE_MODE or
                PlaybackStateCompat.ACTION_SET_REPEAT_MODE or
                PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or
                PlaybackStateCompat.ACTION_STOP
            )
            .setState(
                if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                playerManager.playbackProgress.value,
                1.0f,
                SystemClock.elapsedRealtime()
            )
            .addCustomAction(
                PlaybackStateCompat.CustomAction.Builder(
                    ACTION_TOGGLE_SHUFFLE,
                    if (isShuffleEnabled) "Shuffle On" else "Shuffle Off",
                    shuffleIcon
                ).build()
            )
            .addCustomAction(
                PlaybackStateCompat.CustomAction.Builder(
                    ACTION_TOGGLE_REPEAT,
                    if (isRepeatEnabled) "Repeat On" else "Repeat Off",
                    repeatIcon
                ).build()
            )
        mediaSession.setPlaybackState(stateBuilder.build())

        // Build Notification
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(song.title)
            .setContentText("${song.artist} • ${song.album}")
            .setSmallIcon(R.drawable.ic_music_note)
            .setContentIntent(pendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(isPlaying)
            .addAction(android.R.drawable.ic_media_previous, "Previous", prevPendingIntent)
            .addAction(playPauseIcon, playPauseText, playPausePendingIntent)
            .addAction(android.R.drawable.ic_media_next, "Next", nextPendingIntent)
            .addAction(shuffleIcon, if (isShuffleEnabled) "Shuffle On" else "Shuffle Off", shufflePendingIntent)
            .addAction(repeatIcon, if (isRepeatEnabled) "Repeat On" else "Repeat Off", repeatPendingIntent)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )

        if (currentArtworkBitmap != null) {
            builder.setLargeIcon(currentArtworkBitmap)
        }

        val notification = builder.build()
        updateWidgetFromService(song, isPlaying, playerManager.playbackProgress.value)

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (this::voiceCommandManager.isInitialized && voiceCommandManager.isActive &&
                androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            type
        } else 0

        try {
            if (isPlaying) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notification, fgsType)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } else {
                // Spotify-style: keep foreground with low-priority notification to prevent process death
                // The notification is non-ongoing so the user can swipe it away
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(NOTIFICATION_ID, notification, fgsType)
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                } catch (e: Exception) {
                    // Fallback: detach foreground and just show notification
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        stopForeground(STOP_FOREGROUND_DETACH)
                    } else {
                        @Suppress("DEPRECATION")
                        stopForeground(false)
                    }
                    val mgr = getSystemService(NotificationManager::class.java)
                    mgr?.notify(NOTIFICATION_ID, notification)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        if (!song.artworkPath.isNullOrEmpty() && currentArtworkBitmap == null) {
            serviceScope.launch(Dispatchers.IO) {
                try {
                    val loader = ImageLoader(this@AudioService)
                    val highResArtPath = if (song.artworkPath.contains("i.ytimg.com") || song.artworkPath.contains("ytimg.com")) {
                        song.artworkPath.replace("/hqdefault.jpg", "/maxresdefault.jpg")
                            .replace("/sddefault.jpg", "/maxresdefault.jpg")
                            .replace("/mqdefault.jpg", "/maxresdefault.jpg")
                            .replace("/default.jpg", "/maxresdefault.jpg")
                    } else {
                        song.artworkPath
                    }

                    var request = ImageRequest.Builder(this@AudioService)
                        .data(highResArtPath)
                        .size(512, 512)
                        .allowHardware(false)
                        .build()
                    var result = loader.execute(request)
                    var drawable = (result as? SuccessResult)?.drawable

                    if (drawable == null && highResArtPath != song.artworkPath) {
                        val sdPath = song.artworkPath.replace("/hqdefault.jpg", "/sddefault.jpg")
                        request = ImageRequest.Builder(this@AudioService)
                            .data(sdPath)
                            .size(512, 512)
                            .allowHardware(false)
                            .build()
                        result = loader.execute(request)
                        drawable = (result as? SuccessResult)?.drawable

                        if (drawable == null) {
                            request = ImageRequest.Builder(this@AudioService)
                                .data(song.artworkPath)
                                .size(512, 512)
                                .allowHardware(false)
                                .build()
                            result = loader.execute(request)
                            drawable = (result as? SuccessResult)?.drawable
                        }
                    }

                    val original = (drawable as? BitmapDrawable)?.bitmap
                    if (original != null && original.width > 0 && original.height > 0) {
                        // Center crop to square without cutting off 30% from square album covers
                        val edge = minOf(original.width, original.height)
                        val xOffset = (original.width - edge) / 2
                        val yOffset = (original.height - edge) / 2
                        val squareBitmap = Bitmap.createBitmap(original, xOffset, yOffset, edge, edge)
                        val scaledBitmap = if (edge > 512) {
                            Bitmap.createScaledBitmap(squareBitmap, 512, 512, true)
                        } else {
                            squareBitmap
                        }
                        currentArtworkBitmap = scaledBitmap
                        
                        // Recurse on main thread to update notification with new artwork
                        withContext(Dispatchers.Main) {
                            updateNotification(song, isPlaying)
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }   

    override fun onDestroy() {
        // Unregister noisy receiver
        if (noisyReceiverRegistered) {
            try {
                unregisterReceiver(noisyReceiver)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            noisyReceiverRegistered = false
        }
        playbackStateJob?.cancel()
        progressUpdateJob?.cancel()
        voiceStopJob?.cancel()
        serviceScope.cancel()
        voiceCommandManager.release()
        onTrackEndedListener = null
        onTrackStartedListener = null
        onCrossfadeCompletedListener = null
        onPrepareNextSongListener = null
        onSkipNextListener = null
        onSkipPreviousListener = null
        onToggleShuffleListener = null
        onToggleRepeatListener = null
        onRecentlyPlayedListener = null
        onActivePlaylistSongsListener = null
        onUpcomingOrTopSongsListener = null
        onPlaySpecificSongListener = null
        onPlayFirstPlaylistListener = null
        onActivePlaylistIdListener = null
        onPlaylistStatsListener = null

        EqualizerManager.release()
        abandonAudioFocus()
        
        mediaSession.isActive = false
        mediaSession.release()
        playerManager.release()
        super.onDestroy()
    }

    companion object {
        private const val MEDIA_ROOT_ID = "media_root_id"
        private const val CATEGORY_PLAYLISTS = "category_playlists"
        private const val CATEGORY_FAVORITES = "category_favorites"
        private const val CATEGORY_ALL_SONGS = "category_all_songs"
        private const val PREFIX_PLAYLIST = "playlist_"
        private const val PREFIX_SONG = "song_"

        const val ACTION_PLAY_PAUSE = "com.mp3player.ACTION_PLAY_PAUSE"
        const val ACTION_SKIP_NEXT = "com.mp3player.ACTION_SKIP_NEXT"
        const val ACTION_SKIP_PREVIOUS = "com.mp3player.ACTION_SKIP_PREVIOUS"
        const val ACTION_TOGGLE_SHUFFLE = "com.mp3player.ACTION_TOGGLE_SHUFFLE"
        const val ACTION_TOGGLE_REPEAT = "com.mp3player.ACTION_TOGGLE_REPEAT"
        const val ACTION_PLAY_SPECIFIC_SONG = "com.mp3player.ACTION_PLAY_SPECIFIC_SONG"
        const val EXTRA_SONG_ID = "extra_song_id"
    }
}
