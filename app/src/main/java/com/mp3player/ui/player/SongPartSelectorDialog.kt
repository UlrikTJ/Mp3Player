package com.mp3player.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mp3player.data.entity.SongEntity
import com.mp3player.data.entity.SongPartRuleEntity
import com.mp3player.data.entity.SongSectionEntity
import com.mp3player.playback.SegmentRange
import com.mp3player.playback.SmoothCuts
import com.mp3player.ui.viewmodel.MusicViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private fun formatSectionTime(ms: Long): String {
    val totalSec = ms / 1000
    val m = totalSec / 60
    val s = totalSec % 60
    return String.format("%d:%02d", m, s)
}

private fun getSectionColor(type: String): Color {
    return when (type.uppercase()) {
        "INTRO" -> Color(0xFF00B4D8)
        "VERSE" -> Color(0xFF4361EE)
        "CHORUS" -> Color(0xFFF72585)
        "BRIDGE" -> Color(0xFFFFB703)
        "OUTRO" -> Color(0xFF7209B7)
        else -> Color(0xFF4CC9F0)
    }
}

enum class PartPreviewMode {
    NONE,
    SINGLE_SECTION,
    STITCHED
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SongPartSelectorDialog(
    song: SongEntity,
    playlistId: Int? = null,
    playlistName: String? = null,
    viewModel: MusicViewModel,
    onDismiss: () -> Unit
) {
    key(song.id) {
        val coroutineScope = rememberCoroutineScope()
    val isPlaylistScopeAvailable = playlistId != null && playlistId > 0

    // Scope switcher (Playlist override vs Global default)
    var isPlaylistSpecific by remember { mutableStateOf(isPlaylistScopeAvailable) }

    // Loading & state
    var isLoading by remember { mutableStateOf(true) }
    var isAnalyzing by remember { mutableStateOf(false) }
    var rawSections by remember { mutableStateOf<List<SongSectionEntity>>(emptyList()) }
    var orderedSections by remember { mutableStateOf<List<SongSectionEntity>>(emptyList()) }
    var enabledIndices by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var existingPlaylistRule by remember { mutableStateOf<SongPartRuleEntity?>(null) }
    var existingGlobalRule by remember { mutableStateOf<SongPartRuleEntity?>(null) }

    // Audition & Stitched Playback State
    var previewMode by remember { mutableStateOf(PartPreviewMode.NONE) }
    var auditioningSectionIndex by remember { mutableStateOf<Int?>(null) }

    val playerManager = viewModel.playerManager.collectAsState().value
    val playerProgress by (playerManager?.playbackProgress ?: remember { kotlinx.coroutines.flow.MutableStateFlow(0L) }).collectAsState()
    val isPlayerPlaying by (playerManager?.isPlaying ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
    val currentActiveSegmentIndex by (playerManager?.currentActiveSegmentIndex ?: remember { kotlinx.coroutines.flow.MutableStateFlow<Int?>(null) }).collectAsState()
    val currentPlayingSong by (playerManager?.currentPlayingSong ?: remember { kotlinx.coroutines.flow.MutableStateFlow<SongEntity?>(null) }).collectAsState()

    // Give the player back the song and position it had before any preview, however this dialog goes away
    DisposableEffect(Unit) {
        onDispose { viewModel.endPartPreview() }
    }

    val handleDismiss: () -> Unit = {
        viewModel.endPartPreview()
        onDismiss()
    }

    val stopPreview: () -> Unit = {
        if (previewMode != PartPreviewMode.NONE) {
            playerManager?.pause()
            previewMode = PartPreviewMode.NONE
            auditioningSectionIndex = null
        }
    }

    // The arrangement as last loaded, to tell whether the user changed anything since
    var loadedArrangement by remember { mutableStateOf<List<Int>>(emptyList()) }
    val currentArrangement: () -> List<Int> = {
        orderedSections.map { it.sectionIndex }.filter { it in enabledIndices }
    }

    // Show the saved arrangement for the selected scope (all parts in order when there is none)
    val applySavedArrangement: () -> Unit = {
        val activeRule = if (isPlaylistSpecific) existingPlaylistRule ?: existingGlobalRule else existingGlobalRule
        val sectionMap = rawSections.associateBy { it.sectionIndex }
        val ruleList = activeRule?.getEnabledIndicesList().orEmpty().filter { it in sectionMap }
        if (ruleList.isNotEmpty()) {
            orderedSections = ruleList.mapNotNull { sectionMap[it] } + rawSections.filter { it.sectionIndex !in ruleList }
            enabledIndices = ruleList.toSet()
        } else {
            orderedSections = rawSections
            enabledIndices = sectionMap.keys.toSet()
        }
        loadedArrangement = currentArrangement()
    }

    val loadRules: suspend () -> Unit = {
        existingGlobalRule = viewModel.getEffectiveRule(song.id, 0)
        existingPlaylistRule = if (playlistId != null && playlistId > 0) {
            viewModel.getEffectiveRule(song.id, playlistId)
        } else null
    }

    // Unsaved changes are kept when switching scope, so they can be saved to the other one
    val changeScope: (Boolean) -> Unit = { playlistSpecific ->
        if (playlistSpecific != isPlaylistSpecific) {
            val hasUnsavedChanges = currentArrangement() != loadedArrangement
            isPlaylistSpecific = playlistSpecific
            if (!hasUnsavedChanges) {
                stopPreview()
                applySavedArrangement()
            }
        }
    }

    // Load sections & rules from the database; only ask the server when there is no real analysis yet
    var analysisError by remember { mutableStateOf<String?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    var autoAnalysisTried by remember { mutableStateOf(false) }
    LaunchedEffect(song.id, playlistId) {
        isLoading = true
        var loadedSections = viewModel.loadSongSections(song)
        val hasOnlyEstimates = loadedSections.all { !it.isAiAnalyzed || it.analysisTier == "procedural_fallback" }
        if (hasOnlyEstimates && !autoAnalysisTried) {
            isAnalyzing = true
            try {
                val analysis = viewModel.analyzeSongStructure(song, forceRefresh = false)
                loadedSections = analysis.sections
                analysisError = analysis.error
                autoAnalysisTried = true
            } finally {
                isAnalyzing = false
            }
        }
        rawSections = loadedSections
        loadRules()
        applySavedArrangement()
        isLoading = false
    }

    val reanalyze: () -> Unit = {
        if (!isLoading && !isAnalyzing) {
            isAnalyzing = true
            stopPreview()
            coroutineScope.launch {
                try {
                    val analysis = viewModel.analyzeSongStructure(song, forceRefresh = true, deepAnalysis = true)
                    val fresh = analysis.sections
                    analysisError = analysis.error
                    if (analysis.error != null && fresh.isNotEmpty()) {
                        android.widget.Toast.makeText(context, "${analysis.error}. The parts stay as they were.", android.widget.Toast.LENGTH_LONG).show()
                    }
                    val isSameStructure = fresh.map { Triple(it.sectionIndex, it.startMs, it.endMs) } ==
                        rawSections.map { Triple(it.sectionIndex, it.startMs, it.endMs) }
                    rawSections = fresh
                    loadRules()
                    if (isSameStructure) {
                        // Nothing new (e.g. the server was unreachable): keep the arrangement on screen
                        val freshByIndex = fresh.associateBy { it.sectionIndex }
                        orderedSections = orderedSections.mapNotNull { freshByIndex[it.sectionIndex] }
                    } else {
                        applySavedArrangement()
                    }
                } finally {
                    isAnalyzing = false
                }
            }
        }
    }

    // Single section audition monitor: auto-pause when reaching section.endMs
    LaunchedEffect(previewMode, auditioningSectionIndex) {
        if (previewMode == PartPreviewMode.SINGLE_SECTION && auditioningSectionIndex != null) {
            val targetSection = orderedSections.find { it.sectionIndex == auditioningSectionIndex }
            if (targetSection != null) {
                while (isActive && previewMode == PartPreviewMode.SINGLE_SECTION && auditioningSectionIndex == targetSection.sectionIndex) {
                    val currentPos = playerManager?.playbackProgress?.value ?: 0L
                    if (currentPos >= targetSection.endMs) {
                        playerManager?.pause()
                        previewMode = PartPreviewMode.NONE
                        auditioningSectionIndex = null
                        break
                    }
                    delay(50)
                }
            }
        }
    }

    // Sync previewMode if playback paused externally (debounced to avoid clearing state during brief ExoPlayer seek re-buffering)
    LaunchedEffect(isPlayerPlaying) {
        if (!isPlayerPlaying) {
            delay(350)
            if (!isPlayerPlaying) {
                previewMode = PartPreviewMode.NONE
                auditioningSectionIndex = null
            }
        }
    }

    // Calculate which sectionIndex is actively playing right now
    val activePlayingSectionIndex: Int? = remember(
        previewMode,
        auditioningSectionIndex,
        currentActiveSegmentIndex,
        orderedSections,
        enabledIndices,
        playerProgress,
        isPlayerPlaying,
        currentPlayingSong?.id,
        song.id
    ) {
        when (previewMode) {
            PartPreviewMode.SINGLE_SECTION -> auditioningSectionIndex
            PartPreviewMode.STITCHED -> {
                val enabledOrdered = orderedSections.filter { it.sectionIndex in enabledIndices }
                val idx = currentActiveSegmentIndex
                if (idx != null && idx >= 0 && idx < enabledOrdered.size) {
                    enabledOrdered[idx].sectionIndex
                } else {
                    val pos = playerProgress
                    enabledOrdered.find { pos in it.startMs until it.endMs }?.sectionIndex
                }
            }
            PartPreviewMode.NONE -> {
                if (currentPlayingSong?.id == song.id && isPlayerPlaying) {
                    val enabledOrdered = orderedSections.filter { it.sectionIndex in enabledIndices }
                    val idx = currentActiveSegmentIndex
                    if (idx != null && idx >= 0 && idx < enabledOrdered.size) {
                        enabledOrdered[idx].sectionIndex
                    } else {
                        val pos = playerProgress
                        enabledOrdered.find { pos in it.startMs until it.endMs }?.sectionIndex
                            ?: orderedSections.find { pos in it.startMs until it.endMs }?.sectionIndex
                    }
                } else null
            }
        }
    }

    // Audition a single section
    val toggleSingleSectionAudition: (SongSectionEntity) -> Unit = { section ->
        if (previewMode == PartPreviewMode.SINGLE_SECTION && auditioningSectionIndex == section.sectionIndex) {
            playerManager?.pause()
            previewMode = PartPreviewMode.NONE
            auditioningSectionIndex = null
        } else {
            previewMode = PartPreviewMode.SINGLE_SECTION
            auditioningSectionIndex = section.sectionIndex

            if (playerManager != null) {
                viewModel.beginPartPreview()
                val singleSeg = listOf(SegmentRange(startMs = section.startMs, endMs = section.endMs, label = section.label))
                // Ensure playerManager is playing this targeted song!
                if (playerManager.currentPlayingSong.value?.id != song.id) {
                    playerManager.play(song, segments = singleSeg, autoAdvance = false)
                } else {
                    playerManager.setActiveSegments(singleSeg, autoAdvance = false)
                    playerManager.seekTo(section.startMs)
                    if (playerManager.isPlaying.value != true) {
                        playerManager.resume()
                    }
                }
            }
        }
    }

    // Play/pause stitched preview in the customized order
    val toggleStitchedPreview: () -> Unit = {
        if (previewMode == PartPreviewMode.STITCHED) {
            playerManager?.pause()
            previewMode = PartPreviewMode.NONE
        } else {
            val enabledOrdered = orderedSections.filter { it.sectionIndex in enabledIndices }
            if (enabledOrdered.isNotEmpty() && playerManager != null) {
                viewModel.beginPartPreview()
                previewMode = PartPreviewMode.STITCHED
                auditioningSectionIndex = null
                val segments = SmoothCuts.segments(orderedSections, enabledOrdered)

                // Ensure playerManager is playing this targeted song!
                if (playerManager.currentPlayingSong.value?.id != song.id) {
                    playerManager.play(song, segments = segments, autoAdvance = false)
                } else {
                    playerManager.setActiveSegments(segments, autoAdvance = false)
                    playerManager.seekTo(segments.first().startMs)
                    if (playerManager.isPlaying.value != true) {
                        playerManager.resume()
                    }
                }
            }
        }
    }

    // Reordering actions
    val moveSectionUp: (Int) -> Unit = { index ->
        if (index > 0) {
            val updated = orderedSections.toMutableList()
            val temp = updated[index]
            updated[index] = updated[index - 1]
            updated[index - 1] = temp
            orderedSections = updated
            if (previewMode == PartPreviewMode.STITCHED) {
                val enabledOrdered = updated.filter { it.sectionIndex in enabledIndices }
                val segments = SmoothCuts.segments(orderedSections, enabledOrdered)
                playerManager?.setActiveSegments(segments, autoAdvance = false)
            }
        }
    }

    val moveSectionDown: (Int) -> Unit = { index ->
        if (index < orderedSections.size - 1) {
            val updated = orderedSections.toMutableList()
            val temp = updated[index]
            updated[index] = updated[index + 1]
            updated[index + 1] = temp
            orderedSections = updated
            if (previewMode == PartPreviewMode.STITCHED) {
                val enabledOrdered = updated.filter { it.sectionIndex in enabledIndices }
                val segments = SmoothCuts.segments(orderedSections, enabledOrdered)
                playerManager?.setActiveSegments(segments, autoAdvance = false)
            }
        }
    }

    val resetOrder: () -> Unit = {
        orderedSections = rawSections.sortedBy { it.startMs }
        if (previewMode == PartPreviewMode.STITCHED) {
            val enabledOrdered = orderedSections.filter { it.sectionIndex in enabledIndices }
            val segments = SmoothCuts.segments(orderedSections, enabledOrdered)
            playerManager?.setActiveSegments(segments, autoAdvance = false)
        }
    }

    val isCustomOrderActive = remember(orderedSections, rawSections) {
        val defaultOrder = rawSections.sortedBy { it.startMs }.map { it.sectionIndex }
        orderedSections.map { it.sectionIndex } != defaultOrder
    }

    // Unique singers for filter buttons
    val distinctSingers = remember(rawSections) {
        rawSections.filter { it.singerId != null }
            .map { Pair(it.singerId!!, it.singerName ?: "Singer ${it.singerId}") }
            .distinctBy { it.first }
            .sortedBy { it.first }
    }

    val totalDurationMs = remember(rawSections, song) {
        rawSections.maxOfOrNull { it.endMs }?.takeIf { it > 0 } ?: (song.durationMs.takeIf { it > 0 } ?: 180000L)
    }

    val activeDurationMs = remember(orderedSections, enabledIndices) {
        orderedSections.filter { it.sectionIndex in enabledIndices }.sumOf { it.endMs - it.startMs }
    }

    val isAiAnalyzed = remember(rawSections) { rawSections.any { it.isAiAnalyzed } }
    val detectedBpm = remember(rawSections) { rawSections.firstOrNull { it.bpm != null }?.bpm }
    val currentTier = remember(rawSections) {
        rawSections.firstOrNull { !it.analysisTier.isNullOrBlank() }?.analysisTier
    }
    val isOutdated = MusicViewModel.isOutdatedAnalysis(currentTier)

    Dialog(
        onDismissRequest = handleDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.96f)
                .fillMaxHeight(0.94f)
                .clip(RoundedCornerShape(24.dp)),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.ContentCut,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Customize Song Parts",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "${song.title} • ${song.artist}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        Spacer(modifier = Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            when {
                                currentTier?.startsWith("gpu_hdemucs_ecapa") == true -> {
                                    val tierLabel = "GPU Neural AI (HDEMUCS)"
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = Color(0xFF8B5CF6).copy(alpha = 0.18f),
                                        border = BorderStroke(1.dp, Color(0xFF8B5CF6).copy(alpha = 0.7f))
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.AutoAwesome,
                                                contentDescription = null,
                                                tint = Color(0xFFA78BFA),
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(
                                                text = tierLabel + (detectedBpm?.let { " • ${it.toInt()} BPM" } ?: ""),
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 10.sp,
                                                color = Color(0xFFA78BFA),
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }

                                    if (isOutdated) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = Color(0xFF8B5CF6).copy(alpha = 0.15f),
                                            border = BorderStroke(1.dp, Color(0xFF8B5CF6).copy(alpha = 0.4f)),
                                            modifier = Modifier.clickable { reanalyze() }
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Bolt,
                                                    contentDescription = null,
                                                    tint = Color(0xFFA78BFA),
                                                    modifier = Modifier.size(11.dp)
                                                )
                                                Spacer(modifier = Modifier.width(2.dp))
                                                Text(
                                                    text = "Update v${MusicViewModel.CURRENT_ALGORITHM_VERSION}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontSize = 9.sp,
                                                    color = Color(0xFFA78BFA),
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            }
                                        }
                                    }
                                }
                                currentTier?.startsWith("cpu_laplacian_spectral") == true || (isAiAnalyzed && currentTier != "procedural_fallback") -> {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = Color(0xFF00B4D8).copy(alpha = 0.18f),
                                        border = BorderStroke(1.dp, Color(0xFF00B4D8).copy(alpha = 0.7f))
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.AutoAwesome,
                                                contentDescription = null,
                                                tint = Color(0xFF00B4D8),
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(
                                                text = "CPU Spectral AI (Laplacian)" + (detectedBpm?.let { " • ${it.toInt()} BPM" } ?: ""),
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 10.sp,
                                                color = Color(0xFF00B4D8),
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.width(6.dp))
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = Color(0xFF8B5CF6).copy(alpha = 0.15f),
                                        border = BorderStroke(1.dp, Color(0xFF8B5CF6).copy(alpha = 0.4f)),
                                        modifier = Modifier.clickable { reanalyze() }
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Bolt,
                                                contentDescription = null,
                                                tint = Color(0xFFA78BFA),
                                                modifier = Modifier.size(11.dp)
                                            )
                                            Spacer(modifier = Modifier.width(2.dp))
                                            Text(
                                                text = if (isOutdated) "Update v${MusicViewModel.CURRENT_ALGORITHM_VERSION}" else "Upgrade GPU",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 9.sp,
                                                color = Color(0xFFA78BFA),
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                                else -> {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = Color(0xFFFFB703).copy(alpha = 0.18f),
                                        border = BorderStroke(1.dp, Color(0xFFFFB703).copy(alpha = 0.7f))
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Schedule,
                                                contentDescription = null,
                                                tint = Color(0xFFFFB703),
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(
                                                text = if (rawSections.isEmpty()) "Not analysed yet" else "Only estimated",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 10.sp,
                                                color = Color(0xFFFFB703),
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.width(6.dp))
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                                        modifier = Modifier.clickable { reanalyze() }
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.AutoAwesome,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(11.dp)
                                            )
                                            Spacer(modifier = Modifier.width(2.dp))
                                            Text(
                                                text = "Analyze AI",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 9.sp,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    IconButton(onClick = handleDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close")
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Scope Selector (This Playlist vs Global)
                if (isPlaylistScopeAvailable) {
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = "Arrangement Scope",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FilterChip(
                                    selected = isPlaylistSpecific,
                                    onClick = { changeScope(true) },
                                    label = {
                                        Text(
                                            text = if (!playlistName.isNullOrBlank()) "Playlist: $playlistName" else "This Playlist Only",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Default.ElectricBolt, contentDescription = null, modifier = Modifier.size(16.dp))
                                    },
                                    modifier = Modifier.weight(1f)
                                )

                                FilterChip(
                                    selected = !isPlaylistSpecific,
                                    onClick = { changeScope(false) },
                                    label = { Text("Global (All)") },
                                    leadingIcon = {
                                        Icon(Icons.Default.Public, contentDescription = null, modifier = Modifier.size(16.dp))
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }

                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = if (isPlaylistSpecific) {
                                    "Overrides any global rule when playing in this playlist."
                                } else {
                                    "Applies globally across all playlists and library unless overridden."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }

                // Interactive Segment Timeline Bar
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Track Structure Overview",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (activePlayingSectionIndex != null) {
                        val activeSec = orderedSections.find { it.sectionIndex == activePlayingSectionIndex }
                        if (activeSec != null) {
                            val activeSegDur = (activeSec.endMs - activeSec.startMs).coerceAtLeast(1L)
                            val activeSegElap = (playerProgress - activeSec.startMs).coerceIn(0L, activeSegDur)
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                                modifier = Modifier.padding(2.dp)
                            ) {
                                Text(
                                    text = "● ${activeSec.label} • ${formatSectionTime(activeSegElap)} / ${formatSectionTime(activeSegDur)}",
                                    color = MaterialTheme.colorScheme.primary,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))

                if (rawSections.isNotEmpty() && totalDurationMs > 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.DarkGray.copy(alpha = 0.3f))
                    ) {
                        rawSections.forEach { section ->
                            val sectionDur = (section.endMs - section.startMs).coerceAtLeast(1L)
                            val weight = (sectionDur.toFloat() / totalDurationMs.toFloat()).coerceIn(0.01f, 1f)
                            val isEnabled = section.sectionIndex in enabledIndices
                            val isCurrentSegment = section.sectionIndex == activePlayingSectionIndex
                            val baseColor = getSectionColor(section.type)

                            val segmentColor by animateColorAsState(
                                targetValue = if (isEnabled) baseColor else baseColor.copy(alpha = 0.18f),
                                label = "segColor"
                            )

                            Box(
                                modifier = Modifier
                                    .weight(weight)
                                    .fillMaxHeight()
                                    .padding(horizontal = 1.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(segmentColor)
                                    .border(
                                        width = if (isCurrentSegment) 2.5.dp else 0.dp,
                                        color = if (isCurrentSegment) Color.White else Color.Transparent,
                                        shape = RoundedCornerShape(4.dp)
                                    )
                                    .clickable {
                                        // Toggle section
                                        enabledIndices = if (isEnabled) {
                                            if (enabledIndices.size > 1) enabledIndices - section.sectionIndex else enabledIndices
                                        } else {
                                            enabledIndices + section.sectionIndex
                                        }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                if (isCurrentSegment) {
                                    val activeSegDur = (section.endMs - section.startMs).coerceAtLeast(1L)
                                    val activeSegElap = (playerProgress - section.startMs).coerceIn(0L, activeSegDur)
                                    val activeRatio = (activeSegElap.toFloat() / activeSegDur.toFloat()).coerceIn(0f, 1f)
                                    Box(
                                        modifier = Modifier
                                            .fillMaxHeight()
                                            .fillMaxWidth(activeRatio)
                                            .align(Alignment.CenterStart)
                                            .background(Color.White.copy(alpha = 0.35f))
                                    )
                                }
                                if (weight > 0.08f) {
                                    Text(
                                        text = section.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 9.sp,
                                        fontWeight = if (isCurrentSegment) FontWeight.ExtraBold else FontWeight.Bold,
                                        color = if (isEnabled) Color.White else Color.White.copy(alpha = 0.35f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Clip
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Quick Presets (Two-row layout: Row 1 = Structural Parts, Row 2 = Singer Isolation)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // Row 1: Structural Part Presets
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SuggestionChip(
                            onClick = {
                                enabledIndices = rawSections.map { it.sectionIndex }.toSet()
                            },
                            label = { Text("All", fontSize = 11.sp, fontWeight = FontWeight.Medium) },
                            icon = { Icon(Icons.Default.SelectAll, contentDescription = null, modifier = Modifier.size(13.dp)) }
                        )
                        SuggestionChip(
                            onClick = {
                                val vocals = rawSections.filter { it.isSung() }.map { it.sectionIndex }.toSet()
                                if (vocals.isNotEmpty()) enabledIndices = vocals
                            },
                            label = { Text("Vocals", fontSize = 11.sp, fontWeight = FontWeight.Medium) },
                            icon = { Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(13.dp)) }
                        )
                        SuggestionChip(
                            onClick = {
                                val core = rawSections.filter { it.type.uppercase() !in listOf("INTRO", "OUTRO") }.map { it.sectionIndex }.toSet()
                                if (core.isNotEmpty()) enabledIndices = core
                            },
                            label = { Text("No Intro/Outro", fontSize = 11.sp, fontWeight = FontWeight.Medium) }
                        )
                    }

                    // Row 2: Singer Isolation Presets (if song has distinct singers detected)
                    if (distinctSingers.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Singers:",
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                                modifier = Modifier.padding(end = 2.dp)
                            )
                            distinctSingers.forEach { (singerId, singerName) ->
                                val isSelected = rawSections.filter { it.sectionIndex in enabledIndices }.all { it.singerId == singerId } && enabledIndices.isNotEmpty()
                                FilterChip(
                                    selected = isSelected,
                                    onClick = {
                                        val sSections = rawSections.filter { it.singerId == singerId }.map { it.sectionIndex }.toSet()
                                        if (sSections.isNotEmpty()) enabledIndices = sSections
                                    },
                                    label = { Text(singerName, fontSize = 11.sp) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Default.Person,
                                            contentDescription = null,
                                            modifier = Modifier.size(13.dp)
                                        )
                                    }
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Stitched Preview Bar & Reset Order
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = toggleStitchedPreview,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (previewMode == PartPreviewMode.STITCHED)
                                MaterialTheme.colorScheme.primary
                            else
                                MaterialTheme.colorScheme.primaryContainer,
                            contentColor = if (previewMode == PartPreviewMode.STITCHED)
                                MaterialTheme.colorScheme.onPrimary
                            else
                                MaterialTheme.colorScheme.onPrimaryContainer
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            imageVector = if (previewMode == PartPreviewMode.STITCHED) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (previewMode == PartPreviewMode.STITCHED) "Pause Stitched Preview" else "Play Stitched Arrangement",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    if (isCustomOrderActive) {
                        OutlinedButton(
                            onClick = resetOrder,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Reset Order", fontSize = 11.sp)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Sections List
                if (isLoading || isAnalyzing) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(modifier = Modifier.size(36.dp))
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = if (isAnalyzing) "Analyzing song structure with server AI..." else "Loading song structure...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else if (rawSections.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = "The parts of this song could not be found",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "${analysisError ?: "There is no analysis yet"}. The song plays as a whole.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(onClick = reanalyze) { Text("Try again") }
                    }
                } else {
                    val listState = rememberLazyListState()
                    LaunchedEffect(activePlayingSectionIndex) {
                        if (activePlayingSectionIndex != null) {
                            val targetIdx = orderedSections.indexOfFirst { it.sectionIndex == activePlayingSectionIndex }
                            if (targetIdx >= 0) {
                                listState.animateScrollToItem(targetIdx)
                            }
                        }
                    }

                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(orderedSections, key = { _, s -> s.id.takeIf { it > 0 } ?: s.sectionIndex }) { index, section ->
                            val isEnabled = section.sectionIndex in enabledIndices
                            val isCurrentlyPlaying = section.sectionIndex == activePlayingSectionIndex
                            val sectionColor = getSectionColor(section.type)

                            Card(
                                shape = RoundedCornerShape(12.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isCurrentlyPlaying) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                                    } else if (isEnabled) {
                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(
                                        width = if (isCurrentlyPlaying) 2.dp else if (isEnabled) 1.dp else 0.5.dp,
                                        color = if (isCurrentlyPlaying) MaterialTheme.colorScheme.primary else if (isEnabled) sectionColor.copy(alpha = 0.5f) else Color.Transparent,
                                        shape = RoundedCornerShape(12.dp)
                                    )
                                    .clickable {
                                        enabledIndices = if (isEnabled) {
                                            if (enabledIndices.size > 1) enabledIndices - section.sectionIndex else enabledIndices
                                        } else {
                                            enabledIndices + section.sectionIndex
                                        }
                                    }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    // Left: Status Checkbox & Color pill
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .clip(CircleShape)
                                                .background(if (isEnabled) sectionColor else Color.Gray)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            val segDur = (section.endMs - section.startMs).coerceAtLeast(1L)
                                            val segElapsed = if (isCurrentlyPlaying) (playerProgress - section.startMs).coerceIn(0L, segDur) else 0L

                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(
                                                    text = "${index + 1}. ${section.label}",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = if (isEnabled) FontWeight.Bold else FontWeight.Normal,
                                                    color = if (isCurrentlyPlaying) MaterialTheme.colorScheme.primary else if (isEnabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                                                    textDecoration = if (!isEnabled) TextDecoration.LineThrough else TextDecoration.None
                                                )

                                                if (section.singerId != null) {
                                                    Spacer(modifier = Modifier.width(6.dp))
                                                    Surface(
                                                        shape = RoundedCornerShape(8.dp),
                                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                                                        modifier = Modifier.padding(2.dp)
                                                    ) {
                                                        Text(
                                                            text = section.singerName ?: "Singer ${section.singerId}",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            fontSize = 10.sp,
                                                            color = MaterialTheme.colorScheme.primary,
                                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                        )
                                                    }
                                                }
                                            }
                                            Text(
                                                text = if (isCurrentlyPlaying) {
                                                    "${formatSectionTime(section.startMs)} - ${formatSectionTime(section.endMs)} • ${formatSectionTime(segElapsed)} / ${formatSectionTime(segDur)}"
                                                } else {
                                                    "${formatSectionTime(section.startMs)} - ${formatSectionTime(section.endMs)} (${formatSectionTime(segDur)})"
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (isCurrentlyPlaying) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (isEnabled) 0.8f else 0.4f),
                                                fontWeight = if (isCurrentlyPlaying) FontWeight.SemiBold else FontWeight.Normal
                                            )
                                        }
                                    }

                                    // Right: Reorder Up/Down, Audition, and Checkbox
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        // Move Up button
                                        IconButton(
                                            onClick = { moveSectionUp(index) },
                                            enabled = index > 0,
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.KeyboardArrowUp,
                                                contentDescription = "Move Up",
                                                tint = if (index > 0) Color.White.copy(alpha = 0.8f) else Color.White.copy(alpha = 0.2f),
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        // Move Down button
                                        IconButton(
                                            onClick = { moveSectionDown(index) },
                                            enabled = index < orderedSections.size - 1,
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.KeyboardArrowDown,
                                                contentDescription = "Move Down",
                                                tint = if (index < orderedSections.size - 1) Color.White.copy(alpha = 0.8f) else Color.White.copy(alpha = 0.2f),
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        Spacer(modifier = Modifier.width(4.dp))

                                        // Audition Individual Section Button
                                        val isThisAuditioning = previewMode == PartPreviewMode.SINGLE_SECTION && auditioningSectionIndex == section.sectionIndex
                                        IconButton(
                                            onClick = { toggleSingleSectionAudition(section) },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (isThisAuditioning) Icons.Default.Pause else Icons.Default.PlayArrow,
                                                contentDescription = if (isThisAuditioning) "Pause audition" else "Preview section",
                                                tint = if (isThisAuditioning) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.85f),
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        Spacer(modifier = Modifier.width(4.dp))

                                        Checkbox(
                                            checked = isEnabled,
                                            onCheckedChange = { checked ->
                                                enabledIndices = if (checked) {
                                                    enabledIndices + section.sectionIndex
                                                } else {
                                                    if (enabledIndices.size > 1) enabledIndices - section.sectionIndex else enabledIndices
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Bottom Summary & Actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = if (rawSections.isEmpty()) "Playing the whole song" else "Playing ${enabledIndices.size} of ${rawSections.size} parts",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "${formatSectionTime(activeDurationMs)} / ${formatSectionTime(totalDurationMs)}" + if (isCustomOrderActive) " • Custom Order" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    // Re-detect with Server AI button
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (currentTier?.startsWith("cpu_laplacian_spectral") == true) {
                            TextButton(
                                onClick = reanalyze,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Bolt,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = Color(0xFFA78BFA)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = if (isOutdated) "Update to AI v${MusicViewModel.CURRENT_ALGORITHM_VERSION}" else "Upgrade to GPU AI",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFA78BFA),
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        } else if (isAiAnalyzed && isOutdated) {
                            TextButton(
                                onClick = reanalyze,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Bolt,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = Color(0xFFA78BFA)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Update to AI v${MusicViewModel.CURRENT_ALGORITHM_VERSION}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFA78BFA),
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        } else if (!isAiAnalyzed) {
                            TextButton(
                                onClick = reanalyze,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AutoAwesome,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Analyze with AI",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        } else {
                            IconButton(
                                onClick = reanalyze
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "Re-analyze with AI",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Action Buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            viewModel.endPartPreview()
                            viewModel.clearSongPartRule(song.id, playlistId, isPlaylistSpecific)
                            handleDismiss()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Reset (Full)")
                    }

                    Button(
                        onClick = {
                            viewModel.endPartPreview()
                            viewModel.saveSongPartRule(
                                songId = song.id,
                                playlistId = playlistId,
                                enabledIndices = currentArrangement(),
                                isPlaylistSpecific = isPlaylistSpecific
                            )
                            handleDismiss()
                        },
                        enabled = !isLoading && !isAnalyzing && orderedSections.any { it.sectionIndex in enabledIndices },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Save Arrangement")
                    }
                }
            }
        }
    }
    }
}
