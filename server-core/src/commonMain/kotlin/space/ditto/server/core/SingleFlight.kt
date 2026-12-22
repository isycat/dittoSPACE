package space.ditto.server.core

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Runs one refresh (an access token, public keys, a config file) at a time for everyone who needs it.
 *
 * The refresh runs in [scope], not in the request that asked for it, so a request that gives up does
 * not cancel it and a stalled one does not hold a lock that other requests need. Each caller decides
 * how long to wait; [limit] ends the refresh itself.
 */
class SingleFlight(
    private val scope: CoroutineScope = defaultScope,
    private val limit: Duration = 10.seconds,
    private val retryAfter: Duration = 15.seconds,
) {
    private val lock = SynchronizedObject()
    private var running: CompletableDeferred<Result<Unit>>? = null

    @Volatile
    private var failedAt: TimeMark? = null

    @Volatile
    private var stalledAt: TimeMark? = null

    /** True shortly after a refresh failed or stalled: use the old value and do not wait again yet. */
    val coolingDown: Boolean get() = failedAt.isRecent()

    /**
     * True shortly after a refresh stalled. For a first load, where there is no old value: a quick error
     * is worth another try at once, but requests must not each wait for a server that does not answer.
     */
    val stalledRecently: Boolean get() = stalledAt.isRecent()

    private fun TimeMark?.isRecent() = this != null && elapsedNow() < retryAfter

    /** Starts [work], or joins the run in progress. Null when it is still running after [wait]. */
    suspend fun run(wait: Duration = limit, work: suspend () -> Unit): Result<Unit>? {
        val flight = synchronized(lock) { running ?: start(work) }
        // Real time, also under a test's virtual clock.
        val done = withContext(Dispatchers.Default) { withTimeoutOrNull(wait) { flight.await() } }
        if (done == null) markStalled()
        return done
    }

    private fun start(work: suspend () -> Unit): CompletableDeferred<Result<Unit>> {
        val flight = CompletableDeferred<Result<Unit>>()
        running = flight
        scope.launch {
            val result = runCatching { withTimeout(limit) { work() } }
            stalledAt = null
            failedAt = if (result.isFailure) TimeSource.Monotonic.markNow() else null
            if (result.exceptionOrNull() is TimeoutCancellationException) markStalled()
            synchronized(lock) { running = null }
            flight.complete(result)
        }
        return flight
    }

    private fun markStalled() {
        val now = TimeSource.Monotonic.markNow()
        failedAt = now
        stalledAt = now
    }

    private companion object {
        val defaultScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
