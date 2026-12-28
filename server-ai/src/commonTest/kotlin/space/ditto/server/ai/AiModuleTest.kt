package space.ditto.server.ai

import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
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
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.configureCoreServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AiModuleTest {
    @Test
    fun aiPluginHandlesLawbookMentionWakesAndMcpTokenBudgets() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")
        val verifier = SessionVerifier { token ->
            when (token) {
                "remy" -> MemberPrincipal(remy)
                "bob" -> MemberPrincipal(bob)
                else -> null
            }
        }
        val chat = ChatService(InMemoryChatStore())
        val backlog = BacklogService(InMemoryBacklogStore())
        val plugin = AiServerPlugin(
            verifier = verifier,
            mcpAuth = McpAuthenticator { tok -> if (tok == "agent-secret") "ds-ag" else null },
            chat = chat,
            backlog = backlog,
        )
        plugin.coordinators.register(
            CoordinatorRecord(id = "ds-ag", project = "dittospace", runtime = "antigravity"),
        )

        application {
            configureCoreServer(CoreServerConfig(version = "ai-test"), listOf(plugin))
        }

        // 1. Lawbook: non-owner forbidden, owner succeeds
        val lawForbid = client.put("/api/lawbook") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"body_md":"1. Never break core."}""")
        }
        assertEquals(HttpStatusCode.Forbidden, lawForbid.status)

        val lawOk = client.put("/api/lawbook") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"body_md":"1. Keep AI isolated from core."}""")
        }
        assertEquals(HttpStatusCode.OK, lawOk.status)

        // 2. Chat wakes: plain message & backtick `@owners` produce 0 wakes; real @owners wakes ds-ag
        chat.createChannel("dittospace", project = "dittospace", owners = listOf("ds-ag"), actorRole = "owner")
        chat.postMessage("dittospace", "remy", "plain info message", actorRole = "owner")
        chat.postMessage("dittospace", "remy", "example `@owners` in backticks", actorRole = "owner")
        assertEquals(0, plugin.coordinators.pendingFor("ds-ag").size)

        chat.postMessage("dittospace", "remy", "hey @owners please check this", actorRole = "owner")
        val pending = plugin.coordinators.pendingFor("ds-ag")
        assertEquals(1, pending.size)
        val wakeId = pending[0].id

        // 3. MCP initialize includes lawbook
        val initResp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer agent-secret")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
        }
        assertEquals(HttpStatusCode.OK, initResp.status)
        assertTrue(initResp.bodyAsText().contains("Keep AI isolated from core"))
        assertTrue("/dittospace own <project>" in initResp.bodyAsText(), "own has to work without an installed command")

        // 4. MCP inbox_read acks the wake
        val inboxResp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer agent-secret")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"inbox_read","arguments":{"wake_id":"$wakeId"}}}""")
        }
        assertEquals(HttpStatusCode.OK, inboxResp.status)
        assertTrue(inboxResp.bodyAsText().contains("acked: $wakeId"))
        assertEquals(0, plugin.coordinators.pendingFor("ds-ag").size)

        // 5. MCP chat_read unread_only advances last_read_seq and second unread_only returns 0 messages
        val read1 = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer agent-secret")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"chat_read","arguments":{"channel":"dittospace","unread_only":true}}}""")
        }
        val text1 = CoreJson.parseToJsonElement(read1.bodyAsText())
            .jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(text1.contains("count=3"))
        assertTrue(text1.contains("last_read_seq=3"))

        val read2 = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer agent-secret")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"chat_read","arguments":{"channel":"dittospace","unread_only":true}}}""")
        }
        val text2 = CoreJson.parseToJsonElement(read2.bodyAsText())
            .jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(text2.contains("count=0"))
    }
}
