package space.ditto.server.core

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import space.ditto.core.HealthDto

class CoreServerTest {
    @Test
    fun healthEndpointReturnsOkWithoutAi() = testApplication {
        application {
            configureCoreServer(CoreServerConfig(version = "test-1"))
        }
        val plain = client.get("/health")
        assertEquals(HttpStatusCode.OK, plain.status)
        assertEquals("ok\n", plain.bodyAsText())

        val json = client.get("/api/health")
        assertEquals(HttpStatusCode.OK, json.status)
        val dto = CoreJson.decodeFromString<HealthDto>(json.bodyAsText())
        assertEquals("ok", dto.status)
        assertEquals("kotlin-native", dto.engine)
        assertEquals("test-1", dto.version)
        assertEquals(emptyList(), dto.plugins)
    }

    @Test
    fun crawlersAreKeptAwayUnlessSearchEnginesAreOn() = testApplication {
        val bundled = "User-agent: Googlebot\nAllow: /\n"
        application {
            configureCoreServer(CoreServerConfig(embeddedWebReader = { if (it == "robots.txt") bundled.encodeToByteArray() else null }))
        }
        assertEquals(ROBOTS_TAG, client.get("/health").headers["X-Robots-Tag"])
        assertEquals(ROBOTS_TAG, client.get("/no-such-page").headers["X-Robots-Tag"])
        assertEquals(bundled, client.get("/robots.txt").bodyAsText())
    }

    @Test
    fun robotsTxtRefusesEverythingWithoutAWebBundle() = testApplication {
        application { configureCoreServer(CoreServerConfig()) }
        assertEquals("User-agent: *\nDisallow: /\n", client.get("/robots.txt").bodyAsText())
    }

    @Test
    fun searchEnginesCanBeLetIn() = testApplication {
        application { configureCoreServer(CoreServerConfig(searchEngines = true)) }
        assertEquals(null, client.get("/health").headers["X-Robots-Tag"])
        assertEquals("User-agent: *\nDisallow:\n", client.get("/robots.txt").bodyAsText())
    }

    @Test
    fun pluginAttachesCleanly() = testApplication {
        var installed = false
        val dummy = object : ServerPlugin {
            override val name = "custom-addon"
            override fun install(routing: io.ktor.server.routing.Routing) {
                installed = true
            }
        }
        application {
            configureCoreServer(CoreServerConfig(version = "test-2"), listOf(dummy))
        }
        val json = client.get("/api/health")
        val dto = CoreJson.decodeFromString<HealthDto>(json.bodyAsText())
        assertTrue(installed)
        assertEquals(listOf("custom-addon"), dto.plugins)
    }

    @Test
    fun spacePrefixStrippedTransparently() = testApplication {
        application {
            configureCoreServer(
                CoreServerConfig(
                    version = "test-space",
                    webDir = "virtual-web",
                    clientConfig = ClientConfig(
                        projectId = "example-proj",
                        board = "dittospace",
                        boardName = "dittoSPACE",
                    ),
                ),
            )
        }

        val rootHealth = client.get("/api/health")
        val spaceHealth = client.get("/space/api/health")
        assertEquals(HttpStatusCode.OK, rootHealth.status)
        assertEquals(HttpStatusCode.OK, spaceHealth.status)
        assertEquals(rootHealth.bodyAsText(), spaceHealth.bodyAsText())

        val spaceHealthQuery = client.get("/space/api/health?probe=1")
        assertEquals(HttpStatusCode.OK, spaceHealthQuery.status)
        assertEquals(rootHealth.bodyAsText(), spaceHealthQuery.bodyAsText())

        val rootConfig = client.get("/config.js")
        val spaceConfig = client.get("/space/config.js")
        assertEquals(HttpStatusCode.OK, rootConfig.status)
        assertEquals(HttpStatusCode.OK, spaceConfig.status)
        assertEquals(rootConfig.bodyAsText(), spaceConfig.bodyAsText())
        assertTrue(spaceConfig.bodyAsText().contains("window.DITTOSPACE_CONFIG"))

        val nonMatchingPrefix = client.get("/spacecraft/api/health")
        assertEquals(HttpStatusCode.NotFound, nonMatchingPrefix.status)
    }
}
