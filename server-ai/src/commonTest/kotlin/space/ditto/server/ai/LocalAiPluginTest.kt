package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.listFilesRecursive
import space.ditto.server.core.local.createLocalVaultRuntime
import space.ditto.server.core.readFileBytes
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A local vault server with the AI module off, on, and on again after a restart. All data is made up. */
class LocalAiPluginTest {
    private val vault = "build/tmp/local-ai-test-${currentEpochMillis()}-${Random.nextInt(1_000_000)}"
    private val origin = "http://127.0.0.1:18470"

    private fun serve(ai: Boolean, block: suspend (HttpClient) -> Unit) = testApplication {
        val runtime = createLocalVaultRuntime(vaultDir = vault, port = 18470, version = "test")
        application {
            configureCoreServer(runtime.config, listOfNotNull(if (ai) createLocalAiPlugin(runtime, vault, origin) else null), runtime)
        }
        block(createClient { followRedirects = false })
    }

    private suspend fun HttpClient.mcp(token: String, tool: String, args: String): HttpResponse = post("/mcp") {
        header(HttpHeaders.Host, "127.0.0.1:18470")
        header(HttpHeaders.Authorization, "Bearer $token")
        contentType(ContentType.Application.Json)
        setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":$args}}""")
    }

    private suspend fun HttpClient.page(path: String) = get(path) { header(HttpHeaders.Host, "127.0.0.1:18470") }

    @Test
    fun robotsWorkOnlyWhileTheModuleIsOnAndTheirDataStays() {
        val robotPaths = listOf("/api/ai/status", "/api/coordinators", "/api/lawbook", "/api/runtimes", "/oauth/authorize", "/.well-known/oauth-protected-resource")
        serve(ai = false) { client ->
            assertFalse(client.page("/api/health").bodyAsText().contains("\"ai\""))
            for (path in robotPaths) assertEquals(HttpStatusCode.NotFound, client.page(path).status, path)
            assertEquals(HttpStatusCode.NotFound, client.mcp("x", "whoami", "{}").status)
        }

        var token = ""
        serve(ai = true) { client ->
            assertContains(client.page("/api/health").bodyAsText(), "\"ai\"")
            token = client.signInRobot()
            val registered = client.mcp(token, "register", """{"project":"garden","coordinator":"garden-codex","runtime":"codex-local"}""")
            assertEquals(HttpStatusCode.OK, registered.status)
            assertContains(client.page("/api/coordinators").bodyAsText(), "garden-codex")
            val saved = client.put("/api/lawbook") {
                header(HttpHeaders.Host, "127.0.0.1:18470")
                contentType(ContentType.Application.Json)
                setBody("""{"body_md":"Water the plants."}""")
            }
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        }
        val written = listFilesRecursive("$vault/ai").associateWith { readFileBytes("$vault/ai/$it")!!.decodeToString() }
        assertTrue(written.keys.all { it.endsWith(".md") }, written.keys.toString())
        assertFalse(written.any { (name, text) -> token in name || token in text }, "a token must never be in a file")

        serve(ai = false) { client -> assertEquals(HttpStatusCode.NotFound, client.page("/api/coordinators").status) }
        serve(ai = true) { client ->
            assertContains(client.page("/api/coordinators").bodyAsText(), "garden-codex")
            assertContains(client.page("/api/lawbook").bodyAsText(), "Water the plants.")
            assertEquals(HttpStatusCode.OK, client.mcp(token, "whoami", "{}").status)
        }
    }

    /** The way an app signs in: register, the owner approves on the page, then swap the code for a token. */
    private suspend fun HttpClient.signInRobot(): String {
        val redirect = "http://127.0.0.1:9999/callback"
        val registered = post("/oauth/register") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
            contentType(ContentType.Application.Json)
            setBody("""{"client_name":"Example app","redirect_uris":["$redirect"]}""")
        }
        val clientId = CoreJson.parseToJsonElement(registered.bodyAsText()).jsonObject["client_id"]!!.jsonPrimitive.content
        val verifier = "a".repeat(64)
        val approved = submitForm(
            url = "/oauth/authorize",
            formParameters = parameters {
                append("client_id", clientId)
                append("redirect_uri", redirect)
                append("code_challenge", OAuthServer.s256Challenge(verifier))
                append("runtime", "codex-local")
            },
        ) {
            header(HttpHeaders.Host, "127.0.0.1:18470")
            header("Sec-Fetch-Site", "same-origin")
        }
        assertEquals(HttpStatusCode.Found, approved.status, approved.bodyAsText())
        val code = Url(approved.headers[HttpHeaders.Location]!!).parameters["code"]!!
        val answer = submitForm(
            url = "/oauth/token",
            formParameters = parameters {
                append("grant_type", "authorization_code")
                append("client_id", clientId)
                append("redirect_uri", redirect)
                append("code", code)
                append("code_verifier", verifier)
            },
        ) { header(HttpHeaders.Host, "127.0.0.1:18470") }
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        return CoreJson.parseToJsonElement(answer.bodyAsText()).jsonObject["access_token"]!!.jsonPrimitive.content
    }
}
