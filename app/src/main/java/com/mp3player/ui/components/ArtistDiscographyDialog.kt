package com.mp3player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.mp3player.data.entity.SongEntity
import com.mp3player.data.network.AlbumDetailDto
import com.mp3player.data.network.AlbumSummaryDto
import com.mp3player.data.network.ArtistDetailDto
import com.mp3player.data.network.SearchTrackDto
import com.mp3player.ui.viewmodel.MusicViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArtistDiscographyDialog(
    viewModel: MusicViewModel,
    onDismiss: () -> Unit
) {
    val artistDetail by viewModel.currentArtistDetail.collectAsState()
    val albumDetail by viewModel.currentAlbumDetail.collectAsState()
    val isArtistLoading by viewModel.isArtistLoading.collectAsState()
    val isAlbumLoading by viewModel.isAlbumLoading.collectAsState()
    val downloads by viewModel.downloadProgress.collectAsState()
    val playerManager by viewModel.playerManager.collectAsState()
    val currentSong = playerManager?.currentPlayingSong?.collectAsState(null)?.value
    val isPlaying = playerManager?.isPlaying?.collectAsState(false)?.value ?: false
    val context = LocalContext.current

    Dialog(
        onDismissRequest = {
            if (albumDetail != null || isAlbumLoading) {
                viewModel.closeAlbumDetail()
            } else {
                onDismiss()
            }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 24.dp),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Top App Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (albumDetail != null || isAlbumLoading) {
                        IconButton(onClick = { viewModel.closeAlbumDetail() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to Artist", tint = Color.White)
                        }
                    } else {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
                        }
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (albumDetail != null) albumDetail?.title ?: "Album" else artistDetail?.name ?: "Artist Discography",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }

                HorizontalDivider(color = Color.DarkGray.copy(alpha = 0.5f))

                if (isArtistLoading || isAlbumLoading) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                text = if (isAlbumLoading) "Loading album tracklist..." else "Fetching artist discography...",
                                color = Color.Gray,
                                fontSize = 14.sp
                            )
                        }
                    }
                } else if (albumDetail != null) {
                    // ALBUM TRACKLIST VIEW
                    AlbumTracklistView(
                        album = albumDetail!!,
                        viewModel = viewModel,
                        downloads = downloads,
                        currentSong = currentSong,
                        isPlaying = isPlaying
                    )
                } else if (artistDetail != null) {
                    // ARTIST OVERVIEW
                    ArtistOverviewView(
                        artist = artistDetail!!,
                        viewModel = viewModel,
                        downloads = downloads,
                        currentSong = currentSong,
                        isPlaying = isPlaying
                    )
                }
            }
        }
    }
}

/** True when [track] is what is playing, whether it is streamed or its downloaded copy is used. */
@Composable
private fun isCurrentTrack(track: SearchTrackDto, currentSong: SongEntity?, viewModel: MusicViewModel): Boolean {
    val librarySongs by viewModel.allSongs.collectAsState()
    val librarySong = remember(track, librarySongs) { viewModel.findInLibrary(track) }
    if (currentSong == null) return false
    return (track.id.isNotEmpty() && currentSong.youtubeVideoId == track.id) ||
        (librarySong != null && currentSong.id == librarySong.id)
}

private fun togglePlayback(track: SearchTrackDto, isCurrentPlaying: Boolean, isPlaying: Boolean, viewModel: MusicViewModel) {
    val manager = viewModel.playerManager.value
    if (isCurrentPlaying && manager != null) {
        if (isPlaying) manager.pause() else manager.resume()
    } else {
        viewModel.playOrStreamSearchTrack(track)
    }
}

