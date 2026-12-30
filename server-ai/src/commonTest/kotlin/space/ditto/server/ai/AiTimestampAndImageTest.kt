package space.ditto.server.ai

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.images.InMemoryImageStore
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class AiTimestampAndImageTest {

    private val samplePng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    @Test
    fun coordinatorRegistryAndCompanionEmitIsoTimestamps() = testApplication {
        val fixedNow = 1_797_740_569_000L // 2026-12-20T04:22:49Z
        val expectedIso = "2026-12-20T04:22:49Z"
        val erin = Member(id = "erin", name = "Erin", role = "owner")
        val verifier = SessionVerifier { if (it == "erin") MemberPrincipal(erin) else null }
        val coords = CoordinatorRegistry(nowMillis = { fixedNow }, quietMs = 0)
        coords.register(CoordinatorRecord(id = "ds-coord", project = "dittospace", runtime = "antigravity"))
        val chat = ChatService(InMemoryChatStore(), nowMillis = { fixedNow })
        chat.addListener(coords)
        chat.createChannel("dittospace", project = "dittospace", actorRole = "owner")
        chat.postMessage("dittospace", "erin", "@ds-coord please check", actorRole = "owner")

        val deliveries = coords.listDeliveries("ds-coord")
        assertEquals(1, deliveries.size)
        assertEquals(expectedIso, deliveries.single().createdAt)

        val acked = coords.ackWake(deliveries.single().id, "ds-coord")
        assertNotNull(acked)
        assertEquals(expectedIso, acked.ackedAt)

        val companionRoutes = CompanionRoutes(
            verifier = verifier,
            companionAuth = CompanionAuthenticator { if (it == "dev-tok") "pc-1" else null },
            coordinators = coords,
            nowMillis = { fixedNow },
        )
        application { routing { companionRoutes.install(this) } }

        val pres = client.post("/companion/presence") {
            header(HttpHeaders.Authorization, "Bearer dev-tok")
            contentType(ContentType.Application.Json)
            setBody("""{"device":"pc-1","label":"Erin PC","platform":"windows"}""")
        }
        assertEquals(HttpStatusCode.OK, pres.status)
        val devObj = CoreJson.parseToJsonElement(pres.bodyAsText()).jsonObject
        assertEquals(expectedIso, devObj["last_seen"]?.jsonPrimitive?.content)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun mcpImageGetResolvesBothNewImgPrefixAndLegacyYearPath() = testApplication {
        val fixedNow = 1_797_740_569_000L // 2026-12-20T04:22:49Z
        val imageStore = InMemoryImageStore()
        imageStore.put("img/2026/legacy.png", "image/png", samplePng)

        val backlogStore = InMemoryBacklogStore()
        backlogStore.saveProject(space.ditto.core.ProjectDto(id = "dittospace", key = "DS", name = "dittoSPACE"))
        val backlog = BacklogService(backlogStore, nowMillis = { fixedNow })
        backlog.createItem(
            project = "dittospace",
            title = "Legacy screenshot item",
            bodyMd = "See ![legacy](/img/2026/legacy.png)",
            actorId = "erin",
            actorRole = "owner",
        )

        val coords = CoordinatorRegistry(nowMillis = { fixedNow }, quietMs = 0)
        coords.register(CoordinatorRecord(id = "ds-coord", project = "dittospace", runtime = "antigravity"))
        val mcp = McpHandler(
            auth = McpAuthenticator { if (it == "tok") "ds-coord" else null },
            coordinators = coords,
            lawbook = LawbookService(),
            chat = ChatService(InMemoryChatStore(), nowMillis = { fixedNow }),
            backlog = backlog,
            imageStore = imageStore,
            nowMillis = { fixedNow },
        )
        application { routing { mcp.install(this) } }

        suspend fun callTool(name: String, arguments: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject {
            val req = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "tools/call")
                put("params", buildJsonObject {
                    put("name", name)
                    put("arguments", arguments)
                })
            }
            val resp = client.post("/mcp") {
                header(HttpHeaders.Authorization, "Bearer tok")
                contentType(ContentType.Application.Json)
                setBody(CoreJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), req))
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            val txt = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject["result"]!!
                .jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            return CoreJson.parseToJsonElement(txt).jsonObject
        }

        // Upload stores under "img/$id" scoped to the public project
        val up = callTool(
            "image_upload",
            buildJsonObject {
                put("project", "dittospace")
                put("data_base64", Base64.encode(samplePng))
            },
        )
        val newId = up["id"]!!.jsonPrimitive.content
        assertNotNull(imageStore.get("img/$newId"))

        // Get by new id, legacy dash id, and legacy two-segment id (attached to public item)
        val gotNew = callTool("image_get", buildJsonObject { put("id", "/img/$newId") })
        assertEquals(Base64.encode(samplePng), gotNew["data_base64"]?.jsonPrimitive?.content)

        val gotLegacyDash = callTool("image_get", buildJsonObject { put("id", "/img/2026-legacy.png") })
        assertEquals(Base64.encode(samplePng), gotLegacyDash["data_base64"]?.jsonPrimitive?.content)

        val gotLegacySlash = callTool("image_get", buildJsonObject { put("id", "/img/2026/legacy.png") })
        assertEquals(Base64.encode(samplePng), gotLegacySlash["data_base64"]?.jsonPrimitive?.content)

        // wake_error emits ISO timestamp
        val errRes = callTool("wake_error", buildJsonObject { put("wake_id", "w_1"); put("error", "boom") })
        assertEquals("2026-12-20T04:22:49Z", errRes["at"]?.jsonPrimitive?.content)
    }
}
