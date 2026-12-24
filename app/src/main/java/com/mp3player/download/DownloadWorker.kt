package com.mp3player.download

import android.content.Context
import androidx.work.WorkerParameters
import com.mp3player.data.dao.MusicDao
import com.mp3player.data.network.ApiService
import com.mp3player.queue.QueueControl
import com.mp3player.queue.QueueWorker
import com.mp3player.queue.RetryQueue

/** Runs the [DownloadQueue] in the background. */
class DownloadWorker(context: Context, params: WorkerParameters) : QueueWorker(context, params, DownloadWorker) {
    override val runningText = "Downloading songs"
    override val finishedText = "Downloads finished"

    override fun resultText(progress: Progress) =
        when {
            progress.failed > 0 -> "${progress.total - progress.failed} of ${progress.total} songs are ready, ${progress.failed} could not be downloaded"
            progress.total == 1 -> "The song is ready"
            else -> "${progress.total} songs are ready"
        }

    override fun createQueue(server: () -> ApiService?, onStatus: (RetryQueue.Status) -> Unit) = DownloadQueue(
        dao, server,
        download = { service, track, album, folder, into ->
            TrackDownloader.download(applicationContext, service, dao, track, album, folder, into).also { song ->
                withPlayer { adoptLibrarySong(song) }
            }
        },
        replaceAudio = { service, song, track ->
            val updated = TrackDownloader.replaceAudio(applicationContext, service, dao, song, track)
            withPlayer { onAudioReplaced(updated) }
        },
        onStatus = onStatus
    )

    override suspend fun progress(): Progress {
        val all = dao.getPendingDownloads()
        return Progress(all.count { it.done }, all.count { it.hasFailed }, all.size)
    }

    override suspend fun deleteFinished() = dao.deleteFinishedDownloads()

    companion object : QueueControl(DownloadWorker::class.java, "downloads", "Downloads", 4201, 4202) {
        override suspend fun hasWork(dao: MusicDao) = dao.nextDownloadRetryAt() != null
    }
}