@Composable
private fun ArtistOverviewView(
    artist: ArtistDetailDto,
    viewModel: MusicViewModel,
    downloads: Map<String, Float>,
    currentSong: SongEntity?,
    isPlaying: Boolean
) {
    val context = LocalContext.current
    val topSongs = remember(artist) { artist.top_songs.distinctBy { it.id } }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 80.dp)
    ) {
        // Artist Banner
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (!artist.thumbnail.isNullOrBlank()) {
                    val imgReq = remember(artist.thumbnail) {
                        ImageRequest.Builder(context)
                            .data(artist.thumbnail)
                            .size(200, 200)
                            .crossfade(true)
                            .build()
                    }
                    AsyncImage(
                        model = imgReq,
                        contentDescription = artist.name,
                        modifier = Modifier
                            .size(110.dp)
                            .clip(CircleShape),
                        contentScale = ContentScale.Crop
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }
                Text(
                    text = artist.name,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = "Official Artist • Discography",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        // Top Songs Section
        if (topSongs.isNotEmpty()) {
            item {
                Text(
                    text = "🔥 Top Songs",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                )
            }

            items(topSongs, key = { it.id }) { track ->
                ArtistSongRow(
                    track = track,
                    viewModel = viewModel,
                    isDownloading = downloads.containsKey(track.id),
                    isCurrentPlaying = isCurrentTrack(track, currentSong, viewModel),
                    isPlaying = isPlaying
                )
            }
        }

        // Albums Section
        if (artist.albums.isNotEmpty()) {
            item {
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "💿 Albums (${artist.albums.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    artist.albums.forEach { album ->
                        AlbumCard(album = album, onClick = { viewModel.openAlbumDetail(album.id) })
                    }
                }
            }
        }

        // Singles Section
        if (artist.singles.isNotEmpty()) {
            item {
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "🎵 Singles & EPs (${artist.singles.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    artist.singles.forEach { single ->
                        AlbumCard(album = single, onClick = { viewModel.openAlbumDetail(single.id) })
                    }
                }
            }
        }
    }
}

