package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.gcp.TokenProvider
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClaudeWakeStoreTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun ownerVerifier() = SessionVerifier { token ->
        if (token == "ok") MemberPrincipal(Member(id = "erin", name = "Erin", role = "owner")) else null
    }

    /** The first answer is the example in https://platform.claude.com/docs/en/api/claude-code/routines-fire. */
    @Test
    fun theRunIsReadFromClaudesAnswerInBothForms() {
        val url = "https://claude.ai/code/session_01HJKLMNOPQRSTUVWXYZ"
        fun answer(fields: String) = ClaudeWakeStore.runIdIn("""{"type":"routine_fire",$fields}""")
        val run = "session_01HJKLMNOPQRSTUVWXYZ"
        assertEquals(run, answer(""""claude_code_session_id":"$run","claude_code_session_url":"$url""""))
        assertEquals(run, answer(""""claude_code_session_id":"cse_01HJKLMNOPQRSTUVWXYZ""""))
        assertEquals(run, answer(""""claude_code_session_id":null,"claude_code_session_url":"$url?from=api""""))
        for (none in listOf(""""claude_code_session_id":"../../evil"""", """"claude_code_session_id":{"a":1}""", """"other":1""")) {
            assertEquals("", answer(none), none)
        }
        for (broken in listOf("", "<html>", "[]")) assertEquals("", ClaudeWakeStore.runIdIn(broken))
    }

    @Test
    fun theLogOfAnUnknownAnswerHasNoValues() {
        val body = """{"type":"secret one","data":{"run_id":"abc_secret two","token":"sk-ant-secret three","note_id":"secret four"},"list":["secret five"]}"""
        assertEquals("{type, data: {run_id: abc_..., token, note_id}, list}", ClaudeWakeStore.shapeOf(body))
        assertEquals("not JSON, 11 characters", ClaudeWakeStore.shapeOf("<secret six"))
        assertEquals("JSON, but not an object", ClaudeWakeStore.shapeOf("[1]"))
    }

    @Test
    fun parsesLegacyStateYamlWakeTasksAndValidatesFireUrls() {
        val yaml = """
            wake_tasks:
              examplecad-claude-2:
                fire_url: https://api.anthropic.com/v1/claude_code/routines/trig_01Example123/fire
                token_enc: sm:coordinator:examplecad-claude-2
              bad-host:
                fire_url: https://evil.example/v1/claude_code/routines/trig_123/fire
                token_enc: sm:coordinator:bad-host
            runtime_wake_tasks:
              claude-2:
                fire_url: https://api.anthropic.com/v1/claude_code/routines/trig_01RelayTest123/fire
                token_enc: sm:runtime:claude-2
            coordinators:
              examplecad-claude-2:
                status: idle
        """.trimIndent()

        val (coords, runtimes) = ClaudeWakeStore.parseLegacyWakeTasksYaml(yaml)
        assertEquals(
            "https://api.anthropic.com/v1/claude_code/routines/trig_01Example123/fire",
            coords["examplecad-claude-2"],
        )
        assertFalse("bad-host" in coords)
        assertEquals(
            "https://api.anthropic.com/v1/claude_code/routines/trig_01RelayTest123/fire",
            runtimes["claude-2"],
        )
        assertEquals(
            "trig_01Example123",
            ClaudeWakeStore.extractTriggerId(coords["examplecad-claude-2"]!!),
        )
    }

    @Test
    fun coordinatorAndRuntimeWakeTaskEndpointsUpdateStatusAndFireCleanly() = testApplication {
        val fired = mutableListOf<Triple<String, String, String>>()
        val wakeStore = ClaudeWakeStore(
            fireOverride = { url, tok, text ->
                fired += Triple(url, tok, text)
                Result.success("session_test_123")
            },
        )
        val registry = CoordinatorRegistry(
            accessControl = AccessControl(),
            claudeWakeStore = wakeStore,
        )
        registry.register(
            CoordinatorRecord(
                id = "examplecad-claude-2",
                project = "examplecad",
                runtime = "claude-2",
                where = "cloud",
                enabled = true,
                wakeTrigger = "trig_01Example123",
                wakeTarget = ClaudeWakeSetup.MAIN_CHAT,
            ),
        )

        application {
            routing {
                registry.install(this, ownerVerifier())
                CompanionRoutes(
                    verifier = ownerVerifier(),
                    companionAuth = null,
                    coordinators = registry,
                    claudeWakeStore = wakeStore,
                ).install(this)
            }
        }

        // Initially wake_task_set is false
        val before = json.parseToJsonElement(client.get("/api/coordinators") { cookie("__session", "ok") }.bodyAsText()).jsonObject
        val beforeCad = before["coordinators"]!!.jsonArray.single().jsonObject
        assertFalse(beforeCad["wake_task_set"]!!.jsonPrimitive.boolean)

        // Reject non-Anthropic fire URL
        val badRes = client.put("/api/coordinators/examplecad-claude-2/wake-task") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"fire_url":"https://evil.example/fire","token":"sk-ant-oat01-test"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badRes.status)

        // Save valid routine fire URL + token
        val okRes = client.put("/api/coordinators/examplecad-claude-2/wake-task") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody(
                """{"fire_url":"https://api.anthropic.com/v1/claude_code/routines/trig_01Example123/fire","token":"sk-ant-oat01-test"}""",
            )
        }
        assertEquals(HttpStatusCode.OK, okRes.status)

        // GET /api/coordinators now reports wake_task_set = true and wake_trigger
        val after = json.parseToJsonElement(client.get("/api/coordinators") { cookie("__session", "ok") }.bodyAsText()).jsonObject
        val afterCad = after["coordinators"]!!.jsonArray.single().jsonObject
        assertTrue(afterCad["wake_task_set"]!!.jsonPrimitive.boolean)
        assertEquals("trig_01Example123", afterCad["wake_trigger"]!!.jsonPrimitive.content)
        fired.clear() // the wake that says the token is saved

        // Firing the coordinator sends the exact wake text and token
        val batch = listOf(WakeDelivery(id = "w_7", coordinator = "examplecad-claude-2", channel = "examplecad", seq = 1, author = "erin", preview = "hi"))
        val fireRes = wakeStore.fireCoordinator("examplecad-claude-2", "w_7", batch, ClaudeWakeSetup.LINE_START)
        assertTrue(fireRes.isSuccess)
        assertEquals(1, fired.size)
        assertEquals("[wake](https://dittospace.example.com/chat/examplecad/1?wake_id=w_7): erin in #examplecad: \"hi\"", fired[0].third)

        // A new task the coordinator registered has no token yet; saving one sends the waiting wake
        registry.register(registry.get("examplecad-claude-2")!!.copy(wakeTrigger = "trig_01New"))
        assertEquals(WakeTaskStatus("trig_01New", false, oldTaskWakes = true), registry.wakeTaskOf(registry.get("examplecad-claude-2")!!))
        assertEquals(
            HttpStatusCode.OK,
            client.put("/api/coordinators/examplecad-claude-2/wake-task") {
                cookie("__session", "ok")
                contentType(ContentType.Application.Json)
                setBody("""{"fire_url":"https://api.anthropic.com/v1/claude_code/routines/trig_01New/fire","token":"sk-ant-oat01-new"}""")
            }.status,
        )
        val now = registry.get("examplecad-claude-2")!!
        assertEquals(WakeTaskStatus("trig_01New", true), registry.wakeTaskOf(now))

        // An account's relay task cannot reach a project coordinator, so it does not make the runtime wakeable
        val rtRes = client.put("/api/runtimes/claude-2/wake-task") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody(
                """{"fire_url":"https://api.anthropic.com/v1/claude_code/routines/trig_01Fallback999/fire","token":"sk-ant-oat01-rt"}""",
            )
        }
        assertEquals(HttpStatusCode.OK, rtRes.status)
        val rts = json.parseToJsonElement(client.get("/api/runtimes") { cookie("__session", "ok") }.bodyAsText()).jsonObject
        val claude2 = rts["runtimes"]!!.jsonArray.single().jsonObject
        assertFalse(claude2["wake_ready"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun aSaveKeepsTheOtherTokensAndIsRefusedWhileTheyCannotBeRead() = runTest {
        var stored = """{"coordinator:other":"old-token"}"""
        var up = false
        val http = HttpClient(
            MockEngine { req ->
                when {
                    !up -> respond("", HttpStatusCode.ServiceUnavailable)
                    req.url.encodedPath.endsWith(":addVersion") -> {
                        val sent = json.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                        stored = Base64.decode(sent["payload"]!!.jsonObject["data"]!!.jsonPrimitive.content).decodeToString()
                        respond("{}")
                    }
                    else -> respond("""{"payload":{"data":"${Base64.encode(stored.encodeToByteArray())}"}}""")
                }
            },
        )
        val store = ClaudeWakeStore(http = http, secretResource = "projects/p/secrets/s", tokenProvider = object : TokenProvider {
            override suspend fun accessToken() = "gcp"
        })
        val url = "https://api.anthropic.com/v1/claude_code/routines/trig_01New/fire"
        assertFalse(store.isReadable())
        assertFailsWith<IllegalStateException> { store.saveCoordinatorWakeTask("alpha-claude-2", url, "new-token") }
        assertEquals("""{"coordinator:other":"old-token"}""", stored)

        up = true
        store.saveCoordinatorWakeTask("alpha-claude-2", url, "new-token")
        assertEquals("""{"coordinator:other":"old-token","coordinator:alpha-claude-2":"new-token"}""", stored)
        assertTrue(store.isReadable())
    }

    @Test
    fun aTokenIsNeverRepeatedInAnError() = runTest {
        val url = "https://api.anthropic.com/v1/claude_code/routines/trig_01New/fire"
        val store = ClaudeWakeStore(http = HttpClient(MockEngine { error("cannot send Bearer secret-token") }))
        val pasted = assertFailsWith<IllegalArgumentException> { store.saveCoordinatorWakeTask("alpha-claude-2", url, "secret\ntoken") }
        assertFalse("secret" in pasted.message.orEmpty())
        store.saveCoordinatorWakeTask("alpha-claude-2", url, "secret-token")
        val problem = store.fireCoordinator("alpha-claude-2", "w_1", listOf(WakeDelivery(id = "w_1", coordinator = "alpha-claude-2", channel = "alpha", seq = 1, author = "erin", preview = "hi")), ClaudeWakeSetup.LINE_START).exceptionOrNull()!!.message.orEmpty()
        assertTrue("[token]" in problem && "secret-token" !in problem, problem)
    }
}
