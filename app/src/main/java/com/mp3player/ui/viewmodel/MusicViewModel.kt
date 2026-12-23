package com.mp3player.ui.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mp3player.data.database.AppDatabase
import com.mp3player.data.dao.MusicDao
import com.mp3player.data.dao.SongStats
import com.mp3player.data.dao.KeeperLeaderboardEntry
import com.mp3player.data.entity.SongEntity
import com.mp3player.data.entity.SongSectionEntity
import com.mp3player.data.entity.SongPartRuleEntity
import com.mp3player.data.entity.IgnoredFileEntity
import com.mp3player.data.network.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import com.mp3player.playback.ShuffleEngine
import com.mp3player.playback.PlaybackStatsTracker
import com.mp3player.playback.CrossfadePlayerManager
import com.mp3player.playback.SegmentRange
import com.mp3player.playback.SmoothCuts
import com.mp3player.playback.PlaybackStateManager
import com.mp3player.playback.QueueNavigator
import com.mp3player.util.PlaylistFileParser
import com.mp3player.util.TitleCleaner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import android.provider.MediaStore
import com.mp3player.data.entity.PlaylistEntity
import com.mp3player.data.entity.PlaylistSongCrossRef
import kotlinx.coroutines.flow.flatMapLatest
import android.net.Uri
import android.content.ContentResolver
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.google.gson.JsonParser

data class ImportBatchProgress(
    val playlistName: String,
    val currentTrack: Int,
    val totalTracks: Int,
    val currentTitle: String
)



class MusicViewModel(application: Application) : AndroidViewModel(application) {

    private val db = AppDatabase.getDatabase(application)
    private val musicDao: MusicDao = db.musicDao()
    private val statsTracker = PlaybackStatsTracker(musicDao, viewModelScope)
    private val streamUrlCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val httpClient = okhttp3.OkHttpClient()

    private val sharedPrefs: SharedPreferences = application.getSharedPreferences("Mp3PlayerPrefs", Context.MODE_PRIVATE)

    companion object {
        const val DEFAULT_SERVER_IP = "192.168.1.100"
        const val CURRENT_ALGORITHM_VERSION = 4
        private const val MAX_SHUFFLED_QUEUE = 500
        const val TIER_GPU_LATEST = "gpu_hdemucs_ecapa_v$CURRENT_ALGORITHM_VERSION"
        const val TIER_CPU_LATEST = "cpu_laplacian_spectral_v$CURRENT_ALGORITHM_VERSION"

        /** Whether an AI analysis was made by an older version of the server's method than this app knows. */
        fun isOutdatedAnalysis(tier: String?): Boolean {
            if (tier == "procedural_fallback") return false
            val version = tier?.substringAfterLast("_v", "")?.toIntOrNull() ?: 1 // the first version had no number
            return version < CURRENT_ALGORITHM_VERSION
        }
    }

    // Player manager instance (injected from service binding, or created locally for testing)
    private var _playerManager = MutableStateFlow<CrossfadePlayerManager?>(null)
    val playerManager: StateFlow<CrossfadePlayerManager?> = _playerManager

    // UI Configuration States
    private val _serverIp = MutableStateFlow(sharedPrefs.getString("server_ip", DEFAULT_SERVER_IP) ?: DEFAULT_SERVER_IP)
    val serverIp: StateFlow<String> = _serverIp

    private val _crossfadeSeconds = MutableStateFlow(sharedPrefs.getInt("crossfade_seconds", 5))
    val crossfadeSeconds: StateFlow<Int> = _crossfadeSeconds

    private val _useWeightedShuffle = MutableStateFlow(sharedPrefs.getBoolean("weighted_shuffle", true))
    val useWeightedShuffle: StateFlow<Boolean> = _useWeightedShuffle

    private val _useSkipPenalty = MutableStateFlow(sharedPrefs.getBoolean("skip_penalty", true))
    val useSkipPenalty: StateFlow<Boolean> = _useSkipPenalty

    private val _useKeeperBonus = MutableStateFlow(sharedPrefs.getBoolean("keeper_bonus", true))
    val useKeeperBonus: StateFlow<Boolean> = _useKeeperBonus

    enum class RepeatMode { OFF, ALL, ONE }

    private val _repeatMode = MutableStateFlow(
        RepeatMode.entries.getOrElse(
            sharedPrefs.getInt("repeat_mode", if (sharedPrefs.getBoolean("is_looping", false)) 1 else 0)
        ) { RepeatMode.OFF }
    )
    val repeatMode: StateFlow<RepeatMode> = _repeatMode.asStateFlow()

    private val _isLooping = MutableStateFlow(sharedPrefs.getBoolean("is_looping", false))
    val isLooping: StateFlow<Boolean> = _isLooping

    private val _cooldownFormula = MutableStateFlow(sharedPrefs.getString("cooldown_formula", "n/3") ?: "n/3")
    val cooldownFormula: StateFlow<String> = _cooldownFormula

    private val _libraryViewMode = MutableStateFlow(sharedPrefs.getString("library_view_mode", "ALL") ?: "ALL")
    val libraryViewMode: StateFlow<String> = _libraryViewMode

    // API Instance
    private fun serverBaseUrl(): String? = ServerAddress.toBaseUrl(_serverIp.value)
    private var apiService: ApiService? = serverBaseUrl()?.let { ApiService.getInstance(it) }

    // Data streams
    val allSongs: StateFlow<List<SongEntity>> = musicDao.getAllSongsFlow()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    // Selected Playlist ID flow for details and stats
    private val _selectedPlaylistId = MutableStateFlow<Int?>(null)
    val selectedPlaylistId: StateFlow<Int?> = _selectedPlaylistId.asStateFlow()

