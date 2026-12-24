package com.mp3player.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.BorderStroke
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.mp3player.data.network.ArtistSearchResultDto
import com.mp3player.data.network.SearchTrackDto
import com.mp3player.ui.components.ArtistDiscographyDialog
import com.mp3player.ui.components.SearchDetailDialog
import com.mp3player.ui.viewmodel.MusicViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(viewModel: MusicViewModel) {
    // The view model keeps the query across screens; the local copy keeps typing responsive
    var searchQuery by remember { mutableStateOf(viewModel.searchQuery.value) }
    val updateQuery: (String) -> Unit = {
        searchQuery = it
        viewModel.setSearchQuery(it)
    }
    val searchTab by viewModel.searchTab.collectAsState()
    val rawResults by viewModel.searchResults.collectAsState()
    val rawArtistResults by viewModel.artistResults.collectAsState()
    // Ids are used as list keys, which must be unique
    val results = remember(rawResults) { rawResults.distinctBy { it.id } }
    val artistResults = remember(rawArtistResults) { rawArtistResults.distinctBy { it.id } }
    val isSearching by viewModel.isSearching.collectAsState()
    val isArtistLoading by viewModel.isArtistLoading.collectAsState()
    val currentArtistDetail by viewModel.currentArtistDetail.collectAsState()
    val currentAlbumDetail by viewModel.currentAlbumDetail.collectAsState()
    val downloads by viewModel.downloadProgress.collectAsState()
    val suggestions by viewModel.suggestions.collectAsState()
    val searchError by viewModel.searchError.collectAsState()
    val localSongs by viewModel.allSongs.collectAsState()
    val playerManager by viewModel.playerManager.collectAsState()
    val currentSong = playerManager?.currentPlayingSong?.collectAsState(null)?.value
    val isPlaying = playerManager?.isPlaying?.collectAsState(false)?.value ?: false
    val keyboardController = LocalSoftwareKeyboardController.current

    val quickArtists = remember {
        listOf(
            "Daft Punk", "The Weeknd", "Kendrick Lamar",
            "Taylor Swift", "Queen", "Hans Zimmer",
            "Pink Floyd", "Michael Jackson", "Eminem", "Billie Eilish"
        )
    }

    // Artist Discography modal overlay
    if (currentArtistDetail != null || isArtistLoading || currentAlbumDetail != null) {
        ArtistDiscographyDialog(
            viewModel = viewModel,
            onDismiss = { viewModel.closeArtistDiscography() }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0F0F14))
            .padding(top = 16.dp, start = 16.dp, end = 16.dp)
    ) {
        // Modern Search Bar
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF1E1E26),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = "Search",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )

                Spacer(modifier = Modifier.width(10.dp))

                TextField(
                    value = searchQuery,
                    onValueChange = updateQuery,
                    placeholder = {
                        Text(
                            text = if (searchTab == MusicViewModel.SearchTab.SONGS) "Search studio tracks, songs..." else "Search artists, discographies...",
                            color = Color.Gray,
                            fontSize = 14.sp
                        )
                    },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        keyboardController?.hide()
                        if (searchTab == MusicViewModel.SearchTab.SONGS) {
                            viewModel.searchYouTube(searchQuery)
                        } else {
                            viewModel.searchArtists(searchQuery)
                        }
                    }),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        disabledContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent
                    )
                )

                if (searchQuery.isNotEmpty()) {
                    IconButton(
                        onClick = {
                            updateQuery("")
                        },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Clear",
                            tint = Color.LightGray,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        // Live Suggestions Floating Dropdown
        if (suggestions.isNotEmpty() && results.isEmpty() && artistResults.isEmpty()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                shape = RoundedCornerShape(16.dp),
                color = Color(0xFF1A1A22),
                border = BorderStroke(1.dp, Color.DarkGray.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(vertical = 6.dp)) {
                    suggestions.take(5).forEach { suggestion ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    updateQuery(suggestion)
                                    keyboardController?.hide()
                                    if (searchTab == MusicViewModel.SearchTab.SONGS) {
                                        viewModel.searchYouTube(suggestion)
                                    } else {
                                        viewModel.searchArtists(suggestion)
                                    }
                                }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null,
                                tint = Color.Gray,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = suggestion,
                                color = Color.White,
                                fontSize = 14.sp
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Modern Tab Navigation (Songs vs Artists)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Songs Tab
            val isSongsSelected = searchTab == MusicViewModel.SearchTab.SONGS
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable {
                        viewModel.setSearchTab(MusicViewModel.SearchTab.SONGS)
                        if (searchQuery.isNotBlank()) {
                            viewModel.searchYouTube(searchQuery)
                        }
                    },
                shape = RoundedCornerShape(16.dp),
                color = if (isSongsSelected) MaterialTheme.colorScheme.primaryContainer else Color(0xFF181820),
                border = BorderStroke(
                    1.dp,
                    if (isSongsSelected) MaterialTheme.colorScheme.primary else Color.DarkGray.copy(alpha = 0.4f)
                )
            ) {
                Row(
                    modifier = Modifier.padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.MusicNote,
                        contentDescription = null,
                        tint = if (isSongsSelected) MaterialTheme.colorScheme.primary else Color.Gray,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Songs",
                        fontWeight = if (isSongsSelected) FontWeight.Bold else FontWeight.Medium,
                        color = if (isSongsSelected) Color.White else Color.Gray,
                        fontSize = 14.sp
                    )
                }
            }

            // Artists Tab
            val isArtistsSelected = searchTab == MusicViewModel.SearchTab.ARTISTS
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable {
                        viewModel.setSearchTab(MusicViewModel.SearchTab.ARTISTS)
                        if (searchQuery.isNotBlank()) {
                            viewModel.searchArtists(searchQuery)
                        }
                    },
                shape = RoundedCornerShape(16.dp),
                color = if (isArtistsSelected) MaterialTheme.colorScheme.primaryContainer else Color(0xFF181820),
                border = BorderStroke(
                    1.dp,
                    if (isArtistsSelected) MaterialTheme.colorScheme.primary else Color.DarkGray.copy(alpha = 0.4f)
                )
            ) {
                Row(
                    modifier = Modifier.padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Person,
                        contentDescription = null,
                        tint = if (isArtistsSelected) MaterialTheme.colorScheme.primary else Color.Gray,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Artists & Albums",
                        fontWeight = if (isArtistsSelected) FontWeight.Bold else FontWeight.Medium,
                        color = if (isArtistsSelected) Color.White else Color.Gray,
                        fontSize = 14.sp
                    )
                }
            }
        }

        // Informative Studio Banner for Songs
        if (searchTab == MusicViewModel.SearchTab.SONGS) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF14141C), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Studio Audio Engine: Pure label album releases (no video intros/skits)",
                    color = Color.LightGray,
                    fontSize = 11.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Search Error Notice
        if (searchError != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Error",
                        tint = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = searchError!!,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        // Main Body: Loading or Results or Discover
        if (isSearching) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(42.dp),
                        strokeWidth = 3.dp
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = if (searchTab == MusicViewModel.SearchTab.SONGS) "Searching official studio tracks..." else "Finding artists & discographies...",
                        color = Color.LightGray,
                        fontSize = 14.sp
                    )
                }
            }
        } else if (searchTab == MusicViewModel.SearchTab.SONGS && results.isNotEmpty()) {
            // Track Results List
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 80.dp)
            ) {
                items(results, key = { it.id }) { track ->
                    var showDetailDialog by remember { mutableStateOf(false) }
                    val isDownloading = downloads.containsKey(track.id)
                    val librarySong = remember(track, localSongs) { viewModel.findInLibrary(track) }
                    val isAlreadyDownloaded = librarySong != null
                    val isThisTrackPlaying = (track.id.isNotEmpty() && currentSong?.youtubeVideoId == track.id) ||
                        (librarySong != null && currentSong?.id == librarySong.id)

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showDetailDialog = true
                                viewModel.preplaySearchTrack(track)
                                viewModel.clearSuggestions()
                            },
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isThisTrackPlaying) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f) else Color(0xFF17171F)
                        ),
                        border = BorderStroke(
                            1.dp,
                            if (isThisTrackPlaying) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f) else Color(0xFF22222C)
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Cover art
                            if (track.thumbnail.isNotEmpty()) {
                                AsyncImage(
                                    model = ImageRequest.Builder(LocalContext.current)
                                        .data(track.thumbnail)
                                        .crossfade(true)
                                        .build(),
                                    contentDescription = "Thumbnail",
                                    modifier = Modifier
                                        .size(54.dp)
                                        .clip(RoundedCornerShape(8.dp)),
                                    contentScale = ContentScale.Crop
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(54.dp)
                                        .background(Color(0xFF242430), RoundedCornerShape(8.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.MusicNote, contentDescription = null, tint = Color.Gray)
                                }
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            // Details
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = track.title,
                                    color = if (isThisTrackPlaying) MaterialTheme.colorScheme.primary else Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = buildString {
                                        append(track.uploader)
                                        if (!track.album.isNullOrBlank()) {
                                            append(" • ")
                                            append(track.album)
                                        }
                                    },
                                    color = Color.Gray,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (track.is_studio_audio) {
                                        Surface(
                                            shape = RoundedCornerShape(4.dp),
                                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
                                        ) {
                                            Text(
                                                text = "✨ Studio",
                                                color = MaterialTheme.colorScheme.primary,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(6.dp))
                                    }
                                    if (track.duration > 0) {
                                        Text(
                                            text = "%d:%02d".format(track.duration / 60, track.duration % 60),
                                            color = Color.Gray,
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }

                            // Actions
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                // Preview / Stream
                                IconButton(onClick = {
                                    viewModel.clearSuggestions()
                                    val manager = playerManager
                                    if (isThisTrackPlaying && manager != null) {
                                        if (isPlaying) manager.pause() else manager.resume()
                                    } else {
                                        viewModel.playOrStreamSearchTrack(track)
                                    }
                                }) {
                                    Icon(
                                        imageVector = if (isThisTrackPlaying && isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                        contentDescription = "Preview/Stream",
                                        tint = if (isThisTrackPlaying) MaterialTheme.colorScheme.primary else Color.White
                                    )
                                }

                                // Download
                                IconButton(
                                    onClick = { viewModel.downloadYouTubeTrack(track) },
                                    enabled = !isDownloading && !isAlreadyDownloaded
                                ) {
                                    if (isDownloading) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(20.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    } else if (isAlreadyDownloaded) {
                                        Icon(
                                            imageVector = Icons.Default.Check,
                                            contentDescription = "Downloaded",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Default.Download,
                                            contentDescription = "Download",
                                            tint = Color.LightGray,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }

                                // Playlist Dropdown
                                val playlists by viewModel.allPlaylists.collectAsState()
                                var dropdownExpanded by remember { mutableStateOf(false) }
                                Box {
                                    IconButton(onClick = { dropdownExpanded = true }) {
                                        Icon(
                                            Icons.AutoMirrored.Filled.PlaylistAdd,
                                            contentDescription = "Add to Playlist",
                                            tint = Color.Gray
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = dropdownExpanded,
                                        onDismissRequest = { dropdownExpanded = false }
                                    ) {
                                        if (playlists.isEmpty()) {
                                            DropdownMenuItem(
                                                text = { Text("No Playlists Created") },
                                                onClick = { dropdownExpanded = false }
                                            )
                                        } else {
                                            playlists.forEach { playlist ->
                                                DropdownMenuItem(
                                                    text = { Text(playlist.name) },
                                                    onClick = {
                                                        viewModel.addSearchTrackToPlaylist(track, playlist.id)
                                                        dropdownExpanded = false
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (showDetailDialog) {
                        SearchDetailDialog(
                            track = track,
                            viewModel = viewModel,
                            onDismiss = { showDetailDialog = false }
                        )
                    }
                }
            }
        } else if (searchTab == MusicViewModel.SearchTab.ARTISTS && artistResults.isNotEmpty()) {
            // Artist Results List
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 80.dp)
            ) {
                items(artistResults, key = { it.id }) { artist ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                viewModel.openArtistDiscography(artist.id)
                            },
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF17171F)),
                        border = BorderStroke(1.dp, Color(0xFF22222C))
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (!artist.thumbnail.isNullOrBlank()) {
                                AsyncImage(
                                    model = ImageRequest.Builder(LocalContext.current)
                                        .data(artist.thumbnail)
                                        .crossfade(true)
                                        .build(),
                                    contentDescription = artist.name,
                                    modifier = Modifier
                                        .size(60.dp)
                                        .clip(CircleShape),
                                    contentScale = ContentScale.Crop
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(60.dp)
                                        .background(Color(0xFF242430), CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Default.Person,
                                        contentDescription = null,
                                        tint = Color.LightGray,
                                        modifier = Modifier.size(28.dp)
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.width(14.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = artist.name,
                                    color = Color.White,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = if (!artist.subscribers.isNullOrBlank()) artist.subscribers else "Official Artist • Discography",
                                    color = Color.Gray,
                                    fontSize = 12.sp
                                )
                            }

                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                                modifier = Modifier.clickable {
                                    viewModel.openArtistDiscography(artist.id)
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Explore",
                                        color = MaterialTheme.colorScheme.primary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                        contentDescription = "Explore",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // Discover / Quick Search State
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(modifier = Modifier.height(20.dp))

                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (searchTab == MusicViewModel.SearchTab.SONGS) Icons.Default.MusicNote else Icons.Default.Person,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(36.dp)
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = if (searchTab == MusicViewModel.SearchTab.SONGS) "Search Studio Music" else "Explore Artist Discographies",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = if (searchTab == MusicViewModel.SearchTab.SONGS)
                        "Find official album tracks with pure studio audio and zero video skits"
                    else
                        "Browse complete discographies, top songs, and full album tracklists",
                    color = Color.Gray,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 32.dp)
                )

                Spacer(modifier = Modifier.height(30.dp))

                // Quick Artist Suggestions
                Text(
                    text = "Popular Artists",
                    color = Color.LightGray,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp)
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Horizontal chips row 1 & 2
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    quickArtists.take(5).forEach { artistName ->
                        SuggestionChip(
                            onClick = {
                                updateQuery(artistName)
                                if (searchTab == MusicViewModel.SearchTab.SONGS) {
                                    viewModel.searchYouTube(artistName)
                                } else {
                                    viewModel.searchArtists(artistName)
                                }
                            },
                            label = { Text(artistName, color = Color.White, fontSize = 13.sp) },
                            colors = SuggestionChipDefaults.suggestionChipColors(
                                containerColor = Color(0xFF1E1E26)
                            ),
                            border = BorderStroke(1.dp, Color(0xFF2C2C38)),
                            shape = RoundedCornerShape(16.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    quickArtists.drop(5).forEach { artistName ->
                        SuggestionChip(
                            onClick = {
                                updateQuery(artistName)
                                if (searchTab == MusicViewModel.SearchTab.SONGS) {
                                    viewModel.searchYouTube(artistName)
                                } else {
                                    viewModel.searchArtists(artistName)
                                }
                            },
                            label = { Text(artistName, color = Color.White, fontSize = 13.sp) },
                            colors = SuggestionChipDefaults.suggestionChipColors(
                                containerColor = Color(0xFF1E1E26)
                            ),
                            border = BorderStroke(1.dp, Color(0xFF2C2C38)),
                            shape = RoundedCornerShape(16.dp)
                        )
                    }
                }
            }
        }
    }
}
