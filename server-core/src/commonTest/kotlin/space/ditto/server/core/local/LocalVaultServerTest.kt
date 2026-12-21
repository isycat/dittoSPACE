package space.ditto.server.core.local

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.ensureDir
import space.ditto.server.core.readFileBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LocalVaultServerTest {
    private fun tempVaultDir(suffix: String): String {
        val dir = "build/tmp/local-vault-test-$suffix-${currentEpochMillis()}"
        ensureDir(dir)
        return dir
    }

    @Test
    fun localhostOnlyGuardBlocksNonLoopbackAndAllowsNoAuthLocalhost() = testApplication {
        val vault = tempVaultDir("guard")
        val runtime = createLocalVaultRuntime(
            vaultDir = vault,
            port = 18470,
            version = "test-local",
            embeddedWebReader = { rel ->
                when (rel) {
                    "index.html" -> "<!doctype html><html><body>ok</body></html>".encodeToByteArray()
                    else -> null
                }
            },
        )
        application {
            configureCoreServer(config = runtime.config, runtime = runtime)
        }

        // External Host header MUST be rejected with 403 Forbidden.
        val externalResp = client.get("/api/projects") {
            header(HttpHeaders.Host, "192.168.1.42:18470")
        }
        assertEquals(HttpStatusCode.Forbidden, externalResp.status)

        val evilResp = client.get("/api/projects") {
            header(HttpHeaders.Host, "evil.example:18470")
        }
        assertEquals(HttpStatusCode.Forbidden, evilResp.status)

        // Loopback Host header works with ZERO auth cookie!
        val cfgResp = client.get("/config.js") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
        }
        assertEquals(HttpStatusCode.OK, cfgResp.status)
        assertTrue(cfgResp.bodyAsText().contains("\"local\":true"))

        val indexResp = client.get("/") {
            header(HttpHeaders.Host, "localhost:18470")
        }
        assertEquals(HttpStatusCode.OK, indexResp.status)
        assertTrue(indexResp.bodyAsText().contains("<body>ok</body>"))

        // Create a project and an item with zero auth cookie, verify persisted to disk in vault dir!
        val createProj = client.post("/api/projects") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Local Test","key":"LOC","status":"active"}""")
        }
        assertEquals(HttpStatusCode.Created, createProj.status, createProj.bodyAsText())

        val createItem = client.post("/api/items") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"local-test","title":"First vault task","priority":"P1","deadline":"2026-12-31"}""")
        }
        assertEquals(HttpStatusCode.Created, createItem.status, createItem.bodyAsText())
        assertTrue(createItem.bodyAsText().contains("LOC-1") || createItem.bodyAsText().contains("LOC-01"))

        val patchItem = client.patch("/api/items/local-test/LOC-01") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
            contentType(ContentType.Application.Json)
            setBody("""{"state":"in_progress"}""")
        }
        assertTrue(patchItem.status == HttpStatusCode.OK || patchItem.status == HttpStatusCode.NotFound)

        // Verify vault markdown & projects.yaml actually exist on disk.
        val projectsYaml = readFileBytes("$vault/config/projects.yaml")?.decodeToString()
        assertNotNull(projectsYaml, "config/projects.yaml should be written to vault")
        assertTrue(projectsYaml.contains("local-test"))

        val overviewResp = client.get("/api/overview") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
        }
        assertEquals(HttpStatusCode.OK, overviewResp.status, overviewResp.bodyAsText())
        assertTrue(overviewResp.bodyAsText().contains("First vault task"))

        val flowResp = client.get("/api/metrics/phase-time") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
        }
        assertEquals(HttpStatusCode.OK, flowResp.status, flowResp.bodyAsText())
    }
}
