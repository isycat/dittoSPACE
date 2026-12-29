package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.CoreServerConfig
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiService
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class McpFullToolsTest {
    private val samplePng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.mcpCall(
        token: String,
        tool: String,
        args: JsonObject = JsonObject(emptyMap()),
    ): String {
        val reqBody = CoreJson.encodeToString(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "tools/call")
                put("params", buildJsonObject {
                    put("name", tool)
                    put("arguments", args)
                })
            },
        )
        val resp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(reqBody)
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        return CoreJson.parseToJsonElement(resp.bodyAsText())
            .jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
    }

    @Test
    fun aRefusedItemSaysWhyAndIsNotCreated() = testApplication {
        val backlog = BacklogService(InMemoryBacklogStore())
        backlog.createProject("examplecad", "CAD")
        val plugin = AiServerPlugin(
            mcpAuth = McpAuthenticator { if (it == "tok") "claude-1" else null },
            backlog = backlog,
            publicOrigin = "https://dittospace.example.com",
        )
        plugin.coordinators.register(CoordinatorRecord(id = "cad-claude-1", project = "examplecad", runtime = "claude-1"))
        application { configureCoreServer(CoreServerConfig(version = "mcp-refusal-test"), listOf(plugin)) }

        suspend fun create(vararg args: Pair<String, String>) = mcpCall("tok", "task_create", buildJsonObject {
            put("title", "Example")
            for ((k, v) in args) put(k, v)
        })
        assertEquals("error: project is required", create("coordinator" to "cad-claude-1"))
        assertEquals("error: invalid project", create("coordinator" to "cad-claude-1", "project" to "a/b"))
        assertEquals(
            "error: unknown coordinator nobody: call register with your project first",
            create("coordinator" to "nobody", "project" to "examplecad"),
        )
        assertTrue(backlog.listItems("examplecad").isEmpty())
        assertTrue("Example" in create("coordinator" to "cad-claude-1", "project" to "examplecad"))
        assertEquals(1, backlog.listItems("examplecad").size)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun allRoadmapWikiLinksAgentStatusImagesClaimsChatJoinAndWakeErrorToolsWork() = testApplication {
        val accessControl = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                roles = AccessConfig.DEFAULT.roles + (
                    "full-robot" to (
                        AccessConfig.DEFAULT.roles["robot"].orEmpty() +
                            Permission.WIKI_DELETE +
                            Permission.PROJECT_ICON_WRITE
                        )
                    ),
                actors = mapOf("ds-ag" to listOf("full-robot")),
            ),
        )
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = accessControl)
        val chatExt = ChatExtensions(chat, chatStore, accessControl = accessControl)
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = accessControl)
        backlog.createProject("dittoSPACE", "DS")
        val roadmap = RoadmapService()
        val wiki = WikiService(InMemoryWikiStore())
        val imageStore = InMemoryImageStore()
        val mockHttp = HttpClient(MockEngine { req ->
            if (req.url.toString() == "https://cdn.example.com/logo.png") {
                respond(
                    content = samplePng,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "image/png"),
                )
            } else {
                respond("not found", HttpStatusCode.NotFound)
            }
        })

        val plugin = AiServerPlugin(
            mcpAuth = McpAuthenticator { tok ->
                when (tok) {
                    "tok-ag" -> "ds-ag"
                    "tok-codex" -> "ds-codex"
                    else -> null
                }
            },
            chat = chat,
            chatExtensions = chatExt,
            backlog = backlog,
            roadmap = roadmap,
            wiki = wiki,
            imageStore = imageStore,
            publicOrigin = "https://dittospace.example.com",
            http = mockHttp,
            accessControl = accessControl,
            dnsResolver = { host -> if (host == "cdn.example.com") listOf("93.184.216.34") else emptyList() },
        )
        plugin.coordinators.register(CoordinatorRecord(id = "ds-ag", project = "dittospace", runtime = "antigravity"))
        plugin.coordinators.register(CoordinatorRecord(id = "ds-codex", project = "dittospace", runtime = "codex"))

        application {
            configureCoreServer(CoreServerConfig(version = "mcp-full-test"), listOf(plugin))
        }

        // 1. tools/list registers every expected tool
        val listResp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer tok-ag")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        }
        assertEquals(HttpStatusCode.OK, listResp.status)
        val listedTools = CoreJson.parseToJsonElement(listResp.bodyAsText())
            .jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
            .toSet()
        for (expected in listOf(
            "roadmap_list", "roadmap_get", "roadmap_set", "roadmap_set_state",
            "wiki_spaces", "wiki_list", "wiki_get", "wiki_set", "wiki_move", "wiki_delete", "wiki_history", "wiki_search",
            "link_add", "link_remove", "agent_status",
            "image_get", "image_upload", "image_upload_url",
            "chat_join", "chat_leave", "robot_remove", "channel_set_robots",
            "claim_acquire", "claim_release", "claim_renew",
            "project_set_icon", "wake_error", "pause", "unpause",
        )) {
            assertTrue(expected in listedTools, "Expected MCP tool $expected in tools/list")
        }

        // 2. Roadmap tools
        val rmCreated = CoreJson.parseToJsonElement(
            mcpCall(
                "tok-ag",
                "roadmap_set",
                buildJsonObject {
                    put("project", "dittospace")
                    put("slug", "kotlin-cutover")
                    put("title", "Kotlin Native Cutover")
                    put("section", "Backend")
                    put("body_md", "Ship 100% Kotlin/Native.")
                    put("order", 1)
                },
            ),
        ).jsonObject
        assertEquals("kotlin-cutover", rmCreated["slug"]?.jsonPrimitive?.content)
        assertEquals("planned", rmCreated["state"]?.jsonPrimitive?.content)

        val rmState = CoreJson.parseToJsonElement(
            mcpCall(
                "tok-ag",
                "roadmap_set_state",
                buildJsonObject {
                    put("project", "dittospace")
                    put("slug", "kotlin-cutover")
                    put("state", "active")
                    put("note", "started")
                },
            ),
        ).jsonObject
        assertEquals("active", rmState["state"]?.jsonPrimitive?.content)

        val rmList = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "roadmap_list", buildJsonObject { put("project", "dittospace") }),
        ).jsonObject
        assertEquals(1, rmList["entries"]!!.jsonArray.size)

        val rmGet = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "roadmap_get", buildJsonObject { put("project", "dittospace"); put("slug", "kotlin-cutover") }),
        ).jsonObject
        assertEquals("Kotlin Native Cutover", rmGet["title"]?.jsonPrimitive?.content)

        // 3. Wiki tools
        val wCreated = CoreJson.parseToJsonElement(
            mcpCall(
                "tok-ag",
                "wiki_set",
                buildJsonObject {
                    put("space", "dittospace")
                    put("path", "arch/overview")
                    put("title", "Architecture Overview")
                    put("kind", "design")
                    put("body_md", "# Architecture\n\nFirestore chunks + MCP parity.")
                },
            ),
        ).jsonObject
        assertEquals("arch/overview", wCreated["path"]?.jsonPrimitive?.content)

        val wSpaces = CoreJson.parseToJsonElement(mcpCall("tok-ag", "wiki_spaces")).jsonArray
        assertTrue(wSpaces.any { it.jsonObject["space"]?.jsonPrimitive?.content == "dittospace" })

        val wList = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "wiki_list", buildJsonObject { put("project", "dittospace") }),
        ).jsonArray
        assertEquals(1, wList.size)

        val wGet = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "wiki_get", buildJsonObject { put("space", "dittospace"); put("path", "arch/overview") }),
        ).jsonObject
        assertTrue(wGet["body_md"]!!.jsonPrimitive.content.contains("Firestore chunks"))

        val wSearch = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "wiki_search", buildJsonObject { put("q", "Firestore") }),
        ).jsonArray
        assertEquals(1, wSearch.size)

        val wHist = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "wiki_history", buildJsonObject { put("space", "dittospace"); put("path", "arch/overview") }),
        ).jsonObject
        assertEquals(1, wHist["commits"]!!.jsonArray.size)

        val wMoved = CoreJson.parseToJsonElement(
            mcpCall(
                "tok-ag",
                "wiki_move",
                buildJsonObject {
                    put("space", "dittospace")
                    put("from", "arch/overview")
                    put("to", "arch/v2")
                },
            ),
        ).jsonObject
        assertEquals("arch/v2", wMoved["path"]?.jsonPrimitive?.content)

        val wDel = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "wiki_delete", buildJsonObject { put("space", "dittospace"); put("path", "arch/v2") }),
        ).jsonObject
        assertEquals("true", wDel["deleted"]?.jsonPrimitive?.content)

        // 4. Task default priority + links + claims
        val createdTask = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "task_create", buildJsonObject { put("project", "dittospace"); put("title", "Verify links") }),
        ).jsonObject
        val itemId = createdTask["id"]!!.jsonPrimitive.content
        assertEquals("DS-1", itemId)

        val linked = CoreJson.parseToJsonElement(
            mcpCall(
                "tok-ag",
                "link_add",
                buildJsonObject {
                    put("project", "dittospace")
                    put("id", itemId)
                    put("type", "pr")
                    put("url", "https://github.com/org/repo/pull/42")
                    put("label", "PR #42")
                    put("status", "open")
                },
            ),
        ).jsonObject
        assertEquals(1, linked["links"]!!.jsonArray.size)

        val unlinked = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "link_remove", buildJsonObject { put("project", "dittospace"); put("id", itemId); put("index", 0) }),
        ).jsonObject
        assertEquals(0, unlinked["links"]!!.jsonArray.size)

        // Claims: acquire -> conflict -> renew -> release
        val claim1 = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "claim_acquire", buildJsonObject { put("project", "dittospace"); put("id", itemId); put("ttl_minutes", 30) }),
        ).jsonObject
        assertEquals("true", claim1["claimed"]?.jsonPrimitive?.content)

        val conflict = CoreJson.parseToJsonElement(
            mcpCall("tok-codex", "claim_acquire", buildJsonObject { put("project", "dittospace"); put("id", itemId) }),
        ).jsonObject
        assertEquals("claim_conflict", conflict["error"]?.jsonPrimitive?.content)
        assertEquals("ds-ag", conflict["held_by"]?.jsonPrimitive?.content)

        val renewed = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "claim_renew", buildJsonObject { put("project", "dittospace"); put("id", itemId); put("ttl_minutes", 90) }),
        ).jsonObject
        assertEquals("true", renewed["renewed"]?.jsonPrimitive?.content)

        // Agent status
        val stUpdated = CoreJson.parseToJsonElement(
            mcpCall(
                "tok-ag",
                "agent_status",
                buildJsonObject {
                    put("status", "working")
                    put("task", itemId)
                    put("note", "shipping parity fixes")
                },
            ),
        ).jsonObject
        assertEquals("working", stUpdated["status"]?.jsonPrimitive?.content)
        assertEquals("DS-1", stUpdated["task"]?.jsonPrimitive?.content)
        assertEquals("shipping parity fixes", stUpdated["note"]?.jsonPrimitive?.content)
        assertEquals(1, stUpdated["claims"]!!.jsonArray.size)

        val stByProject = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "agent_status", buildJsonObject { put("project", "dittospace") }),
        ).jsonObject
        assertEquals(2, stByProject["coordinators"]!!.jsonArray.size)

        val released = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "claim_release", buildJsonObject { put("project", "dittospace"); put("id", itemId) }),
        ).jsonObject
        assertEquals("true", released["released"]?.jsonPrimitive?.content)

        // 5. Images: upload base64, get, upload_url (endpoint + fetch)
        val uploaded = CoreJson.parseToJsonElement(
            mcpCall(
                "tok-ag",
                "image_upload",
                buildJsonObject {
                    put("data_base64", Base64.encode(samplePng))
                    put("content_type", "image/png")
                    put("filename", "shot.png")
                },
            ),
        ).jsonObject
        val imgId = uploaded["id"]!!.jsonPrimitive.content
        assertTrue(imgId.endsWith(".png"))
        assertEquals("image/png", uploaded["content_type"]?.jsonPrimitive?.content)

        val fetched = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "image_get", buildJsonObject { put("id", "/img/$imgId") }),
        ).jsonObject
        assertEquals(Base64.encode(samplePng), fetched["data_base64"]?.jsonPrimitive?.content)

        val endpointInfo = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "image_upload_url"),
        ).jsonObject
        assertEquals("https://dittospace.example.com/api/images", endpointInfo["upload_url"]?.jsonPrimitive?.content)

        val uploadedFromUrl = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "image_upload_url", buildJsonObject { put("url", "https://cdn.example.com/logo.png") }),
        ).jsonObject
        assertEquals(imgId, uploadedFromUrl["id"]?.jsonPrimitive?.content)

        // 6. Chat join / leave, project_set_icon, wake_error
        val joined = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "chat_join", buildJsonObject { put("channel", "host") }),
        ).jsonObject
        assertTrue(joined["subscriptions"]!!.jsonArray.any { it.jsonPrimitive.content == "host" })

        val left = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "chat_leave", buildJsonObject { put("channel", "host") }),
        ).jsonObject
        assertTrue(left["subscriptions"]!!.jsonArray.none { it.jsonPrimitive.content == "host" })

        val iconRes = CoreJson.parseToJsonElement(
            mcpCall("tok-ag", "project_set_icon", buildJsonObject { put("project", "dittospace"); put("icon", "🚀") }),
        ).jsonObject
        assertEquals("true", iconRes["ok"]?.jsonPrimitive?.content)
        assertEquals("🚀", iconRes["icon"]?.jsonPrimitive?.content)

        chat.createChannel("dittospace", project = "dittospace", owners = listOf("ds-ag"), actorRole = "owner")
        chat.postMessage("dittospace", "remy", "@ds-ag check this", actorRole = "owner")
        val pendingWake = plugin.coordinators.pendingFor("ds-ag").single()
        val wakeErr = CoreJson.parseToJsonElement(
            mcpCall(
                "tok-ag",
                "wake_error",
                buildJsonObject {
                    put("wake_id", pendingWake.id)
                    put("error", "tool timeout")
                },
            ),
        ).jsonObject
        assertEquals("true", wakeErr["recorded"]?.jsonPrimitive?.content)
        assertEquals("failed", plugin.coordinators.pendingFor("ds-ag").single().state)
    }
}
