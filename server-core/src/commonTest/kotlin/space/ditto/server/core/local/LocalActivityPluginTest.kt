package space.ditto.server.core.local

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.LocalhostOnlyPlugin
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.ensureDir
import space.ditto.server.core.parseIsoTimestampMillis
import space.ditto.server.core.readFileBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LocalActivityPluginTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun mcpPushStoresPrivatelyAndAggregatesProjectsSubtasksAndUnknown() = testApplication {
        val nowMs = parseIsoTimestampMillis("2026-12-21T12:00:00Z")!!
        val storageDir = "build/tmp/activity-plugin-test-${currentEpochMillis()}"
        ensureDir(storageDir)
        val store = LocalActivityStore(storageDir, nowMillis = { nowMs })
        val routes = LocalActivityRoutes(store, port = 18475)

        application {
            install(LocalhostOnlyPlugin)
            routing { routes.install(this) }
        }

        // External Host rejected
        val badHost = client.get("/api/local/activity/status") {
            header(HttpHeaders.Host, "evil.example:18475")
        }
        assertEquals(HttpStatusCode.Forbidden, badHost.status)

        // MCP tools/list exposes activity_push, activity_query, activity_delete, activity_status
        val listResp = client.post("/mcp") {
            header(HttpHeaders.Host, "127.0.0.1:18475")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
        }
        assertEquals(HttpStatusCode.OK, listResp.status)
        assertTrue(listResp.bodyAsText().contains("activity_push"))

        // Push mixed entries:
        // - examplecad with subtask CAD-42 (2h) AND unaccounted examplecad time (1h -> must be "unknown" in project view!)
        // - custom project "talking to robot" with NO subtasks (4h -> must be 100% "unknown" in project view!)
        val pushResp = client.post("/mcp") {
            header(HttpHeaders.Host, "127.0.0.1:18475")
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "jsonrpc":"2.0","id":2,"method":"tools/call",
                  "params":{
                    "name":"activity_push",
                    "arguments":{
                      "entries":[
                        {"id":"e1","date":"2026-12-20","duration_hours":2.0,"project":"examplecad","task_id":"CAD-42"},
                        {"id":"e2","date":"2026-12-20","duration_hours":1.0,"project":"examplecad"},
                        {"id":"e3","date":"2026-12-21","duration_hours":4.0,"project":"talking to robot"}
                      ]
                    }
                  }
                }
                """.trimIndent(),
            )
        }
        assertEquals(HttpStatusCode.OK, pushResp.status, pushResp.bodyAsText())
        assertNotNull(readFileBytes("$storageDir/entries.jsonl"))

        // All-projects view shows projects ("talking to robot" = 4h, "examplecad" = 3h)
        val allResp = client.get("/api/local/activity?from=2026-12-19&to=2026-12-21") {
            header(HttpHeaders.Host, "127.0.0.1:18475")
        }
        assertEquals(HttpStatusCode.OK, allResp.status)
        val allObj = json.parseToJsonElement(allResp.bodyAsText()).jsonObject
        assertEquals("projects", allObj["mode"]!!.jsonPrimitive.content)
        val allSeries = allObj["series"]!!.jsonArray
        assertEquals(2, allSeries.size)
        assertEquals("talking to robot", allSeries[0].jsonObject["key"]!!.jsonPrimitive.content)
        assertEquals(4.0, allSeries[0].jsonObject["total_hours"]!!.jsonPrimitive.double)
        assertEquals("examplecad", allSeries[1].jsonObject["key"]!!.jsonPrimitive.content)
        assertEquals(3.0, allSeries[1].jsonObject["total_hours"]!!.jsonPrimitive.double)

        // Project-specific view for examplecad shows CAD-42 (2h) + unknown (1h remaining unaccounted time)
        val cadResp = client.get("/api/local/activity?from=2026-12-19&to=2026-12-21&project=examplecad") {
            header(HttpHeaders.Host, "127.0.0.1:18475")
        }
        assertEquals(HttpStatusCode.OK, cadResp.status)
        val cadObj = json.parseToJsonElement(cadResp.bodyAsText()).jsonObject
        assertEquals("subtasks", cadObj["mode"]!!.jsonPrimitive.content)
        val cadSeries = cadObj["series"]!!.jsonArray
        assertEquals(2, cadSeries.size)
        assertEquals("CAD-42", cadSeries[0].jsonObject["key"]!!.jsonPrimitive.content)
        assertEquals(2.0, cadSeries[0].jsonObject["total_hours"]!!.jsonPrimitive.double)
        assertEquals("unknown", cadSeries[1].jsonObject["key"]!!.jsonPrimitive.content)
        assertEquals(1.0, cadSeries[1].jsonObject["total_hours"]!!.jsonPrimitive.double)

        // Project-specific view with NO subtasks ("talking to robot") fills 100% with "unknown"
        val robotResp = client.get("/api/local/activity?from=2026-12-19&to=2026-12-21&project=talking%20to%20robot") {
            header(HttpHeaders.Host, "127.0.0.1:18475")
        }
        assertEquals(HttpStatusCode.OK, robotResp.status)
        val robotObj = json.parseToJsonElement(robotResp.bodyAsText()).jsonObject
        val robotSeries = robotObj["series"]!!.jsonArray
        assertEquals(1, robotSeries.size)
        assertEquals("unknown", robotSeries[0].jsonObject["key"]!!.jsonPrimitive.content)
        assertEquals(4.0, robotSeries[0].jsonObject["total_hours"]!!.jsonPrimitive.double)
    }
}
