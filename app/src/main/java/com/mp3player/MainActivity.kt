package com.mp3player

import android.content.ComponentName
import com.mp3player.ui.theme.*
import com.mp3player.ui.components.*
import com.mp3player.ui.player.*
import com.mp3player.ui.screens.*
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import android.provider.OpenableColumns
import com.mp3player.playback.AudioService
import com.mp3player.ui.viewmodel.MusicViewModel
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.ui.layout.ContentScale
import androidx.compose.material.icons.automirrored.filled.ArrowBack

class MainActivity : ComponentActivity() {

    private val viewModel: MusicViewModel by viewModels()
    private var audioService: AudioService? = null
    private var isBound = false

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissionsMap ->
        val audioGranted = permissionsMap[Manifest.permission.READ_MEDIA_AUDIO] == true ||
                permissionsMap[Manifest.permission.READ_EXTERNAL_STORAGE] == true
        if (audioGranted) {
            viewModel.scanLocalStorage()
        }
    }

    fun checkAndRequestScanPermission() {
        val permissions = mutableListOf<String>()
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.READ_MEDIA_AUDIO)
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        val missingPermissions = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missingPermissions.isEmpty()) {
            viewModel.scanLocalStorage()
        } else {
            requestPermissionLauncher.launch(missingPermissions.toTypedArray())
        }
    }


    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as AudioService.AudioBinder
            val boundService = binder.getService()
            audioService = boundService
            isBound = true
            
            // Connect player manager and viewmodel callbacks
            val manager = boundService.getPlayerManager()
            viewModel.setPlayerManager(manager)

            boundService.onTrackEndedListener = {
                viewModel.onTrackEndedEvent()
            }
            boundService.onSkipNextListener = {
                viewModel.playNext()
            }
            boundService.onCrossfadeCompletedListener = { song ->
                viewModel.onCrossfadeCompletedEvent(song)
            }
            boundService.onPrepareNextSongListener = {
                viewModel.getNextSongForQueuePublic()
            }
            boundService.onSkipPreviousListener = {
                viewModel.playPreviousSong()
            }
            boundService.onToggleShuffleListener = {
                viewModel.toggleShuffle()
                boundService.refreshNotification()
            }
            boundService.onToggleRepeatListener = {
                viewModel.toggleRepeatMode()
                boundService.refreshNotification()
            }
            boundService.onRecentlyPlayedListener = {
                viewModel.recentlyPlayedSongs.value
            }
            boundService.onActivePlaylistSongsListener = {
                viewModel.activePlaylistSongs.value.ifEmpty { viewModel.allSongs.value }
            }
            boundService.onUpcomingOrTopSongsListener = {
                viewModel.upcomingOrTopSongs.value
            }
            boundService.onPlaySpecificSongListener = { songId ->
                viewModel.playSongById(songId)
            }
            boundService.onPlayFirstPlaylistListener = {
                viewModel.playFirstPlaylistOrDefault()
            }
            boundService.onActivePlaylistIdListener = {
                viewModel.activePlaylistId.value ?: viewModel.allPlaylists.value.firstOrNull()?.id ?: -1
            }
            boundService.onPlaylistStatsListener = {
                viewModel.activePlaylistStats.value.ifEmpty { viewModel.songStats.value }
            }
        }



        override fun onServiceDisconnected(name: ComponentName?) {
            audioService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // Bind Playback Service
        val serviceIntent = Intent(this, AudioService::class.java)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)

        handleIntent(intent)

        lifecycleScope.launch {
            viewModel.useWeightedShuffle.collect {
                audioService?.refreshNotification()
            }
        }
        lifecycleScope.launch {
            viewModel.repeatMode.collect {
                audioService?.refreshNotification()
            }
        }

        setContent {
            AppTheme {
                MainScreen(viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == ACTION_OPEN_PLAYLIST || intent?.hasExtra(EXTRA_PLAYLIST_ID) == true) {
            val playlistId = intent.getIntExtra(EXTRA_PLAYLIST_ID, -1)
            if (playlistId != -1) {
                viewModel.selectPlaylist(playlistId)
            } else {
                viewModel.selectPlaylist(null)
            }
        }
    }

    companion object {
        const val ACTION_OPEN_PLAYLIST = "com.mp3player.ACTION_OPEN_PLAYLIST"
        const val EXTRA_PLAYLIST_ID = "EXTRA_PLAYLIST_ID"
    }

    override fun onDestroy() {
        if (isBound) {
            audioService?.let { service ->
                service.onTrackEndedListener = null
                service.onSkipNextListener = null
                service.onCrossfadeCompletedListener = null
                service.onPrepareNextSongListener = null
                service.onSkipPreviousListener = null
                service.onToggleShuffleListener = null
                service.onToggleRepeatListener = null
                service.onRecentlyPlayedListener = null
                service.onActivePlaylistSongsListener = null
                service.onUpcomingOrTopSongsListener = null
                service.onPlaySpecificSongListener = null
                service.onPlayFirstPlaylistListener = null
            }
            unbindService(serviceConnection)
            isBound = false
            audioService = null
        }
        super.onDestroy()
    }
}

