package com.mp3player.ui.screens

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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material.icons.filled.BarChart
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


@Composable
private fun BackupSection(viewModel: MusicViewModel) {
    val state by viewModel.backupState.collectAsState()
    fun day(time: Long) = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(time))
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) viewModel.saveBackup(uri)
    }
    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.openBackup(uri)
    }

    Text("Backup", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
    Text(
        "Saves your playlists, statistics, song parts and settings in one file. Keep it somewhere outside this phone, such as Google Drive. " +
            "The music itself is not in it: after restoring, the app downloads the songs again.",
        color = Color.Gray, fontSize = 12.sp
    )
    Text(if (state.lastSavedAt == 0L) "No backup saved yet" else "Last backup: ${day(state.lastSavedAt)}", color = Color.White, fontSize = 13.sp)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(
            enabled = !state.busy,
            onClick = {
                val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
                saveLauncher.launch("mp3player-backup-$date.json")
            }
        ) { Text("Save backup") }
        OutlinedButton(enabled = !state.busy, onClick = { openLauncher.launch(arrayOf("*/*")) }) { Text("Restore") }
        if (state.busy) CircularProgressIndicator(modifier = Modifier.size(24.dp))
    }
    state.message?.let { Text(it, color = Color.LightGray, fontSize = 13.sp) }

    state.toRestore?.let { backup ->
        AlertDialog(
            onDismissRequest = viewModel::cancelRestore,
            title = { Text("Restore this backup?") },
            text = {
                Text(
                    "Saved on ${day(backup.createdAt)}, with ${backup.contents}.\n\n" +
                        "It is added to what is in the app now; no songs or playlists are removed. Your settings are replaced by those in the backup."
                )
            },
            confirmButton = { TextButton(onClick = viewModel::restoreBackup) { Text("Restore") } },
            dismissButton = { TextButton(onClick = viewModel::cancelRestore) { Text("Cancel") } }
        )
    }
}

