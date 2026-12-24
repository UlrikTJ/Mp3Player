package com.mp3player.download

import android.content.Context
import android.media.MediaMetadataRetriever
import android.os.Environment
import com.mp3player.data.dao.MusicDao
import com.mp3player.data.entity.SongEntity
import com.mp3player.data.network.ApiService
import com.mp3player.data.network.DownloadRequestDto
import com.mp3player.data.network.SearchTrackDto
import com.mp3player.util.TitleCleaner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Finds tracks and downloads them into the library. */
object TrackDownloader {
    private val liveRegex = Regex("(?i)\\b(live|live\\s+performance|live\\s+at|live\\s+in|concert|tour)\\b")

    fun isLive(title: String) = liveRegex.containsMatchIn(title)

    /** Prefers studio versions over live recordings and music videos. */
    fun pickStudioMatch(results: List<SearchTrackDto>): SearchTrackDto? =
        results.firstOrNull { it.is_studio_audio && !it.is_likely_music_video && !isLive(it.title) }
            ?: results.firstOrNull { !it.is_likely_music_video && !isLive(it.title) }
            ?: results.firstOrNull { it.is_studio_audio }
            ?: results.firstOrNull { !it.is_likely_music_video }
            ?: results.firstOrNull()

    /** The library copy of an online track: same video, or exactly the same title and artist. */
    fun findIn(songs: List<SongEntity>, dto: SearchTrackDto): SongEntity? {
        val cleanTitle = TitleCleaner.clean(dto.title, dto.uploader)
        return songs.firstOrNull { dto.id.isNotBlank() && it.youtubeVideoId == dto.id }
            ?: songs.firstOrNull {
                it.artist.equals(dto.uploader, ignoreCase = true) &&
                    (it.title.equals(dto.title, ignoreCase = true) || it.title.equals(cleanTitle, ignoreCase = true))
            }
    }

    fun folderName(name: String): String =
        name.replace(Regex("[^a-zA-Z0-9\\-_ ]"), "").trim().replace(" ", "_").ifBlank { "Imported_Playlist" }

    /** Downloads [dto] and adds it to the library, or gives [into] its file back. Throws when anything goes wrong; no half file is left behind. */
    suspend fun download(
        context: Context,
        service: ApiService,
        dao: MusicDao,
        dto: SearchTrackDto,
        album: String,
        subFolder: String?,
        into: SongEntity? = null,
        onReceiving: () -> Unit = {}
    ): SongEntity = withContext(Dispatchers.IO) {
        val response = service.downloadTrack(
            DownloadRequestDto(video_id = dto.id, title = dto.title, artist = dto.uploader, album = album, thumbnail_url = dto.thumbnail)
        )
        val body = response.body() ?: throw IOException("Server answered ${response.code()}")
        onReceiving()
        body.use {
            val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
            val targetDir = if (subFolder.isNullOrBlank()) baseDir else File(baseDir, subFolder).apply { mkdirs() }
            val cleanedTitle = TitleCleaner.clean(dto.title, dto.uploader)
            val safeName = cleanedTitle.replace(Regex("[^a-zA-Z0-9\\-_ ]"), "").trim().replace(" ", "_").ifBlank { "track" }
            val mp3File = File(targetDir, "${safeName}_${System.currentTimeMillis()}.mp3")
            val partFile = File(targetDir, "${mp3File.name}.part") // renamed once complete, so a scan never picks up half a download
            try {
                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
                if (partFile.length() == 0L || !partFile.renameTo(mp3File)) throw IOException("The file could not be saved")
            } finally {
                partFile.delete()
            }
            val song = SongEntity(
                title = cleanedTitle.ifBlank { dto.title },
                artist = dto.uploader,
                album = album,
                filePath = mp3File.absolutePath,
                artworkPath = dto.thumbnail,
                durationMs = readDuration(mp3File.absolutePath),
                source = "LOCAL",
                youtubeVideoId = dto.id,
                replayGainDb = response.headers()["X-ReplayGain-Db"]?.toFloatOrNull() ?: 0.0f
            )
            if (into != null) {
                dao.updateSongFile(into.id, song.filePath, song.durationMs, song.replayGainDb)
                into.copy(filePath = song.filePath, durationMs = song.durationMs, replayGainDb = song.replayGainDb)
            } else song.copy(id = dao.insertSong(song).toInt())
        }
    }

    fun readDuration(filePath: String): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(filePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }
}
