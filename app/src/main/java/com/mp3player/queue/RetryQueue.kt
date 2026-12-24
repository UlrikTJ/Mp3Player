package com.mp3player.queue

import com.mp3player.data.entity.PendingDownloadEntity
import com.mp3player.data.network.ApiService
import com.mp3player.data.network.WrongPasswordException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Trying the same song again cannot help. */
class HopelessException(message: String) : Exception(message)

/**
 * Works through songs waiting in the database. A song that fails is tried again later while the others go on.
 * Without a connection to the server the queue waits, because that is not the fault of any song.
 */
abstract class RetryQueue<T : Any>(
    private val server: () -> ApiService?,
    private val onStatus: (Status) -> Unit,
    private val now: () -> Long,
    private val pause: suspend (Long) -> Unit
) {
    data class Status(val currentTitle: String?, val waitingFor: String? = null)

    enum class Outcome { FINISHED, SERVER_UNREACHABLE }

    protected abstract suspend fun next(now: Long): T?
    protected abstract suspend fun nextRetryAt(): Long?
    protected abstract fun titleOf(item: T): String
    protected abstract fun attemptsOf(item: T): Int
    protected abstract suspend fun process(service: ApiService, item: T)
    protected abstract suspend fun markFailed(item: T, attempts: Int, nextTryAt: Long, error: String)

    suspend fun run(): Outcome {
        var waitedMs = 0L
        var failuresInARow = 0
        while (true) {
            val next = next(now())
            if (next == null) {
                val retryAt = nextRetryAt() ?: return Outcome.FINISHED
                onStatus(Status(null))
                pause((retryAt - now()).coerceIn(500L, 30_000L)) // in short steps, as songs may be added meanwhile
                continue
            }
            onStatus(Status(titleOf(next)))
            try {
                process(server() ?: throw IOException("No server address"), next)
                failuresInARow = 0
                waitedMs = 0L
                pause(BETWEEN_SONGS_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: HopelessException) {
                markFailed(next, PendingDownloadEntity.MAX_ATTEMPTS, 0L, e.message.orEmpty())
            } catch (e: Exception) {
                val problem = connectionProblem()
                if (problem != null) {
                    if (waitedMs >= LONGEST_WAIT_MS) return Outcome.SERVER_UNREACHABLE
                    onStatus(Status(titleOf(next), waitingFor = problem))
                    val wait = (waitedMs / 2).coerceIn(5_000L, 60_000L)
                    pause(wait)
                    waitedMs += wait
                    continue
                }
                waitedMs = 0L
                val attempts = attemptsOf(next)
                val retryIn = RETRY_AFTER_MS[attempts.coerceIn(RETRY_AFTER_MS.indices)]
                markFailed(next, attempts + 1, now() + retryIn, e.message?.take(200) ?: e.javaClass.simpleName)
                // When everything fails, YouTube or the server probably needs a break
                if (++failuresInARow >= 5) pause(60_000L)
            }
        }
    }

    /** Why the server cannot be used right now; null when it can. */
    private suspend fun connectionProblem(): String? = try {
        if (withTimeoutOrNull(15_000L) { server()?.ping() } != null) null else NO_SERVER
    } catch (e: CancellationException) {
        throw e
    } catch (e: WrongPasswordException) {
        e.message
    } catch (e: Exception) {
        NO_SERVER
    }

    companion object {
        private const val NO_SERVER = "Waiting for the server"
        const val BETWEEN_SONGS_MS = 1_000L
        const val LONGEST_WAIT_MS = 30 * 60_000L
        private val RETRY_AFTER_MS = longArrayOf(30_000L, 2 * 60_000L, 5 * 60_000L, 10 * 60_000L, 20 * 60_000L)
        val realPause: suspend (Long) -> Unit = { delay(it) }
    }
}
