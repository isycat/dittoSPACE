package space.ditto.server.ai

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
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
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.configureCoreServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class McpEpicPrefixAndAliasTest {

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
    fun mcpTaskCreateLocksDownPrefixAndUsesEpicSubPrefixAndAliases() = testApplication {
        val roadmap = RoadmapService()
        val backlog = BacklogService(
            store = InMemoryBacklogStore(),
            roadmapSubPrefixResolver = { proj, slug -> roadmap.subPrefixFor(proj, slug) },
        )
        backlog.createProject("AlphaCode", "CODE")

        val plugin = AiServerPlugin(
            mcpAuth = McpAuthenticator { tok -> if (tok == "tok-bot") "code-bot" else null },
            backlog = backlog,
            roadmap = roadmap,
            publicOrigin = "https://space.example.com",
        )
        plugin.coordinators.register(CoordinatorRecord(id = "code-bot", project = "alphacode", runtime = "mcp"))

        application {
            configureCoreServer(CoreServerConfig(version = "mcp-epic-test"), listOf(plugin))
        }

        // 1. tools/list schema for task_create must NOT expose "prefix" and MUST expose "roadmap"
        val listResp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer tok-bot")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        }
        assertEquals(HttpStatusCode.OK, listResp.status)
        val tools = CoreJson.parseToJsonElement(listResp.bodyAsText())
            .jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
        val taskCreateTool = tools.first { it.jsonObject["name"]?.jsonPrimitive?.content == "task_create" }.jsonObject
        val taskCreateProps = taskCreateTool["inputSchema"]!!.jsonObject["properties"]!!.jsonObject
        assertFalse("prefix" in taskCreateProps, "task_create MCP schema must not contain 'prefix'")
        assertTrue("roadmap" in taskCreateProps, "task_create MCP schema must contain 'roadmap'")

        // Every tool says what it accepts, so robots do not have to guess.
        val takesNothing = setOf("whoami", "lawbook_read", "tag_schema", "project_list", "people_list", "chat_channels", "wiki_spaces")
        val undescribed = tools.map { it.jsonObject }.filter { tool ->
            val names = tool["inputSchema"]!!.jsonObject["properties"]?.jsonObject?.keys.orEmpty()
            (names - "coordinator").isEmpty()
        }.map { it["name"]!!.jsonPrimitive.content }.toSet()
        assertEquals(takesNothing, undescribed)
        val comment = tools.first { it.jsonObject["name"]?.jsonPrimitive?.content == "task_comment" }.jsonObject["inputSchema"]!!.jsonObject
        assertEquals(listOf("id", "text_md"), comment["required"]!!.jsonArray.map { it.jsonPrimitive.content })

        // 2. roadmap_set / roadmap_get / roadmap_list expose sub_prefix
        val rmSet = CoreJson.parseToJsonElement(
            mcpCall(
                "tok-bot",
                "roadmap_set",
                buildJsonObject {
                    put("project", "alphacode")
                    put("slug", "fast-start")
                    put("title", "Fast Startup")
                    put("sub_prefix", "PERF")
                },
            ),
        ).jsonObject
        assertEquals("PERF", rmSet["sub_prefix"]?.jsonPrimitive?.content)

        val rmGet = CoreJson.parseToJsonElement(
            mcpCall("tok-bot", "roadmap_get", buildJsonObject { put("project", "alphacode"); put("slug", "fast-start") }),
        ).jsonObject
        assertEquals("PERF", rmGet["sub_prefix"]?.jsonPrimitive?.content)

        val rmList = CoreJson.parseToJsonElement(
            mcpCall("tok-bot", "roadmap_list", buildJsonObject { put("project", "alphacode") }),
        ).jsonObject
        assertEquals("PERF", rmList["entries"]!!.jsonArray.single().jsonObject["sub_prefix"]?.jsonPrimitive?.content)

        // An unknown entry is refused, with the ones there are.
        val unknown = mcpCall(
            "tok-bot",
            "task_create",
            buildJsonObject { put("project", "alphacode"); put("title", "Lost"); put("roadmap", "no-such") },
        )
        assertTrue("no-such" in unknown && "fast-start" in unknown, unknown)

        // 3. task_create ignores any rogue "prefix" arg and strictly derives CODE-PERF-1 from roadmap epic
        val createdEpicTask = CoreJson.parseToJsonElement(
            mcpCall(
                "tok-bot",
                "task_create",
                buildJsonObject {
                    put("project", "alphacode")
                    put("title", "Eliminate cold start lag")
                    put("roadmap", "fast-start")
                    put("prefix", "ROGUE")
                },
            ),
        ).jsonObject
        assertEquals("CODE-PERF-1", createdEpicTask["id"]?.jsonPrimitive?.content)
        assertEquals("fast-start", createdEpicTask["roadmap"]?.jsonPrimitive?.content)

        // 4. Plain item migrated to CODE-PERF-2 can be accessed, commented, claimed & released via old alias CODE-1
        val plainTask = CoreJson.parseToJsonElement(
            mcpCall(
                "tok-bot",
                "task_create",
                buildJsonObject {
                    put("project", "alphacode")
                    put("title", "Plain task to migrate")
                    put("prefix", "CUSTOM")
                },
            ),
        ).jsonObject
        assertEquals("CODE-1", plainTask["id"]?.jsonPrimitive?.content)

        backlog.migrateItemId("alphacode", "CODE-1", roadmap = "fast-start", actorId = "alice", actorRole = "owner")

        val gotViaAlias = CoreJson.parseToJsonElement(
            mcpCall("tok-bot", "task_get", buildJsonObject { put("id", "CODE-1") }),
        ).jsonObject
        assertEquals("CODE-PERF-2", gotViaAlias["id"]?.jsonPrimitive?.content)

        val commentedViaAlias = CoreJson.parseToJsonElement(
            mcpCall("tok-bot", "task_comment", buildJsonObject { put("project", "alphacode"); put("id", "CODE-1"); put("text_md", "Hello via alias") }),
        ).jsonObject
        assertEquals("CODE-PERF-2", commentedViaAlias["id"]?.jsonPrimitive?.content)
        assertEquals(1, commentedViaAlias["comments"]!!.jsonArray.size)

        val claimedViaAlias = CoreJson.parseToJsonElement(
            mcpCall("tok-bot", "claim_acquire", buildJsonObject { put("project", "alphacode"); put("id", "CODE-1") }),
        ).jsonObject
        assertEquals("true", claimedViaAlias["claimed"]?.jsonPrimitive?.content)
        assertEquals("CODE-PERF-2", claimedViaAlias["id"]?.jsonPrimitive?.content)

        val releasedViaCanon = CoreJson.parseToJsonElement(
            mcpCall("tok-bot", "claim_release", buildJsonObject { put("project", "alphacode"); put("id", "CODE-PERF-2") }),
        ).jsonObject
        assertEquals("true", releasedViaCanon["released"]?.jsonPrimitive?.content)
        assertEquals("CODE-PERF-2", releasedViaCanon["id"]?.jsonPrimitive?.content)

        // 5. A code link names a commit; the entry lists its items, and the links of the done ones.
        val site = "https://github.com/a/b/blob"
        fun code(url: String) = buildJsonObject { put("id", "CODE-PERF-1"); put("type", "code"); put("url", url) }
        assertTrue("permalink" in mcpCall("tok-bot", "link_add", code("$site/main/x.kt")))
        mcpCall("tok-bot", "link_add", code("$site/${"a".repeat(40)}/x.kt#L3"))
        mcpCall("tok-bot", "task_set_state", buildJsonObject { put("id", "CODE-PERF-1"); put("state", "done") })
        val entry = CoreJson.parseToJsonElement(
            mcpCall("tok-bot", "roadmap_get", buildJsonObject { put("project", "alphacode"); put("slug", "fast-start") }),
        ).jsonObject
        assertEquals(setOf("CODE-PERF-1", "CODE-PERF-2"), entry["items"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }.toSet())
        assertEquals("CODE-PERF-1", entry["done_links"]!!.jsonArray.single().jsonObject["item"]?.jsonPrimitive?.content)

        // 6. The backlog can be searched by entry.
        suspend fun found(q: String) = CoreJson.parseToJsonElement(
            mcpCall("tok-bot", "task_list", buildJsonObject { put("project", "alphacode"); put("q", q) }),
        ).jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }.toSet()
        mcpCall("tok-bot", "task_create", buildJsonObject { put("project", "alphacode"); put("title", "Loose") })
        assertEquals(setOf("CODE-PERF-1", "CODE-PERF-2"), found("roadmap:fast-start"))
        assertEquals(1, found("roadmap:none").size)
    }
}
