package com.mp3player.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mp3player.MainActivity
import com.mp3player.Mp3PlayerApp
import com.mp3player.R
import com.mp3player.data.database.AppDatabase
import com.mp3player.data.network.ApiService
import com.mp3player.data.network.ServerAddress
import com.mp3player.ui.viewmodel.MusicViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Runs the [DownloadQueue] with a notification, which keeps Android from stopping it while the phone sleeps. */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val dao = AppDatabase.getDatabase(context).musicDao()

    override suspend fun doWork(): Result = oneAtATime.withLock {
        if (dao.nextDownloadRetryAt() == null) return Result.success()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW)
        )
        try {
            setForeground(foregroundInfo(progressNotification(null, 0, 0)))
            runsInForeground = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Android does not allow this when the work resumes by itself; it then gets a few minutes at a time
            e.printStackTrace()
        }
        try {
            val outcome = coroutineScope {
                val updates = launch { showProgress() }
                try {
                    DownloadQueue(dao, ::connect, ::download, { _status.value = it }).run()
                } finally {
                    updates.cancel()
                }
            }
            if (outcome == DownloadQueue.Outcome.SERVER_UNREACHABLE) return Result.retry()
            finish()
            Result.success()
        } finally {
            runsInForeground = false
            _status.value = null
        }
    }

    private fun connect(): ApiService? {
        val address = applicationContext.getSharedPreferences("Mp3PlayerPrefs", Context.MODE_PRIVATE)
            .getString("server_ip", null) ?: MusicViewModel.DEFAULT_SERVER_IP
        return ServerAddress.toBaseUrl(address)?.let { ApiService.getInstance(it) }
    }

    private suspend fun download(
        service: ApiService, track: com.mp3player.data.network.SearchTrackDto, album: String, folder: String?
    ) = TrackDownloader.download(applicationContext, service, dao, track, album, folder).also { song ->
        withContext(Dispatchers.Main) { (applicationContext as? Mp3PlayerApp)?.activeViewModel?.adoptLibrarySong(song) }
    }

    private suspend fun showProgress() {
        status.collect { status ->
            val all = dao.getPendingDownloads()
            notifications.notify(PROGRESS_ID, progressNotification(status, all.count { it.done }, all.size))
        }
    }

    private suspend fun finish() {
        val all = dao.getPendingDownloads()
        val failed = all.count { it.hasFailed }
        if (failed == 0) dao.deleteFinishedDownloads() // otherwise the app keeps showing how it went
        val text = if (failed == 0) "${all.size} songs are ready" else "${all.size - failed} songs are ready, $failed could not be downloaded"
        notifications.notify(RESULT_ID, builder().setContentTitle("Downloads finished").setContentText(text).setAutoCancel(true).build())
    }

    private fun foregroundInfo(notification: Notification) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(PROGRESS_ID, notification)

    private fun progressNotification(status: DownloadQueue.Status?, done: Int, total: Int): Notification =
        builder()
            .setContentTitle(if (total == 0) "Downloading songs" else "Downloading songs: $done of $total")
            .setContentText(
                if (status?.waitingForServer == true) "Waiting for the server" else status?.currentTitle ?: "Trying failed songs again soon"
            )
            .setProgress(total, done, total == 0)
            .setOngoing(true)
            .build()

    private fun builder() = NotificationCompat.Builder(applicationContext, CHANNEL)
        .setSmallIcon(R.drawable.ic_music_note)
        .setOnlyAlertOnce(true)
        .setContentIntent(
            PendingIntent.getActivity(
                applicationContext, 0, Intent(applicationContext, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
        )

    companion object {
        private const val WORK = "downloads"
        private const val CHANNEL = "downloads"
        private const val PROGRESS_ID = 4201
        private const val RESULT_ID = 4202
        private val oneAtATime = Mutex()

        @Volatile
        private var runsInForeground = false

        private val _status = MutableStateFlow<DownloadQueue.Status?>(null)

        /** What the queue is doing; null while it is not running. */
        val status: StateFlow<DownloadQueue.Status?> = _status

        /** Starts working through the queue. Call while the app is visible, or Android may postpone it. */
        fun start(context: Context) {
            val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            // A running queue picks up new songs itself; the extra run covers the moment in which it ends
            val policy = if (runsInForeground) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, policy, request)
        }

        /** Goes on with songs left over from earlier, unless that is already happening. */
        suspend fun resume(context: Context) {
            if (!runsInForeground && AppDatabase.getDatabase(context).musicDao().nextDownloadRetryAt() != null) start(context)
        }

        fun stop(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK)
        }
    }
}