@Composable
private fun AlbumCard(
    album: AlbumSummaryDto,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    Card(
        modifier = Modifier
            .width(130.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            if (!album.thumbnail.isNullOrBlank()) {
                val imgReq = remember(album.thumbnail) {
                    ImageRequest.Builder(context)
                        .data(album.thumbnail)
                        .size(180, 180)
                        .crossfade(false)
                        .build()
                }
                AsyncImage(
                    model = imgReq,
                    contentDescription = album.title,
                    modifier = Modifier
                        .size(114.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    contentScale = ContentScale.Crop
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(114.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.DarkGray),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Album, contentDescription = null, tint = Color.Gray, modifier = Modifier.size(36.dp))
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = album.title,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!album.year.isNullOrBlank()) {
                Text(
                    text = album.year,
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 11.sp
                )
            }
        }
    }
}

@Composable
private fun AlbumTracklistView(
    album: AlbumDetailDto,
    viewModel: MusicViewModel,
    downloads: Map<String, Float>,
    currentSong: SongEntity?,
    isPlaying: Boolean
) {
    val context = LocalContext.current

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 80.dp)
    ) {
        // Album Header
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!album.thumbnail.isNullOrBlank()) {
                    val imgReq = remember(album.thumbnail) {
                        ImageRequest.Builder(context)
                            .data(album.thumbnail)
                            .size(240, 240)
                            .crossfade(false)
                            .build()
                    }
                    AsyncImage(
                        model = imgReq,
                        contentDescription = album.title,
                        modifier = Modifier
                            .size(100.dp)
                            .clip(RoundedCornerShape(12.dp)),
                        contentScale = ContentScale.Crop
                    )
                }

                Spacer(modifier = Modifier.width(16.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = album.title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 2
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = album.artist ?: "Unknown Artist",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.LightGray
                    )
                    if (!album.year.isNullOrBlank()) {
                        Text(
                            text = "${album.year} • ${album.track_count} tracks",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.Gray
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = { viewModel.downloadEntireAlbum(album) },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, tint = Color.Black, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Download Album", color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            HorizontalDivider(color = Color.DarkGray.copy(alpha = 0.4f), modifier = Modifier.padding(horizontal = 16.dp))
            Spacer(modifier = Modifier.height(8.dp))
        }

        // Tracklist
        itemsIndexed(album.tracks, key = { index, track -> "${track.id}_$index" }) { index, track ->
            val isCurrentPlaying = isCurrentTrack(track, currentSong, viewModel)
            val isDownloading = downloads.containsKey(track.id)

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 3.dp),
                shape = RoundedCornerShape(8.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isCurrentPlaying) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surface
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { togglePlayback(track, isCurrentPlaying, isPlaying, viewModel) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${index + 1}",
                        color = if (isCurrentPlaying) MaterialTheme.colorScheme.primary else Color.Gray,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.width(28.dp)
                    )

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = track.title,
                            color = if (isCurrentPlaying) MaterialTheme.colorScheme.primary else Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (track.duration > 0) {
                            Text(
                                text = "%d:%02d".format(track.duration / 60, track.duration % 60),
                                color = Color.Gray,
                                fontSize = 11.sp
                            )
                        }
                    }

                    // Play/Pause Preview
                    IconButton(
                        onClick = { togglePlayback(track, isCurrentPlaying, isPlaying, viewModel) },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = if (isCurrentPlaying && isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isCurrentPlaying && isPlaying) "Pause" else "Play",
                            tint = if (isCurrentPlaying) MaterialTheme.colorScheme.primary else Color.LightGray
                        )
                    }

                    // Download Track
                    IconButton(
                        onClick = { viewModel.downloadYouTubeTrack(track) },
                        enabled = !isDownloading,
                        modifier = Modifier.size(36.dp)
                    ) {
                        if (isDownloading) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = "Download",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    // Add to Playlist
                    val playlists by viewModel.allPlaylists.collectAsState()
                    var playlistMenuExpanded by remember { mutableStateOf(false) }
                    Box {
                        IconButton(
                            onClick = { playlistMenuExpanded = true },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.PlaylistAdd,
                                contentDescription = "Add to Playlist",
                                tint = Color.LightGray
                            )
                        }
                        DropdownMenu(
                            expanded = playlistMenuExpanded,
                            onDismissRequest = { playlistMenuExpanded = false }
                        ) {
                            if (playlists.isEmpty()) {
                                DropdownMenuItem(
                                    text = { Text("No playlists available") },
                                    onClick = { playlistMenuExpanded = false }
                                )
                            } else {
                                playlists.forEach { playlist ->
                                    DropdownMenuItem(
                                        text = { Text(playlist.name) },
                                        onClick = {
                                            viewModel.addSearchTrackToPlaylist(track, playlist.id)
                                            playlistMenuExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistSongRow(
    track: SearchTrackDto,
    viewModel: MusicViewModel,
    isDownloading: Boolean,
    isCurrentPlaying: Boolean,
    isPlaying: Boolean
) {
    val context = LocalContext.current
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isCurrentPlaying) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surface
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { togglePlayback(track, isCurrentPlaying, isPlaying, viewModel) }
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (track.thumbnail.isNotEmpty()) {
                val imgReq = remember(track.thumbnail) {
                    ImageRequest.Builder(context)
                        .data(track.thumbnail)
                        .size(100, 100)
                        .crossfade(false)
                        .build()
                }
                AsyncImage(
                    model = imgReq,
                    contentDescription = null,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(6.dp)),
                    contentScale = ContentScale.Crop
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.DarkGray),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.MusicNote, contentDescription = null, tint = Color.LightGray)
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    color = if (isCurrentPlaying) MaterialTheme.colorScheme.primary else Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = track.album ?: track.uploader,
                    color = Color.Gray,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            IconButton(
                onClick = { togglePlayback(track, isCurrentPlaying, isPlaying, viewModel) },
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = if (isCurrentPlaying && isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (isCurrentPlaying && isPlaying) "Pause" else "Play",
                    tint = if (isCurrentPlaying) MaterialTheme.colorScheme.primary else Color.LightGray
                )
            }

            IconButton(
                onClick = { viewModel.downloadYouTubeTrack(track) },
                enabled = !isDownloading,
                modifier = Modifier.size(36.dp)
            ) {
                if (isDownloading) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        imageVector = Icons.Default.Download,
                        contentDescription = "Download",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            // Add to Playlist
            val playlists by viewModel.allPlaylists.collectAsState()
            var playlistMenuExpanded by remember { mutableStateOf(false) }
            Box {
                IconButton(
                    onClick = { playlistMenuExpanded = true },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.PlaylistAdd,
                        contentDescription = "Add to Playlist",
                        tint = Color.LightGray
                    )
                }
                DropdownMenu(
                    expanded = playlistMenuExpanded,
                    onDismissRequest = { playlistMenuExpanded = false }
                ) {
                    if (playlists.isEmpty()) {
                        DropdownMenuItem(
                            text = { Text("No playlists available") },
                            onClick = { playlistMenuExpanded = false }
                        )
                    } else {
                        playlists.forEach { playlist ->
                            DropdownMenuItem(
                                text = { Text(playlist.name) },
                                onClick = {
                                    viewModel.addSearchTrackToPlaylist(track, playlist.id)
                                    playlistMenuExpanded = false
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
