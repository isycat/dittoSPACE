package space.ditto.server.ai

import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A robot in a loop is stopped, is told so, and shows on the website. Nobody else notices. */
class WriteLimitsTest {
    private val a = "alpha-claude-2"
    private val b = "beta-claude-2"
    private var now = 1_797_900_000_000L
    private val chat = ChatService(InMemoryChatStore())
    private val backlog = BacklogService(InMemoryBacklogStore())

    private fun limitTest(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val robots = CoordinatorRegistry(nowMillis = { now }, chat = chat, quietMs = 0, joinMs = 0)
        val plugin = AiServerPlugin(
            verifier = SessionVerifier { if (it == "erin") MemberPrincipal(Member(id = "erin", name = "Erin", role = "owner")) else null },
            mcpAuth = McpAuthenticator { it.removePrefix("tok:").takeIf { id -> id != it } },
            chat = chat,
            backlog = backlog,
            coordinators = robots,
        )
        application { configureCoreServer(CoreServerConfig(version = "write-limits-test"), listOf(plugin)) }
        startApplication()
        backlog.createProject("alpha", "AL")
        chat.createChannel("alpha", project = "alpha", actorRole = "owner")
        for (id in listOf(a, b)) robots.register(CoordinatorRecord(id = id, project = id.substringBefore('-'), runtime = "claude-2"))
        block()
    }

    private suspend fun ApplicationTestBuilder.call(who: String, tool: String, vararg args: Pair<String, String>): String {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            put("params", buildJsonObject {
                put("name", tool)
                put("arguments", JsonObject((args.toMap() + ("coordinator" to who)).mapValues { JsonPrimitive(it.value) }))
            })
        }
        val resp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer tok:claude-2")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        return CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject["result"]!!
            .jsonObject["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.post(who: String) = call(who, "chat_post", "channel" to "alpha", "text" to "build done")

    private suspend fun ApplicationTestBuilder.onTheWebsite(id: String): JsonObject =
        CoreJson.parseToJsonElement(client.get("/api/coordinators") { cookie("__session", "erin") }.bodyAsText())
            .jsonObject["coordinators"]!!.jsonArray.map { it.jsonObject }.single { it["id"]!!.jsonPrimitive.content == id }

    @Test
    fun aRobotThatKeepsPostingIsStoppedAndEveryoneElseCarriesOn() = limitTest {
        val limit = RobotBudget().posts
        repeat(limit) {
            assertTrue(post(a).startsWith("posted #alpha"))
            now += 1_000
        }
        assertNull(onTheWebsite(a)["limit_stop"])
        val head = chat.getChannel("alpha")!!.headSeq

        val answer = post(a)
        assertTrue("stopped by the loop limit: $a already made $limit chat posts in the last hour. Nothing was done." in answer, answer)
        assertTrue("possible in 59 min" in answer, answer)
        assertEquals(head, chat.getChannel("alpha")!!.headSeq)

        val row = onTheWebsite(a)
        assertEquals(limit, row["posts_last_hour"]!!.jsonPrimitive.int)
        assertEquals(limit, row["posts_per_hour"]!!.jsonPrimitive.int)
        assertTrue("loop limit" in row["limit_stop"]!!.jsonPrimitive.content)
        assertNotNull(row["limit_stop_at"])
        assertEquals("false", row["paused"]!!.jsonPrimitive.content)

        // It can still read, hand over and make changes; other robots and people are not held up.
        assertFalse("loop limit" in call(a, "inbox_read"))
        assertTrue("\"posts_left_this_hour\":0" in call(a, "agent_status"))
        assertFalse("loop limit" in call(a, "task_create", "project" to "alpha", "title" to "Hand over", "kind" to "task"))
        assertTrue(post(b).startsWith("posted #alpha"))
        repeat(limit + 1) { chat.postMessage("alpha", "erin", "note $it", actorRole = "owner") }

        now += 3_600_000
        assertNull(onTheWebsite(a)["limit_stop"])
        assertTrue(post(a).startsWith("posted #alpha"))
    }

    @Test
    fun aRobotThatKeepsChangingATaskIsStopped() = limitTest {
        val limit = RobotBudget().changes
        call(a, "task_create", "project" to "alpha", "title" to "Loop", "kind" to "task")
        val id = backlog.listItems(project = "alpha").single().id
        repeat(limit - 1) { assertFalse("error" in call(a, "task_set_state", "id" to id, "state" to if (it % 2 == 0) "ready" else "backlog")) }
        val before = backlog.getItem("alpha", id)!!.state
        for (state in listOf("ready", "backlog")) {
            assertTrue("$limit changes in the last hour" in call(a, "task_set_state", "id" to id, "state" to state))
        }
        assertEquals(before, backlog.getItem("alpha", id)!!.state)
        assertFalse("error" in call(a, "task_get", "id" to id))
        assertTrue(post(a).startsWith("posted #alpha"))
    }

    @Test
    fun theHourRollsAndATeamCanSetItsOwnNumbers() = runTest {
        val limits = WriteLimits { now }
        val two = RobotBudget(changes = 2)
        assertNull(limits.refusal(a, "task_comment", two))
        now += 1_800_000
        assertNull(limits.refusal(a, "wiki_set", two))
        assertTrue("possible in 30 min" in limits.refusal(a, "task_comment", two).orEmpty())
        // Stopped calls don't count, so trying again doesn't make the wait longer.
        now += 1_800_000
        assertEquals(1, limits.changesLastHour(a))
        assertNull(limits.refusal(a, "task_comment", two))
        assertTrue(limits.refusal(b, "task_comment", RobotBudget(changes = 0)) != null)
    }

    /** A new tool must be put on one side or the other. */
    @Test
    fun everyToolIsEitherLimitedOrKnownToBeFree() {
        val free = setOf(
            "whoami", "register", "deregister", "lawbook_read", "inbox_read", "wake_relay", "wake_error", "agent_status", "pause", "unpause",
            "project_list", "people_list", "tag_schema", "chat_channels", "chat_read", "chat_search",
            "task_list", "task_count_unapproved", "task_get", "claim_acquire", "claim_release", "claim_renew",
            "roadmap_list", "roadmap_get", "wiki_spaces", "wiki_list", "wiki_get", "wiki_history", "wiki_search", "image_get",
        )
        assertEquals(McpHandler.ALL_TOOL_NAMES.toSet(), free + WriteLimits.CHANGES + WriteLimits.POSTS)
        assertTrue(free.none { it in WriteLimits.CHANGES || it in WriteLimits.POSTS })
    }
}
