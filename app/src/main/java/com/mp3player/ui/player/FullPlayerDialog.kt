package com.mp3player.ui.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.delay
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import android.provider.OpenableColumns
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mp3player.data.entity.SongEntity
import com.mp3player.playback.AudioService
import com.mp3player.ui.viewmodel.MusicViewModel
import java.util.Locale
import kotlin.math.roundToInt
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import java.io.File
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.RemoveCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import com.mp3player.data.network.SearchTrackDto
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.shadow
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.aspectRatio
import kotlinx.coroutines.isActive
import android.media.audiofx.AudioEffect
import android.widget.Toast
import com.mp3player.ui.viewmodel.MusicViewModel.StatsSortColumn
import com.mp3player.data.dao.SongStats
import com.mp3player.data.dao.KeeperLeaderboardEntry
import androidx.compose.foundation.horizontalScroll

import com.mp3player.R
import com.mp3player.data.entity.*
import com.mp3player.ui.viewmodel.*
import com.mp3player.ui.theme.*
import com.mp3player.ui.components.*
import com.mp3player.ui.player.*
import com.mp3player.ui.screens.*
import com.mp3player.formatTime


@Composable
fun FullPlayerDialog(song: SongEntity, viewModel: MusicViewModel, onDismiss: () -> Unit) {
    val playerManager = viewModel.playerManager.collectAsState().value ?: return
    val currentPlayingSong by viewModel.currentPlayingSong.collectAsState()
    val activeSong = currentPlayingSong ?: song

    val isPlaying by playerManager.isPlaying.collectAsState()
    val progress by playerManager.playbackProgress.collectAsState()
    val playerDuration = playerManager.getDuration()
    val duration = if (playerDuration > 0) playerDuration else (activeSong.durationMs.takeIf { it > 0 } ?: 0L)
    
    val isLooping by viewModel.isLooping.collectAsState()
    val repeatMode by viewModel.repeatMode.collectAsState()
    val favoriteSongs by viewModel.favoriteSongs.collectAsState()
    val isFavorite = favoriteSongs.contains(activeSong.id)
    val useWeightedShuffle by viewModel.useWeightedShuffle.collectAsState()
    val cooldownFormula by viewModel.cooldownFormula.collectAsState()
    val hasCustomPartsActive by viewModel.hasCustomPartsActive.collectAsState()
    val currentActiveSections by viewModel.currentActiveSections.collectAsState()
    val currentEnabledIndices by viewModel.currentEnabledSectionIndices.collectAsState()
    
    // Dialogs keep the song they were opened for, so a track change underneath can't redirect the action
    var tuningSong by remember { mutableStateOf<SongEntity?>(null) }
    var showQueueDialog by remember { mutableStateOf(false) }
    var songPartsSong by remember { mutableStateOf<SongEntity?>(null) }

    val currentLyrics by viewModel.currentLyrics.collectAsState()
    val isLyricsLoading by viewModel.isLyricsLoading.collectAsState()
    val isRadioLoading by viewModel.isRadioLoading.collectAsState()
    var showLyrics by remember { mutableStateOf(false) }

    var optionsMenuExpanded by remember { mutableStateOf(false) }
    var optionsMenuSong by remember { mutableStateOf<SongEntity?>(null) }
    var playlistPickerSong by remember { mutableStateOf<SongEntity?>(null) }
    var appDeleteSong by remember { mutableStateOf<SongEntity?>(null) }
    var deviceDeleteSong by remember { mutableStateOf<SongEntity?>(null) }

    val activePlaylistId by viewModel.activePlaylistId.collectAsState()
    val playlists by viewModel.allPlaylists.collectAsState()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            val systemBars = WindowInsets.systemBars.asPaddingValues()
            val contentMinHeight = (maxHeight - systemBars.calculateTopPadding() - systemBars.calculateBottomPadding())
                .coerceAtLeast(0.dp)

            // Blurred background layer
            if (activeSong.artworkPath != null) {
                AsyncImage(
                    model = activeSong.artworkPath,
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxSize()
                        .blur(100.dp, edgeTreatment = BlurredEdgeTreatment.Unbounded)
                        .graphicsLayer(alpha = 0.5f),
                    contentScale = ContentScale.Crop
                )
            }
            // Gradient Overlay
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.2f),
                                Color.Black.copy(alpha = 0.8f),
                                Color.Black.copy(alpha = 1.0f)
                            )
                        )
                    )
            )

            // Content: fills the screen when it fits, scrolls when it doesn't (small or landscape screens)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = contentMinHeight)
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Top Bar: Dismiss button and Options menu
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Minimize", tint = Color.White, modifier = Modifier.size(32.dp))
                    }
                    
                    Text(
                        text = "NOW PLAYING",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.6f),
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        letterSpacing = 2.sp
                    )

                    Box {
                        IconButton(onClick = { optionsMenuSong = activeSong; optionsMenuExpanded = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Options", tint = Color.White, modifier = Modifier.size(24.dp))
                        }
                        DropdownMenu(
                            expanded = optionsMenuExpanded,
                            onDismissRequest = { optionsMenuExpanded = false }
                        ) {
                            val menuSong = optionsMenuSong ?: activeSong
                            if (activePlaylistId != null && menuSong.id > 0) {
                                DropdownMenuItem(
                                    text = { Text("Remove from this Playlist") },
                                    onClick = {
                                        optionsMenuExpanded = false
                                        viewModel.removeSongFromPlaylist(activePlaylistId!!, menuSong.id)
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Add to Playlist...") },
                                onClick = {
                                    optionsMenuExpanded = false
                                    playlistPickerSong = menuSong
                                }
                            )
                            if (menuSong.id > 0) {
                                DropdownMenuItem(
                                    text = { Text("✂️ Customize Song Parts") },
                                    onClick = {
                                        optionsMenuExpanded = false
                                        songPartsSong = menuSong
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(if (isRadioLoading) "⏳ Loading Radio..." else "📻 Start Song Radio") },
                                enabled = !isRadioLoading,
                                onClick = {
                                    optionsMenuExpanded = false
                                    viewModel.startSongRadio(menuSong)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(if (showLyrics) "🖼️ Show Album Art" else "🎤 Show Synchronized Lyrics") },
                                onClick = {
                                    optionsMenuExpanded = false
                                    showLyrics = !showLyrics
                                }
                            )
                            if (menuSong.id > 0) {
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text("Delete from App (Keep File)", color = MaterialTheme.colorScheme.error) },
                                    onClick = {
                                        optionsMenuExpanded = false
                                        appDeleteSong = menuSong
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Delete from Device", color = Color(0xFFB71C1C)) },
                                    onClick = {
                                        optionsMenuExpanded = false
                                        deviceDeleteSong = menuSong
                                    }
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                // Album Art or Synchronized Lyrics View
                if (showLyrics) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .sizeIn(maxWidth = 360.dp, maxHeight = 360.dp)
                            .aspectRatio(1f)
                            .shadow(elevation = 24.dp, shape = RoundedCornerShape(12.dp))
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.Black.copy(alpha = 0.55f))
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isLyricsLoading) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(36.dp))
                                Spacer(modifier = Modifier.height(12.dp))
                                Text("Loading lyrics...", color = Color.White.copy(alpha = 0.7f), fontSize = 14.sp)
                            }
                        } else if (currentLyrics == null || currentLyrics?.lines.isNullOrEmpty()) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                                modifier = Modifier.padding(16.dp)
                            ) {
                                Icon(
                                    Icons.Default.MusicNote,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = 0.3f),
                                    modifier = Modifier.size(40.dp)
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    "No synchronized lyrics available",
                                    color = Color.White.copy(alpha = 0.8f),
                                    fontSize = 15.sp,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    "Synced lines from LRCLIB or YouTube Music will appear here.",
                                    color = Color.White.copy(alpha = 0.5f),
                                    fontSize = 12.sp,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                OutlinedButton(
                                    onClick = { viewModel.loadLyricsForSong(activeSong) },
                                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.3f)),
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                                ) {
                                    Text("Retry", color = Color.White, fontSize = 12.sp)
                                }
                            }
                        } else {
                            val lines = currentLyrics!!.lines
                            val lyricsListState = rememberLazyListState()

                            val activeIndex = remember(progress, lines) {
                                val idx = lines.indexOfLast { it.time_ms <= progress }
                                if (idx >= 0) idx else 0
                            }

                            LaunchedEffect(activeIndex) {
                                if (activeIndex >= 0 && activeIndex < lines.size) {
                                    lyricsListState.animateScrollToItem(
                                        index = (activeIndex - 1).coerceAtLeast(0)
                                    )
                                }
                            }

                            Column(modifier = Modifier.fillMaxSize()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (currentLyrics!!.is_synced) "SYNCED LYRICS" else "LYRICS",
                                        color = MaterialTheme.colorScheme.primary,
                                        fontSize = 10.sp,
                                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                        letterSpacing = 1.sp
                                    )
                                    Text(
                                        text = "Tap line to seek",
                                        color = Color.White.copy(alpha = 0.4f),
                                        fontSize = 10.sp
                                    )
                                }
                                LazyColumn(
                                    state = lyricsListState,
                                    modifier = Modifier.weight(1f).fillMaxWidth(),
                                    contentPadding = PaddingValues(vertical = 24.dp),
                                    verticalArrangement = Arrangement.spacedBy(14.dp)
                                ) {
                                    itemsIndexed(lines) { index, line ->
                                        val isActive = index == activeIndex
                                        val isPast = line.time_ms < progress && !isActive

                                        Text(
                                            text = line.text.ifBlank { "♪" },
                                            style = if (isActive) {
                                                MaterialTheme.typography.titleMedium.copy(
                                                    fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold,
                                                    color = Color.White,
                                                    fontSize = 20.sp,
                                                    lineHeight = 26.sp
                                                )
                                            } else {
                                                MaterialTheme.typography.bodyMedium.copy(
                                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Normal,
                                                    color = if (isPast) Color.White.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.25f),
                                                    fontSize = 15.sp,
                                                    lineHeight = 20.sp
                                                )
                                            },
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    playerManager.seekTo(line.time_ms)
                                                }
                                                .padding(vertical = 2.dp, horizontal = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val artModifier = Modifier
                        .fillMaxWidth()
                        .sizeIn(maxWidth = 360.dp, maxHeight = 360.dp)
                        .aspectRatio(1f)
                        .shadow(elevation = 24.dp, shape = RoundedCornerShape(12.dp))
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { showLyrics = true }

                    if (activeSong.artworkPath != null) {
                        AsyncImage(
                            model = activeSong.artworkPath,
                            contentDescription = "Album Art",
                            modifier = artModifier,
                            contentScale = ContentScale.Crop
                        )
                    } else {
                        Box(
                            modifier = artModifier
                                .background(Color.DarkGray.copy(alpha = 0.5f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(120.dp), tint = Color.White.copy(alpha = 0.3f))
                        }
                    }
                }

                Spacer(modifier = Modifier.height(32.dp))

                // Song Title & Artist info
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
                        Text(activeSong.title, color = Color.White, fontSize = 28.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, maxLines = 1, modifier = Modifier.basicMarquee())
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(activeSong.artist, color = Color.White.copy(alpha = 0.7f), fontSize = 18.sp, maxLines = 1, modifier = Modifier.basicMarquee())
                        if (activeSong.id > 0 && hasCustomPartsActive && currentActiveSections.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                                modifier = Modifier.clickable { songPartsSong = activeSong }
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Icon(
                                        Icons.Default.ContentCut,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = "Custom Edit (${currentEnabledIndices.size}/${currentActiveSections.size} parts)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                        }
                    }
                    IconButton(onClick = { viewModel.toggleFavorite(activeSong.id) }) {
                        Icon(
                            imageVector = if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            contentDescription = if (isFavorite) "Unlike" else "Like",
                            tint = if (isFavorite) MaterialTheme.colorScheme.primary else Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                // Progress Bar Slider
                val isSaneDuration = duration > 0 && duration < 24 * 60 * 60 * 1000L
                val progressRatio = if (isSaneDuration) (progress.toFloat() / duration).coerceIn(0f, 1f) else 0f
                // Position under the finger while dragging; the actual seek happens once, on release
                var seekRatio by remember(activeSong.id, activeSong.youtubeVideoId) { mutableStateOf<Float?>(null) }
                Column(modifier = Modifier.fillMaxWidth()) {
                    Slider(
                        value = seekRatio ?: progressRatio,
                        onValueChange = { if (isSaneDuration) seekRatio = it },
                        onValueChangeFinished = {
                            seekRatio?.let { playerManager.seekTo((it * duration).toLong()) }
                            seekRatio = null
                        },
                        colors = SliderDefaults.colors(
                            activeTrackColor = Color.White,
                            inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                            thumbColor = Color.White
                        ),
                        modifier = Modifier.fillMaxWidth().height(24.dp)
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(formatTime(seekRatio?.let { (it * duration).toLong() } ?: progress), color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                        Text(formatTime(duration), color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Playback controls row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { viewModel.toggleShuffle() },
                        modifier = Modifier.semantics { stateDescription = if (useWeightedShuffle) "On" else "Off" }
                    ) {
                        Icon(
                            imageVector = Icons.Default.Shuffle,
                            contentDescription = "Shuffle",
                            tint = if (useWeightedShuffle) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.5f),
                            modifier = Modifier.size(28.dp)
                        )
                    }

                    IconButton(onClick = { viewModel.playPrevious() }) {
                        Icon(Icons.Default.SkipPrevious, contentDescription = "Previous", tint = Color.White, modifier = Modifier.size(42.dp))
                    }

                    IconButton(
                        onClick = { if (isPlaying) playerManager.pause() else playerManager.resume() },
                        modifier = Modifier
                            .size(72.dp)
                            .background(Color.White, RoundedCornerShape(36.dp))
                            .semantics { stateDescription = if (isPlaying) "Playing" else "Paused" }
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "Play/Pause",
                            tint = Color.Black,
                            modifier = Modifier.size(36.dp)
                        )
                    }

                    IconButton(onClick = { viewModel.playNext() }) {
                        Icon(Icons.Default.SkipNext, contentDescription = "Next", tint = Color.White, modifier = Modifier.size(42.dp))
                    }

                    IconButton(onClick = { viewModel.toggleRepeatMode() }) {
                        Icon(
                            imageVector = if (repeatMode == MusicViewModel.RepeatMode.ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                            contentDescription = when (repeatMode) {
                                MusicViewModel.RepeatMode.OFF -> "Repeat Off"
                                MusicViewModel.RepeatMode.ALL -> "Repeat All"
                                MusicViewModel.RepeatMode.ONE -> "Repeat One"
                            },
                            tint = if (repeatMode != MusicViewModel.RepeatMode.OFF) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.5f),
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                // Bottom Tuning, Lyrics, Radio & Queue buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = {
                        // The queued copy may predate a weight change, so prefer the library's version
                        tuningSong = viewModel.allSongs.value.find { it.id == activeSong.id } ?: activeSong
                    }) {
                        Icon(Icons.Default.Tune, contentDescription = "Playback settings", tint = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(24.dp))
                    }
                    if (activeSong.id > 0) {
                        IconButton(onClick = { songPartsSong = activeSong }) {
                            Icon(
                                Icons.Default.ContentCut,
                                contentDescription = "Customize Song Parts",
                                tint = if (hasCustomPartsActive) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.7f),
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                    IconButton(onClick = { showLyrics = !showLyrics }) {
                        Icon(
                            Icons.Default.Mic,
                            contentDescription = "Synchronized Lyrics",
                            tint = if (showLyrics) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.7f),
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    IconButton(
                        onClick = { viewModel.startSongRadio(activeSong) },
                        enabled = !isRadioLoading
                    ) {
                        if (isRadioLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = MaterialTheme.colorScheme.primary,
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                Icons.Default.Radio,
                                contentDescription = "Start Radio",
                                tint = Color.White.copy(alpha = 0.7f),
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                    IconButton(onClick = { showQueueDialog = true }) {
                        Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = "Play Queue", tint = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(24.dp))
                    }
                }
            }
        }
    }

    if (showQueueDialog) {
        QueueDialog(viewModel = viewModel, onDismiss = { showQueueDialog = false })
    }

    songPartsSong?.let { targetSong ->
        val activePlaylistName by viewModel.activePlaylistName.collectAsState()
        SongPartSelectorDialog(
            song = targetSong,
            playlistId = activePlaylistId,
            playlistName = activePlaylistName,
            viewModel = viewModel,
            onDismiss = { songPartsSong = null }
        )
    }

    tuningSong?.let { targetSong ->
        var weightInput by remember(targetSong.id) { mutableFloatStateOf(targetSong.baseWeight) }
        var formulaInput by remember { mutableStateOf(cooldownFormula) }
        
        AlertDialog(
            onDismissRequest = { tuningSong = null },
            title = { Text("Playback Customization") },
            text = {
                Column {
                    Text("Dynamic Weight Settings", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.height(8.dp))
                    
                    if (targetSong.id > 0) {
                        Text("Current Song Weight: %.2fx".format(Locale.US, weightInput), color = Color.White)
                        Slider(
                            value = weightInput,
                            onValueChange = { weightInput = it },
                            valueRange = 0.1f..5.0f,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                    }
                    
                    Text("Cooldown Decay Formula", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Text("Defines played tracks lockout size. Rounds up (Ceiling). E.g. n/3, 3*log(n), n-1", color = Color.Gray, fontSize = 12.sp)
                    Spacer(modifier = Modifier.height(8.dp))
                    
                    OutlinedTextField(
                        value = formulaInput,
                        onValueChange = { formulaInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("e.g. n/3") }
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (targetSong.id > 0 && weightInput != targetSong.baseWeight) {
                            viewModel.updateSongWeight(targetSong.id, weightInput)
                        }
                        viewModel.updateCooldownFormula(formulaInput)
                        tuningSong = null
                    }
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { tuningSong = null }) { Text("Cancel") }
            }
        )
    }
    playlistPickerSong?.let { targetSong ->
        AlertDialog(
            onDismissRequest = { playlistPickerSong = null },
            title = { Text("Add to Playlist") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    if (playlists.isEmpty()) {
                        Text("No playlists available", color = Color.Gray)
                    } else {
                        playlists.forEach { playlist ->
                            TextButton(
                                onClick = {
                                    if (targetSong.id > 0) {
                                        viewModel.addSongToPlaylist(playlist.id, targetSong.id)
                                    } else if (!targetSong.youtubeVideoId.isNullOrBlank()) {
                                        val dto = SearchTrackDto(
                                            id = targetSong.youtubeVideoId,
                                            title = targetSong.title,
                                            uploader = targetSong.artist,
                                            duration = (targetSong.durationMs / 1000).toInt(),
                                            thumbnail = targetSong.artworkPath ?: "",
                                            album = targetSong.album,
                                            is_studio_audio = true
                                        )
                                        viewModel.addSearchTrackToPlaylist(dto, playlist.id)
                                    }
                                    playlistPickerSong = null
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(playlist.name, color = Color.White, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { playlistPickerSong = null }) { Text("Close") }
            }
        )
    }

    appDeleteSong?.let { targetSong ->
        AlertDialog(
            onDismissRequest = { appDeleteSong = null },
            title = { Text("Remove from App?") },
            text = { Text("This will hide '${targetSong.title}' from the app without deleting the original audio file.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteSongFromApp(targetSong)
                    appDeleteSong = null
                    onDismiss()
                }) {
                    Text("Remove", color = Color.Red)
                }
            },
            dismissButton = {
                TextButton(onClick = { appDeleteSong = null }) { Text("Cancel") }
            }
        )
    }

    deviceDeleteSong?.let { targetSong ->
        AlertDialog(
            onDismissRequest = { deviceDeleteSong = null },
            title = { Text("Delete from Device?") },
            text = { Text("This will permanently delete '${targetSong.title}' from your storage. This action cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteSongFromDevice(targetSong)
                    deviceDeleteSong = null
                    onDismiss()
                }) {
                    Text("Delete Permanently", color = Color(0xFFB71C1C))
                }
            },
            dismissButton = {
                TextButton(onClick = { deviceDeleteSong = null }) { Text("Cancel") }
            }
        )
    }
}
