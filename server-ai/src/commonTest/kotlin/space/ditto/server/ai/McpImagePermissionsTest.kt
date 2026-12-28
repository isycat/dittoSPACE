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
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.images.InMemoryImageStore
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class McpImagePermissionsTest {

    private val samplePng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    private suspend fun ApplicationTestBuilder.callMcpText(
        token: String,
        tool: String,
        args: JsonObject,
    ): String {
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            put("params", buildJsonObject {
                put("name", tool)
                put("arguments", args)
            })
        }
        val resp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(JsonObject.serializer(), req))
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        return CoreJson.parseToJsonElement(resp.bodyAsText())
            .jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
    }

    @Test
    fun mcpImageGetAndUploadEnforceProjectChannelAndFailClosedRules() = testApplication {
        val ac = AccessControl(
            initialConfig = AccessConfig(
                roles = AccessConfig.DEFAULT.roles + (
                    "no-backlog-bot" to setOf(Permission.PROJECTS_READ, Permission.CHANNELS_READ_PUBLIC)
                    ) + (
                    "no-chat-bot" to setOf(Permission.PROJECTS_READ, Permission.BACKLOG_READ)
                    ),
                actors = mapOf(
                    "admin-bot" to listOf("owner"),
                    "no-backlog-bot" to listOf("no-backlog-bot"),
                    "no-chat-bot" to listOf("no-chat-bot"),
                ),
                projects = mapOf(
                    "secret" to mapOf("sec-bot" to listOf("robot")),
                ),
                privateProjects = setOf("secret"),
            ),
        )
        val backlogStore = InMemoryBacklogStore()
        val backlog = BacklogService(backlogStore, accessControl = ac)
        backlog.createProject("Alpha", "AL")
        backlog.createProject("Secret", "SEC")
        backlog.updateProject("secret", private = true)

        val chatStore = InMemoryChatStore()
        val chat = ChatService(
            chatStore,
            accessControl = ac,
            projectPrivateResolver = { id -> backlog.listProjects().firstOrNull { it.id == id }?.private == true },
        )
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)
        chat.createChannel("general", topic = "Public", public = true, actorId = "erin", actorRole = "owner")
        chat.createChannel("secret-chan", project = "secret", public = true, actorId = "erin", actorRole = "owner")
        chat.createChannel(
            "priv-room",
            owners = listOf("erin", "sec-bot"),
            public = false,
            actorId = "erin",
            actorRole = "owner",
        )
        val dm = chatExt.openDm("erin", listOf("sec-bot"), actorRole = "owner")

        val imageStore = InMemoryImageStore()
        val coords = CoordinatorRegistry(accessControl = ac)
        coords.register(CoordinatorRecord(id = "pub-bot", project = "alpha", runtime = "antigravity"))
        coords.register(CoordinatorRecord(id = "sec-bot", project = "secret", runtime = "claude"))
        coords.register(CoordinatorRecord(id = "admin-bot", project = "alpha", runtime = "codex"))
        coords.register(CoordinatorRecord(id = "no-backlog-bot", project = "alpha", runtime = "codex"))
        coords.register(CoordinatorRecord(id = "no-chat-bot", project = "alpha", runtime = "codex"))

        val mcp = McpHandler(
            auth = McpAuthenticator { tok -> tok.removePrefix("tok-") },
            coordinators = coords,
            lawbook = LawbookService(),
            chat = chat,
            chatExtensions = chatExt,
            backlog = backlog,
            imageStore = imageStore,
            accessControl = ac,
        )
        application { routing { mcp.install(this) } }

        // 1. Public project upload (inherits pub-bot's project "alpha")
        val pubUpTxt = callMcpText(
            "tok-pub-bot",
            "image_upload",
            buildJsonObject { put("data_base64", Base64.encode(samplePng)) },
        )
        val pubUp = CoreJson.parseToJsonElement(pubUpTxt).jsonObject
        val pubId = pubUp["id"]!!.jsonPrimitive.content
        assertEquals("alpha", pubUp["project"]?.jsonPrimitive?.content)
        assertEquals("alpha", imageStore.getMetadata("img/$pubId")?.project)

        assertTrue("data_base64" in callMcpText("tok-pub-bot", "image_get", buildJsonObject { put("id", pubId) }))
        assertTrue("data_base64" in callMcpText("tok-sec-bot", "image_get", buildJsonObject { put("id", pubId) }))
        assertTrue("data_base64" in callMcpText("tok-admin-bot", "image_get", buildJsonObject { put("id", pubId) }))
        // Robot without BACKLOG_READ cannot read project image
        val deniedNoBacklog = callMcpText("tok-no-backlog-bot", "image_get", buildJsonObject { put("id", pubId) })
        assertTrue(deniedNoBacklog.startsWith("error: forbidden"), deniedNoBacklog)

        // 2. Private project upload & read
        val deniedSecUpload = callMcpText(
            "tok-pub-bot",
            "image_upload",
            buildJsonObject { put("data_base64", Base64.encode(samplePng)); put("project", "secret") },
        )
        assertTrue(deniedSecUpload.startsWith("error:"), deniedSecUpload)

        val secUpTxt = callMcpText(
            "tok-sec-bot",
            "image_upload",
            buildJsonObject { put("data_base64", Base64.encode(samplePng)); put("project", "secret") },
        )
        val secId = CoreJson.parseToJsonElement(secUpTxt).jsonObject["id"]!!.jsonPrimitive.content
        assertEquals("secret", imageStore.getMetadata("img/$secId")?.project)

        assertTrue("data_base64" in callMcpText("tok-sec-bot", "image_get", buildJsonObject { put("id", secId) }))
        assertTrue("data_base64" in callMcpText("tok-admin-bot", "image_get", buildJsonObject { put("id", secId) }))
        val deniedSecRead = callMcpText("tok-pub-bot", "image_get", buildJsonObject { put("id", secId) })
        assertTrue(deniedSecRead.startsWith("error: forbidden"), deniedSecRead)

        // 3. Public channel image
        val genUpTxt = callMcpText(
            "tok-pub-bot",
            "image_upload",
            buildJsonObject { put("data_base64", Base64.encode(samplePng)); put("channel", "general") },
        )
        val genId = CoreJson.parseToJsonElement(genUpTxt).jsonObject["id"]!!.jsonPrimitive.content
        assertEquals("general", imageStore.getMetadata("img/$genId")?.channel)

        assertTrue("data_base64" in callMcpText("tok-pub-bot", "image_get", buildJsonObject { put("id", genId) }))
        assertTrue("data_base64" in callMcpText("tok-no-backlog-bot", "image_get", buildJsonObject { put("id", genId) }))
        val deniedNoChat = callMcpText("tok-no-chat-bot", "image_get", buildJsonObject { put("id", genId) })
        assertTrue(deniedNoChat.startsWith("error: forbidden"), deniedNoChat)

        // 4. Public channel tied to a private project
        val secChanUpTxt = callMcpText(
            "tok-sec-bot",
            "image_upload",
            buildJsonObject { put("data_base64", Base64.encode(samplePng)); put("channel", "secret-chan") },
        )
        val secChanId = CoreJson.parseToJsonElement(secChanUpTxt).jsonObject["id"]!!.jsonPrimitive.content
        assertTrue("data_base64" in callMcpText("tok-sec-bot", "image_get", buildJsonObject { put("id", secChanId) }))
        assertTrue("data_base64" in callMcpText("tok-admin-bot", "image_get", buildJsonObject { put("id", secChanId) }))
        val deniedSecChan = callMcpText("tok-pub-bot", "image_get", buildJsonObject { put("id", secChanId) })
        assertTrue(deniedSecChan.startsWith("error: forbidden"), deniedSecChan)

        // 5. Private channel & DM images
        val privRoomUpTxt = callMcpText(
            "tok-sec-bot",
            "image_upload",
            buildJsonObject { put("data_base64", Base64.encode(samplePng)); put("channel", "priv-room") },
        )
        val privRoomId = CoreJson.parseToJsonElement(privRoomUpTxt).jsonObject["id"]!!.jsonPrimitive.content
        assertTrue("data_base64" in callMcpText("tok-sec-bot", "image_get", buildJsonObject { put("id", privRoomId) }))
        assertTrue("data_base64" in callMcpText("tok-admin-bot", "image_get", buildJsonObject { put("id", privRoomId) }))
        val deniedPrivRoom = callMcpText("tok-pub-bot", "image_get", buildJsonObject { put("id", privRoomId) })
        assertTrue(deniedPrivRoom.startsWith("error: forbidden"), deniedPrivRoom)

        val dmUpTxt = callMcpText(
            "tok-sec-bot",
            "image_upload",
            buildJsonObject { put("data_base64", Base64.encode(samplePng)); put("channel", dm.id) },
        )
        val dmId = CoreJson.parseToJsonElement(dmUpTxt).jsonObject["id"]!!.jsonPrimitive.content
        assertTrue("data_base64" in callMcpText("tok-sec-bot", "image_get", buildJsonObject { put("id", dmId) }))
        assertTrue("data_base64" in callMcpText("tok-admin-bot", "image_get", buildJsonObject { put("id", dmId) }))
        val deniedDm = callMcpText("tok-pub-bot", "image_get", buildJsonObject { put("id", dmId) })
        assertTrue(deniedDm.startsWith("error: forbidden"), deniedDm)

        // 6. Legacy image referenced in private project item -> derived & enforced
        imageStore.put("img/2026-legacysec.png", "image/png", samplePng)
        backlogStore.saveItem(
            ItemRecord(id = "SEC-1", project = "secret", title = "Secret", bodyMd = "![s](/img/2026-legacysec.png)"),
        )
        val deniedLegacySec = callMcpText("tok-pub-bot", "image_get", buildJsonObject { put("id", "2026-legacysec.png") })
        assertTrue(deniedLegacySec.startsWith("error: forbidden"), deniedLegacySec)
        assertTrue("data_base64" in callMcpText("tok-sec-bot", "image_get", buildJsonObject { put("id", "2026-legacysec.png") }))

        // 7. Unknown/legacy orphan image with no recorded place -> restricted to ADMIN only
        imageStore.put("img/2026-orphan.png", "image/png", samplePng)
        val deniedOrphanPub = callMcpText("tok-pub-bot", "image_get", buildJsonObject { put("id", "2026-orphan.png") })
        assertTrue(deniedOrphanPub.startsWith("error: forbidden"), deniedOrphanPub)
        val deniedOrphanSec = callMcpText("tok-sec-bot", "image_get", buildJsonObject { put("id", "2026-orphan.png") })
        assertTrue(deniedOrphanSec.startsWith("error: forbidden"), deniedOrphanSec)
        assertTrue("data_base64" in callMcpText("tok-admin-bot", "image_get", buildJsonObject { put("id", "2026-orphan.png") }))
    }
}
