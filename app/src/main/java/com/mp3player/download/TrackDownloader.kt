package com.mp3player.download

import android.content.Context
import android.media.MediaMetadataRetriever
import android.os.Environment
import com.mp3player.data.dao.MusicDao
import com.mp3player.data.entity.IgnoredFileEntity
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

    private class Audio(val file: File, val replayGainDb: Float)

    /** Saves the audio of [dto] in the file given by [target]. Throws when anything goes wrong; no half file is left behind. */
    private suspend fun fetch(
        service: ApiService, dto: SearchTrackDto, album: String, target: () -> File
    ): Audio = withContext(Dispatchers.IO) {
        val response = service.downloadTrack(
            DownloadRequestDto(video_id = dto.id, title = dto.title, artist = dto.uploader, album = album, thumbnail_url = dto.thumbnail)
        )
        val body = response.body() ?: throw IOException("Server answered ${response.code()}")
        body.use {
            val file = target()
            val partFile = File(file.parentFile, "${file.name}.part") // renamed once complete, so a scan never picks up half a download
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
                // Renaming replaces an older file in one step, so a failure never loses it
                if (partFile.length() == 0L || !partFile.renameTo(file)) throw IOException("The file could not be saved")
            } finally {
                partFile.delete()
            }
            Audio(file, response.headers()["X-ReplayGain-Db"]?.toFloatOrNull() ?: 0.0f)
        }
    }

    private fun musicDir(context: Context) = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir

    /** Downloads [dto] and adds it to the library, or gives [into] its file back. */
    suspend fun download(
        context: Context,
        service: ApiService,
        dao: MusicDao,
        dto: SearchTrackDto,
        album: String,
        subFolder: String?,
        into: SongEntity? = null
    ): SongEntity {
        val cleanedTitle = TitleCleaner.clean(dto.title, dto.uploader)
        val audio = fetch(service, dto, album) {
            val targetDir = if (subFolder.isNullOrBlank()) musicDir(context) else File(musicDir(context), subFolder).apply { mkdirs() }
            val safeName = cleanedTitle.replace(Regex("[^a-zA-Z0-9\\-_ ]"), "").trim().replace(" ", "_").ifBlank { "track" }
            File(targetDir, "${safeName}_${System.currentTimeMillis()}.mp3")
        }
        val path = audio.file.absolutePath
        val duration = withContext(Dispatchers.IO) { readDuration(path) }
        if (into != null) {
            dao.updateSongFile(into.id, path, duration, audio.replayGainDb)
            return into.copy(filePath = path, durationMs = duration, replayGainDb = audio.replayGainDb)
        }
        val song = SongEntity(
            title = cleanedTitle.ifBlank { dto.title },
            artist = dto.uploader,
            album = album,
            filePath = path,
            artworkPath = dto.thumbnail,
            durationMs = duration,
            source = "LOCAL",
            youtubeVideoId = dto.id,
            replayGainDb = audio.replayGainDb
        )
        return song.copy(id = dao.insertSong(song).toInt())
    }

    /** Gives [song] the audio, title and cover of [dto]. Its place in playlists and its statistics stay. */
    suspend fun replaceAudio(context: Context, service: ApiService, dao: MusicDao, song: SongEntity, dto: SearchTrackDto): SongEntity {
        // Android only lets the app overwrite its own files, so other songs get a new file in the app's folder
        val oldFile = File(song.filePath)
        val ownsOldFile = oldFile.canonicalPath.startsWith(musicDir(context).canonicalPath + File.separator)
        val audio = fetch(service, dto, dto.album ?: song.album) {
            if (ownsOldFile) File(oldFile.parentFile, "${oldFile.nameWithoutExtension}.mp3").also { it.parentFile?.mkdirs() }
            else File(musicDir(context), "${oldFile.nameWithoutExtension}_${System.currentTimeMillis()}.mp3")
        }
        val duration = withContext(Dispatchers.IO) { readDuration(audio.file.absolutePath) }
        val current = dao.getSongById(song.id) ?: song
        val updated = current.copy(
            title = dto.title,
            artist = dto.uploader,
            album = dto.album ?: current.album,
            filePath = audio.file.absolutePath,
            durationMs = duration.takeIf { it > 0 } ?: (dto.duration * 1000L),
            youtubeVideoId = dto.id,
            artworkPath = dto.thumbnail.ifBlank { current.artworkPath },
            replayGainDb = audio.replayGainDb
        )
        dao.replaceSongAudio(updated)
        if (!ownsOldFile) dao.insertIgnoredFile(IgnoredFileEntity(filePath = song.filePath)) // keep scans from re-adding it
        else if (audio.file != oldFile) oldFile.delete()
        return updated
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
