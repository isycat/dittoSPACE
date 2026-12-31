package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.images.GcsImageStore
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.reports.BugReportRoutes
import space.ditto.server.core.reports.FeedbackSites
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val MB = 1024 * 1024

class ReportFilesTest {
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D)
    private val store = InMemoryImageStore()
    private var now = 1_800_000_000_000L

    private fun reportTest(block: suspend ApplicationTestBuilder.(BacklogService) -> Unit) = testApplication {
        val ac = AccessControl(initialConfig = AccessConfig.DEFAULT)
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Example", "EX")
        val members = SessionVerifier { if (it == "erin") MemberPrincipal(Member(id = "erin", name = "Erin", role = "owner")) else null }
        application { routing { BugReportRoutes(members, backlog, store, ac, nowMillis = { now }, sites = FeedbackSites(listOf("example.com"))).install(this) } }
        block(backlog)
    }

    private suspend fun HttpResponse.json(): JsonObject = CoreJson.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private suspend fun ApplicationTestBuilder.stage(address: String = "192.0.2.1", extra: String = "") =
        client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            header("X-Forwarded-For", "198.51.100.9, $address")
            setBody("""{"project":"example","title":"Hello"$extra}""")
        }

    private suspend fun ApplicationTestBuilder.staged(address: String = "192.0.2.1"): String {
        val resp = stage(address)
        assertEquals(HttpStatusCode.Created, resp.status)
        return resp.json().text("token")
    }

    private suspend fun ApplicationTestBuilder.send(token: String, name: String, bytes: ByteArray) =
        client.post("/api/reports/stage/$token/files?name=$name") { setBody(bytes) }

    private suspend fun ApplicationTestBuilder.submit(token: String, member: String? = null, address: String = "192.0.2.1") =
        client.post("/api/reports/stage/$token/submit") {
            contentType(ContentType.Application.Json)
            header("X-Forwarded-For", address)
            member?.let { cookie("__session", it) }
            setBody("""{"type":"bug"}""")
        }

    @Test
    fun filesTravelWithTheReportAndEndUpAsDownloadsForSignedInPeople() = reportTest { backlog ->
        val token = staged()
        val log = ByteArray(5 * MB) { (it % 251).toByte() }
        assertEquals(HttpStatusCode.Created, send(token, "crash%20%5Bold%5D.log", log).status)
        val unwanted = send(token, "secret.txt", byteArrayOf(1)).json().text("id")
        assertEquals(HttpStatusCode.OK, client.delete("/api/reports/stage/$token/files/$unwanted").status)
        assertEquals(HttpStatusCode.Created, client.post("/api/reports/stage/$token/screenshot") { setBody(png) }.status)
        assertContentEquals(png, client.get("/api/reports/stage/$token/screenshot").readRawBytes())

        val shown = client.get("/api/reports/stage/$token").json().getValue("attachments").jsonArray
        assertEquals(listOf("crash [old].log"), shown.map { it.jsonObject.text("name") })
        assertEquals(5 * MB, shown.single().jsonObject.getValue("size").jsonPrimitive.int)

        val id = submit(token).json().text("id")
        val body = backlog.getItem("example", id).bodyMd
        val link = assertNotNullMatch(Regex("""- \[crash old\.log\]\((/api/files/[0-9a-f]{32}/crash_old_\.log)\) \(5\.2 MB\)"""), body)
        assertTrue(Regex("""!\[Feedback screenshot\]\(/img/2026-[0-9a-f]{32}\.png\)""").containsMatchIn(body), body)
        assertEquals(HttpStatusCode.Unauthorized, client.get(link).status)
        val file = client.get(link) { cookie("__session", "erin") }
        assertContentEquals(log, file.readRawBytes())
        assertEquals("attachment; filename=\"crash_old_.log\"", file.headers[HttpHeaders.ContentDisposition])
        assertTrue(store.list("feedback/").isEmpty(), "nothing stays behind of a submitted report")
        assertEquals(HttpStatusCode.Conflict, send(token, "late.txt", byteArrayOf(1)).status)
    }

    private fun assertNotNullMatch(pattern: Regex, text: String): String =
        (pattern.find(text) ?: error("no match in $text")).groupValues[1]

    @Test
    fun limitsAreNamedAndTheRestOfTheReportStays() = reportTest {
        val token = staged()
        val tooBig = send(token, "huge.bin", ByteArray(25 * MB + 1))
        assertEquals(HttpStatusCode.PayloadTooLarge, tooBig.status)
        assertEquals("file", tooBig.json().text("limit"))
        assertEquals(HttpStatusCode.Created, send(token, "a.bin", ByteArray(25 * MB)).status)
        assertEquals(HttpStatusCode.Created, send(token, "b.bin", ByteArray(24 * MB)).status)
        assertEquals("report", send(token, "c.bin", ByteArray(2 * MB)).json().text("limit"))
        repeat(8) { assertEquals(HttpStatusCode.Created, send(token, "$it.txt", byteArrayOf(1)).status) }
        assertEquals("files", send(token, "eleventh.txt", byteArrayOf(1)).json().text("limit"))
        assertEquals(HttpStatusCode.Created, submit(token).status)
    }

    /** A web app is on another site. Its browser hides every answer that doesn't allow that, so it could not even say why it was refused. */
    @Test
    fun allowedSitesCanReadTheAnswersOfHandingFeedbackInAndNothingElse() = reportTest {
        val app = "https://cad.example.com"
        fun HttpResponse.check(expected: HttpStatusCode, readable: Boolean) {
            assertEquals(expected, status)
            assertEquals(if (readable) listOf(app) else null, headers.getAll(HttpHeaders.AccessControlAllowOrigin), "$expected")
            assertNull(headers[HttpHeaders.AccessControlAllowCredentials])
        }
        suspend fun post(path: String, body: ByteArray, origin: String = app) =
            client.post("/api/reports/stage$path") { header(HttpHeaders.Origin, origin); setBody(body) }

        val handedIn = post("", """{"project":"example","title":"Hello"}""".encodeToByteArray())
        handedIn.check(HttpStatusCode.Created, readable = true)
        val token = handedIn.json().text("token")
        post("", """{"title":"Again"}""".encodeToByteArray()).check(HttpStatusCode.TooManyRequests, readable = true)
        post("", "{".encodeToByteArray()).check(HttpStatusCode.BadRequest, readable = true)
        post("", ByteArray(16 * MB + 1)).check(HttpStatusCode.PayloadTooLarge, readable = true)

        post("/$token/files?name=a.txt", byteArrayOf(1)).check(HttpStatusCode.Created, readable = true)
        val elsewhere = post("/$token/files", byteArrayOf(1), origin = "https://evil.example")
        elsewhere.check(HttpStatusCode.BadRequest, readable = false)
        assertEquals(HttpHeaders.Origin, elsewhere.headers[HttpHeaders.Vary])
        assertEquals("application/octet-stream", store.get(store.list("feedback/").single().path)?.first, "sent without a type")
        post("/$token/files", byteArrayOf(1)).check(HttpStatusCode.BadRequest, readable = true)
        post("/$token/files?name=b.bin", ByteArray(25 * MB + 1)).check(HttpStatusCode.PayloadTooLarge, readable = true)
        post("/unknown/files?name=a.txt", byteArrayOf(1)).check(HttpStatusCode.NotFound, readable = true)
        post("/$token/screenshot", byteArrayOf(1)).check(HttpStatusCode.BadRequest, readable = true)
        post("/$token/screenshot", png).check(HttpStatusCode.Created, readable = true)
        post("/$token/screenshot", png).check(HttpStatusCode.Conflict, readable = true)

        client.get("/api/reports/stage/$token") { header(HttpHeaders.Origin, app) }.check(HttpStatusCode.OK, readable = false)
        client.get("/api/reports/stage/$token/screenshot") { header(HttpHeaders.Origin, app) }.check(HttpStatusCode.OK, readable = false)
        client.delete("/api/reports/stage/$token/files/unknown") { header(HttpHeaders.Origin, app) }.check(HttpStatusCode.NotFound, readable = false)
        submit(token).check(HttpStatusCode.Created, readable = false)
    }

    @Test
    fun onlyTheListedSitesAndWhatIsUnderThemCount() {
        val sites = FeedbackSites(listOf("https://space.example.com/path", "Example.org", "my-site.web.app", "tools", ""))
        for (yes in listOf("https://space.example.com", "https://a.b.space.example.com", "https://example.org", "https://cad.example.org:8443", "https://my-site.web.app")) {
            assertTrue(sites.allow(yes), yes)
        }
        for (no in listOf(
            "http://example.org", "https://example.com", "https://cad.example.com", "https://evil-example.org", "https://example.org.evil.com",
            "https://web.app", "https://other.web.app", "https://x.tools", "https://example.org@evil.com", "https://example.org/", "https://evil.com/.example.org",
            "null", "", "http://localhost:8080",
        )) assertFalse(sites.allow(no), no)
        assertFalse(FeedbackSites().allow("https://example.org"))
        val local = FeedbackSites(listOf("http://localhost:8080"))
        assertTrue(local.allow("http://localhost:9001"))
        assertFalse(local.allow("https://x.localhost"))
    }

    @Test
    fun oneReportEveryThirtySecondsPerPersonOrAddress() = reportTest {
        val first = staged()
        assertEquals(HttpStatusCode.TooManyRequests, stage().status)
        val other = staged("192.0.2.2")
        val signedIn = staged("192.0.2.3")
        repeat(3) { assertEquals(HttpStatusCode.Created, send(first, "$it.txt", byteArrayOf(1)).status, "files don't count") }
        assertEquals(HttpStatusCode.Created, submit(first).status)
        val refused = submit(other)
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertEquals("30", refused.headers[HttpHeaders.RetryAfter])
        assertEquals(HttpStatusCode.Created, submit(signedIn, member = "erin").status)
        now += 30_000
        assertEquals(HttpStatusCode.Created, submit(other).status)
        assertEquals(HttpStatusCode.Created, stage().status)
    }

    @Test
    fun aReportThatWasRefusedDoesNotCount() = reportTest {
        val token = staged()
        val noType = client.post("/api/reports/stage/$token/submit") { contentType(ContentType.Application.Json); setBody("{}") }
        assertEquals(HttpStatusCode.BadRequest, noType.status)
        assertEquals(HttpStatusCode.Created, submit(token).status)
    }

    @Test
    fun filesOfFeedbackThatNobodySubmittedAreDeleted() = reportTest {
        store.put("feedback/0123/left-by-an-earlier-run", "text/plain", png)
        val token = staged()
        assertTrue(store.list("feedback/").isEmpty())
        send(token, "a.txt", byteArrayOf(1))
        assertEquals(1, store.list("feedback/").size)
        now += 31 * 60_000
        assertEquals(HttpStatusCode.NotFound, client.get("/api/reports/stage/$token").status)
        assertTrue(store.list("feedback/").isEmpty())
    }

    /** Google's storage takes a big file as a row of chunks and only keeps it when the last one says how long it was. */
    @Test
    fun bigFilesGoToCloudStorageInChunks() = runTest {
        val ranges = mutableListOf<String>()
        var received = 0
        var given = 0
        val http = HttpClient(MockEngine { req ->
            when (req.method) {
                HttpMethod.Post -> respond("", headers = headersOf(HttpHeaders.Location, "https://storage.googleapis.com/session"))
                HttpMethod.Put -> {
                    received += req.body.toByteArray().size
                    val range = req.headers[HttpHeaders.ContentRange]!!.also { ranges += it }
                    respond("", if (range.endsWith("*")) HttpStatusCode(308, "Resume Incomplete") else HttpStatusCode.OK)
                }
                else -> { given++; respond("", HttpStatusCode.NoContent) }
            }
        })
        val gcs = GcsImageStore(http, "bucket", object : TokenProvider { override suspend fun accessToken() = "tok" })
        val size = 9 * MB + 5
        assertEquals(size.toLong(), gcs.putStream("files/a", "text/plain", 25L * MB, ByteReadChannel(ByteArray(size))))
        assertEquals(size, received)
        assertEquals(listOf("bytes 0-${4 * MB - 1}/*", "bytes ${4 * MB}-${8 * MB - 1}/*", "bytes ${8 * MB}-${size - 1}/$size"), ranges)
        assertEquals(0, given)
        assertNull(gcs.putStream("files/b", "text/plain", 9L * MB, ByteReadChannel(ByteArray(size))))
        assertEquals(1, given, "an upload that is given up is cancelled")
    }
}
