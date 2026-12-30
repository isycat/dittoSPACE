package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the Robots page shows must come from real use; what isn't known is left out, never sent as 0 or "never". */
class RobotStatusTest {
    private var now = 1_766_370_000_000L

    private suspend fun ApplicationTestBuilder.rows(what: String): Map<String, JsonObject> =
        CoreJson.parseToJsonElement(client.get("/api/$what") { cookie("__session", "erin") }.bodyAsText())
            .jsonObject[what]!!.jsonArray.map { it.jsonObject }.associateBy { it["id"]!!.jsonPrimitive.content }

    private operator fun JsonObject.invoke(key: String) = this[key]?.jsonPrimitive?.content

    @Test
    fun cardsShowRealCoordinatorsUseAndWakes() = testApplication {
        val chat = ChatService(InMemoryChatStore())
        val registry = CoordinatorRegistry(nowMillis = { now }, chat = chat, quietMs = 0)
        val plugin = AiServerPlugin(
            verifier = SessionVerifier { if (it == "erin") MemberPrincipal(Member(id = "erin", name = "Erin", role = "owner")) else null },
            mcpAuth = McpAuthenticator { it },
            chat = chat,
            coordinators = registry,
        )
        registry.register(CoordinatorRecord(id = "alpha-codex", project = "alpha", runtime = "codex-local"))
        registry.register(CoordinatorRecord(id = "beta-codex", project = "beta", runtime = "codex-local"))
        application { routing { plugin.install(this) } }
        startApplication()

        val before = rows("runtimes").getValue("codex-local")
        assertEquals(listOf("alpha-codex", "beta-codex"), before["coordinators"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("null", before("state"))
        assertEquals("null", before("last_seen"))
        assertNull(rows("coordinators").getValue("alpha-codex")["use_state"])

        client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer codex-local")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"whoami","arguments":{"coordinator":"alpha-codex"}}}""")
        }
        chat.createChannel("general", actorId = "erin", actorRole = "owner")
        chat.postMessage("general", "erin", "@alpha-codex look", actorRole = "owner")

        assertEquals("connected", rows("runtimes").getValue("codex-local")("state"))
        val coords = rows("coordinators")
        assertEquals("connected", coords.getValue("alpha-codex")("use_state"))
        assertEquals(1, coords.getValue("alpha-codex")["wakes_last_hour"]!!.jsonPrimitive.int)
        assertEquals(0, coords.getValue("beta-codex")["wakes_last_hour"]!!.jsonPrimitive.int)
        assertNull(coords.getValue("beta-codex")["use_state"])
        assertFalse("budget" in coords.getValue("alpha-codex"))

        now += 2 * 3_600_000L
        assertEquals("idle", rows("runtimes").getValue("codex-local")("state"))
        val later = rows("coordinators").getValue("alpha-codex")
        assertEquals(0, later["wakes_last_hour"]!!.jsonPrimitive.int)
        assertEquals(1, later["wakes_last_day"]!!.jsonPrimitive.int)
    }

    private fun firestore(handler: (HttpMethod, String) -> Pair<HttpStatusCode, String>) = FirestoreClient(
        http = HttpClient(MockEngine { req ->
            val (status, body) = handler(req.method, req.url.encodedPath)
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }),
        tokenProvider = object : TokenProvider { override suspend fun accessToken() = "t" },
        projectId = "p",
    )

    // Default dispatcher below: runTest's virtual clock would fire the network time limits at once.
    @Test
    fun manyCallsShareOneSaveAndStoredTimesSurviveARestart() = runTest { withContext(Dispatchers.Default) {
        var writes = 0
        val use = LastUse(
            firestore { method, _ ->
                if (method == HttpMethod.Patch) { writes++; HttpStatusCode.OK to "{}" }
                else HttpStatusCode.OK to """{"fields":{"times":{"mapValue":{"fields":{"app:claude-1":{"stringValue":"2025-12-21T00:00:00Z"}}}}}}"""
            },
            nowMillis = { now },
        )
        assertEquals(1_766_275_200_000L, use.ofApp("claude-1"))
        repeat(50) { use.app("codex-local"); use.coordinator("alpha-codex"); use.saveIfDue() }
        assertEquals(1, writes)
        now += LastUse.STALE_MS
        repeat(50) { use.app("codex-local"); use.saveIfDue() }
        assertEquals(2, writes)
    } }

    @Test
    fun aFailedReadIsNotKnownAndNeverOverwritesStoredTimes() = runTest { withContext(Dispatchers.Default) {
        var writes = 0
        val fs = firestore { method, _ -> if (method == HttpMethod.Patch) writes++; HttpStatusCode.InternalServerError to "{}" }
        val use = LastUse(fs, nowMillis = { now })
        use.app("codex-local")
        use.saveIfDue()
        assertEquals(0, writes)
        assertNull(use.ofApp("claude-1"))
        assertTrue(runCatching { CoordinatorRegistry(firestore = fs, nowMillis = { now }, quietMs = 0).wakesWithin(1_000) }.isFailure)
    } }
}
