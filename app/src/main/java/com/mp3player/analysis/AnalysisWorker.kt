package com.mp3player.analysis

import android.content.Context
import androidx.work.WorkerParameters
import com.mp3player.data.dao.MusicDao
import com.mp3player.data.dao.QueuedAnalysis
import com.mp3player.data.entity.SongEntity
import com.mp3player.data.network.ApiService
import com.mp3player.queue.QueueControl
import com.mp3player.queue.QueueWorker
import com.mp3player.queue.RetryQueue

/** Analyses the songs waiting in the database, one after the other. */
class AnalysisQueue(
    private val dao: MusicDao,
    server: () -> ApiService?,
    private val analyze: suspend (ApiService, SongEntity) -> Unit,
    onStatus: (Status) -> Unit = {},
    now: () -> Long = System::currentTimeMillis,
    pause: suspend (Long) -> Unit = realPause
) : RetryQueue<QueuedAnalysis>(server, onStatus, now, pause) {
    override suspend fun next(now: Long) = dao.nextPendingAnalysis(now)
    override suspend fun nextRetryAt() = dao.nextAnalysisRetryAt()
    override fun titleOf(item: QueuedAnalysis) = item.title
    override fun attemptsOf(item: QueuedAnalysis) = item.attempts
    override suspend fun markFailed(item: QueuedAnalysis, attempts: Int, nextTryAt: Long, error: String) =
        dao.markAnalysisFailed(item.songId, attempts, nextTryAt, error)

    override suspend fun process(service: ApiService, item: QueuedAnalysis) {
        // Things may have changed since the song was queued, e.g. the user analysed it and chose parts
        val isWanted = dao.getPartRulesForSong(item.songId).isEmpty() &&
            dao.getSectionsForSong(item.songId).none { SongAnalyzer.isUpToDate(it.analysisTier) }
        val song = if (isWanted) dao.getSongById(item.songId) else null
        if (song != null) analyze(service, song)
        dao.markAnalysisDone(item.songId)
    }
}

/** Runs the [AnalysisQueue] in the background. */
class AnalysisWorker(context: Context, params: WorkerParameters) : QueueWorker(context, params, AnalysisWorker) {
    override val runningText = "Finding song parts"
    override val finishedText = "Song parts are ready"

    override fun resultText(progress: Progress) =
        if (progress.failed == 0) "${progress.total} songs were analysed"
        else "${progress.total - progress.failed} songs were analysed, ${progress.failed} could not be"

    override fun createQueue(server: () -> ApiService?, onStatus: (RetryQueue.Status) -> Unit) = AnalysisQueue(
        dao, server,
        analyze = { service, song ->
            SongAnalyzer.analyze(dao, service, song, deep = true)
            withPlayer { if (currentPlayingSong.value?.id == song.id) updateActiveSegmentsForCurrentSong() }
        },
        onStatus = onStatus
    )

    override suspend fun progress(): Progress {
        val all = dao.getPendingAnalyses()
        return Progress(all.count { it.done }, all.count { it.hasFailed }, all.size)
    }

    override suspend fun deleteFinished() = dao.deleteFinishedAnalyses()

    companion object : QueueControl(AnalysisWorker::class.java, "analysis", "Song analysis", 4203, 4204) {
        override suspend fun hasWork(dao: MusicDao) = dao.nextAnalysisRetryAt() != null
    }
}