@Composable
fun SplashScreen() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0D0D12)),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(id = R.drawable.splash_art),
            contentDescription = "Splash Art",
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop
        )

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Image(
                painter = painterResource(id = R.drawable.app_icon),
                contentDescription = "App Logo",
                modifier = Modifier
                    .size(110.dp)
                    .clip(CircleShape)
            )
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = "Music",
                color = Color.White,
                fontSize = 36.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Your Ultimate Audio Player",
                color = Color.Gray,
                fontSize = 14.sp
            )
            Spacer(modifier = Modifier.height(32.dp))
            CircularProgressIndicator(
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 3.dp,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@Composable
fun MainScreen(viewModel: MusicViewModel) {
    val allSongs by viewModel.allSongs.collectAsState()
    val allPlaylists by viewModel.allPlaylists.collectAsState()
    var isLoaded by remember { mutableStateOf(false) }

    LaunchedEffect(allSongs, allPlaylists) {
        if (!isLoaded) {
            isLoaded = true
        }
    }

    if (!isLoaded) {
        SplashScreen()
        return
    }

    var selectedTab by remember { mutableIntStateOf(0) }
    val activePlaylistId by viewModel.selectedPlaylistId.collectAsState()
    val activePlaylist = remember(activePlaylistId, allPlaylists) {
        allPlaylists.firstOrNull { it.id == activePlaylistId }
    }
    
    val playerManager by viewModel.playerManager.collectAsState()
    val currentSong = playerManager?.currentPlayingSong?.collectAsState(null)?.value

    var showLibraryScreen by remember { mutableStateOf(false) }

    BackHandler(enabled = activePlaylist != null) {
        viewModel.selectPlaylist(null)
    }

    BackHandler(enabled = activePlaylist == null && showLibraryScreen) {
        showLibraryScreen = false
    }

    BackHandler(enabled = activePlaylist == null && !showLibraryScreen && selectedTab != 0) {
        selectedTab = 0
    }

    Scaffold(
        bottomBar = {
            Column {
                // Mini Player
                currentSong?.let { song ->
                    MiniPlayer(song = song, viewModel = viewModel)
                }
                
                // Navigation
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 8.dp
                ) {
                    NavigationBarItem(
                        icon = { Icon(Icons.Default.Home, contentDescription = "Home") },
                        label = { Text("Home") },
                        selected = selectedTab == 0 && activePlaylist == null && !showLibraryScreen,
                        onClick = { 
                            selectedTab = 0 
                            showLibraryScreen = false
                            viewModel.selectPlaylist(null)
                        }
                    )
                    NavigationBarItem(
                        icon = { Icon(Icons.Default.Search, contentDescription = "Search") },
                        label = { Text("Search") },
                        selected = selectedTab == 1 && activePlaylist == null && !showLibraryScreen,
                        onClick = { 
                            selectedTab = 1 
                            showLibraryScreen = false
                            viewModel.selectPlaylist(null)
                        }
                    )
                    NavigationBarItem(
                        icon = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Playlists") },
                        label = { Text("Playlists") },
                        selected = (selectedTab == 2 || activePlaylist != null) && !showLibraryScreen,
                        onClick = { 
                            selectedTab = 2 
                            showLibraryScreen = false
                        }
                    )
                    NavigationBarItem(
                        icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                        label = { Text("Settings") },
                        selected = (selectedTab == 3 || showLibraryScreen) && activePlaylist == null,
                        onClick = { 
                            selectedTab = 3 
                            showLibraryScreen = false
                            viewModel.selectPlaylist(null)
                        }
                    )
                }
            }
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(paddingValues)
        ) {
            if (activePlaylist != null) {
                PlaylistDetailView(
                    playlist = activePlaylist,
                    viewModel = viewModel,
                    onBack = { viewModel.selectPlaylist(null) }
                )
            } else if (showLibraryScreen) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { showLibraryScreen = false }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                        }
                        Text("Music Library", style = MaterialTheme.typography.titleMedium, color = Color.White, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        LibraryScreen(viewModel)
                    }
                }
            } else {
                when (selectedTab) {
                    0 -> HomeScreen(
                        viewModel = viewModel, 
                        onOpenLibrary = { showLibraryScreen = true },
                        onOpenPlaylists = { selectedTab = 2 },
                        onOpenSettings = { selectedTab = 3 }
                    )
                    1 -> SearchScreen(viewModel)
                    2 -> PlaylistsScreen(viewModel)
                    3 -> SettingsScreen(viewModel, onOpenLibrary = { showLibraryScreen = true })
                }
            }
        }
    }


    if (viewModel.showRestorePrompt) {
        val context = LocalContext.current
        AlertDialog(
            onDismissRequest = { viewModel.dismissRestorePrompt() },
            title = { Text("Restore Deleted Songs?") },
            text = { Text("You have ${viewModel.pendingIgnoredCount} previously deleted or ignored songs. Would you like to re-add them to your library during this scan?") },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmScanStorage(context, restoreIgnored = true) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) { Text("Re-add & Scan", color = Color.Black) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.confirmScanStorage(context, restoreIgnored = false) }) {
                    Text("Keep Hidden & Scan")
                }
            }
        )
    }
}

fun getFileNameFromUri(context: Context, uri: android.net.Uri): String? {
    var result: String? = null
    if (uri.scheme == "content") {
        val cursor = context.contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val nameIdx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0) result = it.getString(nameIdx)
            }
        }
    }
    if (result == null) {
        result = uri.path
        val cut = result?.lastIndexOf('/') ?: -1
        if (cut != -1) {
            result = result?.substring(cut + 1)
        }
    }
    return result
}

fun formatTime(ms: Long): String {
    if (ms < 0) return "00:00"
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%02d:%02d".format(minutes, seconds)
}

