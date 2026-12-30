package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.SIGTERM
import platform.posix.getpid
import platform.posix.kill
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitHubWikiStore
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.wiki.WikiChange
import space.ditto.server.core.wiki.WikiPage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A real server and a real SIGTERM, as on Cloud Run. The tests run on the main thread, like the server itself. */
class ServerStopTest {
    private val requests = RequestGate()
    private val http = createHttpClient()

    private fun server(routes: Application.() -> Unit) = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
        requests.install(this)
        routes()
    }

    /** Runs [client] next to the server, and returns its result with the exit code and how long the stop took. */
    private fun <T> EmbeddedServer<*, *>.stopDuring(
        work: List<suspend () -> Unit> = emptyList(),
        limit: Duration = 8.seconds,
        client: suspend (base: String, sigterm: () -> Unit) -> T,
    ): Triple<T, Int, Duration> {
        var asked = TimeSource.Monotonic.markNow()
        val result = CoroutineScope(Dispatchers.Default).async {
            val base = "http://127.0.0.1:${engine.resolvedConnectors().first().port}"
            withTimeout(5.seconds) { while (runCatching { http.get("$base/ok").status }.getOrNull() != HttpStatusCode.OK) delay(20) }
            client(base) {
                asked = TimeSource.Monotonic.markNow()
                kill(getpid(), SIGTERM)
            }
        }
        val code = runUntilStopped(requests, work, limit)
        val took = asked.elapsedNow()
        return Triple(runBlocking { withTimeout(10.seconds) { result.await() } }, code, took)
    }

    @Test
    fun anIdleServerStopsAtOnce() {
        val (_, code, took) = server { routing { get("/ok") { call.respondText("ok") } } }.stopDuring { _, sigterm ->
            sigterm()
            sigterm() // more of them change nothing
        }
        assertEquals(0, code)
        assertTrue(took < 3.seconds, "took $took")
    }

    @Test
    fun openRequestsGetTheirAnswerAndNewOnesAreRefused() {
        var worked = false
        val (result, code, took) = server {
            routing {
                get("/ok") { call.respondText("ok") }
                get("/slow") {
                    delay(1.seconds)
                    call.respondText("done")
                }
            }
        }.stopDuring(work = listOf(suspend { worked = true })) { base, sigterm ->
            val slow = CoroutineScope(Dispatchers.Default).async { http.get("$base/slow").bodyAsText() }
            delay(300.milliseconds)
            sigterm()
            delay(300.milliseconds)
            val late = runCatching { http.get("$base/ok").status }.getOrNull()
            slow.await() to late
        }
        val (slow, late) = result
        assertEquals("done", slow)
        assertTrue(late == null || late == HttpStatusCode.ServiceUnavailable, "a new request got $late")
        assertTrue(worked)
        assertEquals(0, code)
        assertTrue(took < 5.seconds, "took $took")
    }

    @Test
    fun aChangeThatIsNotOnGitHubYetIsPushedFirst() {
        val pushed = SharedList<String>()
        var tries = 0
        val github = HttpClient(MockEngine { req ->
            if (req.method != HttpMethod.Put) return@MockEngine respond("{}", HttpStatusCode.NotFound)
            // The first try fails, and the next would be minutes later.
            if (++tries == 1) return@MockEngine respond("{}", HttpStatusCode.ServiceUnavailable)
            delay(500.milliseconds)
            pushed += req.url.encodedPath
            respond("""{"content":{"sha":"s1"}}""", HttpStatusCode.OK)
        })
        val git = GitWorker(retryDelays = List(3) { 5.minutes })
        val store = GitHubWikiStore(GitHubClient(http = github, owner = "org", repo = "data", tokenProvider = { "tok" }), git = git)
        val (_, code, took) = server { routing { get("/ok") { call.respondText("ok") } } }.stopDuring(work = listOf(git::finish)) { _, sigterm ->
            store.savePage(WikiPage(space = "demo", path = "plan", title = "Plan", bodyMd = "text", sha = ""), WikiChange(by = "erin", action = "edit"))
            while (tries == 0) delay(20.milliseconds)
            assertEquals(0, pushed.size)
            sigterm()
        }
        assertEquals(1, pushed.size, "the change was lost")
        assertEquals(0, code)
        assertTrue(took < 5.seconds, "took $took")
    }

    @Test
    fun workThatHangsDoesNotKeepTheServerRunning() {
        val (_, code, took) = server {
            routing {
                get("/ok") { call.respondText("ok") }
            }
        }.stopDuring(work = listOf(suspend { awaitCancellation() }), limit = 1.seconds) { _, sigterm -> sigterm() }
        assertEquals(0, code)
        assertTrue(took in 1.seconds..4.seconds, "took $took")
    }

    @Test
    fun aServerThatCannotStartEndsWithAnError() {
        val first = embeddedServer(CIO, port = 0, host = "127.0.0.1") {}.start(wait = false)
        try {
            val taken = runBlocking { first.engine.resolvedConnectors().first().port }
            assertEquals(1, embeddedServer(CIO, port = taken, host = "127.0.0.1") {}.runUntilStopped(requests, emptyList()))
        } finally {
            first.stop(0, 0)
        }
    }
}
