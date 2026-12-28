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
import space.ditto.server.core.configureCoreServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class McpProjectItemsTest {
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
    fun mcpProjectListIncludesMetadataAndTaskToolsSupportProjectItems() = testApplication {
        val backlog = BacklogService(InMemoryBacklogStore())
        backlog.createProject(
            name = "Portfolio",
            key = "PORT",
            description = "Cross-project tracking",
            tags = listOf("Exec", "planning", "exec"),
        )
        backlog.createProject(
            name = "Mobile App",
            key = "MOB",
            description = "iOS and Android client",
            tags = listOf("iOS", "Android"),
        )
        backlog.createProject(
            name = "Web App",
            key = "WAPP",
            description = "Browser client",
            tags = listOf("Web"),
        )

        val plugin = AiServerPlugin(
            mcpAuth = McpAuthenticator { if (it == "tok") "port-bot" else null },
            backlog = backlog,
            publicOrigin = "https://dittospace.example.com",
        )
        plugin.coordinators.register(CoordinatorRecord(id = "port-bot", project = "portfolio", runtime = "claude"))
        application { configureCoreServer(CoreServerConfig(version = "mcp-project-items-test"), listOf(plugin)) }

        // 1. project_list includes description and normalized tags
        val projArr = CoreJson.parseToJsonElement(mcpCall("tok", "project_list")).jsonArray
        val portProj = projArr.first { it.jsonObject["id"]!!.jsonPrimitive.content == "portfolio" }.jsonObject
        assertEquals("Cross-project tracking", portProj["description"]!!.jsonPrimitive.content)
        assertEquals(listOf("Exec", "planning"), portProj["tags"]!!.jsonArray.map { it.jsonPrimitive.content })

        // 2. tag_schema lists "project" kind
        val schema = CoreJson.parseToJsonElement(mcpCall("tok", "tag_schema")).jsonObject
        assertTrue(schema["kinds"]!!.jsonArray.any { it.jsonPrimitive.content == "project" })

        // 3. task_create supports kind="project" with linked_project and omitted title
        val created = CoreJson.parseToJsonElement(
            mcpCall(
                "tok",
                "task_create",
                buildJsonObject {
                    put("project", "portfolio")
                    put("kind", "project")
                    put("linked_project", "mobile-app")
                },
            ),
        ).jsonObject
        val id = created["id"]!!.jsonPrimitive.content
        assertEquals("project", created["kind"]!!.jsonPrimitive.content)
        assertEquals("mobile-app", created["linked_project"]!!.jsonPrimitive.content)
        assertEquals("", created["title"]!!.jsonPrimitive.content)

        // 4. task_list tag filter merges linked project tags
        val filteredByLinkedTag = CoreJson.parseToJsonElement(
            mcpCall(
                "tok",
                "task_list",
                buildJsonObject {
                    put("project", "portfolio")
                    put("tag", "ios")
                },
            ),
        ).jsonArray
        assertEquals(listOf(id), filteredByLinkedTag.map { it.jsonObject["id"]!!.jsonPrimitive.content })

        // 5. task_set_fields updates linked_project cleanly
        val updated = CoreJson.parseToJsonElement(
            mcpCall(
                "tok",
                "task_set_fields",
                buildJsonObject {
                    put("project", "portfolio")
                    put("id", id)
                    put("linked_project", "web-app")
                },
            ),
        ).jsonObject
        assertEquals("web-app", updated["linked_project"]!!.jsonPrimitive.content)

        // 6. task_assign is refused for project items
        val assignErr = mcpCall(
            "tok",
            "task_assign",
            buildJsonObject {
                put("project", "portfolio")
                put("id", id)
                put("assignee", "port-bot")
            },
        )
        assertTrue(assignErr.contains("Project items cannot be assigned"), "Expected refusal, got: $assignErr")
    }
}
