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
import kotlinx.serialization.json.boolean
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AiFrontendParityTest {
    private val owner = Member(id = "erin", name = "Erin", role = "owner")
    private val verifier = SessionVerifier { if (it == "erin") MemberPrincipal(owner) else null }

    @Test
    fun coordinatorsDeliveriesDevicesAndLawbookFrontendParity() = testApplication {
        val chat = ChatService(InMemoryChatStore())
        val plugin = AiServerPlugin(verifier = verifier, chat = chat)
        plugin.coordinators.register(
            CoordinatorRecord(
                id = "ds-coord",
                project = "dittospace",
                runtime = "antigravity-pc",
                where = "local",
                subscriptions = listOf("general"),
            ),
        )
        plugin.coordinators.upsertCompanionDevice(
            CompanionDevice(id = "pc-1", label = "Workstation", platform = "windows"),
        )

        application {
            routing {
                plugin.install(this)
            }
        }
        startApplication()

        // Trigger a wake delivery
        chat.createChannel("general", actorId = "erin", actorRole = "owner")
        chat.postMessage("general", "erin", "Hey @ds-coord check this", actorRole = "owner")

        // 1. GET /api/coordinators -> status, runtime_kind, runtime_label, inbox_pending, pending_wake, follows, budget
        val coordsResp = client.get("/api/coordinators") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, coordsResp.status)
        val c = CoreJson.parseToJsonElement(coordsResp.bodyAsText()).jsonObject["coordinators"]!!.jsonArray[0].jsonObject
        assertEquals("ds-coord", c["id"]?.jsonPrimitive?.content)
        assertEquals("idle", c["status"]?.jsonPrimitive?.content)
        assertEquals("antigravity", c["runtime_kind"]?.jsonPrimitive?.content)
        assertEquals(1, c["inbox_pending"]?.jsonPrimitive?.int)
        assertEquals("w_1", c["pending_wake"]?.jsonPrimitive?.content)
        assertTrue(c["follows"]!!.jsonArray.map { it.jsonPrimitive.content }.containsAll(listOf("dittospace", "general")))

        // 2. GET /api/deliveries -> wake_id, created, runtime, route, attempts, events
        val delivResp = client.get("/api/deliveries?limit=200") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, delivResp.status)
        val d = CoreJson.parseToJsonElement(delivResp.bodyAsText()).jsonObject["deliveries"]!!.jsonArray[0].jsonObject
        assertEquals("w_1", d["wake_id"]?.jsonPrimitive?.content)
        assertEquals("w_1", d["id"]?.jsonPrimitive?.content)
        assertEquals("ds-coord", d["coordinator"]?.jsonPrimitive?.content)
        assertEquals("antigravity-pc", d["runtime"]?.jsonPrimitive?.content)
        assertTrue(d["created"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals(1, d["events"]!!.jsonArray.size)

        // 3. GET /api/devices -> name
        val devResp = client.get("/api/devices") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, devResp.status)
        val dev = CoreJson.parseToJsonElement(devResp.bodyAsText()).jsonObject["devices"]!!.jsonArray[0].jsonObject
        assertEquals("Workstation", dev["name"]?.jsonPrimitive?.content)

        // 4. PUT /api/lawbook accepts "text" and returns text, version, updated, updated_by, can_edit
        val putLaw = client.put("/api/lawbook") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"# Law 1\nAlways verify parity.","version":""}""")
        }
        assertEquals(HttpStatusCode.OK, putLaw.status)
        val law = CoreJson.parseToJsonElement(putLaw.bodyAsText()).jsonObject
        assertEquals("# Law 1\nAlways verify parity.", law["text"]?.jsonPrimitive?.content)
        assertEquals("# Law 1\nAlways verify parity.", law["body_md"]?.jsonPrimitive?.content)
        assertTrue(law["version"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals(true, law["can_edit"]?.jsonPrimitive?.boolean)
        assertEquals("erin", law["updated_by"]?.jsonPrimitive?.content)
    }
}
