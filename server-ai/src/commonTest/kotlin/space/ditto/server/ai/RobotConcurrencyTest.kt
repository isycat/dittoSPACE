package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChannelRecord
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Uses the robot list and robot tools on several real threads at once, as the server does. */
class RobotConcurrencyTest {
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private suspend fun <T> together(count: Int, call: suspend (Int) -> T): List<T> {
        val go = CompletableDeferred<Unit>()
        val calls = (1..count).map { n ->
            workers.async {
                go.await()
                call(n)
            }
        }
        go.complete(Unit)
        return assertNotNull(withTimeoutOrNull(20.seconds) { calls.awaitAll() }, "a call never finished")
    }

    /** One saved robot and one saved wake, w_7. Every list takes a moment, like the real database. */
    private fun savedState(failFirst: Boolean = false): FirestoreClient {
        var failures = if (failFirst) 1 else 0
        val http = HttpClient(MockEngine { req ->
            if (req.method != HttpMethod.Get) return@MockEngine respond("{}", HttpStatusCode.OK)
            delay(100.milliseconds)
            if (failures > 0) {
                failures--
                return@MockEngine respond("{}", HttpStatusCode.InternalServerError)
            }
            val name = "projects/p/databases/(default)/documents"
            val body = when (req.url.encodedPath.substringAfterLast('/')) {
                "coordinators" ->
                    """{"documents":[{"name":"$name/coordinators/bot","fields":{"id":{"stringValue":"bot"},"project":{"stringValue":"demo"}}}]}"""
                "wake_deliveries" ->
                    """{"documents":[{"name":"$name/wake_deliveries/w_7","fields":{"id":{"stringValue":"w_7"},"coordinator":{"stringValue":"bot"},"state":{"stringValue":"queued"}}}]}"""
                else -> "{}"
            }
            respond(body, HttpStatusCode.OK)
        })
        return FirestoreClient(
            http = http,
            tokenProvider = object : TokenProvider {
                override suspend fun accessToken(): String = "tok"
            },
            projectId = "p",
        )
    }

    @Test
    fun everyCallDuringTheFirstLoadSeesTheSavedRobots() = runBlocking {
        val robots = CoordinatorRegistry(firestore = savedState(), quietMs = 0)
        val seen = together(20) { robots.get("bot")?.id }
        assertEquals(List(20) { "bot" }, seen)
    }

    @Test
    fun aFailedLoadIsTriedAgainAndNeverReusesWakeIds() = runBlocking {
        val robots = CoordinatorRegistry(firestore = savedState(failFirst = true), quietMs = 0)
        assertEquals(true, runCatching { robots.list() }.isFailure)
        robots.onMessagePosted(
            ChannelRecord(id = "general", name = "general", kind = "channel", topic = "", public = true),
            space.ditto.core.ChatMessageDto(seq = 1L, author = "erin", kind = "member", text = "@bot hi", mentions = listOf("bot"), at = ""),
            listOf("bot"),
            "owner",
        )
        assertEquals(listOf("w_8", "w_7"), robots.listDeliveries("bot").map { it.id })
    }

    @Test
    fun parallelRegistrationsAndMentionsAreAllKept() = runBlocking {
        val robots = CoordinatorRegistry(quietMs = 0)
        val chat = ChatService(InMemoryChatStore())
        chat.addListener(robots)
        chat.createChannel("general", actorRole = "owner")
        together(30) { n -> robots.register(CoordinatorRecord(id = "bot-$n", project = "demo", runtime = "other")) }
        assertEquals(30, robots.list().size)
        together(30) { n ->
            chat.postMessage("general", "erin", "@bot-$n hello", actorRole = "owner")
            robots.pause("bot-$n", "busy")
        }
        val wakes = (1..30).flatMap { robots.pendingFor("bot-$it") }
        assertEquals(30, wakes.map { it.id }.toSet().size)
        assertEquals(30, robots.list().count { it.paused })
    }

    @Test
    fun aStuckToolCallEndsWithAClearAnswer() = testApplication {
        val stuck = HttpClient(MockEngine { awaitCancellation() })
        val mcp = McpHandler(
            auth = McpAuthenticator { if (it == "tok") "bot" else null },
            coordinators = CoordinatorRegistry(
                firestore = FirestoreClient(
                    http = stuck,
                    tokenProvider = object : TokenProvider {
                        override suspend fun accessToken(): String = "tok"
                    },
                    projectId = "p",
                ),
            ),
            lawbook = LawbookService(),
            chat = ChatService(InMemoryChatStore()),
            backlog = BacklogService(InMemoryBacklogStore()),
            toolLimit = 500.milliseconds,
        )
        application { routing { mcp.install(this) } }
        suspend fun call(tool: String) = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer tok")
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":{}}}""")
        }.bodyAsText()
        assertContains(call("whoami"), "timed out on the server")
    }
}
