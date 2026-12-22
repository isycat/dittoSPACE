package space.ditto.server.core.local

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.LocalhostOnlyPlugin
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.deleteFile
import space.ditto.server.core.fileExists
import space.ditto.server.core.parseIsoTimestampMillis
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** All entries here are made up. The store writes under `build/tmp`, never to the user's own activity file. */
class LocalActivityPluginTest {
    private val store = LocalActivityStore(
        "build/tmp/activity-test-${currentEpochMillis()}-${Random.nextInt(1_000_000)}",
        nowMillis = { parseIsoTimestampMillis("2026-12-21T12:00:00Z")!! },
    )

    @AfterTest
    fun cleanUp() {
        deleteFile(store.activityFile)
    }

    private fun fileText(): String = readFileBytes(store.activityFile)!!.decodeToString()

    private fun entry(id: String, date: String = "2026-12-20", seconds: Long = 60) =
        LocalActivityEntry(id = id, date = date, durationSeconds = seconds)

    private fun ApplicationTestBuilder.pushServer() = application {
        install(LocalhostOnlyPlugin)
        routing { LocalActivityPushRoutes(store).install(this) }
    }

    private suspend fun HttpClient.rpc(method: String, params: String = "{}"): HttpResponse = post("/mcp") {
        header(HttpHeaders.Host, "127.0.0.1:18475")
        contentType(ContentType.Application.Json)
        setBody("""{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}""")
    }

