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
import com.mp3player.playback.PlaybackStateManager
import kotlinx.coroutines.Dispatchers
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
import java.io.BufferedReader
import java.io.InputStreamReader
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
        const val CURRENT_ALGORITHM_VERSION = 2
        const val TIER_GPU_LATEST = "gpu_hdemucs_ecapa_v2"
        const val TIER_CPU_LATEST = "cpu_laplacian_spectral_v2"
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
    private var apiService: ApiService? = ApiService.getInstance("http://${_serverIp.value}:8000")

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

    private var currentQueueIndex = -1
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

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val upcomingOrTopSongs: StateFlow<List<SongEntity>> = combine(_currentQueue, currentPlayingSong, _isLooping, allSongs) { queue, playingSong, looping, songs ->
        if (queue.isNotEmpty()) {
            val currentIdx = if (playingSong != null) {
                val idx = queue.indexOfFirst { it.id == playingSong.id }
                if (idx >= 0) idx else currentQueueIndex
            } else {
                currentQueueIndex
            }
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
            statsTracker.onTrackEnded(completed = false)
            playCurrentQueueIndex(_activePlaylistId.value)
        } else {
            val song = allSongs.value.find { it.id == songId }
            if (song != null) {
                playSongFromLibrary(song, _activePlaylistId.value)
            }
        }
    }

    fun playFirstPlaylistOrDefault() {
        viewModelScope.launch {
            val playlists = allPlaylists.value
            val firstPlaylist = playlists.firstOrNull()
            if (firstPlaylist != null) {
                playPlaylist(firstPlaylist.id, shuffle = false)
            } else if (allSongs.value.isNotEmpty()) {
                playSongFromLibrary(allSongs.value.first(), null)
            }
        }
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

    private val failedArtworkSongIds = mutableSetOf<Int>()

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
                if (song != null) {
                    val sections = musicDao.getSectionsForSong(song.id)
                    val rule = getEffectiveRule(song.id, playlistId)
                    val enabledIndices = rule?.getEnabledIndicesSet() ?: sections.map { it.sectionIndex }.toSet()
                    val isCustom = rule != null && sections.isNotEmpty() && enabledIndices.size < sections.size
                    _hasCustomPartsActive.value = isCustom
                    _currentActiveSections.value = sections
                    _currentEnabledSectionIndices.value = enabledIndices
                } else {
                    _hasCustomPartsActive.value = false
                    _currentActiveSections.value = emptyList()
                    _currentEnabledSectionIndices.value = emptySet()
                }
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

    /**
     * Restores saved playback state from PlaybackStateManager on app startup.
     * This ensures the app shows the correct song after being killed and reopened.
     */
    private fun restoreSavedPlaybackState() {
        val savedState = PlaybackStateManager.getSavedState() ?: return
        viewModelScope.launch {
            // Wait for songs to load from DB first
            val songs = allSongs.first { it.isNotEmpty() }
            
            // Restore active playlist
            if (savedState.activePlaylistId != null) {
                _activePlaylistId.value = savedState.activePlaylistId
                _activePlaylistName.value = savedState.activePlaylistName
            }
            
            // Restore shuffle/repeat state
            _useWeightedShuffle.value = savedState.shuffleOn
            _isLooping.value = savedState.repeatOn
            if (savedState.repeatOn && _repeatMode.value == RepeatMode.OFF) {
                _repeatMode.value = RepeatMode.ALL
            }
            
            // Restore queue from saved song IDs
            val restoredQueue = savedState.queueSongIds.mapNotNull { id ->
                songs.find { it.id == id }
            }
            if (restoredQueue.isNotEmpty()) {
                _currentQueue.value = restoredQueue
                currentQueueIndex = savedState.queueIndex.coerceIn(0, restoredQueue.size - 1)
                
                // Set the current song for display (don't auto-play)
                val currentSong = restoredQueue.getOrNull(currentQueueIndex)
                if (currentSong != null) {
                    // The playerManager will prepare (not play) this song once service binds
                    _playerManager.value?.prepare(currentSong, getNextSongForQueuePublic())
                }
            }
        }
    }


    fun setPlayerManager(manager: CrossfadePlayerManager) {
        _playerManager.value = manager
        manager.setCrossfadeDuration(_crossfadeSeconds.value)
    }

    fun updateServerIp(ip: String) {
        if (ip.isBlank()) return
        _serverIp.value = ip
        sharedPrefs.edit().putString("server_ip", ip).apply()
        val newService = ApiService.getInstance("http://$ip:8000")
        if (newService != null) {
            apiService = newService
        }
    }

    fun getOrInitApiService(): ApiService? {
        if (apiService != null) return apiService
        val ip = _serverIp.value.ifBlank {
            sharedPrefs.getString("server_ip", DEFAULT_SERVER_IP) ?: DEFAULT_SERVER_IP
        }
        if (ip.isNotBlank()) {
            val newService = ApiService.getInstance("http://$ip:8000")
            if (newService != null) {
                apiService = newService
            }
        }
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
    }

    fun updateSkipPenalty(enabled: Boolean) {
        _useSkipPenalty.value = enabled
        sharedPrefs.edit().putBoolean("skip_penalty", enabled).apply()
    }

    fun updateKeeperBonus(enabled: Boolean) {
        _useKeeperBonus.value = enabled
        sharedPrefs.edit().putBoolean("keeper_bonus", enabled).apply()
    }

    fun updateWidgets() {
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
            progressMs = progressMs,
            recentSongs = upcomingOrTopSongs.value,
            playlistSongs = pSongs,
            activePlaylistId = pId,
            stats = pStats
        )

    }


    fun toggleRepeatMode() {
        val next = when (_repeatMode.value) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        _repeatMode.value = next
        val isLoopingVal = next != RepeatMode.OFF
        _isLooping.value = isLoopingVal
        sharedPrefs.edit()
            .putInt("repeat_mode", next.ordinal)
            .putBoolean("is_looping", isLoopingVal)
            .apply()
        PlaybackStateManager.saveShuffleRepeatState(_useWeightedShuffle.value, isLoopingVal)
        _playerManager.value?.setNextSong(getNextSongForQueuePublic())
        updateWidgets()
    }

    fun toggleLooping() {
        toggleRepeatMode()
    }

    fun toggleShuffle() {
        val newValue = !_useWeightedShuffle.value
        _useWeightedShuffle.value = newValue
        sharedPrefs.edit().putBoolean("weighted_shuffle", newValue).apply()
        _playedSongIds.value = emptySet()
        
        val currentSong = _playerManager.value?.currentPlayingSong?.value
        if (currentSong != null) {
            val activePId = _activePlaylistId.value
            viewModelScope.launch {
                val candidateSongs = if (activePId != null) {
                    withContext(Dispatchers.IO) { musicDao.getSongsForPlaylist(activePId) }
                } else {
                    allSongs.value
                }
                if (candidateSongs.isNotEmpty()) {
                    if (newValue) {
                        // Shuffle ON: generate shuffled sequence starting from current song
                        val pool = candidateSongs.filter { it.id != currentSong.id }
                        val shuffledSeq = generateShuffledQueueSequence(pool, limit = 49)
                        val newQueue = mutableListOf<SongEntity>()
                        newQueue.add(currentSong)
                        newQueue.addAll(shuffledSeq)
                        _currentQueue.value = newQueue
                        currentQueueIndex = 0
                    } else {
                        // Shuffle OFF: preserve natural order with current song at its correct index
                        val songIdx = candidateSongs.indexOfFirst { it.id == currentSong.id }
                        if (songIdx >= 0) {
                            _currentQueue.value = candidateSongs
                            currentQueueIndex = songIdx
                        }
                    }
                    _playerManager.value?.setNextSong(getNextSongForQueuePublic())
                }
                PlaybackStateManager.saveQueue(_currentQueue.value.map { it.id }, currentQueueIndex)
                PlaybackStateManager.saveShuffleRepeatState(_useWeightedShuffle.value, _isLooping.value)
                updateWidgets()
            }
        } else {
            val activePId = _activePlaylistId.value
            viewModelScope.launch {
                val candidateSongs = if (activePId != null) {
                    withContext(Dispatchers.IO) { musicDao.getSongsForPlaylist(activePId) }
                } else {
                    allSongs.value
                }
                
                if (candidateSongs.isNotEmpty()) {
                    if (newValue) {
                        val randomSong = candidateSongs.random()
                        val pool = candidateSongs.filter { it.id != randomSong.id }
                        val shuffledSeq = generateShuffledQueueSequence(pool, limit = 49)
                        val newQueue = mutableListOf<SongEntity>()
                        newQueue.add(randomSong)
                        newQueue.addAll(shuffledSeq)
                        _currentQueue.value = newQueue
                        currentQueueIndex = 0
                        _playerManager.value?.prepare(randomSong, newQueue.getOrNull(1))
                    } else {
                        val firstSong = candidateSongs.first()
                        _currentQueue.value = candidateSongs
                        currentQueueIndex = 0
                        _playerManager.value?.prepare(firstSong, candidateSongs.getOrNull(1))
                    }
                }
                PlaybackStateManager.saveQueue(_currentQueue.value.map { it.id }, currentQueueIndex)
                PlaybackStateManager.saveShuffleRepeatState(_useWeightedShuffle.value, _isLooping.value)
                updateWidgets()
            }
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

        viewModelScope.launch {
            val service = getOrInitApiService()
            if (service == null) {
                _searchError.value = "Connection to server couldn't be established. Check Server IP in settings."
                return@launch
            }
            _isSearching.value = true
            try {
                val results = withContext(Dispatchers.IO) {
                    service.search(trimmed, filter = "songs")
                }
                _searchResults.value = results
                if (results.isNotEmpty()) {
                    val topTrack = results.first()
                    preplaySearchTrack(topTrack)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                _searchError.value = "Connection to server failed: ${e.localizedMessage ?: "Timeout"}"
            } finally {
                _isSearching.value = false
            }
        }
    }

    fun searchArtists(query: String) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        _suggestions.value = emptyList()
        _searchError.value = null
        viewModelScope.launch {
            val service = getOrInitApiService()
            if (service == null) {
                _searchError.value = "Connection to server couldn't be established. Check Server IP in settings."
                return@launch
            }
            _isSearching.value = true
            try {
                val results = withContext(Dispatchers.IO) {
                    service.searchArtists(trimmed)
                }
                _artistResults.value = results
            } catch (e: Exception) {
                e.printStackTrace()
                _searchError.value = "Artist search failed: ${e.localizedMessage ?: "Timeout"}"
            } finally {
                _isSearching.value = false
            }
        }
    }

    fun openArtistDiscography(browseId: String) {
        viewModelScope.launch {
            val service = getOrInitApiService() ?: return@launch
            _isArtistLoading.value = true
            try {
                val detail = withContext(Dispatchers.IO) {
                    service.getArtistDetail(browseId)
                }
                _currentArtistDetail.value = detail
            } catch (e: Exception) {
                e.printStackTrace()
                _searchError.value = "Failed to load artist: ${e.localizedMessage}"
            } finally {
                _isArtistLoading.value = false
            }
        }
    }

    fun closeArtistDiscography() {
        _currentArtistDetail.value = null
    }

    fun openAlbumDetail(browseId: String) {
        viewModelScope.launch {
            val service = getOrInitApiService() ?: return@launch
            _isAlbumLoading.value = true
            try {
                val detail = withContext(Dispatchers.IO) {
                    service.getAlbumDetail(browseId)
                }
                _currentAlbumDetail.value = detail
            } catch (e: Exception) {
                e.printStackTrace()
                _searchError.value = "Failed to load album: ${e.localizedMessage}"
            } finally {
                _isAlbumLoading.value = false
            }
        }
    }

    fun closeAlbumDetail() {
        _currentAlbumDetail.value = null
    }

    fun downloadEntireAlbum(album: AlbumDetailDto) {
        viewModelScope.launch {
            album.tracks.forEach { track ->
                downloadYouTubeTrack(track)
                delay(350)
            }
        }
    }

    fun preplaySearchTrack(dto: SearchTrackDto) {
        val videoId = dto.id
        if (streamUrlCache.containsKey(videoId)) return
        viewModelScope.launch {
            val service = apiService ?: return@launch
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

    fun ensureTrackDownloaded(dto: SearchTrackDto) {
        val exists = allSongs.value.any { it.youtubeVideoId == dto.id }
        if (!exists) {
            downloadYouTubeTrack(dto)
        }
    }

    fun playOrStreamSearchTrack(dto: SearchTrackDto) {
        val existing = allSongs.value.find { 
            (dto.id.isNotEmpty() && it.youtubeVideoId == dto.id) ||
            (it.title.equals(dto.title, ignoreCase = true) && it.artist.equals(dto.uploader, ignoreCase = true)) ||
            (it.title.contains(dto.title, ignoreCase = true))
        }
        if (existing != null) {
            playSongFromLibrary(existing)
        } else if (dto.id.isNotEmpty()) {
            streamYouTubeTrack(dto)
        }
    }

    fun streamYouTubeTrack(dto: SearchTrackDto) {
        val manager = _playerManager.value
        val currentPlaying = manager?.currentPlayingSong?.value

        if (manager != null && currentPlaying?.youtubeVideoId == dto.id) {
            if (manager.isPlaying.value) manager.pause() else manager.resume()
            return
        }

        val cachedUrl = streamUrlCache[dto.id]
        if (cachedUrl != null) {
            val streamSong = SongEntity(
                id = -1,
                title = dto.title,
                artist = dto.uploader,
                album = "YouTube Stream",
                filePath = cachedUrl,
                artworkPath = dto.thumbnail,
                durationMs = if (dto.duration > 0) dto.duration * 1000L else 180000L,
                source = "YOUTUBE",
                youtubeVideoId = dto.id
            )
            playSongDirectly(streamSong)
            return
        }

        viewModelScope.launch {
            val service = getOrInitApiService() ?: return@launch
            try {
                val response = withContext(Dispatchers.IO) {
                    service.getStreamUrl(StreamRequestDto(video_id = dto.id))
                }
                streamUrlCache[dto.id] = response.stream_url
                
                val streamSong = SongEntity(
                    id = -1,
                    title = dto.title,
                    artist = dto.uploader,
                    album = "YouTube Stream",
                    filePath = response.stream_url,
                    artworkPath = dto.thumbnail,
                    durationMs = if (response.duration > 0) response.duration * 1000L else if (dto.duration > 0) dto.duration * 1000L else 180000L,
                    source = "YOUTUBE",
                    youtubeVideoId = dto.id
                )
                playSongDirectly(streamSong)
            } catch (e: Exception) {
                e.printStackTrace()
                streamUrlCache.remove(dto.id)
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(getApplication(), "Failed to stream: ${e.localizedMessage}", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // --- Core Playback flow ---
    fun playSongFromLibrary(song: SongEntity, playlistId: Int? = null) {
        viewModelScope.launch {
            val candidateSongs = if (playlistId != null) {
                withContext(Dispatchers.IO) { musicDao.getSongsForPlaylist(playlistId) }
            } else {
                allSongs.value
            }

            if (candidateSongs.isEmpty()) return@launch

            val manager = _playerManager.value
            val isCross = manager?.isCrossfading ?: false
            val songB = manager?.nextSong

            _playedSongIds.value = emptySet()
            userEnqueuedCount = 0
            _manualQueueSongInstanceIds.value = emptySet()

            if (_useWeightedShuffle.value) {
                val pool = candidateSongs.filter { it.id != song.id }
                val generatedRemaining = generateShuffledQueueSequence(pool, limit = 49)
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

    private var userEnqueuedCount = 0

    fun addToQueue(song: SongEntity) {
        val queue = _currentQueue.value.toMutableList()
        if (queue.isEmpty()) {
            _currentQueue.value = listOf(song)
            currentQueueIndex = 0
            userEnqueuedCount = 0
            _manualQueueSongInstanceIds.update { it + song.instanceId }
            playCurrentQueueIndex(null)
            return
        }

        val baseIndex = if (currentQueueIndex >= 0) currentQueueIndex else 0
        val insertIndex = (baseIndex + userEnqueuedCount + 1).coerceIn(0, queue.size)
        queue.add(insertIndex, song)
        userEnqueuedCount++
        _manualQueueSongInstanceIds.update { it + song.instanceId }
        _currentQueue.value = queue

        if (insertIndex == baseIndex + 1) {
            _playerManager.value?.setNextSong(song)
        }
    }

    private fun playCurrentQueueIndex(playlistId: Int?, isNavigatingBack: Boolean = false) {
        val queue = _currentQueue.value
        if (currentQueueIndex < 0 || currentQueueIndex >= queue.size) return
        val song = queue[currentQueueIndex]
        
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
        if (userEnqueuedCount > 0) {
            userEnqueuedCount--
        }

        val nextSong = getNextSongForQueuePublic()

        viewModelScope.launch(Dispatchers.IO) {
            val segments = getActiveSegmentsForSong(song.id, playlistId)
            val nextSegments = if (nextSong != null) getActiveSegmentsForSong(nextSong.id, playlistId) else null
            val sections = musicDao.getSectionsForSong(song.id)
            val rule = getEffectiveRule(song.id, playlistId)
            val defaultIndices = sections.map { it.sectionIndex }
            val orderedIndices = rule?.getEnabledIndicesList() ?: defaultIndices
            val isCustom = rule != null && sections.isNotEmpty() && (orderedIndices.size < sections.size || orderedIndices != defaultIndices)

            withContext(Dispatchers.Main) {
                _hasCustomPartsActive.value = isCustom
                _currentActiveSections.value = sections
                _currentEnabledSectionIndices.value = orderedIndices.toSet()
                _playerManager.value?.setNextSongSegments(nextSegments)
                _playerManager.value?.play(song, nextSong, segments)
            }
        }
        
        // Persist playback state for widget cold-start recovery
        PlaybackStateManager.saveCurrentSong(
            songId = song.id,
            title = song.title,
            artist = song.artist,
            artworkPath = song.artworkPath,
            durationMs = song.durationMs,
            filePath = song.filePath
        )
        PlaybackStateManager.saveQueue(_currentQueue.value.map { it.id }, currentQueueIndex)
        PlaybackStateManager.saveShuffleRepeatState(_useWeightedShuffle.value, _isLooping.value)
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

    fun onCrossfadeCompletedEvent(incomingSong: SongEntity) {
        val queue = _currentQueue.value
        val idx = queue.indexOfFirst { it.id == incomingSong.id }
        if (idx != -1) {
            currentQueueIndex = idx
        }
        // Remove from manual queue tracking when played
        _manualQueueSongInstanceIds.update { it - incomingSong.instanceId }
        if (userEnqueuedCount > 0) {
            userEnqueuedCount--
        }
        statsTracker.onTrackEnded(completed = true)
        statsTracker.onTrackStarted(incomingSong, _activePlaylistId.value)
        if (incomingSong.id > 0) {
            _playbackHistory.update { it + incomingSong.id }
            _playedSongIds.update { it + incomingSong.id }
            updateRecentlyPlayed(incomingSong)
        }
        val nextUpcoming = getNextSongForQueuePublic()

        viewModelScope.launch(Dispatchers.IO) {
            val sections = musicDao.getSectionsForSong(incomingSong.id)
            val rule = getEffectiveRule(incomingSong.id, _activePlaylistId.value)
            val defaultIndices = sections.map { it.sectionIndex }
            val orderedIndices = rule?.getEnabledIndicesList() ?: defaultIndices
            val isCustom = rule != null && sections.isNotEmpty() && (orderedIndices.size < sections.size || orderedIndices != defaultIndices)
            val nextSegments = if (nextUpcoming != null) getActiveSegmentsForSong(nextUpcoming.id, _activePlaylistId.value) else null

            withContext(Dispatchers.Main) {
                _hasCustomPartsActive.value = isCustom
                _currentActiveSections.value = sections
                _currentEnabledSectionIndices.value = orderedIndices.toSet()
                _playerManager.value?.setNextSongSegments(nextSegments)
                _playerManager.value?.setNextSong(nextUpcoming)
            }
        }

        // Persist updated state
        PlaybackStateManager.saveCurrentSong(
            songId = incomingSong.id,
            title = incomingSong.title,
            artist = incomingSong.artist,
            artworkPath = incomingSong.artworkPath,
            durationMs = incomingSong.durationMs,
            filePath = incomingSong.filePath
        )
        PlaybackStateManager.saveQueue(_currentQueue.value.map { it.id }, currentQueueIndex)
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

    suspend fun getActiveSegmentsForSong(songId: Int, playlistId: Int?): List<SegmentRange>? {
        val sections = musicDao.getSectionsForSong(songId)
        if (sections.isEmpty()) return null
        val rule = getEffectiveRule(songId, playlistId) ?: return null
        val orderedIndices = rule.getEnabledIndicesList()
        val defaultIndices = sections.map { it.sectionIndex }
        if (orderedIndices.size == sections.size && orderedIndices == defaultIndices) {
            return null // Standard full playback
        }
        val sectionMap = sections.associateBy { it.sectionIndex }
        val orderedSections = orderedIndices.mapNotNull { sectionMap[it] }
        if (orderedSections.isEmpty()) return null
        return orderedSections.map { SegmentRange(startMs = it.startMs, endMs = it.endMs, label = it.label) }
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
            val existing = if (!forceRefresh) musicDao.getSectionsForSong(song.id) else emptyList()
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

            val tierUsed = serverResponse?.tier_used ?: (if (serverResponse?.is_ai_analyzed == true) (if (effectiveDeep) TIER_GPU_LATEST else TIER_CPU_LATEST) else "procedural_fallback")
            val sectionsToSave = if (serverResponse != null && serverResponse.sections.isNotEmpty()) {
                val isAi = serverResponse.is_ai_analyzed
                val detectedBpm = serverResponse.bpm
                serverResponse.sections.mapIndexed { idx, dto ->
                    SongSectionEntity(
                        songId = song.id,
                        sectionIndex = dto.index,
                        label = dto.label,
                        startMs = dto.start_ms,
                        endMs = dto.end_ms,
                        type = dto.type,
                        singerId = dto.singer_id,
                        singerName = dto.singer_name,
                        isAiAnalyzed = isAi,
                        bpm = detectedBpm,
                        analysisTier = tierUsed
                    )
                }
            } else if (existing.isNotEmpty()) {
                existing
            } else {
                generateProceduralSections(song)
            }

            val isTierUpgrade = existing.isNotEmpty() && serverResponse != null && (existingTier == null || existingTier == "procedural_fallback" || existingTier != tierUsed)
            if (forceRefresh || isTierUpgrade) {
                musicDao.deletePartRulesForSong(song.id)
            }
            if (serverResponse != null || existing.isEmpty()) {
                musicDao.deleteSectionsForSong(song.id)
                musicDao.insertSongSections(sectionsToSave)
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
        val song = currentPlayingSong.value ?: return
        val playlistId = _activePlaylistId.value
        viewModelScope.launch(Dispatchers.IO) {
            val sections = musicDao.getSectionsForSong(song.id)
            val rule = getEffectiveRule(song.id, playlistId)
            val defaultIndices = sections.map { it.sectionIndex }
            val orderedIndices = rule?.getEnabledIndicesList() ?: defaultIndices
            val isCustom = rule != null && sections.isNotEmpty() && (orderedIndices.size < sections.size || orderedIndices != defaultIndices)
            val sectionMap = sections.associateBy { it.sectionIndex }
            val segments = if (isCustom) {
                orderedIndices.mapNotNull { sectionMap[it] }
                    .map { SegmentRange(startMs = it.startMs, endMs = it.endMs, label = it.label) }
            } else null

            withContext(Dispatchers.Main) {
                _hasCustomPartsActive.value = isCustom
                _currentActiveSections.value = sections
                _currentEnabledSectionIndices.value = orderedIndices.toSet()
                _playerManager.value?.setActiveSegments(segments)
            }
        }
    }

    fun playPreviousSong() {
        playPrevious()
    }

    fun generateShuffledQueueSequence(candidates: List<SongEntity>, limit: Int = 50): List<SongEntity> {
        if (candidates.isEmpty()) return emptyList()
        if (candidates.size == 1) return List(limit) { candidates[0] }

        val result = mutableListOf<SongEntity>()
        val statsMap = songStats.value.associateBy { it.songId }
        val simulatedHistory = _playbackHistory.value.toMutableList()
        var pool = candidates.toMutableList()

        val targetCount = minOf(limit, 50)

        for (i in 0 until targetCount) {
            if (!_isLooping.value && pool.isEmpty()) {
                pool = candidates.toMutableList()
            }

            val availableSongs = if (_isLooping.value) candidates else pool
            val next = ShuffleEngine.selectNextSong(
                songs = availableSongs,
                statsMap = statsMap,
                history = simulatedHistory,
                cooldownFormula = _cooldownFormula.value,
                useSkipPenalty = _useSkipPenalty.value,
                useKeeperBonus = _useKeeperBonus.value
            ) ?: availableSongs.randomOrNull() ?: break

            result.add(next)
            simulatedHistory.add(next.id)
            if (!_isLooping.value) {
                pool.removeAll { it.id == next.id }
            }
        }

        return result
    }

    fun playAllShuffled() {
        val songs = allSongs.value
        if (songs.isNotEmpty()) {
            _playedSongIds.value = emptySet()
            sharedPrefs.edit().putBoolean("weighted_shuffle", true).apply()
            _useWeightedShuffle.value = true

            val generatedQueue = generateShuffledQueueSequence(songs, limit = 50)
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
                android.widget.Toast.makeText(getApplication(), "No songs in queue", android.widget.Toast.LENGTH_SHORT).show()
            }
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
            
            // Sync up the crossfade manager's next song just in case
            val nextUpcoming = getNextSongForQueuePublic()
            _playerManager.value?.setNextSong(nextUpcoming)
            
            PlaybackStateManager.saveQueue(_currentQueue.value.map { it.id }, currentQueueIndex)
        }
    }

    fun playNext() {
        val manager = _playerManager.value ?: return
        if (manager.isCrossfading) {
            val crossfadingSong = manager.nextSong
            if (crossfadingSong != null) {
                val queue = _currentQueue.value
                val idx = queue.indexOfFirst { it.id == crossfadingSong.id }
                if (idx != -1) {
                    currentQueueIndex = idx
                    statsTracker.onTrackEnded(completed = false)
                    playCurrentQueueIndex(_activePlaylistId.value)
                    return
                }
            }
        }
        statsTracker.onTrackEnded(completed = false)
        selectNextTrack(completed = false)
    }

    fun playPrevious() {
        val queue = _currentQueue.value
        if (queue.isEmpty()) return

        statsTracker.onTrackEnded(completed = false)

        if (_useWeightedShuffle.value) {
            // Shuffle mode: step back through playback history
            val history = _playbackHistory.value.toMutableList()
            if (history.size > 1) {
                history.removeAt(history.lastIndex) // Pop currently playing track
                val prevSongId = history.last()
                _playbackHistory.value = history

                val idx = queue.indexOfFirst { it.id == prevSongId }
                if (idx != -1) {
                    currentQueueIndex = idx
                } else {
                    val all = allSongs.value
                    val prevSong = all.find { it.id == prevSongId }
                    if (prevSong != null) {
                        val newQueue = queue.toMutableList()
                        newQueue.add(0, prevSong)
                        _currentQueue.value = newQueue
                        currentQueueIndex = 0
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

    private fun playSongDirectly(song: SongEntity) {
        _playedSongIds.value = emptySet()
        // statsTracker.onTrackEnded(completed = false) // Removed redundant call
        statsTracker.onTrackStarted(song, null)
        _playerManager.value?.play(song, null)
    }

    // --- Downloading & Local Storage ---
    fun downloadYouTubeTrack(dto: SearchTrackDto) {
        viewModelScope.launch {
            val service = apiService ?: return@launch
            val videoId = dto.id
            if (_downloadProgress.value.containsKey(videoId)) return@launch // already downloading
            
            _downloadProgress.update { it + (videoId to 0.05f) }
            
            try {
                val response = withContext(Dispatchers.IO) {
                    service.downloadTrack(
                        DownloadRequestDto(
                            video_id = videoId,
                            title = dto.title,
                            artist = dto.uploader,
                            album = dto.album ?: "YouTube Downloads",
                            thumbnail_url = dto.thumbnail
                        )
                    )
                }

                val replayGainDb = response.headers()["X-ReplayGain-Db"]?.toFloatOrNull() ?: 0.0f
                val responseBody = response.body() ?: throw java.io.IOException("Empty download response body")

                _downloadProgress.update { it + (videoId to 0.50f) }

                // Save file locally
                val localSong = saveTrackToLocalStorage(
                    title = dto.title, 
                    artist = dto.uploader, 
                    thumbnailUrl = dto.thumbnail, 
                    inputStream = responseBody.byteStream(), 
                    youtubeVideoId = videoId,
                    albumName = dto.album,
                    replayGainDb = replayGainDb
                )
                
                if (localSong != null) {
                    // Save to Room DB
                    withContext(Dispatchers.IO) {
                        musicDao.insertSong(localSong)
                    }
                    _downloadProgress.update { it.toMutableMap().apply { remove(videoId) } } // completed
                } else {
                    _downloadProgress.update { it.toMutableMap().apply { remove(videoId) } } // error
                }
            } catch (e: Exception) {
                e.printStackTrace()
                _downloadProgress.update { it.toMutableMap().apply { remove(videoId) } } // error
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(getApplication(), "Download failed: ${e.localizedMessage}", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun updateSongTitle(song: SongEntity, newTitle: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val trimmed = newTitle.trim()
            if (trimmed.isNotBlank() && trimmed != song.title) {
                val updated = song.copy(title = trimmed)
                musicDao.updateSong(updated)
                _musicVideoScanResults.value = _musicVideoScanResults.value.map {
                    if (it.song.id == song.id) it.copy(song = updated) else it
                }
            }
        }
    }

    fun addSearchTrackToPlaylist(dto: SearchTrackDto, playlistId: Int) {
        val existingSong = allSongs.value.find { 
            (dto.id.isNotBlank() && it.youtubeVideoId == dto.id) || 
            (it.title.equals(dto.title, ignoreCase = true) && it.artist.equals(dto.uploader, ignoreCase = true)) 
        }
        if (existingSong != null && existingSong.id > 0) {
            addSongToPlaylist(playlistId, existingSong.id)
            return
        }

        viewModelScope.launch {
            val service = getOrInitApiService() ?: return@launch
            val videoId = dto.id
            if (videoId.isBlank()) return@launch
            if (_downloadProgress.value.containsKey(videoId)) return@launch // already downloading
            
            _downloadProgress.update { it + (videoId to 0.05f) }
            
            try {
                val targetAlbum = dto.album ?: "YouTube Downloads"
                val response = withContext(Dispatchers.IO) {
                    service.downloadTrack(
                        DownloadRequestDto(
                            video_id = videoId,
                            title = dto.title,
                            artist = dto.uploader,
                            thumbnail_url = dto.thumbnail,
                            album = targetAlbum
                        )
                    )
                }

                val replayGainDb = response.headers()["X-ReplayGain-Db"]?.toFloatOrNull() ?: 0.0f
                val responseBody = response.body() ?: throw java.io.IOException("Empty download response body")

                _downloadProgress.update { it + (videoId to 0.50f) }

                val localSong = saveTrackToLocalStorage(
                    title = dto.title,
                    artist = dto.uploader,
                    thumbnailUrl = dto.thumbnail,
                    inputStream = responseBody.byteStream(),
                    youtubeVideoId = videoId,
                    albumName = targetAlbum,
                    replayGainDb = replayGainDb
                )
                
                if (localSong != null) {
                    withContext(Dispatchers.IO) {
                        val insertedId = musicDao.insertSong(localSong)
                        if (insertedId > 0) {
                            val songs = musicDao.getSongsForPlaylist(playlistId)
                            if (songs.none { it.id == insertedId.toInt() }) {
                                val nextPosition = songs.size + 1
                                musicDao.insertPlaylistSongCrossRef(
                                    PlaylistSongCrossRef(playlistId = playlistId, songId = insertedId.toInt(), position = nextPosition)
                                )
                            }
                            
                            // If this track is currently streaming, seamlessly update its database ID in the player
                            val currentPlaying = _playerManager.value?.currentPlayingSong?.value
                            if (currentPlaying != null && currentPlaying.youtubeVideoId == videoId && currentPlaying.id <= 0) {
                                _playerManager.value?.setNextSong(currentPlaying.copy(id = insertedId.toInt()))
                            }
                        }
                    }
                    _downloadProgress.update { it.toMutableMap().apply { remove(videoId) } } // completed
                } else {
                    _downloadProgress.update { it.toMutableMap().apply { remove(videoId) } } // error
                }
            } catch (e: Exception) {
                e.printStackTrace()
                _downloadProgress.update { it.toMutableMap().apply { remove(videoId) } } // error
            }
        }
    }

    fun playPlaylist(playlistId: Int, shuffle: Boolean = false, startSongId: Int? = null) {
        viewModelScope.launch {
            val songs = withContext(Dispatchers.IO) {
                musicDao.getSongsForPlaylist(playlistId)
            }
            if (songs.isNotEmpty()) {
                _playedSongIds.value = emptySet()
                userEnqueuedCount = 0
                _manualQueueSongInstanceIds.value = emptySet()
                
                if (shuffle) {
                    _useWeightedShuffle.value = true
                    sharedPrefs.edit().putBoolean("weighted_shuffle", true).apply()
                    val generatedQueue = generateShuffledQueueSequence(songs, limit = 50)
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
        try {
            val context = getApplication<Application>().applicationContext
            val baseMusicDir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
            val targetDir = if (!subFolder.isNullOrBlank()) {
                File(baseMusicDir, subFolder).apply { if (!exists()) mkdirs() }
            } else baseMusicDir
            
            val cleanedTitle = performTitleCleaning(title, artist)
            val safeName = cleanedTitle.replace(Regex("[^a-zA-Z0-9\\-_ ]"), "").trim().replace(" ", "_")
            val mp3File = File(targetDir, "${safeName}_${System.currentTimeMillis()}.mp3")
            
            // Write stream to file
            FileOutputStream(mp3File).use { outputStream ->
                val buffer = ByteArray(4096)
                var bytesRead: Int
                while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                    outputStream.write(buffer, 0, bytesRead)
                }
            }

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
            null
        }
    }

    private fun parseCsvRow(row: String): List<String> {
        val tokens = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < row.length) {
            val c = row[i]
            if (c == '"') {
                if (inQuotes && i + 1 < row.length && row[i + 1] == '"') {
                    sb.append('"')
                    i++
                } else {
                    inQuotes = !inQuotes
                }
            } else if (c == ',' && !inQuotes) {
                tokens.add(sb.toString().trim())
                sb.clear()
            } else {
                sb.append(c)
            }
            i++
        }
        tokens.add(sb.toString().trim())
        return tokens
    }

    fun parsePlaylistFile(uri: Uri, contentResolver: ContentResolver): List<String> {
        val queries = mutableListOf<String>()
        try {
            contentResolver.openInputStream(uri)?.use { inputStream ->
                val reader = BufferedReader(InputStreamReader(inputStream))
                var line: String? = reader.readLine()
                var isHeader = true
                var titleColIdx = -1
                var artistColIdx = -1

                while (line != null) {
                    val trimmed = line.trim()
                    if (trimmed.isNotBlank()) {
                        if (isHeader && (trimmed.contains("Track", ignoreCase = true) || trimmed.contains("Title", ignoreCase = true) || trimmed.contains("Artist", ignoreCase = true))) {
                            val cols = parseCsvRow(trimmed)
                            for (i in cols.indices) {
                                val colLower = cols[i].lowercase()
                                if (colLower == "track name" || colLower == "song name" || colLower == "title" || colLower == "track title" || colLower == "name" || (colLower.contains("track") && !colLower.contains("uri") && !colLower.contains("id") && !colLower.contains("url") && !colLower.contains("number") && !colLower.contains("link"))) {
                                    if (titleColIdx == -1) titleColIdx = i
                                }
                                if (colLower.contains("artist")) {
                                    if (artistColIdx == -1) artistColIdx = i
                                }
                            }
                            // If title column was not found specifically by name, check any column matching title/track
                            if (titleColIdx == -1) {
                                for (i in cols.indices) {
                                    val colLower = cols[i].lowercase()
                                    if (colLower.contains("title") || (colLower.contains("track") && !colLower.contains("uri"))) {
                                        titleColIdx = i
                                        break
                                    }
                                }
                            }
                            isHeader = false
                        } else {
                            isHeader = false
                            if (trimmed.contains(",")) {
                                val parts = parseCsvRow(trimmed)
                                if (titleColIdx != -1 && titleColIdx < parts.size) {
                                    val rawTitle = parts[titleColIdx]
                                    val rawArtist = if (artistColIdx != -1 && artistColIdx < parts.size) parts[artistColIdx].replace(";", ", ") else ""
                                    if (rawTitle.isNotBlank() && !rawTitle.startsWith("spotify:track:")) {
                                        val query = if (rawArtist.isNotBlank()) "$rawArtist - $rawTitle" else rawTitle
                                        queries.add(query)
                                    }
                                } else if (parts.size >= 2) {
                                    val part0 = parts[0]
                                    val part1 = parts[1]
                                    if (part0.isNotBlank() && part1.isNotBlank()) {
                                        if (!part0.startsWith("spotify:track:") && !part1.startsWith("spotify:track:")) {
                                            queries.add("$part0 - $part1")
                                        } else if (!part1.startsWith("spotify:track:")) {
                                            queries.add(part1)
                                        }
                                    } else if (part0.isNotBlank() && !part0.startsWith("spotify:track:")) {
                                        queries.add(part0)
                                    }
                                } else if (parts.isNotEmpty() && parts[0].isNotBlank() && !parts[0].startsWith("spotify:track:")) {
                                    queries.add(parts[0])
                                }
                            } else {
                                if (!trimmed.startsWith("spotify:track:")) {
                                    queries.add(trimmed)
                                }
                            }
                        }
                    }
                    line = reader.readLine()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return queries
    }

    fun importPlaylistFromFile(uri: Uri, playlistName: String, contentResolver: ContentResolver) {
        viewModelScope.launch {
            val queries = withContext(Dispatchers.IO) {
                parsePlaylistFile(uri, contentResolver)
            }
            if (queries.isEmpty()) return@launch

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
                        val liveFilterRegex = Regex("(?i)\\b(live|live\\s+performance|live\\s+at|live\\s+in|concert|tour)\\b")
                        val cleanQuery = query.replace(Regex("(?i)\\.(mp3|flac|wav|m4a)$"), "")
                            .replace(Regex("(?i)(official video|music video|m/v|mv|visualizer|live|official audio)"), "")
                            .trim()
                        val searchResults = withContext(Dispatchers.IO) {
                            try { service.search(cleanQuery, filter = "songs") } catch (e: Exception) { emptyList() }
                        }
                        val studioResults = searchResults.filter { it.is_studio_audio && !it.is_likely_music_video && !liveFilterRegex.containsMatchIn(it.title) }
                        val topResult = studioResults.firstOrNull() 
                            ?: searchResults.firstOrNull { !it.is_likely_music_video && !liveFilterRegex.containsMatchIn(it.title) } 
                            ?: searchResults.firstOrNull { it.is_studio_audio }
                            ?: searchResults.firstOrNull { !it.is_likely_music_video }
                            ?: searchResults.firstOrNull()

                        if (topResult != null) {
                            val videoId = topResult.id
                            val existingSong = allSongs.value.find { it.youtubeVideoId == videoId || (it.title == topResult.title && it.artist == topResult.uploader) }
                            val songIdToLink = if (existingSong != null) {
                                existingSong.id
                            } else {
                                val targetAlbum = topResult.album ?: playlistName
                                val response = withContext(Dispatchers.IO) {
                                    try {
                                        service.downloadTrack(
                                            DownloadRequestDto(
                                                video_id = videoId,
                                                title = topResult.title,
                                                artist = topResult.uploader,
                                                thumbnail_url = topResult.thumbnail,
                                                album = targetAlbum
                                            )
                                        )
                                    } catch (e: Exception) { null }
                                }
                                val responseBody = response?.body()
                                val replayGainDb = response?.headers()?.get("X-ReplayGain-Db")?.toFloatOrNull() ?: 0.0f
                                if (responseBody != null) {
                                    val localSong = saveTrackToLocalStorage(
                                        title = topResult.title,
                                        artist = topResult.uploader,
                                        thumbnailUrl = topResult.thumbnail,
                                        inputStream = responseBody.byteStream(),
                                        subFolder = safeFolder,
                                        youtubeVideoId = videoId,
                                        albumName = targetAlbum,
                                        replayGainDb = replayGainDb
                                    )
                                    if (localSong != null) {
                                        withContext(Dispatchers.IO) {
                                            musicDao.insertSong(localSong).toInt()
                                        }
                                    } else null
                                } else null
                            }

                            if (songIdToLink != null && songIdToLink > 0) {
                                withContext(Dispatchers.IO) {
                                    val songs = musicDao.getSongsForPlaylist(playlistId)
                                    val nextPosition = songs.size + 1
                                    musicDao.insertPlaylistSongCrossRef(
                                        PlaylistSongCrossRef(playlistId = playlistId, songId = songIdToLink, position = nextPosition)
                                    )
                                }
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
            scanLocalStorage()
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
            if (_isFetchingArtwork.value) return@launch
            val service = getOrInitApiService() ?: return@launch
            _isFetchingArtwork.value = true
            
            try {
                val songsToFetch = allSongs.value.filter { it.artworkPath.isNullOrBlank() && !failedArtworkSongIds.contains(it.id) }
                val updatedSongs = mutableListOf<SongEntity>()
                for (song in songsToFetch) {
                    try {
                        val cleanTitle = song.title.replace(Regex("(?i)\\.(mp3|flac|wav|m4a)$"), "")
                            .replace(Regex("^[0-9]+\\s*[-._]?\\s*"), "").trim()
                        val cleanArtist = if (song.artist != "Unknown Artist" && song.artist != "Downloaded Track") song.artist else ""
                        val query = "$cleanTitle $cleanArtist".trim()
                        if (query.length < 2) {
                            failedArtworkSongIds.add(song.id)
                            continue
                        }
                        
                        val results = service.search(query)
                        if (results.isNotEmpty()) {
                            val bestMatch = results.first()
                            if (bestMatch.thumbnail.isNotEmpty()) {
                                val updatedSong = song.copy(artworkPath = bestMatch.thumbnail)
                                updatedSongs.add(updatedSong)
                            } else {
                                failedArtworkSongIds.add(song.id)
                            }
                        } else {
                            failedArtworkSongIds.add(song.id)
                        }
                        kotlinx.coroutines.delay(800)
                    } catch (e: Exception) {
                        e.printStackTrace()
                        failedArtworkSongIds.add(song.id)
                    }
                }
                if (updatedSongs.isNotEmpty()) {
                    musicDao.updateSongs(updatedSongs)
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
            val songs = musicDao.getSongsForPlaylist(playlistId)
            if (songs.any { it.id == songId }) {
                return@launch // Already in playlist
            }
            val nextPosition = songs.size + 1
            musicDao.insertPlaylistSongCrossRef(
                PlaylistSongCrossRef(playlistId = playlistId, songId = songId, position = nextPosition)
            )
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
                musicDao.insertPlaylistSongCrossRef(
                    PlaylistSongCrossRef(playlistId = favPlaylist.id, songId = songId, position = existing.size + 1)
                )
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

    fun deleteSongFromDevice(song: SongEntity) {
        removeSongFromQueue(song.id)
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.deleteSong(song)
            val file = File(song.filePath)
            var deleted = false
            if (file.exists()) {
                try {
                    deleted = file.delete()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            if (!deleted) {
                try {
                    val resolver = getApplication<Application>().contentResolver
                    val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    resolver.delete(
                        uri,
                        "${MediaStore.Audio.Media.DATA} = ?",
                        arrayOf(song.filePath)
                    )
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    private fun removeSongFromQueue(songId: Int) {
        val currentQueue = _currentQueue.value
        val indexToRemove = currentQueue.indexOfFirst { it.id == songId }
        if (indexToRemove != -1) {
            val removedSong = currentQueue[indexToRemove]
            val updatedQueue = currentQueue.toMutableList()
            updatedQueue.removeAt(indexToRemove)
            _currentQueue.value = updatedQueue
            _manualQueueSongInstanceIds.update { it - removedSong.instanceId }
            
            // Adjust index if needed
            if (indexToRemove < currentQueueIndex) {
                currentQueueIndex--
            } else if (indexToRemove == currentQueueIndex) {
                // The playing song was deleted! 
                // Tell the stats tracker it's gone to prevent crashes later
                statsTracker.onTrackEnded(completed = false)

                if (currentQueueIndex >= updatedQueue.size) {
                    currentQueueIndex = if (updatedQueue.isEmpty()) -1 else 0
                }
                if (updatedQueue.isNotEmpty() && currentQueueIndex >= 0) {
                    playCurrentQueueIndex(_activePlaylistId.value)
                } else {
                    _playerManager.value?.pause()
                    PlaybackStateManager.saveCurrentSong(-1, "", "", null, 0, "")
                }
            }
            
            // Sync with music engine to ensure it doesn't try to crossfade into the deleted song
            _playerManager.value?.setNextSong(getNextSongForQueuePublic())
            PlaybackStateManager.saveQueue(updatedQueue.map { it.id }, currentQueueIndex)
            updateWidgets()
        }
    }

    fun restoreIgnoredFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.clearAllIgnoredFiles()
        }
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        val queue = _currentQueue.value.toMutableList()
        if (fromIndex < 0 || fromIndex >= queue.size || toIndex < 0 || toIndex >= queue.size) return
        val item = queue.removeAt(fromIndex)
        queue.add(toIndex, item)
        
        _currentQueue.value = queue
        
        if (currentQueueIndex == fromIndex) {
            currentQueueIndex = toIndex
        } else if (fromIndex < currentQueueIndex && toIndex >= currentQueueIndex) {
            currentQueueIndex--
        } else if (fromIndex > currentQueueIndex && toIndex <= currentQueueIndex) {
            currentQueueIndex++
        }
        
        // Ensure playback engine is synced if next track changed
        _playerManager.value?.setNextSong(getNextSongForQueuePublic())
    }

    fun removeFromQueueAt(index: Int) {
        val queue = _currentQueue.value
        if (index < 0 || index >= queue.size) return
        val removedSong = queue[index]
        val updatedQueue = queue.toMutableList()
        updatedQueue.removeAt(index)
        _currentQueue.value = updatedQueue
        _manualQueueSongInstanceIds.update { it - removedSong.instanceId }

        if (index < currentQueueIndex) {
            currentQueueIndex--
        } else if (index == currentQueueIndex) {
            statsTracker.onTrackEnded(completed = false)
            if (currentQueueIndex >= updatedQueue.size) {
                currentQueueIndex = if (updatedQueue.isEmpty()) -1 else 0
            }
            if (updatedQueue.isNotEmpty() && currentQueueIndex >= 0) {
                playCurrentQueueIndex(_activePlaylistId.value)
            } else {
                _playerManager.value?.pause()
                PlaybackStateManager.saveCurrentSong(-1, "", "", null, 0, "")
            }
        }
        _playerManager.value?.setNextSong(getNextSongForQueuePublic())
        PlaybackStateManager.saveQueue(updatedQueue.map { it.id }, currentQueueIndex)
        updateWidgets()
    }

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
        statsTracker.onTrackEnded(completed = false)
        playCurrentQueueIndex(_activePlaylistId.value)
    }

    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions: StateFlow<List<String>> = _suggestions

    fun fetchSearchSuggestions(query: String) {
        if (query.isBlank()) {
            _suggestions.value = emptyList()
            return
        }
        viewModelScope.launch {
            try {
                val client = httpClient
                val request = okhttp3.Request.Builder()
                    .url("https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&q=${java.net.URLEncoder.encode(query, "UTF-8")}")
                    .build()
                val response = withContext(Dispatchers.IO) {
                    client.newCall(request).execute()
                }
                val body = response.body?.string()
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
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun clearSuggestions() {
        _suggestions.value = emptyList()
    }


    fun resetPlaylistWeights(playlistId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.resetPlaylistSongWeights(playlistId)
        }
    }

    fun resetPlaylistSkips(playlistId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.deletePlaybackEventsForPlaylist(playlistId)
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
            musicDao.deletePlaybackEventsForPlaylist(playlistId)
            musicDao.deleteKeeperEventsForPlaylist(playlistId)
        }
    }

    fun renamePlaylist(playlistId: Int, newName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            musicDao.renamePlaylist(playlistId, newName)
        }
    }

    fun moveSongInPlaylist(playlistId: Int, songId: Int, moveUp: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val songs = musicDao.getSongsForPlaylist(playlistId)
            val index = songs.indexOfFirst { it.id == songId }
            if (index == -1) return@launch
            
            val newIndex = if (moveUp) index - 1 else index + 1
            if (newIndex < 0 || newIndex >= songs.size) return@launch
            
            val song1 = songs[index]
            val song2 = songs[newIndex]
            
            musicDao.insertPlaylistSongCrossRef(PlaylistSongCrossRef(playlistId, song1.id, newIndex + 1))
            musicDao.insertPlaylistSongCrossRef(PlaylistSongCrossRef(playlistId, song2.id, index + 1))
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
                    val matchedKeyword = mvKeywords.firstOrNull { titleLower.contains(it) }
                    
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

            val cleanTitle = song.title.replace(Regex("(?i)\\.(mp3|flac|wav|m4a)$"), "")
                .replace(Regex("(?i)(official video|music video|m/v|mv|visualizer)"), "")
                .trim()
            val cleanArtist = if (song.artist != "Unknown Artist" && song.artist != "Downloaded Track") song.artist else ""
            val query = "$cleanArtist $cleanTitle".trim()

            val liveFilterRegex = Regex("(?i)\\b(live|live\\s+performance|live\\s+at|live\\s+in|concert|tour)\\b")
            try {
                val results = service.search(query, filter = "songs")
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
        viewModelScope.launch(Dispatchers.IO) {
            _isReplacingAudio.value = _isReplacingAudio.value + (oldSong.id to true)
            try {
                val service = getOrInitApiService() ?: return@launch

                val response = service.downloadTrack(
                    DownloadRequestDto(
                        video_id = replacement.id,
                        title = replacement.title,
                        artist = replacement.uploader,
                        album = replacement.album ?: oldSong.album,
                        thumbnail_url = replacement.thumbnail
                    )
                )
                val responseBody = response.body() ?: return@launch
                val replayGainDb = response.headers()["X-ReplayGain-Db"]?.toFloatOrNull() ?: 0.0f

                val targetFile = File(oldSong.filePath)
                val tempFile = File(targetFile.parentFile, "${targetFile.nameWithoutExtension}_replacement.mp3")

                responseBody.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        input.copyTo(output)
                    }
                }

                if (tempFile.exists() && tempFile.length() > 0) {
                    if (targetFile.exists()) {
                        targetFile.delete()
                    }
                    tempFile.renameTo(targetFile)

                    val updatedSong = oldSong.copy(
                        title = replacement.title,
                        artist = replacement.uploader,
                        album = replacement.album ?: oldSong.album,
                        durationMs = replacement.duration * 1000L,
                        youtubeVideoId = replacement.id,
                        artworkPath = replacement.thumbnail.ifBlank { oldSong.artworkPath },
                        replayGainDb = replayGainDb
                    )

                    musicDao.updateSong(updatedSong)

                    // Re-scan playlist to update status
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                _isReplacingAudio.value = _isReplacingAudio.value - oldSong.id
            }
        }
    }

    fun replaceAllMusicVideoAudios() {
        viewModelScope.launch(Dispatchers.IO) {
            val flaggedItems = _musicVideoScanResults.value.filter { it.isLikelyMusicVideo }
            if (flaggedItems.isEmpty()) return@launch

            _replaceAllProgress.value = Pair(0, flaggedItems.size)
            try {
                for ((index, item) in flaggedItems.withIndex()) {
                    _replaceAllProgress.value = Pair(index + 1, flaggedItems.size)
                    val service = getOrInitApiService() ?: continue

                    val cleanTitle = item.song.title.replace(Regex("(?i)\\.(mp3|flac|wav|m4a)$"), "")
                        .replace(Regex("(?i)(official video|music video|m/v|mv|visualizer)"), "")
                        .trim()
                    val cleanArtist = if (item.song.artist != "Unknown Artist" && item.song.artist != "Downloaded Track") item.song.artist else ""
                    val query = "$cleanArtist $cleanTitle".trim()

                    val liveFilterRegex = Regex("(?i)\\b(live|live\\s+performance|live\\s+at|live\\s+in|concert|tour)\\b")
                    try {
                        val results = service.search(query, filter = "songs")
                        val bestMatch = results.firstOrNull { it.is_studio_audio && !it.is_likely_music_video && !liveFilterRegex.containsMatchIn(it.title) }
                            ?: results.firstOrNull { !it.is_likely_music_video && !liveFilterRegex.containsMatchIn(it.title) }
                            ?: results.firstOrNull { it.is_studio_audio }
                            ?: results.firstOrNull { !it.is_likely_music_video }
                            ?: results.firstOrNull()

                        if (bestMatch != null) {
                            replaceSongAudio(item.song, bestMatch)
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            } finally {
                _replaceAllProgress.value = null
            }
        }
    }

    fun performTitleCleaning(title: String, artist: String): String {
        var cleaned = title.replace(Regex("(?i)\\.(mp3|flac|wav|m4a)$"), "")

        val artistPrefixRegex = if (artist.isNotBlank() && artist != "Unknown Artist" && artist != "Downloaded Track") {
            Regex("(?i)^" + Regex.escape(artist) + "\\s*[-:_~|]\\s*")
        } else null

        if (artistPrefixRegex != null) {
            cleaned = cleaned.replace(artistPrefixRegex, "")
        }

        // Remove any bracket contents (parentheses, square brackets, curly braces) containing video/live/lyric/audio/performance/studio keywords
        val bracketKeywords = "(official\\s*video|music\\s*video|official\\s*audio|lyric\\s*video|official\\s*lyric\\s*video|official|lyrics|lyric|audio|video|unreleased|hd|4k|m/v|mv|visualizer|short\\s*film|live\\s*from\\s*the\\s*studio|live\\s*from|live\\s*session|live\\s*at|live\\s*in|live\\s*performance|live|studio\\s*session|performance)"
        cleaned = cleaned.replace(Regex("(?i)\\([^)]*" + bracketKeywords + "[^)]*\\)"), "")
        cleaned = cleaned.replace(Regex("(?i)\\[[^\\]]*" + bracketKeywords + "[^\\]]*\\]"), "")
        cleaned = cleaned.replace(Regex("(?i)\\{[^}]*" + bracketKeywords + "[^}]*\\}"), "")
        cleaned = cleaned.replace(Regex("(?i)\\b" + bracketKeywords + "\\b"), "")

        // Strip leftover empty brackets (), [], {}
        cleaned = cleaned.replace(Regex("\\(\\s*\\)"), "")
        cleaned = cleaned.replace(Regex("\\[\\s*\\]"), "")
        cleaned = cleaned.replace(Regex("\\{\\s*\\}"), "")
        cleaned = cleaned.replace(Regex("^[0-9]+\\s*[-._]?\\s*"), "") // strip track numbers like 01 - 

        // Strip remaining "Artist - Title" pattern if present
        if (cleaned.contains(" - ")) {
            val parts = cleaned.split(" - ", limit = 2)
            if (parts.size == 2 && parts[0].length < 30) {
                cleaned = parts[1]
            }
        }

        return cleaned.replace(Regex("\\s+"), " ").trim()
    }

    fun cleanSongTitle(song: SongEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            val cleaned = performTitleCleaning(song.title, song.artist)

            if (cleaned != song.title && cleaned.isNotBlank()) {
                val updatedSong = song.copy(title = cleaned)
                musicDao.updateSong(updatedSong)
                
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
                musicDao.updateSongs(updatedList)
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

        lyricsJob = viewModelScope.launch {
            _isLyricsLoading.value = true
            _currentLyrics.value = null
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
            } catch (e: Exception) {
                _currentLyrics.value = LyricsResponseDto(is_synced = false, lines = emptyList(), source = "none")
            } finally {
                _isLyricsLoading.value = false
            }
        }
    }

    // --- Dynamic Radio & Autoplay Engine ---
    fun startSongRadio(song: SongEntity) {
        viewModelScope.launch {
            _isRadioLoading.value = true
            try {
                val service = getOrInitApiService() ?: run {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(getApplication(), "Server connection unavailable", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                val videoId = song.youtubeVideoId ?: run {
                    val searchResults = withContext(Dispatchers.IO) {
                        service.search("${song.title} ${song.artist}", filter = "songs")
                    }
                    searchResults.firstOrNull()?.id
                }

                if (videoId.isNullOrBlank()) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(getApplication(), "Could not find matching radio station", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                val radioTracks = withContext(Dispatchers.IO) {
                    service.getSongRadio(videoId)
                }

                if (radioTracks.isNotEmpty()) {
                    val radioEntities = radioTracks.map { dto ->
                        SongEntity(
                            id = -1, // Ephemeral streaming track
                            title = dto.title,
                            artist = dto.uploader,
                            album = dto.album ?: "Radio",
                            filePath = "http://${_serverIp.value}:8000/stream-audio/${dto.id}",
                            artworkPath = dto.thumbnail,
                            durationMs = dto.duration * 1000L,
                            source = "YOUTUBE",
                            youtubeVideoId = dto.id
                        )
                    }

                    val currentSongItem = currentPlayingSong.value ?: song
                    val newQueue = mutableListOf<SongEntity>()
                    newQueue.add(currentSongItem)
                    newQueue.addAll(radioEntities)

                    _currentQueue.value = newQueue
                    currentQueueIndex = 0
                    _activePlaylistId.value = null
                    _activePlaylistName.value = "Radio: ${song.title}"

                    _playerManager.value?.let { pm ->
                        if (pm.currentPlayingSong.value?.id != currentSongItem.id) {
                            pm.play(currentSongItem, radioEntities.firstOrNull())
                        } else {
                            pm.setNextSong(radioEntities.firstOrNull())
                        }
                    }

                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(getApplication(), "Started radio station with ${radioEntities.size} tracks", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(getApplication(), "Radio generation error: ${e.localizedMessage}", android.widget.Toast.LENGTH_SHORT).show()
                }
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
                var importedCount = 0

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

                        val studioResults = searchResults.filter { it.is_studio_audio && !it.is_likely_music_video && !liveFilterRegex.containsMatchIn(it.title) }
                        val topResult = studioResults.firstOrNull()
                            ?: searchResults.firstOrNull { !it.is_likely_music_video && !liveFilterRegex.containsMatchIn(it.title) }
                            ?: searchResults.firstOrNull { it.is_studio_audio }
                            ?: searchResults.firstOrNull()

                        if (topResult != null) {
                            val videoId = topResult.id
                            val existingSong = allSongs.value.find { it.youtubeVideoId == videoId || (it.title.equals(topResult.title, ignoreCase = true) && it.artist.equals(topResult.uploader, ignoreCase = true)) }

                            val songIdToLink = if (existingSong != null) {
                                existingSong.id
                            } else {
                                val targetAlbum = topResult.album ?: track.album ?: targetPlaylistName
                                val response = withContext(Dispatchers.IO) {
                                    try {
                                        service.downloadTrack(
                                            DownloadRequestDto(
                                                video_id = videoId,
                                                title = topResult.title,
                                                artist = topResult.uploader,
                                                thumbnail_url = topResult.thumbnail.ifBlank { track.thumbnail ?: "" },
                                                album = targetAlbum
                                            )
                                        )
                                    } catch (e: Exception) { null }
                                }
                                val responseBody = response?.body()
                                val replayGainDb = response?.headers()?.get("X-ReplayGain-Db")?.toFloatOrNull() ?: 0.0f

                                if (responseBody != null) {
                                    val localSong = saveTrackToLocalStorage(
                                        title = topResult.title,
                                        artist = topResult.uploader,
                                        thumbnailUrl = topResult.thumbnail.ifBlank { track.thumbnail ?: "" },
                                        inputStream = responseBody.byteStream(),
                                        subFolder = safeFolderName,
                                        youtubeVideoId = videoId,
                                        albumName = targetAlbum,
                                        replayGainDb = replayGainDb
                                    )
                                    if (localSong != null) {
                                        withContext(Dispatchers.IO) {
                                            musicDao.insertSong(localSong).toInt()
                                        }
                                    } else null
                                } else null
                            }

                            if (songIdToLink != null && songIdToLink > 0) {
                                importedCount++
                                withContext(Dispatchers.IO) {
                                    musicDao.insertPlaylistSongCrossRef(
                                        PlaylistSongCrossRef(
                                            playlistId = playlistId,
                                            songId = songIdToLink,
                                            position = importedCount
                                        )
                                    )
                                }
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
}