    val allPlaylists: StateFlow<List<PlaylistEntity>> = musicDao.getAllPlaylistsFlow()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val favoriteSongs: StateFlow<Set<Int>> = allPlaylists.flatMapLatest { playlists ->
        val favPlaylist = playlists.find { it.name.equals("Favorites", ignoreCase = true) }
        if (favPlaylist != null) {
            musicDao.getSongsForPlaylistFlow(favPlaylist.id).map { list -> list.map { it.id }.toSet() }
        } else {
            flowOf(emptySet())
        }
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptySet())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val playlistSongs: StateFlow<List<SongEntity>> = _selectedPlaylistId.flatMapLatest { id ->
        id?.let { musicDao.getSongsForPlaylistFlow(it) } ?: flowOf(emptyList())
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val playlistStats: StateFlow<List<SongStats>> = _selectedPlaylistId.flatMapLatest { id ->
        id?.let { musicDao.getPlaylistSongStatsFlow(it) } ?: flowOf(emptyList())
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val playlistKeepers: StateFlow<List<KeeperLeaderboardEntry>> = _selectedPlaylistId.flatMapLatest { id ->
        id?.let { musicDao.getPlaylistKeepersLeaderboardFlow(it) } ?: flowOf(emptyList())
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val songsNotInPlaylist: StateFlow<List<SongEntity>> = _selectedPlaylistId.flatMapLatest { id ->
        id?.let { musicDao.getSongsNotInPlaylistFlow(it) } ?: flowOf(emptyList())
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())


    val songStats: StateFlow<List<SongStats>> = musicDao.getSongStatsFlow()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val keepersLeaderboard: StateFlow<List<KeeperLeaderboardEntry>> = musicDao.getKeepersLeaderboardFlow()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    // UI Search & Download States
    enum class SearchTab {
        SONGS,
        ARTISTS
    }

    private val _searchTab = MutableStateFlow(SearchTab.SONGS)
    val searchTab: StateFlow<SearchTab> = _searchTab.asStateFlow()

    private val _searchResults = MutableStateFlow<List<SearchTrackDto>>(emptyList())
    val searchResults: StateFlow<List<SearchTrackDto>> = _searchResults

    private val _artistResults = MutableStateFlow<List<ArtistSearchResultDto>>(emptyList())
    val artistResults: StateFlow<List<ArtistSearchResultDto>> = _artistResults.asStateFlow()

    private val _currentArtistDetail = MutableStateFlow<ArtistDetailDto?>(null)
    val currentArtistDetail: StateFlow<ArtistDetailDto?> = _currentArtistDetail.asStateFlow()

    private val _currentAlbumDetail = MutableStateFlow<AlbumDetailDto?>(null)
    val currentAlbumDetail: StateFlow<AlbumDetailDto?> = _currentAlbumDetail.asStateFlow()

    private val _isArtistLoading = MutableStateFlow(false)
    val isArtistLoading: StateFlow<Boolean> = _isArtistLoading.asStateFlow()

    private val _isAlbumLoading = MutableStateFlow(false)
    val isAlbumLoading: StateFlow<Boolean> = _isAlbumLoading.asStateFlow()

    fun setSearchTab(tab: SearchTab) {
        _searchTab.value = tab
    }

    private val _searchError = MutableStateFlow<String?>(null)
    val searchError: StateFlow<String?> = _searchError

    private val _replaceAllProgress = MutableStateFlow<Pair<Int, Int>?>(null) // current, total
    val replaceAllProgress: StateFlow<Pair<Int, Int>?> = _replaceAllProgress

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap()) // videoId -> progress percentage
    val downloadProgress: StateFlow<Map<String, Float>> = _downloadProgress

    private val _importProgress = MutableStateFlow<ImportBatchProgress?>(null)
    val importProgress: StateFlow<ImportBatchProgress?> = _importProgress

    // Synchronized Lyrics State
    private val _currentLyrics = MutableStateFlow<LyricsResponseDto?>(null)
    val currentLyrics: StateFlow<LyricsResponseDto?> = _currentLyrics.asStateFlow()

    private val _isLyricsLoading = MutableStateFlow(false)
    val isLyricsLoading: StateFlow<Boolean> = _isLyricsLoading.asStateFlow()

    // Dynamic Radio & Autoplay State
    private val _isRadioLoading = MutableStateFlow(false)
    val isRadioLoading: StateFlow<Boolean> = _isRadioLoading.asStateFlow()

    private val _isAutoplayEnabled = MutableStateFlow(sharedPrefs.getBoolean("autoplay_radio", true))
    val isAutoplayEnabled: StateFlow<Boolean> = _isAutoplayEnabled.asStateFlow()

    // Volume Normalization & SponsorBlock Preferences
    private val _isVolumeNormalizationEnabled = MutableStateFlow(sharedPrefs.getBoolean("volume_normalization", true))
    val isVolumeNormalizationEnabled: StateFlow<Boolean> = _isVolumeNormalizationEnabled.asStateFlow()

    private val _isSponsorBlockEnabled = MutableStateFlow(sharedPrefs.getBoolean("sponsor_block", true))
    val isSponsorBlockEnabled: StateFlow<Boolean> = _isSponsorBlockEnabled.asStateFlow()

    private val liveFilterRegex = Regex("(?i)\\b(live|live\\s+performance|live\\s+at|live\\s+in|concert|tour)\\b")

    // URL Playlist Import Progress: Triple(currentIndex, totalCount, currentTrackTitle)
    private val _playlistUrlImportProgress = MutableStateFlow<Triple<Int, Int, String>?>(null)
    val playlistUrlImportProgress: StateFlow<Triple<Int, Int, String>?> = _playlistUrlImportProgress.asStateFlow()

    // Music Video Scanner & Replacement States
    data class MusicVideoScanItem(
        val song: SongEntity,
        val isLikelyMusicVideo: Boolean,
        val reason: String
    )

    private val _musicVideoScanResults = MutableStateFlow<List<MusicVideoScanItem>>(emptyList())
    val musicVideoScanResults: StateFlow<List<MusicVideoScanItem>> = _musicVideoScanResults

    private val _isScanningMusicVideos = MutableStateFlow(false)
    val isScanningMusicVideos: StateFlow<Boolean> = _isScanningMusicVideos

    private val _replacementSearchResults = MutableStateFlow<Map<Int, List<SearchTrackDto>>>(emptyMap()) // songId -> results
    val replacementSearchResults: StateFlow<Map<Int, List<SearchTrackDto>>> = _replacementSearchResults

    private val _isReplacingAudio = MutableStateFlow<Map<Int, Boolean>>(emptyMap()) // songId -> loading state
    val isReplacingAudio: StateFlow<Map<Int, Boolean>> = _isReplacingAudio

    // History and Queue
    private val _playbackHistory = MutableStateFlow<List<Int>>(emptyList())
    val playbackHistoryFlow: StateFlow<List<Int>> = _playbackHistory

    private val _currentQueue = MutableStateFlow<List<SongEntity>>(emptyList())
    val currentQueueFlow: StateFlow<List<SongEntity>> = _currentQueue

    private val _queueIndex = MutableStateFlow(-1)
    private var currentQueueIndex: Int
        get() = _queueIndex.value
        set(value) { _queueIndex.value = value }
    private val _playedSongIds = MutableStateFlow<Set<Int>>(emptySet())

    val activeQueue: List<SongEntity> get() = _currentQueue.value
    val activeQueueIndex: Int get() = currentQueueIndex

    // Queue segmentation: track manually enqueued songs by their instanceId
    private val _manualQueueSongInstanceIds = MutableStateFlow<Set<Long>>(emptySet())
    val manualQueueSongInstanceIds: StateFlow<Set<Long>> = _manualQueueSongInstanceIds

    // Active playlist tracking for queue section labels
    private val _activePlaylistName = MutableStateFlow<String?>(null)
    val activePlaylistName: StateFlow<String?> = _activePlaylistName

    private val _activePlaylistId = MutableStateFlow<Int?>(null)
    val activePlaylistId: StateFlow<Int?> = _activePlaylistId

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val activePlaylistSongs: StateFlow<List<SongEntity>> = combine(_activePlaylistId, allPlaylists) { playlistId, playlists ->
        playlistId ?: playlists.firstOrNull()?.id
    }.flatMapLatest { pId ->
        if (pId != null) {
            musicDao.getSongsForPlaylistFlow(pId)
        } else {
            flowOf(emptyList())
        }
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val activePlaylistStats: StateFlow<List<SongStats>> = _activePlaylistId.flatMapLatest { id ->
        id?.let { musicDao.getPlaylistSongStatsFlow(it) } ?: songStats
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val currentPlayingSong: StateFlow<SongEntity?> = _playerManager
        .flatMapLatest { pm -> pm?.currentPlayingSong ?: flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.Lazily, null)

    private val _hasCustomPartsActive = MutableStateFlow(false)
    val hasCustomPartsActive: StateFlow<Boolean> = _hasCustomPartsActive

    private val _currentActiveSections = MutableStateFlow<List<SongSectionEntity>>(emptyList())
    val currentActiveSections: StateFlow<List<SongSectionEntity>> = _currentActiveSections

    private val _currentEnabledSectionIndices = MutableStateFlow<Set<Int>>(emptySet())
    val currentEnabledSectionIndices: StateFlow<Set<Int>> = _currentEnabledSectionIndices

    val upcomingOrTopSongs: StateFlow<List<SongEntity>> = combine(_currentQueue, _queueIndex, _isLooping, allSongs) { queue, currentIdx, looping, songs ->
        if (queue.isNotEmpty()) {
            val result = mutableListOf<SongEntity>()
            if (currentIdx >= 0) {
                for (offset in 1..5) {
                    val targetIdx = currentIdx + offset
                    if (targetIdx < queue.size) {
                        result.add(queue[targetIdx])
                    } else if (looping && queue.size > 1) {
                        val wrappedIdx = targetIdx % queue.size
                        if (wrappedIdx != currentIdx) {
                            result.add(queue[wrappedIdx])
                        }
                    }
                }
            } else {
                result.addAll(queue.take(5))
            }
            result
        } else {
            songs.take(5)
        }
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    // Recently played unique songs for widget
    private val _recentlyPlayedSongs = MutableStateFlow<List<SongEntity>>(emptyList())
    val recentlyPlayedSongs: StateFlow<List<SongEntity>> = _recentlyPlayedSongs

    fun playSongById(songId: Int) {
        val queue = _currentQueue.value
        val foundIndex = if (currentQueueIndex >= 0) {
            val ahead = queue.drop(currentQueueIndex + 1).indexOfFirst { it.id == songId }
            if (ahead != -1) currentQueueIndex + 1 + ahead else queue.indexOfFirst { it.id == songId }
        } else {
            queue.indexOfFirst { it.id == songId }
        }

        if (foundIndex != -1) {
            currentQueueIndex = foundIndex
            playCurrentQueueIndex(_activePlaylistId.value)
        } else {
            viewModelScope.launch {
                val song = withContext(Dispatchers.IO) { musicDao.getSongById(songId) }
                if (song != null) {
                    playSongFromLibrary(song, _activePlaylistId.value)
                }
            }
        }
    }

    /** For Android Auto and other media browsers. */
    fun playSongInContext(songId: Int, playlistId: Int?) {
        viewModelScope.launch {
            val song = withContext(Dispatchers.IO) { musicDao.getSongById(songId) } ?: return@launch
            playSongFromLibrary(song, playlistId)
        }
    }

    // allSongs is still empty right after a cold start from a widget or the car
    private suspend fun librarySongs(): List<SongEntity> = allSongs.value.ifEmpty {
        withContext(Dispatchers.IO) { musicDao.getAllSongsSync().sortedByDescending { it.dateAdded } }
    }

    /** Returns false when there is nothing to play. */
    suspend fun playFirstPlaylistOrDefault(): Boolean {
        val firstPlaylist = withContext(Dispatchers.IO) {
            musicDao.getAllPlaylistsSync().firstOrNull { musicDao.getSongsForPlaylistSync(it.id).isNotEmpty() }
        }
        if (firstPlaylist != null) {
            playPlaylist(firstPlaylist.id, shuffle = false)
            return true
        }
        val firstSong = librarySongs().firstOrNull() ?: return false
        playSongFromLibrary(firstSong, null)
        return true
    }

    // Stats sorting
    enum class StatsSortColumn { TITLE, PLAY_COUNT, SKIP_COUNT, SKIP_RATE, KEEPER_COUNT }
    private val _statsSortColumn = MutableStateFlow(StatsSortColumn.PLAY_COUNT)
    val statsSortColumn: StateFlow<StatsSortColumn> = _statsSortColumn.asStateFlow()

    private val _statsSortAscending = MutableStateFlow(false)
    val statsSortAscending: StateFlow<Boolean> = _statsSortAscending.asStateFlow()

    fun setStatsSortColumn(col: StatsSortColumn) {
        if (_statsSortColumn.value == col) {
            _statsSortAscending.value = !_statsSortAscending.value
        } else {
            _statsSortColumn.value = col
            _statsSortAscending.value = false
        }
    }

    fun toggleStatsSortAscending() {
        _statsSortAscending.value = !_statsSortAscending.value
    }

    private val failedArtworkSongIds: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    // Completed once the saved queue has been read, so widget and headset commands don't act on an empty queue
    private val stateRestored = CompletableDeferred<Unit>()

    /** Waits until the last session's queue and song are loaded. */
    suspend fun awaitPlaybackReady() {
        stateRestored.await()
        playJob?.join()
    }

    /** Restores the last queue, song and position, paused. Shuffle and repeat come from the preferences. */
    private fun restoreSavedPlaybackState() {
        viewModelScope.launch {
            try {
                val savedState = PlaybackStateManager.getSavedState() ?: return@launch
                val songs = withContext(Dispatchers.IO) { musicDao.getAllSongsSync() }.associateBy { it.id }
                if (_currentQueue.value.isNotEmpty()) return@launch // the user already started something

                _activePlaylistId.value = savedState.activePlaylistId
                _activePlaylistName.value = savedState.activePlaylistName

                val restoredQueue = savedState.queueSongIds.mapNotNull { id -> songs[id]?.copy() }
                if (restoredQueue.isNotEmpty()) {
                    val deletedBefore = savedState.queueSongIds.take(savedState.queueIndex.coerceAtLeast(0)).count { it !in songs }
                    _currentQueue.value = restoredQueue
                    currentQueueIndex = (savedState.queueIndex - deletedBefore).coerceIn(0, restoredQueue.size - 1)
                    loadCurrentPaused(PlaybackStateManager.getSeekPosition())
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                stateRestored.complete(Unit)
            }
        }
    }

    /** Loads the current queue entry into the player without starting it. */
    private fun loadCurrentPaused(positionMs: Long) {
        val manager = _playerManager.value ?: return // setPlayerManager() calls this again
        val song = _currentQueue.value.getOrNull(currentQueueIndex) ?: return
        playJob?.cancel()
        playJob = viewModelScope.launch {
            val segments = withContext(Dispatchers.IO) { loadPartInfo(song.id, _activePlaylistId.value).segments }
            manager.prepare(song, null, segments, startPositionMs = positionMs)
            statsTracker.onTrackStarted(song, _activePlaylistId.value)
            statsTracker.onPlayingChanged(false)
            syncNextSong()
        }
    }

    private var playingStateJob: Job? = null

    /** Called by the playback service, which owns the player. */
    fun setPlayerManager(manager: CrossfadePlayerManager) {
        if (_playerManager.value === manager) return
        _playerManager.value = manager
        manager.setCrossfadeDuration(_crossfadeSeconds.value)
        playingStateJob?.cancel()
        playingStateJob = viewModelScope.launch {
            manager.isPlaying.collect { statsTracker.onPlayingChanged(it) }
        }
        if (manager.currentPlayingSong.value == null) {
            loadCurrentPaused(PlaybackStateManager.getSeekPosition())
        }
    }

    fun clearPlayerManager(manager: CrossfadePlayerManager) {
        if (_playerManager.value !== manager) return
        playingStateJob?.cancel()
        playJob?.cancel()
        nextSongJob?.cancel()
        _playerManager.value = null
    }

    fun updateServerIp(ip: String) {
        if (ip.isBlank()) return
        val previousUrl = serverBaseUrl()
        _serverIp.value = ip.trim()
        sharedPrefs.edit().putString("server_ip", ip.trim()).apply()
        val newUrl = serverBaseUrl() ?: return
        if (newUrl != previousUrl || apiService == null) {
            apiService = ApiService.getInstance(newUrl)
            streamUrlCache.clear() // cached links point at the old server
        }
    }

    fun getOrInitApiService(): ApiService? {
        if (apiService == null) apiService = serverBaseUrl()?.let { ApiService.getInstance(it) }
        return apiService
    }

    fun updateCrossfadeSeconds(seconds: Int) {
        _crossfadeSeconds.value = seconds
        sharedPrefs.edit().putInt("crossfade_seconds", seconds).apply()
        _playerManager.value?.setCrossfadeDuration(seconds)
    }

    fun updateWeightedShuffle(enabled: Boolean) {
        _useWeightedShuffle.value = enabled
        sharedPrefs.edit().putBoolean("weighted_shuffle", enabled).apply()
        persistPlaybackModes()
    }

    fun updateSkipPenalty(enabled: Boolean) {
        _useSkipPenalty.value = enabled
        sharedPrefs.edit().putBoolean("skip_penalty", enabled).apply()
    }

    fun updateKeeperBonus(enabled: Boolean) {
        _useKeeperBonus.value = enabled
        sharedPrefs.edit().putBoolean("keeper_bonus", enabled).apply()
    }

    fun updateWidgets(artwork: android.graphics.Bitmap? = null) {
        val song = currentPlayingSong.value
        val isPlaying = _playerManager.value?.isPlaying?.value ?: false
        val progressMs = _playerManager.value?.playbackProgress?.value ?: 0L
        val pSongs = activePlaylistSongs.value.ifEmpty { allSongs.value }
        val pId = _activePlaylistId.value ?: allPlaylists.value.firstOrNull()?.id ?: -1
        val pStats = activePlaylistStats.value.ifEmpty { songStats.value }
        com.mp3player.widget.MusicAppWidgetProvider.updateWidget(
            context = getApplication(),
            song = song,
            isPlaying = isPlaying,
            isShuffleEnabled = _useWeightedShuffle.value,
            isRepeatEnabled = _isLooping.value,
            artworkBitmap = artwork,
            progressMs = progressMs,
            recentSongs = upcomingOrTopSongs.value,
            playlistSongs = pSongs,
            activePlaylistId = pId,
            stats = pStats
        )

    }


    fun toggleRepeatMode() {
        setRepeatMode(when (_repeatMode.value) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        })
    }

    fun setRepeatMode(mode: RepeatMode) {
        if (mode == _repeatMode.value) return
        _repeatMode.value = mode
        _isLooping.value = mode != RepeatMode.OFF
        sharedPrefs.edit()
            .putInt("repeat_mode", mode.ordinal)
            .putBoolean("is_looping", _isLooping.value)
            .apply()
        persistPlaybackModes()
        syncNextSong()
        updateWidgets()
    }

    private fun persistPlaybackModes() {
        PlaybackStateManager.saveShuffleRepeatState(_useWeightedShuffle.value, _isLooping.value)
    }

    private fun persistQueue() {
        val (ids, index) = QueueNavigator.persistable(_currentQueue.value, currentQueueIndex)
        PlaybackStateManager.saveQueue(ids, index)
    }

    private fun persistCurrentSong(song: SongEntity) {
        if (song.id <= 0) return // streams can't be restored; keep the last library song instead
        PlaybackStateManager.saveCurrentSong(
            songId = song.id,
            title = song.title,
            artist = song.artist,
            artworkPath = song.artworkPath,
            durationMs = song.durationMs,
            filePath = song.filePath
        )
        PlaybackStateManager.saveSeekPosition(0L)
    }

    private var nextSongJob: Job? = null

    /** Hands the player the song after the current one, together with that song's own part rules. */
    private fun syncNextSong() {
        nextSongJob?.cancel()
        nextSongJob = viewModelScope.launch {
            val next = getNextSongForQueuePublic()
            val segments = next?.let { withContext(Dispatchers.IO) { loadPartInfo(it.id, _activePlaylistId.value).segments } }
            _playerManager.value?.setNextSong(next, segments)
        }
    }

    fun setShuffleEnabled(enabled: Boolean) {
        if (enabled != _useWeightedShuffle.value) toggleShuffle()
    }

    fun toggleShuffle() {
        val newValue = !_useWeightedShuffle.value
        _useWeightedShuffle.value = newValue
        sharedPrefs.edit().putBoolean("weighted_shuffle", newValue).apply()
        _playedSongIds.value = emptySet()
        
        val currentSong = _playerManager.value?.currentPlayingSong?.value
        val activePId = _activePlaylistId.value
        viewModelScope.launch {
            val candidateSongs = if (activePId != null) {
                withContext(Dispatchers.IO) { musicDao.getSongsForPlaylist(activePId) }
            } else {
                librarySongs()
            }
            if (candidateSongs.isNotEmpty()) {
                if (newValue) {
                    // Shuffle ON: generate shuffled sequence starting from current song
                    val first = currentSong ?: candidateSongs.random()
                    val pool = candidateSongs.filter { it.id != first.id }
                    _currentQueue.value = listOf(first) + generateShuffledQueueSequence(pool)
                    currentQueueIndex = 0
                } else {
                    // Shuffle OFF: preserve natural order with current song at its correct index
                    val songIdx = if (currentSong == null) 0 else candidateSongs.indexOfFirst { it.id == currentSong.id }
                    if (songIdx >= 0) {
                        _currentQueue.value = candidateSongs
                        currentQueueIndex = songIdx
                    }
                }
                _manualQueueSongInstanceIds.value = emptySet()
                if (currentSong == null) loadCurrentPaused(0L) else syncNextSong()
            }
            persistQueue()
            persistPlaybackModes()
            updateWidgets()
        }
    }

    fun updateCooldownFormula(formula: String) {
        if (formula.isNotBlank()) {
            _cooldownFormula.value = formula
            sharedPrefs.edit().putString("cooldown_formula", formula).apply()
        }
    }

    fun updateLibraryViewMode(mode: String) {
        _libraryViewMode.value = mode
        sharedPrefs.edit().putString("library_view_mode", mode).apply()
    }

    fun updateSongWeight(songId: Int, weight: Float) {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.updateSongWeight(songId, weight)
        }
    }

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()
    private var searchJob: Job? = null

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        if (query.isBlank()) {
            searchJob?.cancel()
            _isSearching.value = false
            _searchResults.value = emptyList()
            _artistResults.value = emptyList()
            _searchError.value = null
        }
        fetchSearchSuggestions(query)
    }

    // --- Search & Streaming ---
    fun searchYouTube(query: String) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        _suggestions.value = emptyList()
        _searchError.value = null

        if (_searchTab.value == SearchTab.ARTISTS) {
            searchArtists(trimmed)
            return
        }

        runSearch("Connection to server failed") { service ->
            val results = withContext(Dispatchers.IO) { service.search(trimmed, filter = "songs") }
            _searchResults.value = results
            results.firstOrNull()?.let { preplaySearchTrack(it) }
        }
    }

    /** Runs one search at a time, so a slow earlier answer can't replace a newer one. */
    private fun runSearch(errorPrefix: String, search: suspend (ApiService) -> Unit) {
        searchJob?.cancel()
        suggestionsJob?.cancel()
        val service = getOrInitApiService()
        if (service == null) {
            _isSearching.value = false
            _searchError.value = "Connection to server couldn't be established. Check Server IP in settings."
            return
        }
        _isSearching.value = true
        searchJob = viewModelScope.launch {
            try {
                search(service)
            } catch (e: CancellationException) {
                throw e // the newer search owns the loading state now
            } catch (e: Exception) {
                e.printStackTrace()
                _searchError.value = "$errorPrefix: ${e.localizedMessage ?: "Timeout"}"
            }
            _isSearching.value = false
        }
    }

    fun searchArtists(query: String) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        _suggestions.value = emptyList()
        _searchError.value = null
        runSearch("Artist search failed") { service ->
            _artistResults.value = withContext(Dispatchers.IO) { service.searchArtists(trimmed) }
        }
    }

    private var artistJob: Job? = null
    private var albumJob: Job? = null

    fun openArtistDiscography(browseId: String) {
        val service = getOrInitApiService() ?: return
        artistJob?.cancel()
        _isArtistLoading.value = true
        artistJob = viewModelScope.launch {
            try {
                _currentArtistDetail.value = withContext(Dispatchers.IO) { service.getArtistDetail(browseId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                _searchError.value = "Failed to load artist: ${e.localizedMessage}"
            }
            _isArtistLoading.value = false
        }
    }

    fun closeArtistDiscography() {
        artistJob?.cancel()
        _isArtistLoading.value = false
        _currentArtistDetail.value = null
        closeAlbumDetail()
    }

    fun openAlbumDetail(browseId: String) {
        val service = getOrInitApiService() ?: return
        albumJob?.cancel()
        _isAlbumLoading.value = true
        albumJob = viewModelScope.launch {
            try {
                _currentAlbumDetail.value = withContext(Dispatchers.IO) { service.getAlbumDetail(browseId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                _searchError.value = "Failed to load album: ${e.localizedMessage}"
            }
            _isAlbumLoading.value = false
        }
    }

    fun closeAlbumDetail() {
        albumJob?.cancel()
        _isAlbumLoading.value = false
        _currentAlbumDetail.value = null
    }

    fun downloadEntireAlbum(album: AlbumDetailDto) {
        viewModelScope.launch {
            var failed = 0
            for (track in album.tracks) {
                if (findInLibrary(track) == null && downloadToLibrary(track) == null) failed++
            }
            if (failed > 0) showToast("$failed of ${album.tracks.size} tracks could not be downloaded")
        }
    }

    private fun showToast(message: String) {
        android.widget.Toast.makeText(getApplication(), message, android.widget.Toast.LENGTH_SHORT).show()
    }

    /** The library copy of an online track: same video, or exactly the same title and artist. */
    fun findInLibrary(dto: SearchTrackDto): SongEntity? {
        val songs = allSongs.value
        val cleanTitle = TitleCleaner.clean(dto.title, dto.uploader)
        return songs.firstOrNull { dto.id.isNotBlank() && it.youtubeVideoId == dto.id }
            ?: songs.firstOrNull {
                it.artist.equals(dto.uploader, ignoreCase = true) &&
                    (it.title.equals(dto.title, ignoreCase = true) || it.title.equals(cleanTitle, ignoreCase = true))
            }
    }

    fun preplaySearchTrack(dto: SearchTrackDto) {
        val videoId = dto.id
        if (streamUrlCache.containsKey(videoId)) return
        viewModelScope.launch {
            val service = getOrInitApiService() ?: return@launch
            try {
                val response = withContext(Dispatchers.IO) {
                    service.getStreamUrl(StreamRequestDto(video_id = videoId))
                }
                streamUrlCache[videoId] = response.stream_url
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun playOrStreamSearchTrack(dto: SearchTrackDto) {
        val existing = findInLibrary(dto)
        if (existing != null) {
            playSongFromLibrary(existing)
        } else if (dto.id.isNotEmpty()) {
            streamYouTubeTrack(dto)
        }
    }

    // The last thing the user asked to play; a slower earlier request must not start after it
    private var playRequestJob: Job? = null

    private fun streamEntity(dto: SearchTrackDto, url: String, durationSec: Int, album: String) = SongEntity(
        id = -1, // not in the library
        title = dto.title,
        artist = dto.uploader,
        album = album,
        filePath = url,
        artworkPath = dto.thumbnail,
        durationMs = durationSec.coerceAtLeast(0) * 1000L,
        source = "YOUTUBE",
        youtubeVideoId = dto.id
    )

    fun streamYouTubeTrack(dto: SearchTrackDto) {
        val manager = _playerManager.value
        val currentPlaying = manager?.currentPlayingSong?.value

        if (manager != null && currentPlaying?.youtubeVideoId == dto.id) {
            if (manager.isPlaying.value) manager.pause() else manager.resume()
            return
        }

        playRequestJob?.cancel()
        val cachedUrl = streamUrlCache[dto.id]
        if (cachedUrl != null) {
            playSongDirectly(streamEntity(dto, cachedUrl, dto.duration, "YouTube Stream"))
            return
        }

        playRequestJob = viewModelScope.launch {
            val service = getOrInitApiService() ?: return@launch
            try {
                val response = withContext(Dispatchers.IO) {
                    service.getStreamUrl(StreamRequestDto(video_id = dto.id))
                }
                streamUrlCache[dto.id] = response.stream_url
                val duration = if (response.duration > 0) response.duration else dto.duration
                playSongDirectly(streamEntity(dto, response.stream_url, duration, "YouTube Stream"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                showToast("Failed to stream: ${e.localizedMessage}")
            }
        }
    }

    // --- Core Playback flow ---
    fun playSongFromLibrary(song: SongEntity, playlistId: Int? = null) {
        playRequestJob?.cancel()
        playRequestJob = viewModelScope.launch {
            val candidateSongs = if (playlistId != null) {
                withContext(Dispatchers.IO) { musicDao.getSongsForPlaylist(playlistId) }
            } else {
                librarySongs()
            }

            if (candidateSongs.isEmpty()) return@launch

            val manager = _playerManager.value
            val isCross = manager?.isCrossfading ?: false
            val songB = manager?.nextSong

            _playedSongIds.value = emptySet()
            _manualQueueSongInstanceIds.value = emptySet()

            if (_useWeightedShuffle.value) {
                val pool = candidateSongs.filter { it.id != song.id }
                val generatedRemaining = generateShuffledQueueSequence(pool)
                val fullQueue = mutableListOf<SongEntity>()
                fullQueue.add(song)
                if (isCross && songB != null && songB.id != song.id) {
                    fullQueue.add(songB)
                    fullQueue.addAll(generatedRemaining.filter { it.id != songB.id })
                } else {
                    fullQueue.addAll(generatedRemaining)
                }
                _currentQueue.value = fullQueue
                currentQueueIndex = 0
            } else {
                // Sequential playback: start from the tapped song's position in the list
                val songIndex = candidateSongs.indexOfFirst { it.id == song.id }
                if (songIndex >= 0) {
                    _currentQueue.value = candidateSongs
                    currentQueueIndex = songIndex
                } else {
                    val queueList = candidateSongs.toMutableList()
                    queueList.add(0, song)
                    _currentQueue.value = queueList
                    currentQueueIndex = 0
                }
            }

            // Track active playlist
            if (playlistId != null) {
                _activePlaylistId.value = playlistId
                val playlist = withContext(Dispatchers.IO) {
                    musicDao.getPlaylistById(playlistId)
                }
                _activePlaylistName.value = playlist?.name
            } else {
                _activePlaylistId.value = null
                _activePlaylistName.value = null
            }

            playCurrentQueueIndex(playlistId)
        }
    }

    fun addToQueue(song: SongEntity) {
        val entry = song.copy() // own instanceId, so the same song can be queued twice
        val queue = _currentQueue.value.toMutableList()
        _manualQueueSongInstanceIds.update { it + entry.instanceId }
        if (queue.isEmpty()) {
            _currentQueue.value = listOf(entry)
            currentQueueIndex = 0
            playCurrentQueueIndex(null)
            return
        }

        // Behind the songs the user already queued up after the current one
        var insertIndex = (currentQueueIndex.coerceAtLeast(0) + 1).coerceAtMost(queue.size)
        while (insertIndex < queue.size && queue[insertIndex].instanceId in _manualQueueSongInstanceIds.value) insertIndex++
        queue.add(insertIndex, entry)
        _currentQueue.value = queue
        syncNextSong()
        persistQueue()
    }

    private var playJob: Job? = null

    private fun playCurrentQueueIndex(playlistId: Int?, isNavigatingBack: Boolean = false) {
        val queue = _currentQueue.value
        if (currentQueueIndex < 0 || currentQueueIndex >= queue.size) return
        val song = queue[currentQueueIndex]

        statsTracker.onTrackEnded(completed = false) // no-op when the previous song was already logged
        statsTracker.onTrackStarted(song, playlistId)

        if (song.id > 0) {
            if (!isNavigatingBack) {
                _playbackHistory.update { it + song.id }
            }
            // Update recently played unique songs (last 4)
            updateRecentlyPlayed(song)
        }

        // Remove from manual queue tracking once it starts playing
        _manualQueueSongInstanceIds.update { it - song.instanceId }

        // Cancelling the previous request keeps rapid skips from starting an older song last
        playJob?.cancel()
        nextSongJob?.cancel()
        playJob = viewModelScope.launch {
            val segments = withContext(Dispatchers.IO) { loadPartInfo(song.id, playlistId).segments }
            _playerManager.value?.play(song, null, segments)
            syncNextSong()
        }

        // Persist playback state for widget cold-start recovery
        persistCurrentSong(song)
        persistQueue()
        persistPlaybackModes()
        PlaybackStateManager.saveActivePlaylist(_activePlaylistId.value, _activePlaylistName.value)
    }

    private fun updateRecentlyPlayed(song: SongEntity) {
        val current = _recentlyPlayedSongs.value.toMutableList()
        current.removeAll { it.id == song.id }
        current.add(0, song)
        _recentlyPlayedSongs.value = current.take(4)
    }

    fun onTrackEndedEvent() {
        statsTracker.onTrackEnded(completed = true)
        selectNextTrack(completed = true)
    }

    /** The song could not be played: move on without counting it as listened to. */
    fun onTrackFailedEvent() {
        statsTracker.discardCurrentTrack()
        selectNextTrack(completed = false)
    }

    fun onCrossfadeCompletedEvent(incomingSong: SongEntity) {
        currentQueueIndex = QueueNavigator.resolveAdvancedIndex(_currentQueue.value, currentQueueIndex, incomingSong)
        // Remove from manual queue tracking when played
        _manualQueueSongInstanceIds.update { it - incomingSong.instanceId }
        statsTracker.onTrackEnded(completed = true)
        statsTracker.onTrackStarted(incomingSong, _activePlaylistId.value)
        if (incomingSong.id > 0) {
            _playbackHistory.update { it + incomingSong.id }
            _playedSongIds.update { it + incomingSong.id }
            updateRecentlyPlayed(incomingSong)
        }
        syncNextSong()
        persistCurrentSong(incomingSong)
        persistQueue()
    }

    private class PartInfo(
        val sections: List<SongSectionEntity>,
        val enabledIndices: List<Int>,
        val segments: List<SegmentRange>? // null = play the whole song
    )

    private suspend fun loadPartInfo(songId: Int, playlistId: Int?): PartInfo {
        if (songId <= 0) return PartInfo(emptyList(), emptyList(), null)
        val sections = musicDao.getSectionsForSong(songId)
        val defaultIndices = sections.map { it.sectionIndex }
        val enabledIndices = getEffectiveRule(songId, playlistId)?.getEnabledIndicesList() ?: defaultIndices
        val sectionMap = sections.associateBy { it.sectionIndex }
        val segments = if (enabledIndices == defaultIndices) null else {
            SmoothCuts.segments(sections, enabledIndices.mapNotNull { sectionMap[it] }).takeIf { it.isNotEmpty() }
        }
        return PartInfo(sections, enabledIndices, segments)
    }

    private fun publishPartInfo(info: PartInfo?) {
        _hasCustomPartsActive.value = info?.segments != null
        _currentActiveSections.value = info?.sections ?: emptyList()
        _currentEnabledSectionIndices.value = info?.enabledIndices?.toSet() ?: emptySet()
    }

    suspend fun loadSongSections(song: SongEntity): List<SongSectionEntity> =
        if (song.id <= 0) emptyList() else withContext(Dispatchers.IO) { musicDao.getSectionsForSong(song.id) }

    private class PreviewSnapshot(val song: SongEntity?, val positionMs: Long, val wasPlaying: Boolean)
    private var previewSnapshot: PreviewSnapshot? = null
    private var previewRestoreJob: Job? = null

    /** Remembers what is playing before the part editor takes over the player. */
    fun beginPartPreview() {
        if (previewSnapshot != null) return
        val manager = _playerManager.value ?: return
        previewSnapshot = PreviewSnapshot(manager.currentPlayingSong.value, manager.playbackProgress.value, manager.isPlaying.value)
    }

    /** Puts the player back where it was before [beginPartPreview]. */
    fun endPartPreview() {
        val snapshot = previewSnapshot ?: return
        previewSnapshot = null
        val manager = _playerManager.value ?: return
        manager.pause()
        val song = snapshot.song ?: return manager.clear()
        previewRestoreJob = viewModelScope.launch {
            val segments = withContext(Dispatchers.IO) { loadPartInfo(song.id, _activePlaylistId.value).segments }
            val current = manager.currentPlayingSong.value
            if (QueueNavigator.isSameTrack(current, song)) {
                manager.setActiveSegments(segments)
                manager.seekTo(snapshot.positionMs)
            } else {
                manager.prepare(song, null, segments, startPositionMs = snapshot.positionMs)
            }
            if (snapshot.wasPlaying) manager.resume()
            syncNextSong()
        }
    }

    fun getSongSectionsFlow(songId: Int): Flow<List<SongSectionEntity>> {
        return musicDao.getSectionsForSongFlow(songId)
    }

    suspend fun getEffectiveRule(songId: Int, playlistId: Int?): SongPartRuleEntity? {
        if (playlistId != null && playlistId > 0) {
            val playlistRule = musicDao.getPartRule(songId, playlistId)
            if (playlistRule != null) return playlistRule
        }
        return musicDao.getPartRule(songId, 0)
    }

    fun generateProceduralSections(song: SongEntity): List<SongSectionEntity> {
        val totalMs = if (song.durationMs > 0) song.durationMs else 180000L
        val sections = mutableListOf<SongSectionEntity>()
        
        val introEnd = minOf(totalMs * 10 / 100, 20000L)
        val v1End = totalMs * 28 / 100
        val c1End = totalMs * 44 / 100
        val v2End = totalMs * 62 / 100
        val c2End = totalMs * 78 / 100
        val bridgeEnd = totalMs * 88 / 100
        val outroEnd = totalMs

        sections.add(SongSectionEntity(songId = song.id, sectionIndex = 0, label = "Intro", startMs = 0L, endMs = introEnd, type = "INTRO", singerId = null, singerName = null, isAiAnalyzed = false, bpm = 120.0f, analysisTier = "procedural_fallback"))
        sections.add(SongSectionEntity(songId = song.id, sectionIndex = 1, label = "Verse 1", startMs = introEnd, endMs = v1End, type = "VERSE", singerId = 1, singerName = "Singer 1", isAiAnalyzed = false, bpm = 120.0f, analysisTier = "procedural_fallback"))
        sections.add(SongSectionEntity(songId = song.id, sectionIndex = 2, label = "Chorus 1", startMs = v1End, endMs = c1End, type = "CHORUS", singerId = 1, singerName = "Singer 1", isAiAnalyzed = false, bpm = 120.0f, analysisTier = "procedural_fallback"))
        sections.add(SongSectionEntity(songId = song.id, sectionIndex = 3, label = "Verse 2", startMs = c1End, endMs = v2End, type = "VERSE", singerId = 2, singerName = "Singer 2", isAiAnalyzed = false, bpm = 120.0f, analysisTier = "procedural_fallback"))
        sections.add(SongSectionEntity(songId = song.id, sectionIndex = 4, label = "Chorus 2", startMs = v2End, endMs = c2End, type = "CHORUS", singerId = 1, singerName = "Singer 1", isAiAnalyzed = false, bpm = 120.0f, analysisTier = "procedural_fallback"))
        sections.add(SongSectionEntity(songId = song.id, sectionIndex = 5, label = "Bridge", startMs = c2End, endMs = bridgeEnd, type = "BRIDGE", singerId = 2, singerName = "Singer 2", isAiAnalyzed = false, bpm = 120.0f, analysisTier = "procedural_fallback"))
        sections.add(SongSectionEntity(songId = song.id, sectionIndex = 6, label = "Outro", startMs = bridgeEnd, endMs = outroEnd, type = "OUTRO", singerId = null, singerName = null, isAiAnalyzed = false, bpm = 120.0f, analysisTier = "procedural_fallback"))

        return sections
    }

    suspend fun analyzeSongStructure(song: SongEntity, forceRefresh: Boolean = false, deepAnalysis: Boolean = false): List<SongSectionEntity> {
        return withContext(Dispatchers.IO) {
            val existing = if (song.id > 0) musicDao.getSectionsForSong(song.id) else emptyList()
            val existingTier = existing.firstOrNull()?.analysisTier
            val hasValidAiSegmentation = existing.isNotEmpty() && existing.any { it.isAiAnalyzed } && existingTier != null && existingTier != "procedural_fallback"

            // Respect existing segmentation: do NOT automatically overwrite or re-segment
            // an already-analyzed track unless the user explicitly requested a deep GPU upgrade from CPU,
            // or explicitly forced a refresh / re-analysis!
            val isExplicitDeepUpgrade = deepAnalysis && (existingTier?.contains("gpu") != true)

            if (!forceRefresh && !isExplicitDeepUpgrade && hasValidAiSegmentation) {
                return@withContext existing
            }

            val isGpuTrack = existingTier?.contains("gpu") == true
            val effectiveDeep = deepAnalysis || isGpuTrack

            var serverResponse: SongStructureResponseDto? = null
            try {
                val service = getOrInitApiService()

                if (service != null) {
                    val streamUrl = if (song.filePath.startsWith("http")) song.filePath else null
                    val localFile = if (!song.filePath.startsWith("http")) File(song.filePath) else null
                    val videoId = song.youtubeVideoId ?: if (song.filePath.contains("/stream-audio/")) {
                        song.filePath.substringAfter("/stream-audio/").substringBefore("?")
                    } else null

                    // 1. If local audio file exists and is readable, upload to server for genuine DSP/chroma waveform analysis
                    if (localFile != null && localFile.exists() && localFile.length() > 0) {
                        try {
                            val mediaType = "audio/*".toMediaTypeOrNull()
                            val requestBody = localFile.asRequestBody(mediaType)
                            val filePart = MultipartBody.Part.createFormData("file", localFile.name, requestBody)
                            val titlePart = "${song.title} ${song.artist}".trim().toRequestBody("text/plain".toMediaTypeOrNull())
                            val durPart = song.durationMs.toString().toRequestBody("text/plain".toMediaTypeOrNull())
                            val deepPart = effectiveDeep.toString().toRequestBody("text/plain".toMediaTypeOrNull())
                            serverResponse = service.analyzeStructureFile(filePart, titlePart, durPart, deepAnalysis = deepPart)
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }

                    // 2. If not uploaded, call analyzeStructure with video_id / stream_url / title search
                    if (serverResponse == null) {
                        serverResponse = service.analyzeStructure(
                            AnalyzeStructureRequestDto(
                                video_id = videoId,
                                stream_url = streamUrl,
                                title = "${song.title} ${song.artist}".trim(),
                                duration_ms = song.durationMs,
                                deep_analysis = effectiveDeep
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                // Server offline or unavailable, will use procedural fallback or keep existing
            }

            // A response without AI analysis is only a guess from the duration; never replace real sections with it
            val response = serverResponse?.takeIf { it.sections.isNotEmpty() && (it.is_ai_analyzed || existing.isEmpty()) }
            if (response == null && existing.isNotEmpty()) {
                return@withContext existing // server failed: keep the sections and the user's part rules
            }

            val sectionsToSave = if (response != null) {
                val tierUsed = response.tier_used
                    ?: if (!response.is_ai_analyzed) "procedural_fallback" else if (effectiveDeep) TIER_GPU_LATEST else TIER_CPU_LATEST
                response.sections.map { dto ->
                    SongSectionEntity(
                        songId = song.id,
                        sectionIndex = dto.index,
                        label = dto.label,
                        startMs = dto.start_ms,
                        endMs = dto.end_ms,
                        type = dto.type,
                        singerId = dto.singer_id,
                        singerName = dto.singer_name,
                        isAiAnalyzed = response.is_ai_analyzed,
                        bpm = response.bpm,
                        analysisTier = tierUsed,
                        voice = dto.voice
                    )
                }
            } else {
                generateProceduralSections(song)
            }

            if (song.id <= 0) return@withContext sectionsToSave // streams have no library row to attach to
            try {
                val numberingChanged = existing.isNotEmpty() && existing.map { it.startMs to it.endMs } != sectionsToSave.map { it.startMs to it.endMs }
                musicDao.replaceSections(song.id, sectionsToSave, clearRules = numberingChanged)
            } catch (e: android.database.sqlite.SQLiteConstraintException) {
                return@withContext sectionsToSave // the song was deleted while it was being analysed
            }

            val currentSong = currentPlayingSong.value
            if (currentSong?.id == song.id) {
                updateActiveSegmentsForCurrentSong()
            }

            sectionsToSave
        }
    }

    fun saveSongPartRule(
        songId: Int,
        playlistId: Int?,
        enabledIndices: List<Int>,
        isPlaylistSpecific: Boolean
    ) {
        if (songId <= 0) return
        viewModelScope.launch(Dispatchers.IO) {
            val targetPlaylistId = if (isPlaylistSpecific && playlistId != null && playlistId > 0) playlistId else 0
            val rule = SongPartRuleEntity(
                songId = songId,
                playlistId = targetPlaylistId,
                enabledSectionIndices = enabledIndices.joinToString(",")
            )
            musicDao.insertOrUpdatePartRule(rule)
            
            val currentSong = currentPlayingSong.value
            if (currentSong?.id == songId) {
                updateActiveSegmentsForCurrentSong()
            }
        }
    }

    fun clearSongPartRule(songId: Int, playlistId: Int?, isPlaylistSpecific: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            if (isPlaylistSpecific && playlistId != null && playlistId > 0) {
                musicDao.deletePartRule(songId, playlistId)
            } else {
                musicDao.deletePartRule(songId, 0)
            }
            val currentSong = currentPlayingSong.value
            if (currentSong?.id == songId) {
                updateActiveSegmentsForCurrentSong()
            }
        }
    }

    fun updateActiveSegmentsForCurrentSong() {
        viewModelScope.launch {
            previewRestoreJob?.join() // it may still be applying the rule from before the change
            val song = currentPlayingSong.value ?: return@launch
            val playlistId = _activePlaylistId.value
            val info = withContext(Dispatchers.IO) { loadPartInfo(song.id, playlistId) }
            publishPartInfo(info)
            if (previewSnapshot == null) _playerManager.value?.setActiveSegments(info.segments)
        }
    }

    /** With repeat off every candidate appears once; with repeat on, songs may come back after their cooldown. */
    private suspend fun generateShuffledQueueSequence(candidates: List<SongEntity>): List<SongEntity> = withContext(Dispatchers.Default) {
        if (candidates.size <= 1) return@withContext candidates

        val looping = _isLooping.value
        val targetCount = candidates.size.coerceIn(if (looping) 50 else 1, MAX_SHUFFLED_QUEUE)
        val result = mutableListOf<SongEntity>()
        val statsMap = songStats.value.associateBy { it.songId }
        val simulatedHistory = _playbackHistory.value.toMutableList()
        val pool = candidates.toMutableList()

        while (result.size < targetCount && pool.isNotEmpty()) {
            val next = ShuffleEngine.selectNextSong(
                songs = pool,
                statsMap = statsMap,
                history = simulatedHistory,
                cooldownFormula = _cooldownFormula.value,
                useSkipPenalty = _useSkipPenalty.value,
                useKeeperBonus = _useKeeperBonus.value
            ) ?: break

            result.add(next.copy()) // copies get their own instanceId, which the queue screen uses as key
            simulatedHistory.add(next.id)
            if (!looping) {
                pool.removeAll { it.id == next.id }
            }
        }

        result
    }

    fun playAllShuffled() {
        playRequestJob?.cancel()
        playRequestJob = viewModelScope.launch {
            val songs = librarySongs()
            if (songs.isEmpty()) return@launch
            sharedPrefs.edit().putBoolean("weighted_shuffle", true).apply()
            _useWeightedShuffle.value = true

            val generatedQueue = generateShuffledQueueSequence(songs)
            _playedSongIds.value = emptySet()
            _activePlaylistId.value = null
            _activePlaylistName.value = null
            _manualQueueSongInstanceIds.value = emptySet()
            _currentQueue.value = generatedQueue
            currentQueueIndex = 0
            playCurrentQueueIndex(null)
        }
    }

    fun getNextSongForQueuePublic(): SongEntity? {
        val queue = _currentQueue.value
        if (queue.isEmpty()) return null
        
        if (_repeatMode.value == RepeatMode.ONE && currentQueueIndex in queue.indices) {
            return queue[currentQueueIndex]
        }

        val nextIndex = currentQueueIndex + 1
        return if (nextIndex < queue.size) {
            queue[nextIndex]
        } else if (_isLooping.value) {
            queue.firstOrNull()
        } else {
            null
        }
    }

    private fun selectNextTrack(completed: Boolean) {
        val queue = _currentQueue.value
        if (queue.isEmpty()) {
            android.widget.Toast.makeText(getApplication(), "No songs in queue", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        if (completed && _repeatMode.value == RepeatMode.ONE && currentQueueIndex in queue.indices) {
            playCurrentQueueIndex(_activePlaylistId.value)
            return
        }

        val currentSong = queue.getOrNull(currentQueueIndex)
        if (currentSong != null && completed) {
            _playedSongIds.update { it + currentSong.id }
        }

        val nextIndex = currentQueueIndex + 1
        if (nextIndex < queue.size) {
            currentQueueIndex = nextIndex
            playCurrentQueueIndex(_activePlaylistId.value)
        } else {
            if (_isLooping.value) {
                currentQueueIndex = 0
                playCurrentQueueIndex(_activePlaylistId.value)
            } else {
                _playerManager.value?.pause()
                _playedSongIds.value = emptySet()
                if (_isAutoplayEnabled.value && currentSong != null) {
                    continueWithRadio(currentSong)
                } else {
                    showToast("No songs in queue")
                }
            }
        }
    }

    private var autoplayJob: Job? = null

    /** Autoplay: extends the finished queue with songs similar to its last one. */
    private fun continueWithRadio(seed: SongEntity) {
        if (autoplayJob?.isActive == true) return
        val finishedQueue = _currentQueue.value
        val finishedIndex = currentQueueIndex
        autoplayJob = viewModelScope.launch {
            val tracks = try {
                fetchRadioTracks(seed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                emptyList()
            }
            // Drop the result when the user started something else in the meantime
            if (_currentQueue.value !== finishedQueue || currentQueueIndex != finishedIndex || _playerManager.value?.isPlaying?.value == true) return@launch
            if (tracks.isEmpty()) {
                showToast("No songs in queue")
                return@launch
            }
            _currentQueue.value = finishedQueue + tracks
            currentQueueIndex = finishedIndex + 1
            playCurrentQueueIndex(_activePlaylistId.value)
        }
    }

    fun reorderQueue(fromIndex: Int, toIndex: Int) {
        val queue = _currentQueue.value.toMutableList()
        if (fromIndex in queue.indices && toIndex in queue.indices && fromIndex != toIndex) {
            val item = queue.removeAt(fromIndex)
            queue.add(toIndex, item)
            _currentQueue.value = queue
            
            // Adjust active index if affected
            if (currentQueueIndex == fromIndex) {
                currentQueueIndex = toIndex
            } else if (currentQueueIndex in (fromIndex + 1)..toIndex) {
                currentQueueIndex--
            } else if (currentQueueIndex in toIndex..<fromIndex) {
                currentQueueIndex++
            }
            
            syncNextSong()
            persistQueue()
        }
    }

    fun playNext() {
        val manager = _playerManager.value ?: return
        if (manager.isCrossfading) {
            val crossfadingSong = manager.nextSong
            if (crossfadingSong != null) {
                val idx = QueueNavigator.resolveAdvancedIndex(_currentQueue.value, currentQueueIndex, crossfadingSong)
                if (idx != currentQueueIndex) {
                    currentQueueIndex = idx
                    playCurrentQueueIndex(_activePlaylistId.value)
                    return
                }
            }
        }
        selectNextTrack(completed = false)
    }

    fun playPrevious() {
        val queue = _currentQueue.value
        if (queue.isEmpty()) return

        if (_useWeightedShuffle.value) {
            // Shuffle mode: step back through playback history
            val history = _playbackHistory.value.toMutableList()
            val currentId = queue.getOrNull(currentQueueIndex)?.id
            // Pop currently playing track (streams never enter the history)
            if (history.size > 1 && history.last() == currentId) history.removeAt(history.lastIndex)
            if (history.isNotEmpty() && history.last() != currentId) {
                val prevSongId = history.last()
                _playbackHistory.value = history

                val idx = queue.take(currentQueueIndex.coerceAtLeast(0)).indexOfLast { it.id == prevSongId }
                    .let { before -> if (before != -1) before else queue.indexOfFirst { it.id == prevSongId } }
                if (idx != -1) {
                    currentQueueIndex = idx
                } else {
                    val all = allSongs.value
                    val prevSong = all.find { it.id == prevSongId }
                    if (prevSong != null) {
                        val newQueue = queue.toMutableList()
                        val insertIndex = currentQueueIndex.coerceIn(0, queue.size)
                        newQueue.add(insertIndex, prevSong.copy())
                        _currentQueue.value = newQueue
                        currentQueueIndex = insertIndex
                    }
                }
            } else if (currentQueueIndex > 0) {
                currentQueueIndex--
            } else {
                currentQueueIndex = 0
            }
        } else {
            // Sequential playback: step back in queue index, wrapping if looping
            val prevIndex = currentQueueIndex - 1
            currentQueueIndex = if (prevIndex >= 0) {
                prevIndex
            } else if (_isLooping.value && queue.isNotEmpty()) {
                queue.size - 1
            } else {
                0
            }
        }

        playCurrentQueueIndex(_activePlaylistId.value, isNavigatingBack = true)
    }

    /** Plays a stream right away; the existing queue continues after it. */
    private fun playSongDirectly(song: SongEntity) {
        _playedSongIds.value = emptySet()
        val queue = _currentQueue.value.toMutableList()
        val insertIndex = (currentQueueIndex + 1).coerceIn(0, queue.size)
        queue.add(insertIndex, song)
        _currentQueue.value = queue
        currentQueueIndex = insertIndex
        playCurrentQueueIndex(_activePlaylistId.value)
    }

    // --- Downloading & Local Storage ---
    private val activeDownloads = mutableMapOf<String, Deferred<Int?>>()

    /**
     * Downloads a track into the library and returns its song id, or null if that failed.
     * Asking for a track that is already downloading waits for the same download. Main thread only.
     */
    private suspend fun downloadToLibrary(
        dto: SearchTrackDto,
        album: String = dto.album ?: "YouTube Downloads",
        subFolder: String? = null
    ): Int? {
        if (dto.id.isBlank()) return null
        val service = getOrInitApiService() ?: return null
        val download = activeDownloads.getOrPut(dto.id) {
            viewModelScope.async {
                _downloadProgress.update { it + (dto.id to 0.05f) }
                try {
                    val response = withContext(Dispatchers.IO) {
                        service.downloadTrack(
                            DownloadRequestDto(
                                video_id = dto.id,
                                title = dto.title,
                                artist = dto.uploader,
                                album = album,
                                thumbnail_url = dto.thumbnail
                            )
                        )
                    }
                    val body = response.body() ?: throw java.io.IOException("Server answered ${response.code()}")
                    _downloadProgress.update { it + (dto.id to 0.50f) }

                    val localSong = saveTrackToLocalStorage(
                        title = dto.title,
                        artist = dto.uploader,
                        thumbnailUrl = dto.thumbnail,
                        inputStream = body.byteStream(),
                        subFolder = subFolder,
                        youtubeVideoId = dto.id,
                        albumName = album,
                        replayGainDb = response.headers()["X-ReplayGain-Db"]?.toFloatOrNull() ?: 0.0f
                    ) ?: throw java.io.IOException("The file could not be saved")
                    val songId = withContext(Dispatchers.IO) { musicDao.insertSong(localSong).toInt() }
                    adoptLibrarySong(localSong.copy(id = songId))
                    songId
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                    showToast("Download failed: ${e.localizedMessage}")
                    null
                } finally {
                    activeDownloads.remove(dto.id)
                    _downloadProgress.update { it - dto.id }
                }
            }
        }
        return download.await()
    }

    /** Links queued or playing streams of [song] to its new library entry without interrupting playback. */
    private fun adoptLibrarySong(song: SongEntity) {
        fun isStreamOfSong(other: SongEntity) = other.id <= 0 && other.youtubeVideoId == song.youtubeVideoId
        val playing = _playerManager.value?.currentPlayingSong?.value
        if (playing != null && isStreamOfSong(playing)) {
            _playerManager.value?.updateCurrentSongMetadata(playing.copy(id = song.id))
        }
        if (_currentQueue.value.any { isStreamOfSong(it) }) {
            _currentQueue.update { queue -> queue.map { if (isStreamOfSong(it)) song.copy() else it } }
            syncNextSong()
            persistQueue()
        }
    }

    fun downloadYouTubeTrack(dto: SearchTrackDto) {
        viewModelScope.launch { downloadToLibrary(dto) }
    }

    fun updateSongTitle(song: SongEntity, newTitle: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val trimmed = newTitle.trim()
            if (trimmed.isNotBlank() && trimmed != song.title) {
                val updated = song.copy(title = trimmed)
                musicDao.updateSongTitle(song.id, trimmed)
                _musicVideoScanResults.value = _musicVideoScanResults.value.map {
                    if (it.song.id == song.id) it.copy(song = updated) else it
                }
            }
        }
    }

    fun addSearchTrackToPlaylist(dto: SearchTrackDto, playlistId: Int) {
        viewModelScope.launch {
            val songId = findInLibrary(dto)?.id ?: downloadToLibrary(dto) ?: return@launch
            withContext(Dispatchers.IO) { musicDao.appendSongToPlaylist(playlistId, songId) }
        }
    }

    fun playPlaylist(playlistId: Int, shuffle: Boolean = false, startSongId: Int? = null) {
        playRequestJob?.cancel()
        playRequestJob = viewModelScope.launch {
            val songs = withContext(Dispatchers.IO) {
                musicDao.getSongsForPlaylist(playlistId)
            }
            if (songs.isNotEmpty()) {
                _playedSongIds.value = emptySet()
                _manualQueueSongInstanceIds.value = emptySet()
                
                if (shuffle) {
                    _useWeightedShuffle.value = true
                    sharedPrefs.edit().putBoolean("weighted_shuffle", true).apply()
                    val generatedQueue = generateShuffledQueueSequence(songs)
                    _currentQueue.value = generatedQueue
                    currentQueueIndex = 0
                } else {
                    _useWeightedShuffle.value = false
                    sharedPrefs.edit().putBoolean("weighted_shuffle", false).apply()
                    
                    // Start from the tapped song position if provided
                    val startIndex = if (startSongId != null) {
                        songs.indexOfFirst { it.id == startSongId }.coerceAtLeast(0)
                    } else {
                        0
                    }
                    
                    // Preserve natural playlist order with startIndex as active position
                    _currentQueue.value = songs
                    currentQueueIndex = startIndex
                }
                
                // Track active playlist
                _activePlaylistId.value = playlistId
                val playlist = withContext(Dispatchers.IO) {
                    musicDao.getPlaylistById(playlistId)
                }
                _activePlaylistName.value = playlist?.name
                
                playCurrentQueueIndex(playlistId)
            }
        }
    }

    private suspend fun saveTrackToLocalStorage(
        title: String,
        artist: String,
        thumbnailUrl: String,
        inputStream: InputStream,
        subFolder: String? = null,
        youtubeVideoId: String? = null,
        albumName: String? = null,
        replayGainDb: Float = 0.0f
    ): SongEntity? = withContext(Dispatchers.IO) {
        var partFile: File? = null // renamed once complete, so a scan never picks up half a download
        try {
            val context = getApplication<Application>().applicationContext
            val baseMusicDir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
            val targetDir = if (!subFolder.isNullOrBlank()) {
                File(baseMusicDir, subFolder).apply { if (!exists()) mkdirs() }
            } else baseMusicDir
            
            val cleanedTitle = performTitleCleaning(title, artist)
            val safeName = cleanedTitle.replace(Regex("[^a-zA-Z0-9\\-_ ]"), "").trim().replace(" ", "_").ifBlank { "track" }
            val mp3File = File(targetDir, "${safeName}_${System.currentTimeMillis()}.mp3")
            
            val tempFile = File(targetDir, "${mp3File.name}.part")
            partFile = tempFile
            inputStream.use { input -> FileOutputStream(tempFile).use { output -> input.copyTo(output) } }
            if (tempFile.length() == 0L || !tempFile.renameTo(mp3File)) throw java.io.IOException("Incomplete download")

            val extractedDur = extractMediaDuration(mp3File.absolutePath)
            val durationMs = if (extractedDur > 0) extractedDur else 0L
            
            SongEntity(
                title = if (cleanedTitle.isNotBlank()) cleanedTitle else title,
                artist = artist,
                album = albumName ?: subFolder ?: "YouTube Downloads",
                filePath = mp3File.absolutePath,
                artworkPath = thumbnailUrl, // Store thumbnail URL or path
                durationMs = durationMs,
                source = "LOCAL",
                youtubeVideoId = youtubeVideoId,
                replayGainDb = replayGainDb
            )
        } catch (e: Exception) {
            e.printStackTrace()
            partFile?.delete()
            null
        }
    }

    fun parsePlaylistFile(uri: Uri, contentResolver: ContentResolver): List<String> = try {
        contentResolver.openInputStream(uri)?.bufferedReader()?.useLines { PlaylistFileParser.parse(it) } ?: emptyList()
    } catch (e: Exception) {
        e.printStackTrace()
        emptyList()
    }

    /** Prefers studio versions over live recordings and music videos. */
    private fun pickStudioMatch(results: List<SearchTrackDto>): SearchTrackDto? {
        fun isLive(track: SearchTrackDto) = liveFilterRegex.containsMatchIn(track.title)
        return results.firstOrNull { it.is_studio_audio && !it.is_likely_music_video && !isLive(it) }
            ?: results.firstOrNull { !it.is_likely_music_video && !isLive(it) }
            ?: results.firstOrNull { it.is_studio_audio }
            ?: results.firstOrNull { !it.is_likely_music_video }
            ?: results.firstOrNull()
    }

    private fun studioSearchQuery(song: SongEntity): String {
        val artist = song.artist.takeIf { it != "Unknown Artist" && it != "Downloaded Track" } ?: ""
        return "$artist ${TitleCleaner.searchQuery(song.title)}".trim()
    }

    fun importPlaylistFromFile(uri: Uri, playlistName: String, contentResolver: ContentResolver) {
        viewModelScope.launch {
            val queries = withContext(Dispatchers.IO) {
                parsePlaylistFile(uri, contentResolver)
            }
            if (queries.isEmpty()) {
                showToast("No songs found in that file")
                return@launch
            }

            val safeFolder = playlistName.replace(Regex("[^a-zA-Z0-9\\-_ ]"), "").trim().ifBlank { "Imported_Playlist" }

            val playlistId = withContext(Dispatchers.IO) {
                val newPlaylist = PlaylistEntity(name = playlistName)
                musicDao.insertPlaylist(newPlaylist).toInt()
            }

            _importProgress.value = ImportBatchProgress(playlistName, 0, queries.size, "Starting batch download...")

            for ((index, query) in queries.withIndex()) {
                _importProgress.value = ImportBatchProgress(playlistName, index + 1, queries.size, query)
                
                try {
                    val service = getOrInitApiService()
                    
                    if (service != null) {
                        val searchResults = withContext(Dispatchers.IO) {
                            service.search(TitleCleaner.searchQuery(query), filter = "songs")
                        }
                        val topResult = pickStudioMatch(searchResults)
                        if (topResult != null) {
                            val songId = findInLibrary(topResult)?.id
                                ?: downloadToLibrary(topResult, topResult.album ?: playlistName, safeFolder)
                            if (songId != null) {
                                withContext(Dispatchers.IO) { musicDao.appendSongToPlaylist(playlistId, songId) }
                            }
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }

                // Rate limiting delay (1.5 seconds)
                kotlinx.coroutines.delay(1500)
            }

            _importProgress.value = null
        }
    }

    var showRestorePrompt by mutableStateOf(false)
        private set
    var pendingIgnoredCount by mutableStateOf(0)
        private set

    fun scanLocalStorage() {
        val context = getApplication<Application>().applicationContext
        checkScanStorage(context)
    }

    fun checkScanStorage(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val ignoredFiles = musicDao.getAllIgnoredFilePaths()
            if (ignoredFiles.isNotEmpty()) {
                pendingIgnoredCount = ignoredFiles.size
                withContext(Dispatchers.Main) {
                    showRestorePrompt = true
                }
            } else {
                scanStorage(context)
            }
        }
    }

    private fun extractMediaDuration(filePath: String): Long {
        var retriever: android.media.MediaMetadataRetriever? = null
        return try {
            retriever = android.media.MediaMetadataRetriever()
            retriever.setDataSource(filePath)
            val time = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
            time?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            try {
                retriever?.release()
            } catch (e: Exception) {}
        }
    }

    fun dismissRestorePrompt() {
        showRestorePrompt = false
    }

    fun confirmScanStorage(context: Context, restoreIgnored: Boolean) {
        showRestorePrompt = false
        viewModelScope.launch(Dispatchers.IO) {
            if (restoreIgnored) {
                musicDao.clearAllIgnoredFiles()
            }
            scanStorage(context)
        }
    }

    fun scanStorage(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val contentResolver = context.contentResolver
            val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.DATA
            )
            
            val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
            val cursor = contentResolver.query(uri, projection, selection, null, null)
            
            val existingPaths = musicDao.getAllSongFilePaths().map { File(it).canonicalPath.lowercase() }.toMutableSet()
            val ignoredPaths = musicDao.getAllIgnoredFilePaths().map { File(it).canonicalPath.lowercase() }.toSet()
            val scannedSongs = mutableListOf<SongEntity>()

            cursor?.use { c ->
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val durationCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val dataCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
                
                while (c.moveToNext()) {
                    val dataPath = c.getString(dataCol) ?: continue
                    val normPath = try { File(dataPath).canonicalPath.lowercase() } catch (e: Exception) { dataPath.lowercase() }
                    if (existingPaths.contains(normPath) || ignoredPaths.contains(normPath)) continue
                    
                    val title = c.getString(titleCol) ?: "Unknown Title"
                    val artist = c.getString(artistCol) ?: "Unknown Artist"
                    val album = c.getString(albumCol) ?: "Unknown Album"
                    val duration = c.getLong(durationCol)
                    val realDur = if (duration > 0) duration else extractMediaDuration(dataPath)
                    
                    val song = SongEntity(
                        title = title,
                        artist = artist,
                        album = album,
                        filePath = dataPath,
                        artworkPath = null,
                        durationMs = realDur,
                        source = "LOCAL",
                        youtubeVideoId = null
                    )
                    scannedSongs.add(song)
                    existingPaths.add(normPath)
                }
            }
            
            // Also scan app music folder & public music folder for downloaded tracks
            val appMusicDir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
            val publicMusicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            val dirsToScan = listOfNotNull(appMusicDir, publicMusicDir)
            
            for (dir in dirsToScan) {
                if (dir.exists()) {
                    dir.walkTopDown().filter { it.isFile && (it.extension.equals("mp3", ignoreCase = true) || it.extension.equals("m4a", ignoreCase = true) || it.extension.equals("flac", ignoreCase = true)) }.forEach { file ->
                        val path = file.absolutePath
                        val normPath = try { file.canonicalPath.lowercase() } catch (e: Exception) { path.lowercase() }
                        if (!existingPaths.contains(normPath) && !ignoredPaths.contains(normPath)) {
                            val rawName = file.nameWithoutExtension.replace("_", " ")
                            val parts = rawName.split(" - ")
                            val title = if (parts.size > 1) parts[1].trim() else rawName
                            val artist = if (parts.size > 1) parts[0].trim() else "Downloaded Track"
                            val realDur = extractMediaDuration(path)
                            
                            val song = SongEntity(
                                title = title,
                                artist = artist,
                                album = "YouTube Downloads",
                                filePath = path,
                                artworkPath = null,
                                durationMs = realDur,
                                source = "LOCAL",
                                youtubeVideoId = null
                            )
                            scannedSongs.add(song)
                            existingPaths.add(normPath)
                        }
                    }
                }
            }

            if (scannedSongs.isNotEmpty()) {
                musicDao.insertSongs(scannedSongs)
            }
            
            triggerAutoArtworkFetcher()
        }
    }

    private val _isFetchingArtwork = MutableStateFlow(false)
    val isFetchingArtwork: StateFlow<Boolean> = _isFetchingArtwork

    fun triggerAutoArtworkFetcher() {
        viewModelScope.launch(Dispatchers.IO) {
            val service = getOrInitApiService() ?: return@launch
            if (!_isFetchingArtwork.compareAndSet(expect = false, update = true)) return@launch

            try {
                val songsToFetch = allSongs.value.filter { it.artworkPath.isNullOrBlank() && !failedArtworkSongIds.contains(it.id) }
                for (song in songsToFetch) {
                    val query = studioSearchQuery(song)
                    if (query.length < 2) {
                        failedArtworkSongIds.add(song.id)
                        continue
                    }
                    try {
                        val thumbnail = service.search(query).firstOrNull()?.thumbnail
                        if (thumbnail.isNullOrEmpty()) {
                            failedArtworkSongIds.add(song.id)
                        } else {
                            musicDao.setMissingArtwork(song.id, thumbnail)
                        }
                    } catch (e: java.io.IOException) {
                        break // server unreachable: try the rest again later
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.printStackTrace()
                        failedArtworkSongIds.add(song.id)
                    }
                    delay(800)
                }
            } finally {
                _isFetchingArtwork.value = false
            }
        }
    }

    fun selectPlaylist(playlistId: Int?) {
        _selectedPlaylistId.value = playlistId
    }

    fun createPlaylist(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.insertPlaylist(PlaylistEntity(name = name))
        }
    }

    fun deletePlaylist(playlistId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.deletePlaylistById(playlistId)
            if (_selectedPlaylistId.value == playlistId) {
                _selectedPlaylistId.value = null
            }
            if (_activePlaylistId.value == playlistId) {
                _activePlaylistId.value = null
                _activePlaylistName.value = null
                PlaybackStateManager.saveActivePlaylist(null, null)
            }
        }
    }

    fun addSongToPlaylist(playlistId: Int, songId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            if (songId <= 0) {
                val currentSong = _playerManager.value?.currentPlayingSong?.value
                if (currentSong != null && currentSong.id == songId && !currentSong.youtubeVideoId.isNullOrBlank()) {
                    val searchDto = SearchTrackDto(
                        id = currentSong.youtubeVideoId,
                        title = currentSong.title,
                        uploader = currentSong.artist,
                        duration = (currentSong.durationMs / 1000).toInt(),
                        thumbnail = currentSong.artworkPath ?: "",
                        album = currentSong.album,
                        is_studio_audio = true
                    )
                    addSearchTrackToPlaylist(searchDto, playlistId)
                }
                return@launch
            }
            musicDao.appendSongToPlaylist(playlistId, songId)
        }
    }

    fun removeSongFromPlaylist(playlistId: Int, songId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            if (songId <= 0) return@launch
            musicDao.removeSongFromPlaylist(playlistId, songId)
        }
    }

    fun toggleFavorite(songId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val playlists = musicDao.getAllPlaylistsSync()
            var favPlaylist = playlists.find { it.name.equals("Favorites", ignoreCase = true) }
            if (favPlaylist == null) {
                val newId = musicDao.insertPlaylist(PlaylistEntity(name = "Favorites"))
                favPlaylist = PlaylistEntity(id = newId.toInt(), name = "Favorites")
            }
            if (songId <= 0) {
                val currentSong = _playerManager.value?.currentPlayingSong?.value
                if (currentSong != null && currentSong.id == songId && !currentSong.youtubeVideoId.isNullOrBlank()) {
                    val searchDto = SearchTrackDto(
                        id = currentSong.youtubeVideoId,
                        title = currentSong.title,
                        uploader = currentSong.artist,
                        duration = (currentSong.durationMs / 1000).toInt(),
                        thumbnail = currentSong.artworkPath ?: "",
                        album = currentSong.album,
                        is_studio_audio = true
                    )
                    addSearchTrackToPlaylist(searchDto, favPlaylist.id)
                }
                return@launch
            }
            val existing = musicDao.getSongsForPlaylist(favPlaylist.id)
            if (existing.any { it.id == songId }) {
                musicDao.removeSongFromPlaylist(favPlaylist.id, songId)
            } else {
                musicDao.appendSongToPlaylist(favPlaylist.id, songId)
            }
        }
    }

    fun deleteSongFromApp(song: SongEntity) {
        removeSongFromQueue(song.id)
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.insertIgnoredFile(IgnoredFileEntity(filePath = song.filePath))
            musicDao.deleteSong(song)
        }
    }

    /** A file Android only lets us delete after the user confirms in a system dialog. */
    class PendingDelete(val song: SongEntity, val intentSender: android.content.IntentSender, val retryAfterConsent: Boolean) {
        var isShown = false // the activity may be recreated while the dialog is open
    }

    private val _pendingDelete = MutableStateFlow<PendingDelete?>(null)
    val pendingDelete: StateFlow<PendingDelete?> = _pendingDelete.asStateFlow()

    fun deleteSongFromDevice(song: SongEntity) {
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) { deleteAudioFile(song) }
            when {
                deleted -> forgetDeletedSong(song)
                _pendingDelete.value == null -> showToast("Could not delete the file. The song stays in your library.")
            }
        }
    }

    /** Result of the system dialog for [pendingDelete]. */
    fun onDeleteConsentResult(granted: Boolean) {
        val pending = _pendingDelete.value ?: return
        _pendingDelete.value = null
        if (!granted) return
        if (pending.retryAfterConsent) deleteSongFromDevice(pending.song) else forgetDeletedSong(pending.song)
    }

    private fun forgetDeletedSong(song: SongEntity) {
        removeSongFromQueue(song.id)
        viewModelScope.launch(Dispatchers.IO) { musicDao.deleteSong(song) }
    }

    /** Returns true once the file is gone. Otherwise [pendingDelete] may hold a request for the user. */
    private fun deleteAudioFile(song: SongEntity): Boolean {
        val file = File(song.filePath)
        if (!file.exists() || file.delete()) return true

        val resolver = getApplication<Application>().contentResolver
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val uri = try {
            resolver.query(collection, arrayOf(MediaStore.Audio.Media._ID), "${MediaStore.Audio.Media.DATA} = ?", arrayOf(song.filePath), null)
                ?.use { if (it.moveToFirst()) android.content.ContentUris.withAppendedId(collection, it.getLong(0)) else null }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        } ?: return false

        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val request = MediaStore.createDeleteRequest(resolver, listOf(uri))
                _pendingDelete.value = PendingDelete(song, request.intentSender, retryAfterConsent = false)
                false
            } else {
                resolver.delete(uri, null, null) > 0
            }
        } catch (e: SecurityException) {
            if (android.os.Build.VERSION.SDK_INT == android.os.Build.VERSION_CODES.Q && e is android.app.RecoverableSecurityException) {
                _pendingDelete.value = PendingDelete(song, e.userAction.actionIntent.intentSender, retryAfterConsent = true)
            }
            false
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private fun removeSongFromQueue(songId: Int) = removeQueueEntries { _, song -> song.id == songId }

    private fun removeQueueEntries(shouldRemove: (Int, SongEntity) -> Boolean) {
        val queue = _currentQueue.value
        val removed = queue.filterIndexed(shouldRemove)
        if (removed.isEmpty()) return
        val kept = queue.filterIndexed { index, song -> !shouldRemove(index, song) }
        val current = queue.getOrNull(currentQueueIndex)
        val removedBefore = queue.take(currentQueueIndex.coerceAtLeast(0)).filterIndexed(shouldRemove).size
        val removesCurrent = current != null && shouldRemove(currentQueueIndex, current)
        var newIndex = currentQueueIndex - removedBefore
        if (newIndex >= kept.size) newIndex = if (kept.isEmpty()) -1 else 0

        _currentQueue.value = kept
        currentQueueIndex = newIndex
        _manualQueueSongInstanceIds.update { ids -> ids - removed.map { it.instanceId }.toSet() }

        if (!removesCurrent) {
            syncNextSong()
        } else if (kept.isEmpty()) {
            statsTracker.onTrackEnded(completed = false)
            playJob?.cancel()
            _playerManager.value?.clear()
            PlaybackStateManager.saveCurrentSong(-1, "", "", null, 0, "")
        } else if (_playerManager.value?.isPlaying?.value == true) {
            playCurrentQueueIndex(_activePlaylistId.value)
        } else {
            statsTracker.onTrackEnded(completed = false)
            persistCurrentSong(kept[newIndex])
            loadCurrentPaused(0L)
        }
        persistQueue()
        updateWidgets()
    }

    fun restoreIgnoredFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.clearAllIgnoredFiles()
        }
    }

    fun removeFromQueueAt(index: Int) = removeQueueEntries { i, _ -> i == index }

    fun getSongsForPlaylistFlow(playlistId: Int): kotlinx.coroutines.flow.Flow<List<SongEntity>> {
        return musicDao.getSongsForPlaylistFlow(playlistId)
    }

    fun getPlaylistSongStatsFlow(playlistId: Int): kotlinx.coroutines.flow.Flow<List<com.mp3player.data.dao.SongStats>> {
        return musicDao.getPlaylistSongStatsFlow(playlistId)
    }

    fun playQueueSongAt(index: Int) {
        val queue = _currentQueue.value
        if (index !in queue.indices) return
        currentQueueIndex = index
        playCurrentQueueIndex(_activePlaylistId.value)
    }

    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions: StateFlow<List<String>> = _suggestions

    private var suggestionsJob: Job? = null

    fun fetchSearchSuggestions(query: String) {
        suggestionsJob?.cancel()
        if (query.isBlank()) {
            _suggestions.value = emptyList()
            return
        }
        suggestionsJob = viewModelScope.launch {
            delay(250) // wait for a pause in typing
            try {
                val client = httpClient
                val request = okhttp3.Request.Builder()
                    .url("https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&q=${java.net.URLEncoder.encode(query, "UTF-8")}")
                    .build()
                val body = withContext(Dispatchers.IO) {
                    client.newCall(request).execute().use { it.body?.string() }
                }
                if (body != null) {
                    val rootElement = JsonParser.parseString(body)
                    if (rootElement is com.google.gson.JsonArray && rootElement.size() > 1) {
                        val suggestionsArray = rootElement.get(1).asJsonArray
                        val suggestionsList = mutableListOf<String>()
                        for (i in 0 until suggestionsArray.size()) {
                            suggestionsList.add(suggestionsArray.get(i).asString)
                        }
                        _suggestions.value = suggestionsList
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun clearSuggestions() {
        suggestionsJob?.cancel()
        _suggestions.value = emptyList()
    }


    fun resetPlaylistWeights(playlistId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.resetPlaylistSongWeights(playlistId)
        }
    }

    fun resetPlaylistSkips(playlistId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.deleteSkipEventsForPlaylist(playlistId)
        }
    }

    fun resetPlaylistSkippedTo(playlistId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.deleteKeeperEventsForPlaylist(playlistId)
        }
    }

    fun resetPlaylistStats(playlistId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.resetPlaylistSongWeights(playlistId)
            musicDao.deleteKeeperEventsForPlaylist(playlistId) // finds its sessions through the playback events
            musicDao.deletePlaybackEventsForPlaylist(playlistId)
        }
    }

    fun renamePlaylist(playlistId: Int, newName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.renamePlaylist(playlistId, newName)
        }
    }

    /** Stores a new order; songs added in the meantime stay at the end. */
    fun savePlaylistOrder(playlistId: Int, orderedSongIds: List<Int>) {
        viewModelScope.launch(Dispatchers.IO) {
            val current = musicDao.getSongsForPlaylist(playlistId).map { it.id }
            val order = orderedSongIds.distinct().filter { it in current } + current.filter { it !in orderedSongIds }
            musicDao.updatePlaylistOrder(playlistId, order.mapIndexed { i, id -> PlaylistSongCrossRef(playlistId, id, i + 1) })
        }
    }

    fun reorderSongInPlaylist(playlistId: Int, fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        viewModelScope.launch(Dispatchers.IO) {
            val songs = musicDao.getSongsForPlaylist(playlistId).toMutableList()
            if (fromIndex < 0 || fromIndex >= songs.size || toIndex < 0 || toIndex >= songs.size) return@launch
            val item = songs.removeAt(fromIndex)
            songs.add(toIndex, item)
            
            val crossRefs = songs.mapIndexed { posIndex, song ->
                PlaylistSongCrossRef(playlistId = playlistId, songId = song.id, position = posIndex + 1)
            }
            musicDao.updatePlaylistOrder(playlistId, crossRefs)
        }
    }

    fun scanPlaylistForMusicVideos(playlistId: Int?) {
        viewModelScope.launch(Dispatchers.IO) {
            _isScanningMusicVideos.value = true
            try {
                val songsToScan = if (playlistId != null) {
                    musicDao.getSongsForPlaylist(playlistId)
                } else {
                    allSongs.value
                }

                val mvKeywords = listOf(
                    "official video", "music video", "official music video", "m/v", "mv", 
                    "visualizer", "short film", "directed by", "full video", "lyric video", 
                    "official lyric", "live from", "live session", "live at", "live performance", 
                    "studio session", "in studio", "vevo", "concert", "4k video", "hd video"
                )
                val results = mutableListOf<MusicVideoScanItem>()

                for (song in songsToScan) {
                    val titleLower = song.title.lowercase()
                    val matchedKeyword = mvKeywords.firstOrNull { Regex("(?<!\\w)${Regex.escape(it)}(?!\\w)").containsMatchIn(titleLower) }
                    
                    if (matchedKeyword != null) {
                        results.add(MusicVideoScanItem(song, true, "Title contains '$matchedKeyword'"))
                    } else {
                        results.add(MusicVideoScanItem(song, false, "Audio release"))
                    }
                }
                _musicVideoScanResults.value = results
            } finally {
                _isScanningMusicVideos.value = false
            }
        }
    }

    fun findAudioReplacements(song: SongEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            val service = getOrInitApiService() ?: return@launch

            try {
                val results = service.search(studioSearchQuery(song), filter = "songs")
                // Sort with studio audio album versions at the very top
                val sortedCandidates = results.sortedWith(
                    compareByDescending<SearchTrackDto> { it.is_studio_audio }
                        .thenBy { it.is_likely_music_video }
                        .thenBy { liveFilterRegex.containsMatchIn(it.title) }
                )
                _replacementSearchResults.value = _replacementSearchResults.value + (song.id to sortedCandidates)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun replaceSongAudio(oldSong: SongEntity, replacement: SearchTrackDto) {
        viewModelScope.launch {
            if (!replaceAudio(oldSong, replacement)) showToast("Could not replace '${oldSong.title}'")
        }
    }

    private suspend fun replaceAudio(oldSong: SongEntity, replacement: SearchTrackDto): Boolean = withContext(Dispatchers.IO) {
        _isReplacingAudio.update { it + (oldSong.id to true) }
        var tempFile: File? = null
        try {
            val service = getOrInitApiService() ?: return@withContext false
            val response = service.downloadTrack(
                DownloadRequestDto(
                    video_id = replacement.id,
                    title = replacement.title,
                    artist = replacement.uploader,
                    album = replacement.album ?: oldSong.album,
                    thumbnail_url = replacement.thumbnail
                )
            )
            val responseBody = response.body() ?: return@withContext false

            // Android only lets the app overwrite its own files, so other songs get a new file in the app's folder
            val app = getApplication<Application>()
            val musicDir = app.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: app.filesDir
            val oldFile = File(oldSong.filePath)
            val ownsOldFile = oldFile.canonicalPath.startsWith(musicDir.canonicalPath + File.separator)
            val targetFile = if (ownsOldFile) File(oldFile.parentFile, "${oldFile.nameWithoutExtension}.mp3")
                else File(musicDir, "${oldFile.nameWithoutExtension}_${System.currentTimeMillis()}.mp3")
            val download = File(targetFile.parentFile, "${targetFile.name}.part")
            tempFile = download

            responseBody.byteStream().use { input -> FileOutputStream(download).use { output -> input.copyTo(output) } }
            // Renaming replaces the old file in one step, so a failure never loses the original
            if (download.length() == 0L || !download.renameTo(targetFile)) return@withContext false
            if (ownsOldFile) {
                if (targetFile != oldFile) oldFile.delete()
            } else {
                musicDao.insertIgnoredFile(IgnoredFileEntity(filePath = oldSong.filePath)) // keep scans from re-adding it
            }

            val current = musicDao.getSongById(oldSong.id) ?: return@withContext false
            musicDao.updateSong(
                current.copy(
                    title = replacement.title,
                    artist = replacement.uploader,
                    album = replacement.album ?: current.album,
                    filePath = targetFile.absolutePath,
                    durationMs = extractMediaDuration(targetFile.absolutePath).takeIf { it > 0 } ?: (replacement.duration * 1000L),
                    youtubeVideoId = replacement.id,
                    artworkPath = replacement.thumbnail.ifBlank { current.artworkPath },
                    replayGainDb = response.headers()["X-ReplayGain-Db"]?.toFloatOrNull() ?: 0.0f
                )
            )
            // The old sections and part rules describe different audio
            musicDao.deletePartRulesForSong(oldSong.id)
            musicDao.deleteSectionsForSong(oldSong.id)
            refreshQueuedSong(oldSong.id)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            false
        } finally {
            tempFile?.delete() // already renamed when everything went well
            _isReplacingAudio.update { it - oldSong.id }
        }
    }

    /** Queue entries are snapshots; without this they would keep pointing at a replaced file. */
    private suspend fun refreshQueuedSong(songId: Int) {
        val updated = musicDao.getSongById(songId) ?: return
        withContext(Dispatchers.Main) {
            if (_currentQueue.value.none { it.id == songId }) return@withContext
            _currentQueue.update { queue -> queue.map { if (it.id == songId) updated.copy() else it } }
            syncNextSong()
        }
    }

    fun replaceAllMusicVideoAudios() {
        if (_replaceAllProgress.value != null) return
        val flaggedItems = _musicVideoScanResults.value.filter { it.isLikelyMusicVideo }
        if (flaggedItems.isEmpty()) return
        _replaceAllProgress.value = Pair(0, flaggedItems.size)
        viewModelScope.launch {
            var failed = 0
            try {
                for ((index, item) in flaggedItems.withIndex()) {
                    _replaceAllProgress.value = Pair(index + 1, flaggedItems.size)
                    val bestMatch = try {
                        getOrInitApiService()?.let { pickStudioMatch(it.search(studioSearchQuery(item.song), filter = "songs")) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.printStackTrace()
                        null
                    }
                    if (bestMatch == null || !replaceAudio(item.song, bestMatch)) failed++
                }
            } finally {
                _replaceAllProgress.value = null
            }
            if (failed > 0) showToast("$failed of ${flaggedItems.size} songs could not be replaced")
        }
    }

    fun performTitleCleaning(title: String, artist: String): String = TitleCleaner.clean(title, artist)

    fun cleanSongTitle(song: SongEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            val cleaned = performTitleCleaning(song.title, song.artist)

            if (cleaned != song.title && cleaned.isNotBlank()) {
                val updatedSong = song.copy(title = cleaned)
                musicDao.updateSongTitle(song.id, cleaned)
                
                // Update scan results UI
                _musicVideoScanResults.value = _musicVideoScanResults.value.map {
                    if (it.song.id == song.id) it.copy(song = updatedSong) else it
                }
            }
        }
    }

    fun cleanPlaylistSongTitles(playlistId: Int?) {
        viewModelScope.launch(Dispatchers.IO) {
            val songsToClean = if (playlistId != null) {
                musicDao.getSongsForPlaylist(playlistId)
            } else {
                allSongs.value
            }

            val updatedList = mutableListOf<SongEntity>()
            for (song in songsToClean) {
                val cleaned = performTitleCleaning(song.title, song.artist)

                if (cleaned != song.title && cleaned.isNotBlank()) {
                    updatedList.add(song.copy(title = cleaned))
                }
            }

            if (updatedList.isNotEmpty()) {
                updatedList.forEach { musicDao.updateSongTitle(it.id, it.title) }
                // Re-scan playlist
                scanPlaylistForMusicVideos(playlistId)
            }
        }
    }

    // --- Volume Normalization & SponsorBlock Controls ---
    fun toggleVolumeNormalization() {
        val next = !_isVolumeNormalizationEnabled.value
        _isVolumeNormalizationEnabled.value = next
        sharedPrefs.edit().putBoolean("volume_normalization", next).apply()
        _playerManager.value?.setVolumeNormalizationEnabled(next)
    }

    fun toggleSponsorBlock() {
        val next = !_isSponsorBlockEnabled.value
        _isSponsorBlockEnabled.value = next
        sharedPrefs.edit().putBoolean("sponsor_block", next).apply()
        _playerManager.value?.setSponsorBlockEnabled(next)
    }

    fun toggleAutoplay() {
        val next = !_isAutoplayEnabled.value
        _isAutoplayEnabled.value = next
        sharedPrefs.edit().putBoolean("autoplay_radio", next).apply()
    }

    // --- Synchronized Lyrics Engine ---
    private var lyricsJob: kotlinx.coroutines.Job? = null

    fun loadLyricsForSong(song: SongEntity?) {
        lyricsJob?.cancel()
        if (song == null) {
            _currentLyrics.value = null
            _isLyricsLoading.value = false
            return
        }

        _isLyricsLoading.value = true
        _currentLyrics.value = null
        lyricsJob = viewModelScope.launch {
            try {
                val service = getOrInitApiService()
                if (service != null) {
                    val resp = withContext(Dispatchers.IO) {
                        service.getLyrics(
                            title = song.title,
                            artist = song.artist,
                            duration = (song.durationMs / 1000).toInt().takeIf { it > 0 },
                            videoId = song.youtubeVideoId
                        )
                    }
                    _currentLyrics.value = resp
                }
            } catch (e: CancellationException) {
                throw e // the next song's request owns the lyrics state now
            } catch (e: Exception) {
                _currentLyrics.value = LyricsResponseDto(is_synced = false, lines = emptyList(), source = "none")
            }
            _isLyricsLoading.value = false
        }
    }

    // --- Dynamic Radio & Autoplay Engine ---
    private suspend fun fetchRadioTracks(seed: SongEntity): List<SongEntity> {
        val service = getOrInitApiService() ?: throw java.io.IOException("Server connection unavailable")
        val baseUrl = serverBaseUrl() ?: throw java.io.IOException("Server address is not valid")
        return withContext(Dispatchers.IO) {
            val videoId = seed.youtubeVideoId?.ifBlank { null }
                ?: service.search("${seed.title} ${seed.artist}", filter = "songs").firstOrNull()?.id?.ifBlank { null }
                ?: return@withContext emptyList()
            service.getSongRadio(videoId)
                .filter { it.id.isNotBlank() && it.id != videoId }
                .distinctBy { it.id }
                .map { streamEntity(it, "$baseUrl/stream-audio/${it.id}", it.duration, it.album ?: "Radio") }
        }
    }

    fun startSongRadio(song: SongEntity) {
        if (_isRadioLoading.value) return
        _isRadioLoading.value = true
        viewModelScope.launch {
            try {
                val radioTracks = fetchRadioTracks(song)
                if (radioTracks.isEmpty()) {
                    showToast("Could not find matching radio station")
                    return@launch
                }

                val playing = _playerManager.value?.currentPlayingSong?.value
                val keepPlaying = QueueNavigator.isSameTrack(playing, song)
                _currentQueue.value = listOf(if (keepPlaying && playing != null) playing else song.copy()) + radioTracks
                currentQueueIndex = 0
                _manualQueueSongInstanceIds.value = emptySet()
                _activePlaylistId.value = null
                _activePlaylistName.value = "Radio: ${song.title}"
                if (keepPlaying) {
                    syncNextSong()
                    persistQueue()
                } else {
                    playCurrentQueueIndex(null)
                }
                showToast("Started radio station with ${radioTracks.size} tracks")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                showToast("Radio generation error: ${e.localizedMessage}")
            } finally {
                _isRadioLoading.value = false
            }
        }
    }

    // --- Direct Playlist URL Importer (Spotify & YouTube) ---
    fun parsePlaylistUrl(
        url: String,
        onSuccess: (ImportPlaylistUrlResponseDto) -> Unit,
        onError: (String) -> Unit
    ) {
        viewModelScope.launch {
            try {
                val service = getOrInitApiService() ?: run {
                    onError("Server connection unavailable. Please verify Server IP in Settings.")
                    return@launch
                }
                val response = withContext(Dispatchers.IO) {
                    service.importPlaylistFromUrl(ImportPlaylistUrlRequestDto(url.trim()))
                }
                onSuccess(response)
            } catch (e: Exception) {
                onError(e.localizedMessage ?: "Failed to parse playlist link")
            }
        }
    }

    fun importParsedPlaylist(
        parsed: ImportPlaylistUrlResponseDto,
        playlistName: String,
        onProgress: (Int, Int, String) -> Unit,
        onComplete: (Int) -> Unit,
        onError: (String) -> Unit
    ) {
        viewModelScope.launch {
            try {
                val service = getOrInitApiService() ?: run {
                    onError("Server connection unavailable")
                    return@launch
                }

                val safeFolderName = playlistName.replace(Regex("[^a-zA-Z0-9\\-_ ]"), "").trim().replace(" ", "_").ifBlank { "Imported_Playlist" }
                val targetPlaylistName = playlistName.trim().ifBlank { parsed.title }

                // Create playlist in database
                val playlistId = withContext(Dispatchers.IO) {
                    musicDao.insertPlaylist(PlaylistEntity(name = targetPlaylistName)).toInt()
                }

                val totalTracks = parsed.tracks.size

                for ((index, track) in parsed.tracks.withIndex()) {
                    _playlistUrlImportProgress.value = Triple(index + 1, totalTracks, track.title)
                    onProgress(index + 1, totalTracks, track.title)

                    try {
                        // Search for the studio song on YouTube Music
                        val searchQuery = "${track.title} ${track.artist}".trim()
                        val searchResults = withContext(Dispatchers.IO) {
                            try {
                                service.search(searchQuery, filter = "songs")
                            } catch (e: Exception) { emptyList() }
                        }

                        val topResult = pickStudioMatch(searchResults)?.let {
                            it.copy(thumbnail = it.thumbnail.ifBlank { track.thumbnail ?: "" })
                        }
                        if (topResult != null) {
                            val songId = findInLibrary(topResult)?.id
                                ?: downloadToLibrary(topResult, topResult.album ?: track.album ?: targetPlaylistName, safeFolderName)
                            if (songId != null) {
                                withContext(Dispatchers.IO) { musicDao.appendSongToPlaylist(playlistId, songId) }
                            }
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }

                _playlistUrlImportProgress.value = null
                onComplete(playlistId)
            } catch (e: Exception) {
                _playlistUrlImportProgress.value = null
                onError(e.localizedMessage ?: "Failed during playlist import")
            }
        }
    }

    // Keep this block last: its coroutines start immediately and use the properties declared above
    init {
        statsTracker.onSessionStarted()
        com.mp3player.util.PlaylistCoverManager.clearStaleCovers(getApplication())
        PlaybackStateManager.init(getApplication())
        restoreSavedPlaybackState()

        // Automatically push widget updates whenever upcoming songs, active playlist, all songs, current track, or stats update
        viewModelScope.launch {
            combine(upcomingOrTopSongs, activePlaylistSongs, allSongs, currentPlayingSong, activePlaylistStats, songStats) { _ -> }.collect {
                updateWidgets()
            }
        }

        // Automatically fetch synchronized real-time lyrics whenever the playing song changes
        viewModelScope.launch {
            currentPlayingSong.collectLatest { song ->
                loadLyricsForSong(song)
            }
        }

        // Sync custom song parts when current track or active playlist changes
        viewModelScope.launch {
            combine(currentPlayingSong, _activePlaylistId) { song, playlistId ->
                Pair(song, playlistId)
            }.collectLatest { (song, playlistId) ->
                publishPartInfo(song?.let { loadPartInfo(it.id, playlistId) })
            }
        }


        // Periodic check for missing artworks
        viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(30_000)
                val hasMissingArtworks = allSongs.value.any { it.artworkPath.isNullOrBlank() && !failedArtworkSongIds.contains(it.id) }
                if (hasMissingArtworks) {
                    triggerAutoArtworkFetcher()
                }
            }
        }
    }
}