    /** Returns the tool's `isError` and its text. */
    private suspend fun HttpClient.push(entries: String): Pair<Boolean, String> {
        val body = rpc("tools/call", """{"name":"activity_push","arguments":{"entries":$entries}}""").bodyAsText()
        val result = Json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject
        val text = result["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        return result["isError"]!!.jsonPrimitive.boolean to text
    }

    @Test
    fun pushIsTheOnlyToolAndTheOnlyRoute() = testApplication {
        pushServer()
        val listed = Json.parseToJsonElement(client.rpc("tools/list").bodyAsText()).jsonObject
        val tools = listed["result"]!!.jsonObject["tools"]!!.jsonArray
        assertEquals(listOf("activity_push"), tools.map { it.jsonObject["name"]!!.jsonPrimitive.content })

        for (removed in listOf("activity_query", "activity_delete", "activity_status")) {
            val body = client.rpc("tools/call", """{"name":"$removed","arguments":{}}""").bodyAsText()
            assertTrue("Unknown tool" in body, body)
        }
        for (path in listOf("/api/local/activity", "/api/local/activity/status", "/mcp", "/")) {
            val status = client.get(path) { header(HttpHeaders.Host, "127.0.0.1:18475") }.status
            assertTrue(status == HttpStatusCode.NotFound || status == HttpStatusCode.MethodNotAllowed, "$path: $status")
        }
    }

    @Test
    fun webPagesAndOtherHostsCannotPush() = testApplication {
        pushServer()
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"activity_push",
            "arguments":{"entries":[{"id":"x","date":"2026-12-20","duration_seconds":60}]}}}"""

        for (origin in listOf("https://evil.example", "https://dittospace.example.com", "null")) {
            val resp = client.post("/mcp") {
                header(HttpHeaders.Host, "127.0.0.1:18475")
                header(HttpHeaders.Origin, origin)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            assertEquals(HttpStatusCode.Forbidden, resp.status)
            assertNull(resp.headers[HttpHeaders.AccessControlAllowOrigin])
        }
        val preflight = client.options("/mcp") {
            header(HttpHeaders.Host, "127.0.0.1:18475")
            header(HttpHeaders.Origin, "https://evil.example")
        }
        assertNull(preflight.headers[HttpHeaders.AccessControlAllowOrigin])
        val plainText = client.post("/mcp") {
            header(HttpHeaders.Host, "127.0.0.1:18475")
            contentType(ContentType.Text.Plain)
            setBody(body)
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, plainText.status)
        val otherHost = client.post("/mcp") {
            header(HttpHeaders.Host, "evil.example:18475")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.Forbidden, otherHost.status)
        assertFalse(fileExists(store.activityFile))
    }

    @Test
    fun pushWritesMarkdownAndTheSameIdReplaces() = testApplication {
        pushServer()
        val (failed, text) = client.push(
            """[{"id":"b","date":"2026-12-21","duration_seconds":14400,"project":"talking to robot"},
                {"id":"a","date":"2026-12-20","duration_seconds":7200,"project":"examplecad","task_id":"CAD-42",
                 "start":"2026-12-20T09:00:00Z","end":"2026-12-20T11:00:00Z","notes":"a|b \\ c\nnext"}]""",
        )
        assertFalse(failed, text)
        assertEquals("""{"saved":2,"total_entries":2}""", text)
        assertEquals(
            """
            |---
            |schema: dittospace-activity/1
            |---
            |
            |# Activity
            |
            || date | project | task_id | task_name | duration_seconds | start | end | source | notes | id |
            || --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
            || 2026-12-20 | examplecad | CAD-42 |  | 7200 | 2026-12-20T09:00:00Z | 2026-12-20T11:00:00Z | activitywatch | a\|b \\ c next | a |
            || 2026-12-21 | talking to robot |  |  | 14400 |  |  | activitywatch |  | b |
            |
            """.trimMargin(),
            fileText(),
        )
        assertEquals("a|b \\ c next", ActivityMarkdown.parse(fileText()).first().notes)

        client.push("""[{"id":"b","date":"2026-12-21","duration_seconds":60}]""")
        assertEquals(listOf(7200L, 60L), ActivityMarkdown.parse(fileText()).map { it.durationSeconds })
    }

    @Test
    fun oneInvalidEntryRejectsTheWholePush() = testApplication {
        pushServer()
        val good = """{"id":"good","date":"2026-12-20","duration_seconds":60}"""
        val invalid = listOf(
            """{"date":"2026-12-20","duration_seconds":60}""",
            """{"id":" ","date":"2026-12-20","duration_seconds":60}""",
            """{"id":"x","date":"2026-02-30","duration_seconds":60}""",
            """{"id":"x","date":"2026-12-20","duration_seconds":0}""",
            """{"id":"x","date":"2026-12-20","duration_seconds":86401}""",
            """{"id":"x","date":"2026-12-20","duration_seconds":60,"path":"C:/x"}""",
            """{"id":"x","date":"2026-12-20","duration_seconds":60,"start":"noon"}""",
            """{"id":"x","date":"2026-12-20","duration_seconds":60,
                "start":"2026-12-20T11:00:00Z","end":"2026-12-20T09:00:00Z"}""",
            """{"id":"x","date":"2026-12-20","duration_seconds":60,"notes":"${"n".repeat(241)}"}""",
            "7",
        )
        for (bad in invalid) {
            val (failed, text) = client.push("[$good,$bad]")
            assertTrue(failed, bad)
            assertTrue("entries[1]" in text, text)
        }
        assertTrue(client.push("[]").first)
        assertTrue(client.push(List(MAX_ACTIVITY_PUSH_ENTRIES + 1) { good }.joinToString(",", "[", "]")).first)
        assertFalse(fileExists(store.activityFile))
    }

    @Test
    fun handEditsAreKeptAndAnUnreadableFileIsNotOverwritten() = runBlocking {
        store.upsert(listOf(entry("a"), entry("b")))
        writeFileBytes(store.activityFile, fileText().replace("| 60 |", "| 90 |").encodeToByteArray())
        store.upsert(listOf(entry("c")))
        assertEquals(listOf(90L, 90L, 60L), ActivityMarkdown.parse(fileText()).map { it.durationSeconds })

        val broken = fileText() + "| half a row |\n"
        writeFileBytes(store.activityFile, broken.encodeToByteArray())
        assertFailsWith<LocalActivityException> { store.upsert(listOf(entry("d"))) }
        assertEquals(broken, fileText())
    }

    @Test
    fun localVaultPageReadsTotalsPerProjectAndTask() = testApplication {
        store.upsert(
            listOf(
                entry("e1", seconds = 7200).copy(project = "examplecad", taskId = "CAD-42"),
                entry("e2", seconds = 3600).copy(project = "examplecad"),
                entry("e3", "2026-12-21", 14400).copy(project = "talking to robot"),
            ),
        )
        application {
            install(LocalhostOnlyPlugin)
            routing { LocalActivityReadRoutes(store).install(this) }
        }
        suspend fun totals(project: String): List<Pair<String, Double>> {
            val resp = client.get("/api/local/activity?from=2026-12-19&to=2026-12-21&project=$project") {
                header(HttpHeaders.Host, "127.0.0.1:18470")
                header(HttpHeaders.Origin, "https://evil.example")
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            assertNull(resp.headers[HttpHeaders.AccessControlAllowOrigin])
            return Json.parseToJsonElement(resp.bodyAsText()).jsonObject["series"]!!.jsonArray.map {
                it.jsonObject["key"]!!.jsonPrimitive.content to it.jsonObject["total_hours"]!!.jsonPrimitive.double
            }
        }
        assertEquals(listOf("talking to robot" to 4.0, "examplecad" to 3.0), totals(""))
        assertEquals(listOf("CAD-42" to 2.0, "unknown" to 1.0), totals("examplecad"))
        assertEquals(listOf("unknown" to 4.0), totals("talking%20to%20robot"))
    }
}
