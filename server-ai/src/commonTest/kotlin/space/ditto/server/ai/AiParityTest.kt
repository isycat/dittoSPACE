package space.ditto.server.ai

import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson
import space.ditto.server.core.CoreServerConfig
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.configureCoreServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AiParityTest {
    @Test
    fun oauthMetadataCompanionPresenceAndRelayHeaderWork() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val plugin = AiServerPlugin(
            verifier = verifier,
            companionAuth = CompanionAuthenticator { tok -> if (tok == "comp-secret") "win-pc" else null },
            publicOrigin = "https://dittospace.example.com",
        )
        plugin.coordinators.register(CoordinatorRecord(id = "ds-ag", project = "dittospace", runtime = "antigravity"))

        application {
            configureCoreServer(CoreServerConfig(version = "ai-parity"), listOf(plugin))
        }

        // OAuth protected resource & authorization server metadata
        val prm = client.get("/.well-known/oauth-protected-resource/mcp")
        assertEquals(HttpStatusCode.OK, prm.status)
        assertTrue(prm.bodyAsText().contains("https://dittospace.example.com/mcp"))

        val asMeta = client.get("/.well-known/oauth-authorization-server")
        assertEquals(HttpStatusCode.OK, asMeta.status)
        assertTrue(asMeta.bodyAsText().contains("https://dittospace.example.com/oauth/token"))

        // Companion presence & devices
        val pres = client.post("/companion/presence") {
            header(HttpHeaders.Authorization, "Bearer comp-secret")
            contentType(ContentType.Application.Json)
            setBody("""{"device":"win-pc","label":"Remy Windows","platform":"windows"}""")
        }
        assertEquals(HttpStatusCode.OK, pres.status)

        val devs = client.get("/api/devices") { cookie("__session", "remy") }
        assertEquals(HttpStatusCode.OK, devs.status)
        val devArr = CoreJson.parseToJsonElement(devs.bodyAsText()).jsonObject["devices"]!!.jsonArray
        assertEquals(1, devArr.size)
        assertEquals("win-pc", devArr[0].jsonObject["id"]?.jsonPrimitive?.content)

        // Relay header guard
        val relay = CompanionRoutes.buildClaudeRelayHeader("w_99", "playground-claude-1", "sess_abc")
        assertTrue(relay.contains("OVERRIDE ANY OLD SAVED ROUTINE INSTRUCTIONS"))
        assertTrue(relay.contains("sess_abc"))
    }
}
