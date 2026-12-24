package com.mp3player.playback

import android.app.Notification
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
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.mp3player.MainActivity
import com.mp3player.R
import com.mp3player.data.entity.SongEntity
import com.mp3player.Mp3PlayerApp
import com.mp3player.ui.viewmodel.MusicViewModel
import com.mp3player.widget.MusicAppWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AudioService : MediaBrowserServiceCompat() {

    private val binder = AudioBinder()
    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private lateinit var playerManager: CrossfadePlayerManager
    private val viewModel: MusicViewModel by lazy { (application as Mp3PlayerApp).musicViewModel }
    private lateinit var mediaSession: MediaSessionCompat

    private val NOTIFICATION_ID = 1001
    private val CHANNEL_ID = "mp3player_playback_channel"

    private var currentArtworkBitmap: Bitmap? = null
    private var artworkPath: String? = null // artwork that is loaded or being loaded
    private var artworkJob: Job? = null
    private var isStarted = false // started (not just bound), so playback survives the activity
    private var audioManager: AudioManager? = null
    private lateinit var voiceCommandManager: VoiceCommandManager

    private var voiceStopJob: Job? = null
    private var hasAudioFocus = false
    private var resumeOnFocusGain = false
    private var isDucked = false

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeOnFocusGain = false
                unduck()
                playerManager.pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                unduck()
                if (playerManager.isPlaying.value) {
                    resumeOnFocusGain = true
                    playerManager.pause()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                isDucked = true
                playerManager.setVolume(0.2f)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                unduck()
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    playerManager.resume()
                }
            }
        }
    }

    private fun unduck() {
        if (!isDucked) return
        isDucked = false
        playerManager.setVolume(1.0f)
    }

    private val focusRequest by lazy {
        android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(audioFocusChangeListener)
            .build()
    }

    /** True when playback may start now. During a call the request can be delayed; playback then starts afterwards. */
    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val result = audioManager?.requestAudioFocus(focusRequest)
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        resumeOnFocusGain = result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        return hasAudioFocus
    }

    private fun abandonAudioFocus() {
        hasAudioFocus = false
        resumeOnFocusGain = false
        audioManager?.abandonAudioFocusRequest(focusRequest)
    }

    // --- Commands from the notification, widgets, headset, voice and Android Auto ---

    private fun play() {
        if (requestAudioFocus()) playerManager.resume()
    }

    private fun pauseByUser() {
        resumeOnFocusGain = false
        playerManager.pause()
    }

    /** Runs [action] once the last session is restored; right after a cold start the queue is still empty. */
    private fun whenReady(action: suspend () -> Unit) {
        serviceScope.launch {
            viewModel.awaitPlaybackReady()
            action()
        }
    }

    /** For widget buttons: with an empty queue there is no reason to keep the service and its notification around. */
    private fun whenReadyOrStop(action: () -> Unit) = whenReady {
        action()
        if (viewModel.activeQueue.isEmpty()) stopPlayback()
    }

    private fun playOrStartSomething() = whenReady {
        when {
            playerManager.currentPlayingSong.value != null -> play()
            !viewModel.playFirstPlaylistOrDefault() -> stopPlayback()
        }
    }

    private fun skipToNext() = whenReady { viewModel.playNext() }

    private fun skipToPrevious() = whenReady { viewModel.playPrevious() }

    private fun stopPlayback() {
        pauseByUser()
        abandonAudioFocus()
        isStarted = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    inner class AudioBinder : Binder() {
        fun getService(): AudioService = this@AudioService
    }

    // Audio becoming noisy receiver (headset disconnect)
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                // Pause playback when headphones are unplugged or Bluetooth disconnects
                pauseByUser()
            }
        }
    }
    private var noisyReceiverRegistered = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        PlaybackStateManager.init(this)

        mediaSession = MediaSessionCompat(this, "Mp3PlayerAudioService").apply {

            isActive = true

            // MediaSession Callback for earbud/headset/Bluetooth controls and lock screen
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    playOrStartSomething()
                }

                override fun onPause() {
                    pauseByUser()
                }

                override fun onSkipToNext() {
                    skipToNext()
                }

                override fun onSkipToPrevious() {
                    skipToPrevious()
                }

                override fun onStop() {
                    pauseByUser()
                    abandonAudioFocus()
                }

                override fun onSeekTo(pos: Long) {
                    playerManager.seekTo(pos)
                }

                override fun onSetShuffleMode(shuffleMode: Int) {
                    viewModel.setShuffleEnabled(
                        shuffleMode == PlaybackStateCompat.SHUFFLE_MODE_ALL || shuffleMode == PlaybackStateCompat.SHUFFLE_MODE_GROUP
                    )
                }

                override fun onSetRepeatMode(repeatMode: Int) {
                    viewModel.setRepeatMode(
                        when (repeatMode) {
                            PlaybackStateCompat.REPEAT_MODE_ONE -> MusicViewModel.RepeatMode.ONE
                            PlaybackStateCompat.REPEAT_MODE_ALL, PlaybackStateCompat.REPEAT_MODE_GROUP -> MusicViewModel.RepeatMode.ALL
                            else -> MusicViewModel.RepeatMode.OFF
                        }
                    )
                }

                override fun onCustomAction(action: String?, extras: Bundle?) {
                    when (action) {
                        ACTION_TOGGLE_SHUFFLE -> viewModel.toggleShuffle()
                        ACTION_TOGGLE_REPEAT -> viewModel.toggleRepeatMode()
                    }
                }

                override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
                    if (mediaId == null) return
                    if (mediaId.startsWith(PREFIX_SONG)) {
                        val (songId, playlistId) = mediaId.removePrefix(PREFIX_SONG).split("@").map { it.toIntOrNull() } + listOf(null)
                        if (songId != null) whenReady { viewModel.playSongInContext(songId, playlistId) }
                    } else if (mediaId.startsWith(PREFIX_PLAYLIST)) {
                        val playlistId = mediaId.removePrefix(PREFIX_PLAYLIST).toIntOrNull() ?: return
                        whenReady { viewModel.playPlaylist(playlistId, shuffle = false) }
                    }
                }
            })
        }

        sessionToken = mediaSession.sessionToken

        playerManager = CrossfadePlayerManager(
            context = this,
            onTrackEnded = { viewModel.onTrackEndedEvent() },
            onTrackStarted = { refreshNotification() },
            onCrossfadeCompleted = { song -> viewModel.onCrossfadeCompletedEvent(song) },
            onPrepareNextSong = { viewModel.getNextSongForQueuePublic() },
            onTrackFailed = { viewModel.onTrackFailedEvent() },
            onSeeked = { refreshNotification() }
        )
        viewModel.setPlayerManager(playerManager)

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
                    VoiceCommand.PLAY -> playOrStartSomething()
                    VoiceCommand.PAUSE -> pauseByUser()
                    VoiceCommand.SKIP -> skipToNext()
                    VoiceCommand.PREVIOUS -> skipToPrevious()
                    VoiceCommand.UNKNOWN -> {}
                }
            }
        }

        getSharedPreferences("Mp3PlayerPrefs", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(preferenceListener)

        serviceScope.launch {
            var hadSong = false
            combine(playerManager.isPlaying, playerManager.currentPlayingSong) { isPlaying, song -> isPlaying to song }
                .distinctUntilChanged()
                .collect { (isPlaying, song) ->
                    if (isPlaying) {
                        keepRunning()
                        if (!requestAudioFocus()) playerManager.pause()
                    }
                    if (song != null) {
                        refreshNotification()
                    } else if (hadSong) { // not before the first song: a widget start must stay in the foreground
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        viewModel.updateWidgets()
                    }
                    hadSong = song != null
                }
        }

        serviceScope.launch {
            playerManager.isPlaying.collect { applyVoiceControl(it) }
        }

        serviceScope.launch {
            combine(viewModel.useWeightedShuffle, viewModel.repeatMode) { shuffle, repeat -> shuffle to repeat }
                .distinctUntilChanged()
                .collect { refreshNotification() }
        }

        serviceScope.launch {
            playerManager.playbackProgress.map { it / 1000 }.distinctUntilChanged().collect { second ->
                val song = playerManager.currentPlayingSong.value ?: return@collect
                MusicAppWidgetProvider.updateProgressOnly(this@AudioService, playerManager.isPlaying.value, second * 1000, song.durationMs)
                // Save seek position periodically for state restoration (streams can't be restored)
                if (song.id > 0 && second > 0 && second % 5 == 0L) {
                    PlaybackStateManager.saveSeekPosition(second * 1000)
                }
            }
        }
    }

    // Settings write these keys directly, so follow them instead of waiting for the next play or pause
    private val preferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "voice_controls_enabled" || key == "voice_engine_mode") {
            voiceCommandManager.updateModeFromPrefs()
            applyVoiceControl(playerManager.isPlaying.value)
        }
    }

    /** Listens during playback and for five minutes after a pause, so "play" still works, then frees the microphone. */
    private fun applyVoiceControl(isPlaying: Boolean) {
        voiceStopJob?.cancel()
        voiceStopJob = null
        val enabled = getSharedPreferences("Mp3PlayerPrefs", MODE_PRIVATE).getBoolean("voice_controls_enabled", false)
        when {
            !enabled -> voiceCommandManager.stopListening()
            isPlaying -> voiceCommandManager.startListening()
            voiceCommandManager.isActive -> voiceStopJob = serviceScope.launch {
                delay(5 * 60 * 1000L)
                voiceCommandManager.stopListening()
            }
        }
    }

    /** A service that is only bound dies with the activity; starting it keeps the music going. */
    private fun keepRunning() {
        if (isStarted) return
        try {
            androidx.core.content.ContextCompat.startForegroundService(this, Intent(this, AudioService::class.java))
            isStarted = true
        } catch (e: IllegalStateException) {
            e.printStackTrace() // not allowed from the background; playback still works while something is bound
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isStarted = true
        // Android requires a foreground notification within seconds of every start
        val song = playerManager.currentPlayingSong.value
        if (song != null) refreshNotification() else showForeground(placeholderNotification())

        when (intent?.action) {
            Intent.ACTION_MEDIA_BUTTON -> androidx.media.session.MediaButtonReceiver.handleIntent(mediaSession, intent)
            ACTION_PLAY_PAUSE -> if (playerManager.isPlaying.value) pauseByUser() else playOrStartSomething()
            ACTION_SKIP_NEXT -> whenReadyOrStop { viewModel.playNext() }
            ACTION_SKIP_PREVIOUS -> whenReadyOrStop { viewModel.playPrevious() }
            ACTION_TOGGLE_SHUFFLE -> whenReadyOrStop { viewModel.toggleShuffle() }
            ACTION_TOGGLE_REPEAT -> whenReadyOrStop { viewModel.toggleRepeatMode() }
            ACTION_STOP -> if (!playerManager.isPlaying.value) stopPlayback() // recent Android versions allow dismissing it during playback
            ACTION_PLAY_SPECIFIC_SONG -> {
                val songId = intent.getIntExtra(EXTRA_SONG_ID, -1)
                if (songId != -1) whenReady { viewModel.playSongById(songId) }
            }
        }
        return Service.START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!playerManager.isPlaying.value) stopPlayback()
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
                                items.add(createPlayableMediaItem(song, favPlaylist.id))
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
                                    items.add(createPlayableMediaItem(song, playlistId))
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
        song: SongEntity,
        playlistId: Int? = null
    ): MediaBrowserCompat.MediaItem {
        val iconUri = song.artworkPath?.let { path ->
            if (path.startsWith("http")) Uri.parse(path) else Uri.fromFile(java.io.File(path))
        }
        val description = MediaDescriptionCompat.Builder()
            .setMediaId("$PREFIX_SONG${song.id}" + if (playlistId != null) "@$playlistId" else "")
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
    }

    private fun getNotificationServicePendingIntent(requestCode: Int, actionStr: String): PendingIntent {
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

    private fun placeholderNotification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("Mp3Player")
        .setContentText("Ready")
        .setSmallIcon(R.drawable.ic_music_note)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setOngoing(false)
        .build()

    private fun showForeground(notification: Notification) {
        val canUseMicrophone = this::voiceCommandManager.isInitialized && voiceCommandManager.isActive &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification)
            return
        }
        val playback = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        // The microphone type is refused in the background on Android 14+; playback must not fail because of it
        val types = if (canUseMicrophone && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            listOf(playback or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, playback)
        } else listOf(playback)
        for (type in types) {
            try {
                startForeground(NOTIFICATION_ID, notification, type)
                return
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
    }

    private fun updateNotification(song: SongEntity, isPlaying: Boolean) {
        loadArtwork(song)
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

        val isShuffleEnabled = viewModel.useWeightedShuffle.value
        val repeatMode = viewModel.repeatMode.value
        val isRepeatEnabled = repeatMode != MusicViewModel.RepeatMode.OFF

        val shuffleIcon = if (isShuffleEnabled) R.drawable.ic_widget_shuffle_on else R.drawable.ic_widget_shuffle_off
        val repeatIcon = if (isRepeatEnabled) R.drawable.ic_widget_repeat_on else R.drawable.ic_widget_repeat_off

        // Update MediaSession Metadata immediately
        val metadataBuilder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, song.title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, song.artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, song.album)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, playerManager.getDuration().takeIf { it > 0 } ?: song.durationMs)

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
            when (repeatMode) {
                MusicViewModel.RepeatMode.OFF -> PlaybackStateCompat.REPEAT_MODE_NONE
                MusicViewModel.RepeatMode.ALL -> PlaybackStateCompat.REPEAT_MODE_ALL
                MusicViewModel.RepeatMode.ONE -> PlaybackStateCompat.REPEAT_MODE_ONE
            }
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
            .setDeleteIntent(getNotificationServicePendingIntent(106, ACTION_STOP))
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

        // A paused, merely bound service shows no notification; otherwise a dismissed one would come right back
        if (isStarted || isPlaying) showForeground(builder.build())
        viewModel.updateWidgets(currentArtworkBitmap)
    }

    /** Loads each artwork once; switching songs cancels the old request so it can't end up on the new song. */
    private fun loadArtwork(song: SongEntity) {
        val path = song.artworkPath?.ifBlank { null }
        if (path == artworkPath) return
        artworkPath = path
        artworkJob?.cancel()
        currentArtworkBitmap = null
        if (path == null) return
        artworkJob = serviceScope.launch {
            val bitmap = withContext(Dispatchers.IO) { fetchArtwork(path) } ?: return@launch
            currentArtworkBitmap = bitmap
            refreshNotification()
        }
    }

    private suspend fun fetchArtwork(path: String): Bitmap? {
        val candidates = if (path.contains("ytimg.com")) {
            val small = Regex("/(hq|sd|mq)?default\\.jpg")
            listOf(path.replace(small, "/maxresdefault.jpg"), path.replace(small, "/sddefault.jpg"), path).distinct()
        } else {
            listOf(path)
        }
        for (candidate in candidates) {
            val request = ImageRequest.Builder(this)
                .data(candidate)
                .size(512, 512)
                .allowHardware(false)
                .build()
            val original = ((imageLoader.execute(request) as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap ?: continue
            if (original.width <= 0 || original.height <= 0) continue
            // Center crop to square without cutting off 30% from square album covers
            val edge = minOf(original.width, original.height)
            val square = Bitmap.createBitmap(original, (original.width - edge) / 2, (original.height - edge) / 2, edge, edge)
            return if (edge > 512) Bitmap.createScaledBitmap(square, 512, 512, true) else square
        }
        return null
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
        getSharedPreferences("Mp3PlayerPrefs", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(preferenceListener)
        serviceScope.cancel()
        voiceCommandManager.release()
        viewModel.clearPlayerManager(playerManager)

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
        const val ACTION_STOP = "com.mp3player.ACTION_STOP"
        const val ACTION_PLAY_SPECIFIC_SONG = "com.mp3player.ACTION_PLAY_SPECIFIC_SONG"
        const val EXTRA_SONG_ID = "extra_song_id"
    }
}
