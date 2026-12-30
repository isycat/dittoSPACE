package space.ditto.server.core.git

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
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

    /** Work that is queued, running or waiting for its next try. */
    private val open = MutableStateFlow(0)

    /** Completed when the server stops: what waits for its next try then goes at once. */
    private val hurry = Job()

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
        open.update { it + 1 }
        scope.launch {
            done.complete(logTimed("git", label) { runCatching { work() } })
            open.update { it - 1 }
        }
        return withContext(Dispatchers.Default) { withTimeoutOrNull(wait) { done.await() } }
    }

    /**
     * Tries [work], which just failed, again after each of [RETRY_DELAYS] until it succeeds or [stillNeeded] is
     * false. Without this a change stays in memory only and is gone when the instance stops.
     */
    fun retry(label: String, stillNeeded: () -> Boolean, work: suspend () -> Unit, onEnd: () -> Unit = {}) {
        open.update { it + 1 }
        scope.launch {
            try {
                for (wait in retryDelays) {
                    if (hurry.isActive) withTimeoutOrNull(wait) { hurry.join() } else delay(minOf(wait, LAST_RETRY_DELAY))
                    if (!stillNeeded()) return@launch
                    if (submit("retry $label") { if (stillNeeded()) work() }.await().isSuccess) return@launch
                }
                println("git: gave up on $label, the change is not in the data repo")
            } finally {
                onEnd()
                open.update { it - 1 }
            }
        }
    }

    /** Waits until every change is in the data repo or was given up. Those that failed before are tried again at once. */
    suspend fun finish() {
        hurry.complete()
        try {
            open.first { it == 0 }
        } catch (e: CancellationException) {
            println("git: the server stops before ${open.value} pushes or pulls were done")
            throw e
        }
    }

    private fun <T> submit(label: String, work: suspend () -> T): CompletableDeferred<Result<T>> {
        val done = CompletableDeferred<Result<T>>()
        open.update { it + 1 }
        queue.trySend {
            done.complete(logTimed("git", label) { runCatching { work() } })
            open.update { it - 1 }
        }
        return done
    }

    companion object {
        /** One thread for the whole process: there is one data repo. */
        val shared: GitWorker by lazy { GitWorker() }
    }
}

/** Waits between the tries of a push that failed. */
private val RETRY_DELAYS: List<Duration> = listOf(5.seconds, 15.seconds, 30.seconds, 1.minutes, 2.minutes, 5.minutes)

/** The longest wait between tries while the server stops. */
private val LAST_RETRY_DELAY: Duration = 1.seconds

/** How long a request waits for a config file it already has an older copy of. It then uses that copy. */
val REFRESH_WAIT: Duration = 2.seconds

/** How long a request waits for a config file that was never loaded. */
val FIRST_LOAD_WAIT: Duration = 8.seconds

/** How long a request waits for its own change to reach GitHub. */
val SAVE_WAIT: Duration = 15.seconds
