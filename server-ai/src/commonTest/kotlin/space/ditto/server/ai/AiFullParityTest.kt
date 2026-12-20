package space.ditto.server.ai

import io.ktor.client.request.cookie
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
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.configureCoreServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AiFullParityTest {
    @Test
    fun oauthPkceFlowAuthenticatesFullMcpToolSetAndRevokes() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore)
        val chatExt = ChatExtensions(chat, chatStore)
        val backlog = BacklogService(InMemoryBacklogStore())
        backlog.createProject("dittoSPACE", "DS")

        val plugin = AiServerPlugin(
            verifier = verifier,
            chat = chat,
            chatExtensions = chatExt,
            backlog = backlog,
        )

        application {
            configureCoreServer(CoreServerConfig(version = "oauth-test"), listOf(plugin))
        }

        // 1. Dynamic client registration
        val reg = client.post("/oauth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"client_name":"codex","redirect_uris":["http://127.0.0.1/cb"]}""")
        }
        assertEquals(HttpStatusCode.Created, reg.status)
        val clientId = CoreJson.parseToJsonElement(reg.bodyAsText()).jsonObject["client_id"]!!.jsonPrimitive.content

        // 2. Authorize with PKCE S256
        val pkceVerifier = "super-secret-pkce-verifier-1234567890"
        val challenge = OAuthServer.s256Challenge(pkceVerifier)
        val auth = client.post("/oauth/authorize") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"client_id":"$clientId","redirect_uri":"http://127.0.0.1/cb","code_challenge":"$challenge","coordinator":"ds-codex"}""")
        }
        assertEquals(HttpStatusCode.OK, auth.status)
        val code = CoreJson.parseToJsonElement(auth.bodyAsText()).jsonObject["code"]!!.jsonPrimitive.content

        // 3. Exchange code + PKCE verifier for Bearer token
        val tokResp = client.post("/oauth/token") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("grant_type=authorization_code&code=$code&code_verifier=$pkceVerifier&client_id=$clientId&redirect_uri=http%3A%2F%2F127.0.0.1%2Fcb")
        }
        assertEquals(HttpStatusCode.OK, tokResp.status)
        val accessToken = CoreJson.parseToJsonElement(tokResp.bodyAsText()).jsonObject["access_token"]!!.jsonPrimitive.content

        // 4. Call MCP task_create + task_set_state + task_comment using OAuth Bearer token
        val createTask = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $accessToken")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"task_create","arguments":{"project":"dittospace","title":"Ship Kotlin Native","priority":"P1"}}}""")
        }
        assertEquals(HttpStatusCode.OK, createTask.status)
        val taskText = CoreJson.parseToJsonElement(createTask.bodyAsText())
            .jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(taskText.contains("DS-1"))

        val setState = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $accessToken")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"task_set_state","arguments":{"project":"dittospace","id":"DS-1","state":"done"}}}""")
        }
        assertTrue(setState.bodyAsText().contains("done"))

        // 5. Revoke token -> subsequent /mcp returns 401
        val rev = client.post("/oauth/revoke") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("token=$accessToken")
        }
        assertEquals(HttpStatusCode.OK, rev.status)

        val afterRevoke = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $accessToken")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":3,"method":"tools/list"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, afterRevoke.status)
    }
}
