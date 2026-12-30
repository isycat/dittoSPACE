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
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.CoreServerConfig
import space.ditto.server.core.auth.AccessControl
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProjectOwnersInboxTest {
    private val erin = Member(id = "erin", name = "Erin", role = "owner")
    private val bob = Member(id = "bob", name = "Bob", role = "contributor")
    private val verifier = SessionVerifier { tok ->
        when (tok) {
            "erin" -> MemberPrincipal(erin)
            "bob" -> MemberPrincipal(bob)
            else -> null
        }
    }

    private suspend fun ApplicationTestBuilder.mcpCall(
        token: String,
        tool: String,
        vararg args: Pair<String, String>,
    ): String {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            put("params", buildJsonObject {
                put("name", tool)
                put("arguments", JsonObject(args.toMap().mapValues { JsonPrimitive(it.value) }))
            })
        }
        val resp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        return CoreJson.parseToJsonElement(resp.bodyAsText())
            .jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
    }

    @Test
    fun ownersPostInProjectWithoutRobotsQueuesForFirstRegisteredRobotAndMakesClearNobodyWoke() = testApplication {
        val fired = mutableListOf<String>()
        val ac = AccessControl()
        val chatStore = InMemoryChatStore()
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        val chat = ChatService(
            store = chatStore,
            accessControl = ac,
            projectPrivateResolver = { projId ->
                val dtoPriv = backlog.listProjects().firstOrNull { it.id.equals(projId, ignoreCase = true) }?.private == true
                ac.isProjectPrivate(projId, dtoPriv)
            },
        )
        val dms = ChatExtensions(chat, chatStore, accessControl = ac)
        val tasks = ClaudeWakeStore(fireOverride = { _, _, text -> fired += text; Result.success("session_1") })
        val robots = CoordinatorRegistry(accessControl = ac, chat = chat, claudeWakeStore = tasks, quietMs = 0, joinMs = 0)
        val plugin = AiServerPlugin(
            verifier = verifier,
            mcpAuth = McpAuthenticator { it.removePrefix("tok:").takeIf { id -> id != it } },
            chat = chat,
            chatExtensions = dms,
            backlog = backlog,
            accessControl = ac,
            claudeWakeStore = tasks,
            coordinators = robots,
        )

        application {
            configureCoreServer(CoreServerConfig(version = "owners-inbox-test"), listOf(plugin))
        }
        startApplication()

        // Creating project kotl immediately creates #kotl channel with zero robots registered.
        backlog.createProject("kotl", "KOTL")
        backlog.createProject("alpha", "AL")
        robots.register(CoordinatorRecord(id = "alpha-claude-2", project = "alpha", runtime = "claude-2"))

        // Owner posts @owners in #kotl while no robot is registered for kotl.
        chat.postMessage("kotl", "erin", "@owners please set up the kotl repo", actorRole = "owner")
        assertTrue(fired.isEmpty(), "No wake should fire when no robot is registered for kotl")

        // Another robot posts @owners in #kotl via MCP: response makes clear nobody woke yet & it's queued.
        val postResp = mcpCall(
            "tok:claude-2",
            "chat_post",
            "coordinator" to "alpha-claude-2",
            "channel" to "kotl",
            "text" to "@owners handoff notes from alpha",
        )
        assertTrue("NOT WOKEN" in postResp, postResp)
        assertTrue("no robot is registered for kotl yet" in postResp, postResp)

        // Deliveries API exposes the queued entries with state=paused and project=kotl.
        val deliveriesResp = client.get("/api/deliveries") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, deliveriesResp.status)
        val rows = CoreJson.parseToJsonElement(deliveriesResp.bodyAsText()).jsonObject["deliveries"]!!.jsonArray
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.jsonObject["state"]!!.jsonPrimitive.content == "paused" })
        assertTrue(rows.all { "no robot is registered for kotl yet" in it.jsonObject["last_error"]!!.jsonPrimitive.content })

        // First robot registers for kotl -> queued @owners posts transfer to its inbox!
        robots.register(CoordinatorRecord(id = "kotl-codex", project = "kotl", runtime = "codex-local"))
        val pending = robots.pendingFor("kotl-codex")
        assertEquals(2, pending.size)
        assertEquals(listOf("erin", "alpha-claude-2"), pending.map { it.author })
        assertTrue(pending[0].owner, "Owner flag must be preserved when backfilling to first robot")
        assertFalse(pending[1].owner)

        // A second robot registering later does NOT receive duplicates of already-claimed posts.
        robots.register(CoordinatorRecord(id = "kotl-claude-2", project = "kotl", runtime = "claude-2"))
        assertTrue(robots.pendingFor("kotl-claude-2").isEmpty())

        // First robot reads its inbox via MCP and gets both messages with (owner) intact.
        val inbox = mcpCall("tok:codex-local", "inbox_read", "coordinator" to "kotl-codex")
        assertTrue("please set up the kotl repo" in inbox, inbox)
        assertTrue("erin (owner):" in inbox, inbox)
        assertTrue("handoff notes from alpha" in inbox, inbox)
        assertTrue(robots.pendingFor("kotl-codex").isEmpty())
    }

    @Test
    fun privateProjectOwnersBackfillRespectsVisibilityAndAppChannelsHaveNoAutoMembership() = testApplication {
        val ac = AccessControl()
        val chatStore = InMemoryChatStore()
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        val chat = ChatService(
            store = chatStore,
            accessControl = ac,
            projectPrivateResolver = { projId ->
                val dtoPriv = backlog.listProjects().firstOrNull { it.id.equals(projId, ignoreCase = true) }?.private == true
                ac.isProjectPrivate(projId, dtoPriv)
            },
        )
        val tasks = ClaudeWakeStore(fireOverride = { _, _, _ -> Result.success("session_1") })
        val robots = CoordinatorRegistry(
            accessControl = ac,
            chat = chat,
            projectPrivateResolver = { projId ->
                val dtoPriv = backlog.listProjects().firstOrNull { it.id.equals(projId, ignoreCase = true) }?.private == true
                ac.isProjectPrivate(projId, dtoPriv)
            },
            claudeWakeStore = tasks,
            quietMs = 0, joinMs = 0,
        )
        val plugin = AiServerPlugin(
            verifier = verifier,
            mcpAuth = McpAuthenticator { it.removePrefix("tok:").takeIf { id -> id != it } },
            chat = chat,
            backlog = backlog,
            accessControl = ac,
            claudeWakeStore = tasks,
            coordinators = robots,
        )

        application {
            configureCoreServer(CoreServerConfig(version = "owners-priv-test"), listOf(plugin))
        }
        startApplication()

        // Create private project directly -> channel exists and is private from the start.
        backlog.createProject("stealth", "STL", private = true, actorId = "erin")
        chat.postMessage("stealth", "erin", "@owners top secret task", actorRole = "owner")

        // Unauthorized member bob cannot see the queued private-project delivery.
        val bobDeliveries = CoreJson.parseToJsonElement(
            client.get("/api/deliveries") { cookie("__session", "bob") }.bodyAsText(),
        ).jsonObject["deliveries"]!!.jsonArray
        assertTrue(bobDeliveries.isEmpty(), "Bob must not see private project queued delivery: $bobDeliveries")

        // Owner erin can see it.
        val erinDeliveries = CoreJson.parseToJsonElement(
            client.get("/api/deliveries") { cookie("__session", "erin") }.bodyAsText(),
        ).jsonObject["deliveries"]!!.jsonArray
        assertEquals(1, erinDeliveries.size)

        // Registering stealth's first robot grants private access and transfers the queued delivery.
        robots.register(CoordinatorRecord(id = "stealth-codex", project = "stealth", runtime = "codex-local"))
        assertEquals(1, robots.pendingFor("stealth-codex").size)
        assertEquals("@owners top secret task", robots.pendingFor("stealth-codex").single().text)

        // DS-82: Creating channels named #codex or #antigravity does NOT auto-join robots on those apps.
        chat.createChannel("codex", actorRole = "owner")
        chat.createChannel("antigravity", actorRole = "owner")
        chat.postMessage("codex", "erin", "@owners hello codex?", actorRole = "owner")
        chat.postMessage("antigravity", "erin", "@owners hello agy?", actorRole = "owner")
        assertEquals(1, robots.pendingFor("stealth-codex").size, "#codex @owners must not wake stealth-codex")
    }
}
