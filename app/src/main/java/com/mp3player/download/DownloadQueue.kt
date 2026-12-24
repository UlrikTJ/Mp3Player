package com.mp3player.download

import com.mp3player.data.dao.MusicDao
import com.mp3player.data.entity.PendingDownloadEntity
import com.mp3player.data.entity.SongEntity
import com.mp3player.data.network.ApiService
import com.mp3player.data.network.SearchTrackDto
import com.mp3player.queue.RetryQueue
import java.io.File

/** Downloads the songs waiting in the database. */
class DownloadQueue(
    private val dao: MusicDao,
    server: () -> ApiService?,
    private val download: suspend (ApiService, SearchTrackDto, album: String, folder: String?, into: SongEntity?) -> SongEntity,
    private val replaceAudio: suspend (ApiService, SongEntity, SearchTrackDto) -> Unit,
    onStatus: (Status) -> Unit = {},
    now: () -> Long = System::currentTimeMillis,
    pause: suspend (Long) -> Unit = realPause
) : RetryQueue<PendingDownloadEntity>(server, onStatus, now, pause) {
    override suspend fun next(now: Long) = dao.nextPendingDownload(now)
    override suspend fun nextRetryAt() = dao.nextDownloadRetryAt()
    override fun titleOf(item: PendingDownloadEntity) = item.title
    override fun attemptsOf(item: PendingDownloadEntity) = item.attempts
    override suspend fun markFailed(item: PendingDownloadEntity, attempts: Int, nextTryAt: Long, error: String) =
        dao.markDownloadFailed(item.id, attempts, nextTryAt, error)

    override suspend fun process(service: ApiService, item: PendingDownloadEntity) {
        if (item.songId != null) {
            val song = dao.getSongById(item.songId)
            when {
                song == null -> Unit // deleted in the meantime
                item.replaceAudio -> replaceAudio(service, song, findTrack(service, item))
                else -> restoreFile(service, item, song)
            }
            dao.markDownloadDone(item.id)
            return
        }
        val track = findTrack(service, item)
        val songId = TrackDownloader.findIn(dao.getAllSongsSync(), track)?.id
            ?: download(service, track, track.album ?: item.album ?: item.listName, item.folder, null).id
        dao.completeDownload(item, songId)
    }

    private suspend fun findTrack(service: ApiService, item: PendingDownloadEntity): SearchTrackDto =
        if (item.videoId != null) {
            SearchTrackDto(item.videoId, item.title, item.artist, 0, item.thumbnail.orEmpty(), album = item.album)
        } else {
            val match = TrackDownloader.pickStudioMatch(service.search(item.searchQuery ?: "${item.artist} ${item.title}", filter = "songs"))
                ?.takeIf { it.id.isNotBlank() } ?: throw NoSuchElementException("Not found on YouTube Music")
            match.copy(thumbnail = match.thumbnail.ifBlank { item.thumbnail.orEmpty() })
        }

    private suspend fun restoreFile(service: ApiService, item: PendingDownloadEntity, song: SongEntity) {
        val videoId = item.videoId ?: song.youtubeVideoId
        if (videoId != null && !File(song.filePath).exists()) {
            val track = SearchTrackDto(videoId, song.title, song.artist, 0, item.thumbnail.orEmpty(), album = song.album)
            download(service, track, song.album, item.folder, song)
        }
    }
}
