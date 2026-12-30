package space.ditto.server.ai

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Routing
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import space.ditto.server.core.secureRandomBytes
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Keeps this server running for work that goes on after a person got their answer.
 *
 * On Cloud Run a server gets processor time only while a request is open, so the server sends itself one that stays
 * open until the work is done. That does not depend on the person's browser, which may be closed by then.
 * Work that starts while such a request is open shares it, so many posts at once don't use up the requests the
 * server can take. [call] sends a POST to a path of this server's own public address.
 */
class OpenRequest(private val scope: CoroutineScope, private val call: suspend (path: String) -> Unit) {
    private class Held(val token: String) {
        val since = TimeSource.Monotonic.markNow()
        val work = mutableListOf<Job>()
        val arrived = CompletableDeferred<Boolean>()
        var ended = false
    }

    private val mutex = Mutex()

    /** The request that new work joins. It and what is in it are used only while [mutex] is held. */
    private var current: Held? = null

    /** Those that were sent and have not arrived yet, by their token. */
    private val expected = mutableMapOf<String, Held>()

    /**
     * Returns true once such a request has arrived here and waits for [work], which takes at most [limit]. False means
     * that it did not get here, for example because the public address leads elsewhere: then the caller has to wait itself.
     */
    suspend fun holdFor(work: List<Job>, limit: Duration): Boolean {
        if (limit > LONGEST) return false
        val held = mutex.withLock {
            val open = current?.takeIf { !it.ended && it.since.elapsedNow() + limit <= LONGEST } ?: open()
            open.work += work
            open
        }
        return held.arrived.await()
    }

    /** Sends a new request. Call it while [mutex] is held. */
    private fun open(): Held {
        val token = secureRandomBytes(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        val held = Held(token)
        current = held
        expected[token] = held
        val sending = scope.launch {
            try {
                call("$PATH/$token")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("wake problem: the request the server keeps open to itself failed: ${e::class.simpleName}")
            }
        }
        scope.launch {
            withTimeoutOrNull(ARRIVAL_WAIT) { held.arrived.await() }
            // One that arrives only now finds nothing to wait for.
            val lost = mutex.withLock {
                (expected.remove(token) != null).also { if (it) held.ended = true }
            }
            if (lost) {
                held.arrived.complete(false)
                sending.cancel()
            }
        }
        return held
    }

    fun install(routing: Routing) {
        // Without sign-in: the token is random, works once, and does nothing but keep this request waiting.
        routing.post("$PATH/{token}") {
            val held = mutex.withLock { expected.remove(call.parameters["token"].orEmpty()) }
            if (held == null) {
                call.respond(HttpStatusCode.NotFound)
                return@post
            }
            held.arrived.complete(true)
            try {
                withContext(Dispatchers.Default) { withTimeoutOrNull(LONGEST - held.since.elapsedNow()) { waitFor(held) } }
            } finally {
                withContext(NonCancellable) { mutex.withLock { held.ended = true } }
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }

    /** Waits for all work in [held], also what joins it meanwhile. */
    private suspend fun waitFor(held: Held) {
        while (true) {
            val open = mutex.withLock {
                held.work.removeAll { it.isCompleted }
                if (held.work.isEmpty()) held.ended = true
                held.work.toList()
            }
            if (open.isEmpty()) return
            open.joinAll()
        }
    }

    companion object {
        private const val PATH = "/api/wakes/hold"
        private val ARRIVAL_WAIT = 1_500.milliseconds

        /** How long one request stays open at most, below the server's limit of 30 seconds for a request. */
        val LONGEST = 25.seconds
    }
}
