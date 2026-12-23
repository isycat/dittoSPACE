package space.ditto.server.ai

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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClaudeWakeStoreTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun ownerVerifier() = SessionVerifier { token ->
        if (token == "ok") MemberPrincipal(Member(id = "erin", name = "Erin", role = "owner")) else null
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

        // Firing the coordinator sends the exact wake text and token
        val batch = listOf(WakeDelivery(id = "w_7", coordinator = "examplecad-claude-2", channel = "examplecad", seq = 1, author = "erin", preview = "hi"))
        val fireRes = wakeStore.fireCoordinator("examplecad-claude-2", "w_7", batch)
        assertTrue(fireRes.isSuccess)
        assertEquals(1, fired.size)
        assertEquals("dittoSPACE wake w_7 from @erin in #examplecad: \"hi\" (inbox_read w_7)", fired[0].third)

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
}
