package space.ditto.server.core

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.util.pipeline.PipelinePhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import space.ditto.server.core.git.GitWorker
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Cloud Run kills a server 10 seconds after it asked it to stop. This leaves time to send the last answers. */
private val STOP_LIMIT = 8.seconds
private val LAST_ANSWERS = 300.milliseconds

/** Counts the requests that are being answered, and refuses new ones once [close] was called. */
class RequestGate {
    private val open = MutableStateFlow(0)

    @Volatile
    private var closed = false

    fun install(application: Application) {
        val phase = PipelinePhase("RequestGate")
        application.insertPhaseBefore(ApplicationCallPipeline.Setup, phase)
        application.intercept(phase) {
            // Counted before looking at [closed], so that no request slips past [finish].
            open.update { it + 1 }
            try {
                if (closed) {
                    call.response.header(HttpHeaders.Connection, "close")
                    call.response.header(HttpHeaders.RetryAfter, "1")
                    call.respondText(
                        """{"error":"unavailable","message":"the server is restarting; try again"}""",
                        ContentType.Application.Json,
                        HttpStatusCode.ServiceUnavailable,
                    )
                    finish()
                } else {
                    proceed()
                }
            } finally {
                open.update { it - 1 }
            }
        }
    }

    fun close() {
        closed = true
    }

    /** Waits until every request has its answer. */
    suspend fun finish() {
        open.first { it == 0 }
    }
}

/** Runs the server until the system asks it to stop, finishes what is under way, and ends the process. */
fun serve(config: CoreServerConfig, plugins: List<ServerPlugin>, runtime: CoreRuntime): Nothing {
    val requests = RequestGate()
    val server = embeddedServer(CIO, host = config.host, port = config.port) {
        requests.install(this)
        configureCoreServer(config, plugins = plugins, runtime = runtime)
    }
    endProcess(server.runUntilStopped(requests, plugins.map { it::finish } + GitWorker.shared::finish))
}

/**
 * Starts this server and blocks until the system asks it to stop. Then it takes no new requests, completes the open
 * ones and waits for [work], at most [limit] in all. Returns the exit code for the process.
 *
 * Ktor has a handler of its own for these signals, which stops the server inside the interrupted thread. There it waits
 * for coroutines that may need that same thread, so the server never ended. It also knows nothing about [work].
 * Call this on the main thread: the system delivers the signals there, and it does nothing but wait for them.
 */
internal fun EmbeddedServer<*, *>.runUntilStopped(
    requests: RequestGate,
    work: List<suspend () -> Unit>,
    limit: Duration = STOP_LIMIT,
): Int {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val ended = CompletableDeferred<Unit>()
    listenForStop()
    monitor.subscribe(ApplicationStarted) { listenForStop() } // Ktor has set its own handler by now
    val serving = scope.launch(Dispatchers.IO) {
        try {
            start(wait = true)
        } catch (e: Throwable) {
            println("server: could not run: $e")
        }
        ended.complete(Unit)
        stopWaiting()
    }
    waitForStop()
    val failed = ended.isCompleted // it ended without being asked to

    val started = TimeSource.Monotonic.markNow()
    println("server: stopping")
    requests.close()
    scope.launch { stopEngine(limit, limit) } // accepts no new connections
    val finishing = scope.launch {
        // Twice, because one can still have given work to another. What has nothing to do returns at once.
        repeat(2) {
            coroutineScope {
                launch { requests.finish() }
                for (finish in work) launch { finish() }
            }
        }
    }
    val finished = runBlocking {
        val inTime = withTimeoutOrNull(limit) { finishing.join() } != null
        finishing.cancel()
        // Connections that a browser or proxy keeps open would otherwise hold this up until they time out.
        withTimeoutOrNull(LAST_ANSWERS * 2) {
            stopEngine(LAST_ANSWERS, LAST_ANSWERS * 2)
            serving.join()
        }
        inTime
    }
    println(formatTiming("server", "stop", started.elapsedNow(), if (finished) "all work done" else "ran out of time"))
    return if (failed) 1 else 0
}

private suspend fun EmbeddedServer<*, *>.stopEngine(grace: Duration, limit: Duration) {
    try {
        engine.stopSuspend(grace.inWholeMilliseconds, limit.inWholeMilliseconds)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // A server that could not start throws the same error again.
    }
}
