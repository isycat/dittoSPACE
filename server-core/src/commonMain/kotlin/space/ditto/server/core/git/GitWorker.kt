package space.ditto.server.core.git

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import space.ditto.server.core.logTimed
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The data repo's own thread. Pushes and pulls run here one after the other, in the order they were
 * asked for, so commits stay in order and a slow or stuck one never holds up a request.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class GitWorker(private val retryDelays: List<Duration> = RETRY_DELAYS) {
    /** For refreshes of single config files, which do not need to wait for queued pushes. */
    val scope = CoroutineScope(SupervisorJob() + newSingleThreadContext("git"))
    private val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (job in queue) job()
        }
    }

    /** Queues [work] and returns at once. */
    fun enqueue(label: String, work: suspend () -> Unit) {
        submit(label, work)
    }

    /** Queues [work] and waits at most [wait] for it. Null when it is not finished yet; it still runs. */
    suspend fun <T> runQueued(label: String, wait: Duration, work: suspend () -> T): Result<T>? {
        val result = submit(label, work)
        // Real time, also under a test's virtual clock.
        return withContext(Dispatchers.Default) { withTimeoutOrNull(wait) { result.await() } }
    }

    /**
     * Runs a longer pull on the git thread next to the queue, so pushes do not wait for it, and waits at
     * most [wait]. Null when it is not finished yet; it still runs.
     */
    suspend fun <T> pull(label: String, wait: Duration, work: suspend () -> T): Result<T>? {
        val done = CompletableDeferred<Result<T>>()
        scope.launch { done.complete(logTimed("git", label) { runCatching { work() } }) }
        return withContext(Dispatchers.Default) { withTimeoutOrNull(wait) { done.await() } }
    }

    /**
     * Tries [work], which just failed, again after each of [RETRY_DELAYS] until it succeeds or [stillNeeded] is
     * false. Without this a change stays in memory only and is gone when the instance stops.
     */
    fun retry(label: String, stillNeeded: () -> Boolean, work: suspend () -> Unit, onEnd: () -> Unit = {}) {
        scope.launch {
            try {
                for (wait in retryDelays) {
                    delay(wait)
                    if (!stillNeeded()) return@launch
                    if (submit("retry $label") { if (stillNeeded()) work() }.await().isSuccess) return@launch
                }
                println("git: gave up on $label, the change is not in the data repo")
            } finally {
                onEnd()
            }
        }
    }

    private fun <T> submit(label: String, work: suspend () -> T): CompletableDeferred<Result<T>> {
        val done = CompletableDeferred<Result<T>>()
        queue.trySend { done.complete(logTimed("git", label) { runCatching { work() } }) }
        return done
    }

    companion object {
        /** One thread for the whole process: there is one data repo. */
        val shared: GitWorker by lazy { GitWorker() }
    }
}

/** Waits between the tries of a push that failed. */
private val RETRY_DELAYS: List<Duration> = listOf(5.seconds, 15.seconds, 30.seconds, 1.minutes, 2.minutes, 5.minutes)

/** How long a request waits for a config file it already has an older copy of. It then uses that copy. */
val REFRESH_WAIT: Duration = 2.seconds

/** How long a request waits for a config file that was never loaded. */
val FIRST_LOAD_WAIT: Duration = 8.seconds

/** How long a request waits for its own change to reach GitHub. */
val SAVE_WAIT: Duration = 15.seconds
