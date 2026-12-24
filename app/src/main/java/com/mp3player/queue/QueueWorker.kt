package com.mp3player.queue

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
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mp3player.MainActivity
import com.mp3player.Mp3PlayerApp
import com.mp3player.R
import com.mp3player.data.dao.MusicDao
import com.mp3player.data.database.AppDatabase
import com.mp3player.data.network.ApiService
import com.mp3player.data.network.ServerAddress
import com.mp3player.ui.viewmodel.MusicViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Starts and stops one kind of [QueueWorker], and tells what it is doing. */
abstract class QueueControl(
    private val worker: Class<out QueueWorker>,
    private val work: String,
    val channelName: String,
    val progressId: Int,
    val resultId: Int
) {
    val channel: String get() = work
    internal val oneAtATime = Mutex()

    @Volatile
    internal var runsInForeground = false

    internal val currentStatus = MutableStateFlow<RetryQueue.Status?>(null)

    /** What the queue is doing; null while it is not running. */
    val status: StateFlow<RetryQueue.Status?> = currentStatus

    abstract suspend fun hasWork(dao: MusicDao): Boolean

    /** Starts working through the queue. Call while the app is visible, or Android may postpone it. */
    fun start(context: Context) {
        val request = OneTimeWorkRequest.Builder(worker)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        // A running queue picks up new songs itself; the extra run covers the moment in which it ends
        val policy = if (runsInForeground) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
        WorkManager.getInstance(context).enqueueUniqueWork(work, policy, request)
    }

    /** Goes on with songs left over from earlier, unless that is already happening. */
    suspend fun resume(context: Context) {
        if (!runsInForeground && hasWork(AppDatabase.getDatabase(context).musicDao())) start(context)
    }

    fun stop(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(work)
    }
}

/** Runs a [RetryQueue] with a notification, which keeps Android from stopping it while the phone sleeps. */
abstract class QueueWorker(
    context: Context,
    params: WorkerParameters,
    private val control: QueueControl
) : CoroutineWorker(context, params) {
    protected class Progress(val done: Int, val failed: Int, val total: Int)

    private val notifications = context.getSystemService(NotificationManager::class.java)
    protected val dao = AppDatabase.getDatabase(context).musicDao()

    protected abstract val runningText: String
    protected abstract val finishedText: String
    protected abstract fun resultText(progress: Progress): String
    protected abstract fun createQueue(server: () -> ApiService?, onStatus: (RetryQueue.Status) -> Unit): RetryQueue<*>
    protected abstract suspend fun progress(): Progress
    protected abstract suspend fun deleteFinished()

    override suspend fun doWork(): Result = control.oneAtATime.withLock {
        if (!control.hasWork(dao)) return Result.success()
        notifications.createNotificationChannel(
            NotificationChannel(control.channel, control.channelName, NotificationManager.IMPORTANCE_LOW)
        )
        try {
            setForeground(foregroundInfo(progressNotification(null, Progress(0, 0, 0))))
            control.runsInForeground = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Android does not allow this when the work resumes by itself; it then gets a few minutes at a time
            e.printStackTrace()
        }
        try {
            val outcome = coroutineScope {
                val updates = launch {
                    control.status.collect { notifications.notify(control.progressId, progressNotification(it, progress())) }
                }
                try {
                    createQueue(::connect) { control.currentStatus.value = it }.run()
                } finally {
                    updates.cancel()
                }
            }
            if (outcome == RetryQueue.Outcome.SERVER_UNREACHABLE) return Result.retry()
            val progress = progress()
            if (progress.failed == 0) deleteFinished() // otherwise the app keeps showing how it went
            notifications.notify(
                control.resultId,
                builder().setContentTitle(finishedText).setContentText(resultText(progress)).setAutoCancel(true).build()
            )
            Result.success()
        } finally {
            control.runsInForeground = false
            control.currentStatus.value = null
        }
    }

    private fun connect(): ApiService? {
        val address = applicationContext.getSharedPreferences("Mp3PlayerPrefs", Context.MODE_PRIVATE)
            .getString("server_ip", null) ?: MusicViewModel.DEFAULT_SERVER_IP
        return ServerAddress.toBaseUrl(address)?.let { ApiService.getInstance(it) }
    }

    /** Runs [action] with the open player, if there is one. */
    protected suspend fun withPlayer(action: MusicViewModel.() -> Unit) = withContext(Dispatchers.Main) {
        (applicationContext as? Mp3PlayerApp)?.activeViewModel?.action()
    }

    private fun foregroundInfo(notification: Notification) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(control.progressId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(control.progressId, notification)

    private fun progressNotification(status: RetryQueue.Status?, progress: Progress): Notification =
        builder()
            .setContentTitle(if (progress.total == 0) runningText else "$runningText: ${progress.done} of ${progress.total}")
            .setContentText(
                if (status?.waitingForServer == true) "Waiting for the server" else status?.currentTitle ?: "Trying failed songs again soon"
            )
            .setProgress(progress.total, progress.done, progress.total == 0)
            .setOngoing(true)
            .build()

    private fun builder() = NotificationCompat.Builder(applicationContext, control.channel)
        .setSmallIcon(R.drawable.ic_music_note)
        .setOnlyAlertOnce(true)
        .setContentIntent(
            PendingIntent.getActivity(
                applicationContext, 0, Intent(applicationContext, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
        )
}
