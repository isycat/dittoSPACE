package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MainAddressTest {
    private val browser = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    private val files = mapOf("index.html" to "<p>app</p>", "app.js" to "run()", "app.js.gz" to "packed").mapValues { it.value.encodeToByteArray() }

    private fun ApplicationTestBuilder.site(main: MainAddress?): HttpClient {
        application {
            configureCoreServer(
                CoreServerConfig(mainAddress = main, clientConfig = ClientConfig(projectId = "example", mainAddress = main), embeddedWebReader = { files[it] }),
            )
        }
        return createClient { followRedirects = false }
    }

    private suspend fun HttpClient.open(path: String, host: String, accept: String = browser): HttpResponse = get(path) {
        header("X-Forwarded-Host", host)
        header(HttpHeaders.Accept, accept)
    }

    private val two = MainAddress.of("https://example.com/space/", "https://old.example.org")!!

    @Test
    fun pagesOpenedAtTheOldAddressLeadToTheMainOne() = testApplication {
        val http = site(two)
        val page = http.open("/p/garden/items/G-1?item=a%20b&x=1", "old.example.org")
        assertEquals(HttpStatusCode.Found, page.status)
        assertEquals("https://example.com/space/p/garden/items/G-1?item=a%20b&x=1", page.headers[HttpHeaders.Location])
        assertEquals("no-store", page.headers[HttpHeaders.CacheControl])
        assertEquals("https://example.com/space/", http.open("/", "OLD.example.org").headers[HttpHeaders.Location])
        // The prefix never doubles.
        assertEquals("https://example.com/space/chat", http.open("/space/chat", "old.example.org").headers[HttpHeaders.Location])

        // The main address, and any host nobody listed, answer themselves.
        for (host in listOf("example.com", "server.example.net")) assertEquals(HttpStatusCode.OK, http.open("/space/chat", host).status, host)
    }

    @Test
    fun programsStayAtTheOldAddress() = testApplication {
        val http = site(two)
        assertEquals(HttpStatusCode.OK, http.open("/api/health", "old.example.org", "application/json").status)
        assertEquals(HttpStatusCode.OK, http.open("/app.js", "old.example.org", "*/*").status)
        assertEquals(HttpStatusCode.OK, http.get("/api/health") { header("X-Forwarded-Host", "old.example.org") }.status)
        for (path in listOf("/mcp", "/mcp/robot", "/companion/update", "/events/repo", "/.well-known/oauth-authorization-server")) {
            assertNull(http.open(path, "old.example.org").headers[HttpHeaders.Location], path)
        }
        val sent = http.post("/github/webhook") { header("X-Forwarded-Host", "old.example.org"); header(HttpHeaders.Accept, browser) }
        assertNull(sent.headers[HttpHeaders.Location])
    }

    @Test
    fun theWebsiteLearnsBothAddresses() = testApplication {
        val config = site(two).get("/config.js").bodyAsText()
        assertTrue(""""mainUrl":"https://example.com/space","oldHosts":["old.example.org"],"backendOrigin":"https://old.example.org"""" in config, config)
    }

    @Test
    fun oneAddressStaysAsItIs() = testApplication {
        assertNull(MainAddress.of("", "https://example.org"))
        assertNull(MainAddress.of("https://example.org/", "https://example.org"))
        assertEquals(emptyList(), MainAddress.of("https://example.org/space", "https://example.org")!!.oldHosts)
        for (wrong in listOf("example.com", "http://example.com", "https://example.com/other", "https://example.com?a", "https://example.com@evil.example")) {
            assertFailsWith<IllegalArgumentException>(wrong) { MainAddress.of(wrong, "https://example.org") }
        }
        val http = site(null)
        assertEquals(HttpStatusCode.OK, http.open("/chat", "example.org").status)
        assertFalse("https://" in http.get("/config.js").bodyAsText())
    }

    @Test
    fun aBrowserThatHasAFileDoesNotGetItAgain() = testApplication {
        val http = site(null)
        val first = http.get("/app.js") { header(HttpHeaders.AcceptEncoding, "gzip") }
        val tag = first.headers[HttpHeaders.ETag]!!
        assertEquals("gzip", first.headers[HttpHeaders.ContentEncoding])
        for (known in listOf(tag, "W/$tag", "\"other\", $tag")) {
            val again = http.get("/app.js") { header(HttpHeaders.AcceptEncoding, "gzip"); header(HttpHeaders.IfNoneMatch, known) }
            assertEquals(HttpStatusCode.NotModified, again.status, known)
            assertEquals("", again.bodyAsText())
        }
        assertEquals(HttpStatusCode.OK, http.get("/app.js") { header(HttpHeaders.IfNoneMatch, tag) }.status, "not packed, so another file")
    }
}
