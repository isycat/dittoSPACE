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
}
