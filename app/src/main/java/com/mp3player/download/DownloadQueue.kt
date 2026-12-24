package com.mp3player.download

import com.mp3player.data.dao.MusicDao
import com.mp3player.data.entity.PendingDownloadEntity
import com.mp3player.data.entity.SongEntity
import com.mp3player.data.network.ApiService
import com.mp3player.data.network.SearchTrackDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Works through the songs waiting in the database. A song that fails is tried again later while the others go on.
 * Without a connection to the server the queue waits, because that is not the fault of any song.
 */
class DownloadQueue(
    private val dao: MusicDao,
    private val server: () -> ApiService?,
    private val download: suspend (ApiService, SearchTrackDto, album: String, folder: String?) -> SongEntity,
    private val onStatus: (Status) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) }
) {
    data class Status(val currentTitle: String?, val waitingForServer: Boolean = false)

    enum class Outcome { FINISHED, SERVER_UNREACHABLE }

    suspend fun run(): Outcome {
        var waitedMs = 0L
        var failuresInARow = 0
        while (true) {
            val next = dao.nextPendingDownload(now())
            if (next == null) {
                val retryAt = dao.nextDownloadRetryAt() ?: return Outcome.FINISHED
                onStatus(Status(null))
                pause((retryAt - now()).coerceIn(500L, 30_000L)) // in short steps, as songs may be added meanwhile
                continue
            }
            onStatus(Status(next.title))
            try {
                process(next)
                failuresInARow = 0
                waitedMs = 0L
                pause(BETWEEN_SONGS_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isServerReachable()) {
                    if (waitedMs >= LONGEST_WAIT_MS) return Outcome.SERVER_UNREACHABLE
                    onStatus(Status(next.title, waitingForServer = true))
                    val wait = (waitedMs / 2).coerceIn(5_000L, 60_000L)
                    pause(wait)
                    waitedMs += wait
                    continue
                }
                waitedMs = 0L
                val retryIn = RETRY_AFTER_MS[next.attempts.coerceIn(RETRY_AFTER_MS.indices)]
                dao.markDownloadFailed(next.id, now() + retryIn, e.message?.take(200) ?: e.javaClass.simpleName)
                // When everything fails, YouTube or the server probably needs a break
                if (++failuresInARow >= 5) pause(60_000L)
            }
        }
    }

    private suspend fun process(item: PendingDownloadEntity) {
        val service = server() ?: throw IOException("No server address")
        val track = if (item.videoId != null) {
            SearchTrackDto(item.videoId, item.title, item.artist, 0, item.thumbnail.orEmpty(), album = item.album)
        } else {
            val match = TrackDownloader.pickStudioMatch(service.search(item.searchQuery ?: "${item.artist} ${item.title}", filter = "songs"))
                ?.takeIf { it.id.isNotBlank() } ?: throw NoSuchElementException("Not found on YouTube Music")
            match.copy(thumbnail = match.thumbnail.ifBlank { item.thumbnail.orEmpty() })
        }
        val songId = TrackDownloader.findIn(dao.getAllSongsSync(), track)?.id
            ?: download(service, track, track.album ?: item.album ?: item.listName, item.folder).id
        dao.completeDownload(item, songId)
    }

    private suspend fun isServerReachable(): Boolean = try {
        withTimeoutOrNull(15_000L) { server()?.ping() } != null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    companion object {
        const val BETWEEN_SONGS_MS = 1_000L
        const val LONGEST_WAIT_MS = 30 * 60_000L
        private val RETRY_AFTER_MS = longArrayOf(30_000L, 2 * 60_000L, 5 * 60_000L, 10 * 60_000L, 20 * 60_000L)
    }
}
