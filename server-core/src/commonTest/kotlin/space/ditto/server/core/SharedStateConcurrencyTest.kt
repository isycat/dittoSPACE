package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.get
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.chat.ReadCursorRecord
import space.ditto.server.core.gcp.FirestoreChatStore
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitWorker
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Runs store calls on several real threads at once, as the server does. */
@OptIn(ExperimentalEncodingApi::class)
class SharedStateConcurrencyTest {
    // Separate from the test's own scope, so a call that never ends fails the test instead of hanging it.
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Keeps what is written, by document path. */
    private fun firestore(): FirestoreClient {
        val docs = SharedMap<String, JsonObject>()
        val http = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath.removePrefix("/v1/")
            if (req.method == HttpMethod.Patch) {
                val written = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject["fields"]!!.jsonObject
                docs.update(path) { old -> JsonObject(old.orEmpty() + written) }
            }
            if (path.endsWith("/documents:commit")) {
                val writes = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject["writes"]!!.jsonArray
                for (update in writes.map { it.jsonObject["update"]!!.jsonObject }) {
                    docs.update(update["name"]!!.jsonPrimitive.content) { old -> JsonObject(old.orEmpty() + update["fields"]!!.jsonObject) }
                }
                return@MockEngine respond("{}", HttpStatusCode.OK)
            }
            val fields = docs[path] ?: return@MockEngine respond("{}", HttpStatusCode.NotFound)
            respond("""{"name":"$path","fields":$fields}""", HttpStatusCode.OK)
        })
        return FirestoreClient(
            http = http,
            tokenProvider = object : TokenProvider {
                override suspend fun accessToken(): String = "fake-tok"
            },
            projectId = "test-proj",
        )
    }

    @Test
    fun parallelCursorWritesForOneRobotAllFinishAndAreAllKept() = runBlocking {
        val fs = firestore()
        val started = TimeSource.Monotonic.markNow()
        var round = 0
        while (started.elapsedNow() < 3.seconds) {
            val store = FirestoreChatStore(fs)
            store.getCursor("general", "robot-1")
            val go = CompletableDeferred<Unit>()
            val writes = (1..24).map { n ->
                workers.async {
                    go.await()
                    store.saveCursor("channel-$n", "robot-1", ReadCursorRecord(lastReadSeq = n.toLong()))
                }
            }
            go.complete(Unit)
            assertNotNull(withTimeoutOrNull(10.seconds) { writes.awaitAll() }, "round $round: a cursor write never finished")
            val kept = (1..24).map { store.getCursor("channel-$it", "robot-1").lastReadSeq }
            assertEquals((1L..24L).toList(), kept, "round $round lost cursor writes")
            round++
        }
    }

    /** Runs [count] calls at the same moment on real threads. Fails when one does not finish. */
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

    @Test
    fun parallelPostsKeepEveryMessageUnderItsOwnNumber() = runBlocking {
        for (store in listOf(InMemoryChatStore(), FirestoreChatStore(firestore()))) {
            val chat = ChatService(store)
            chat.createChannel("general", actorRole = "owner")
            val posted = together(40) { n -> chat.postMessage("general", "erin", "message $n", actorRole = "owner") }
            assertEquals((1L..40L).toList(), posted.map { it.seq }.sorted())
            assertEquals((1..40).map { "message $it" }.toSet(), store.listMessages("general").map { it.text }.toSet())
        }
    }

    @Test
    fun parallelItemsGetDifferentIdsAndKeepEveryComment() = runBlocking {
        val backlog = BacklogService(InMemoryBacklogStore())
        backlog.createProject("demo", key = "DEMO")
        val items = together(30) { n -> backlog.createItem(project = "demo", title = "item $n", actorId = "erin", actorRole = "owner") }
        assertEquals(30, items.map { it.id }.toSet().size)
        val id = items.first().id
        together(20) { n -> backlog.addComment("demo", id, "erin", "comment $n", actorRole = "owner") }
        val comments = backlog.getItem("demo", id).comments
        assertEquals(20, comments.size)
        assertEquals(20, comments.map { it.id }.toSet().size)
    }

    @Test
    fun aSharedMapSurvivesParallelAddsAndRemoves() = runBlocking {
        val started = TimeSource.Monotonic.markNow()
        while (started.elapsedNow() < 1.seconds) {
            val map = SharedMap<Int, Int>()
            together(8) { n ->
                repeat(500) { i ->
                    map[i % 7] = n
                    map.remove((i + n) % 7)
                }
                map[100 + n] = n
            }
            assertEquals((1..8).toList(), (1..8).map { map[100 + it] })
            assertEquals(map.size, map.keys.size)
        }
    }

    @Test
    fun aStalledGitHubHoldsUpNeitherSavesNorReads() = runBlocking {
        val github = HttpClient(MockEngine { req ->
            if (req.method == HttpMethod.Put) awaitCancellation()
            respond(if ("/git/trees/" in req.url.encodedPath) """{"tree":[]}""" else "{}", if ("/git/trees/" in req.url.encodedPath) HttpStatusCode.OK else HttpStatusCode.NotFound)
        })
        val store = GitHubBacklogStore(
            GitHubClient(http = github, owner = "org", repo = "data", tokenProvider = { "tok" }),
            git = GitWorker(),
        )
        val backlog = BacklogService(store)
        val started = TimeSource.Monotonic.markNow()
        backlog.createProject("demo", key = "DEMO")
        val items = together(10) { n -> backlog.createItem(project = "demo", title = "item $n", actorId = "erin", actorRole = "owner") }
        assertEquals(10, backlog.listItems("demo").size)
        assertEquals(10, items.map { it.id }.toSet().size)
        assertTrue(started.elapsedNow() < 5.seconds, "took ${started.elapsedNow()}")
    }

    @Test
    fun aFailedCommitIsTriedAgainAndNeverReplacesANewerChange() = runBlocking {
        val contents = SharedList<String>()
        val refuse = SharedMap<String, Boolean>().also { it["on"] = true }
        val github = HttpClient(MockEngine { req ->
            if (req.method == HttpMethod.Put && "/items/" in req.url.encodedPath) {
                if (refuse["on"] == true) return@MockEngine respond("{}", HttpStatusCode.ServiceUnavailable)
                val sent = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject["content"]!!.jsonPrimitive.content
                contents += Base64.decode(sent).decodeToString()
                return@MockEngine respond("""{"content":{"sha":"s${contents.size}"}}""", HttpStatusCode.OK)
            }
            respond(if ("/git/trees/" in req.url.encodedPath) """{"tree":[]}""" else "{}", if ("/git/trees/" in req.url.encodedPath) HttpStatusCode.OK else HttpStatusCode.NotFound)
        })
        val store = GitHubBacklogStore(
            GitHubClient(http = github, owner = "org", repo = "data", tokenProvider = { "tok" }),
            git = GitWorker(retryDelays = List(20) { 200.milliseconds }),
        )
        val backlog = BacklogService(store)
        backlog.createProject("demo", key = "DEMO")
        val item = backlog.createItem(project = "demo", title = "first", actorId = "erin", actorRole = "owner")
        store.saveItem(store.getItem("demo", item.id)!!.copy(title = "second"))
        delay(300.milliseconds)
        assertEquals(0, contents.size)
        refuse["on"] = false
        assertNotNull(withTimeoutOrNull(5.seconds) { while (contents.size == 0) delay(20.milliseconds) }, "never tried again")
        delay(600.milliseconds)
        assertEquals(1, contents.size)
        assertTrue("second" in contents.toList().single())
    }

    @Test
    fun aStuckTokenRequestEndsAndTheNextOneWorks() = runBlocking {
        var calls = 0
        val flight = SingleFlight(limit = 300.milliseconds)
        val stuck = together(5) { flight.run(100.milliseconds) { calls++; awaitCancellation() } }
        assertTrue(stuck.all { it == null })
        assertEquals(1, calls)
        assertTrue(flight.coolingDown)
        delay(500.milliseconds)
        assertTrue(assertNotNull(flight.run { calls++ }).isSuccess)
        assertEquals(2, calls)
    }

    @Test
    fun aQuickErrorIsRetriedAtOnceButAStallIsNotWaitedForAgain() = runBlocking<Unit> {
        // Each run ends by itself. A shorter wait could end first on a busy machine and count as a stall.
        val wait = 60.seconds
        val flight = SingleFlight(limit = 300.milliseconds, retryAfter = 600.seconds)
        assertTrue(assertNotNull(flight.run(wait) { error("server error") }).isFailure)
        assertTrue(flight.coolingDown)
        assertTrue(!flight.stalledRecently)

        assertTrue(assertNotNull(flight.run(wait) { awaitCancellation() }).isFailure)
        assertTrue(flight.coolingDown)
        assertTrue(flight.stalledRecently)

        assertTrue(assertNotNull(flight.run(wait) { }).isSuccess)
        assertTrue(!flight.coolingDown)
        assertTrue(!flight.stalledRecently)

        // A caller that stops waiting before the refresh ends also counts as a stall.
        val answer = CompletableDeferred<Unit>()
        val slow = SingleFlight(limit = 600.seconds, retryAfter = 600.seconds)
        assertEquals(null, slow.run(50.milliseconds) { answer.await() })
        assertTrue(slow.coolingDown)
        assertTrue(slow.stalledRecently)
        answer.complete(Unit)
    }

    @Test
    fun aStuckRequestIsAnsweredWhileOthersGoOn() = testApplication {
        application {
            configureCoreServer(
                CoreServerConfig(requestLimit = { 1.seconds }),
                plugins = listOf(object : ServerPlugin {
                    override val name = "stuck"
                    override fun install(routing: Routing) {
                        routing.get("/api/stuck") { awaitCancellation() }
                    }
                }),
            )
        }
        val stuck = workers.async { client.get("/api/stuck") }
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
        val answer = assertNotNull(withContext(Dispatchers.Default) { withTimeoutOrNull(10.seconds) { stuck.await() } })
        assertEquals(HttpStatusCode.ServiceUnavailable, answer.status)
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
    }

    @Test
    fun uploadsGetMoreTimeThanOtherRequests() {
        val normal = requestLimit("/api/chat/channels/general/messages")
        for (uri in listOf("/api/chat/channels/general/images", "/api/images", "/api/reports/stage", "/api/github/resync?project=x")) {
            assertTrue(requestLimit(uri) > normal, uri)
        }
    }

    @Test
    fun timingLinesHoldNoLineBreaks() {
        assertEquals("timing tool a?b 5ms ok", formatTiming("tool", "a\nb", 5.milliseconds, "ok"))
    }

    @Test
    fun aFailureIsLoggedWithItsFixedCauseAndNeverItsMessage() {
        assertEquals("failed BacklogException (not_found)", failure(BacklogException("not_found", "what someone wrote")))
        assertEquals("failed IllegalStateException", failure(IllegalStateException("what someone wrote")))
    }
}