@Composable
fun SettingsScreen(viewModel: MusicViewModel, onOpenLibrary: () -> Unit = {}) {
    val serverIp by viewModel.serverIp.collectAsState()
    val crossfade by viewModel.crossfadeSeconds.collectAsState()
    val useWeightedShuffle by viewModel.useWeightedShuffle.collectAsState()
    val useSkipPenalty by viewModel.useSkipPenalty.collectAsState()
    val useKeeperBonus by viewModel.useKeeperBonus.collectAsState()
    val isVolumeNormalizationEnabled by viewModel.isVolumeNormalizationEnabled.collectAsState()
    val isSponsorBlockEnabled by viewModel.isSponsorBlockEnabled.collectAsState()
    val isAutoplayEnabled by viewModel.isAutoplayEnabled.collectAsState()
    
    val backupState by viewModel.backupState.collectAsState()
    var ipInput by remember(backupState.message) { mutableStateOf(serverIp) } // restoring a backup may change it

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("App Settings", style = MaterialTheme.typography.headlineMedium, color = Color.White)

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onOpenLibrary() },
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.2f)),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Music Library", tint = MaterialTheme.colorScheme.primary)
                    Column {
                        Text("Music Library", style = MaterialTheme.typography.titleMedium, color = Color.White, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                        Text("View all scanned local audio files & downloads", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                    }
                }
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.graphicsLayer { rotationZ = 180f })
            }
        }
        
        OutlinedTextField(
            value = ipInput,
            onValueChange = { ipInput = it; viewModel.updateServerIp(it) },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Server IP or full URL") }
        )

        val serverPassword by viewModel.serverPassword.collectAsState()
        var passwordInput by remember { mutableStateOf(serverPassword) }
        OutlinedTextField(
            value = passwordInput,
            onValueChange = { passwordInput = it; viewModel.updateServerPassword(it) },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Server password (empty if it has none)") },
            singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password)
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Crossfade Duration (${crossfade}s)", color = Color.White)
            Slider(
                value = crossfade.toFloat(),
                onValueChange = { viewModel.updateCrossfadeSeconds(it.toInt()) },
                valueRange = 0f..15f,
                modifier = Modifier.width(180.dp)
            )
        }

        HorizontalDivider()

        Text("Audio Intelligence & Streaming", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text("Volume Normalization", color = Color.White)
                Text("Standardize perceived loudness to -14 LUFS (EBU R128)", color = Color.Gray, fontSize = 12.sp)
            }
            Switch(
                checked = isVolumeNormalizationEnabled,
                onCheckedChange = { viewModel.toggleVolumeNormalization() }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text("SponsorBlock for Music", color = Color.White)
                Text("Automatically skip non-music intros, outros & dialogue", color = Color.Gray, fontSize = 12.sp)
            }
            Switch(
                checked = isSponsorBlockEnabled,
                onCheckedChange = { viewModel.toggleSponsorBlock() }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text("Autoplay / Infinite Queue", color = Color.White)
                Text("Automatically play similar radio tracks when queue ends", color = Color.Gray, fontSize = 12.sp)
            }
            Switch(
                checked = isAutoplayEnabled,
                onCheckedChange = { viewModel.toggleAutoplay() }
            )
        }

        HorizontalDivider()

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Weighted Shuffle", color = Color.White)
                Text("Increase/decrease selection odds", color = Color.Gray, fontSize = 12.sp)
            }
            Switch(checked = useWeightedShuffle, onCheckedChange = { viewModel.updateWeightedShuffle(it) })
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Skip Penalty", color = Color.White)
                Text("Lowers odds of tracks you often skip", color = Color.Gray, fontSize = 12.sp)
            }
            Switch(checked = useSkipPenalty, onCheckedChange = { viewModel.updateSkipPenalty(it) })
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Auto Keeper Bonus", color = Color.White)
                Text("Boosts landing target tracks", color = Color.Gray, fontSize = 12.sp)
            }
            Switch(checked = useKeeperBonus, onCheckedChange = { viewModel.updateKeeperBonus(it) })
        }

        HorizontalDivider()

        BackupSection(viewModel)

        HorizontalDivider()

        val context = LocalContext.current
        val prefs = remember { context.getSharedPreferences("Mp3PlayerPrefs", Context.MODE_PRIVATE) }
        var voiceControlsEnabled by remember { mutableStateOf(prefs.getBoolean("voice_controls_enabled", false)) }

        val permissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission()
        ) { isGranted ->
            if (isGranted) {
                voiceControlsEnabled = true
                prefs.edit().putBoolean("voice_controls_enabled", true).apply()
                Toast.makeText(context, "Hands-free voice controls enabled", Toast.LENGTH_SHORT).show()
            } else {
                voiceControlsEnabled = false
                prefs.edit().putBoolean("voice_controls_enabled", false).apply()
                Toast.makeText(context, "Microphone permission required for Voice Controls", Toast.LENGTH_SHORT).show()
            }
        }

        var selectedEngineMode by remember {
            mutableStateOf(prefs.getString("voice_engine_mode", "LITERT_KEYWORD_SPOTTING") ?: "LITERT_KEYWORD_SPOTTING")
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text("Hands-Free Voice Controls", color = Color.White)
                val subText = if (selectedEngineMode == "LITERT_KEYWORD_SPOTTING") {
                    "LiteRT KWS Mode: Say 'go' (play), 'stop' (pause), 'right' (skip), 'left' (previous)"
                } else {
                    "SpeechRecognizer Mode: Say 'play', 'pause', 'skip', or 'previous'"
                }
                Text(subText, color = Color.Gray, fontSize = 12.sp)
            }
            Switch(
                checked = voiceControlsEnabled,
                onCheckedChange = { enabled ->
                    if (enabled) {
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            voiceControlsEnabled = true
                            prefs.edit().putBoolean("voice_controls_enabled", true).apply()
                        } else {
                            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    } else {
                        voiceControlsEnabled = false
                        prefs.edit().putBoolean("voice_controls_enabled", false).apply()
                    }
                }
            )
        }

        if (voiceControlsEnabled) {
            Spacer(modifier = Modifier.height(8.dp))
            Text("Voice Recognition Engine", color = Color.White, fontSize = 14.sp)
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = selectedEngineMode == "SPEECH_RECOGNIZER",
                    onClick = {
                        selectedEngineMode = "SPEECH_RECOGNIZER"
                        prefs.edit().putString("voice_engine_mode", "SPEECH_RECOGNIZER").apply()
                    },
                    label = { Text("Android Speech API") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = Color.White
                    )
                )
                FilterChip(
                    selected = selectedEngineMode == "LITERT_KEYWORD_SPOTTING",
                    onClick = {
                        selectedEngineMode = "LITERT_KEYWORD_SPOTTING"
                        prefs.edit().putString("voice_engine_mode", "LITERT_KEYWORD_SPOTTING").apply()
                    },
                    label = { Text("Offline LiteRT Model") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = Color.White
                    )
                )
            }
        }

        HorizontalDivider()

        var showEqualizerDialog by remember { mutableStateOf(false) }

        Button(
            onClick = { showEqualizerDialog = true },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Equalizer")
        }

        if (showEqualizerDialog) {
            EqualizerDialog(onDismiss = { showEqualizerDialog = false })
        }

        var showGlobalStats by remember { mutableStateOf(false) }

        Button(
            onClick = { showGlobalStats = true },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Library Stats")
        }

        if (showGlobalStats) {
            val stats by viewModel.songStats.collectAsState()
            val keepers by viewModel.keepersLeaderboard.collectAsState()
            val sortColumn by viewModel.statsSortColumn.collectAsState()
            val sortAscending by viewModel.statsSortAscending.collectAsState()

            StatsScreen(
                stats = stats,
                keepers = keepers,
                sortColumn = sortColumn,
                sortAscending = sortAscending,
                onSortChange = { 
                    viewModel.setStatsSortColumn(it)
                },
                onToggleAscending = { viewModel.toggleStatsSortAscending() },
                title = "Global Stats",
                onDismiss = { showGlobalStats = false }
            )
        }
    }
}
