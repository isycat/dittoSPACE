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
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.CoreServerConfig
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChatException
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.configureCoreServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Robots wake each other by mention and assignment, with the default permissions and within [WakeLimits]. */
class RobotWakeTest {
    private val a = "alpha-claude-2"
    private val b = "beta-claude-2"
    private val c = "gamma-claude-2"
    private val fired = mutableListOf<String>()
    private var now = 1_797_900_000_000L
    private val chatStore = InMemoryChatStore()
    private val chat = ChatService(chatStore)
    private val dms = ChatExtensions(chat, chatStore)
    private val backlog = BacklogService(InMemoryBacklogStore())
    private val tasks = ClaudeWakeStore(fireOverride = { _, _, text -> fired += text.substringAfter("---\n"); Result.success("session_1") })

    private fun robotTest(batchMs: Long = 0, block: suspend ApplicationTestBuilder.(CoordinatorRegistry) -> Unit) = testApplication {
        val robots = CoordinatorRegistry(nowMillis = { now }, chat = chat, claudeWakeStore = tasks, batchMs = batchMs)
        val plugin = AiServerPlugin(
            verifier = SessionVerifier { if (it == "ella") MemberPrincipal(Member(id = "ella", name = "Ella", role = "owner")) else null },
            mcpAuth = McpAuthenticator { it.removePrefix("tok:").takeIf { id -> id != it } },
            chat = chat,
            chatExtensions = dms,
            backlog = backlog,
            claudeWakeStore = tasks,
            coordinators = robots,
        )
        application { configureCoreServer(CoreServerConfig(version = "robot-wake-test"), listOf(plugin)) }
        startApplication()
        backlog.createProject("alpha", "AL")
        chat.createChannel("alpha", project = "alpha")
        for (id in listOf(a, b, c)) {
            robots.register(CoordinatorRecord(id = id, project = id.substringBefore('-'), runtime = "claude-2"))
            tasks.saveCoordinatorWakeTask(id, "https://api.anthropic.com/v1/claude_code/routines/trig_test/fire", "test-token")
        }
        block(robots)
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
            .jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.say(who: String, text: String) = call(who, "chat_post", "channel" to "alpha", "text" to text)

    @Test
    fun aRobotsMentionWakesTheOtherRobotAndSaysSo() = robotTest { robots ->
        assertTrue(say(a, "@$b please look").endsWith("; woke $b"))
        val wake = robots.pendingFor(b).single()
        assertEquals("sent", wake.state)
        assertFalse(wake.owner)
        assertEquals(1, fired.size)
        assertTrue(robots.pendingFor(a).isEmpty())
    }

    @Test
    fun aPlainPostWakesNobody() = robotTest { robots ->
        assertEquals("posted #alpha seq 1", say(a, "done with the build"))
        assertTrue(robots.listDeliveries().isEmpty())
    }

    @Test
    fun aChainOfRobotWakesStopsAndIsShownAsAProblem() = robotTest { robots ->
        chat.postMessage("alpha", "ella", "@$a start", actorRole = "owner")
        fun other(who: String) = if (who == a) b else a
        var who = a
        repeat(WakeLimits.MAX_DEPTH) {
            call(who, "inbox_read", "wake_id" to robots.pendingFor(who).single().id)
            now += 60_000
            assertTrue("woke ${other(who)}" in say(who, "@${other(who)} over to you"))
            who = other(who)
        }
        call(who, "inbox_read", "wake_id" to robots.pendingFor(who).single().id)
        val sentBefore = fired.size
        val answer = say(who, "@${other(who)} and again")
        assertTrue("NOT WOKEN: ${other(who)}. stopped by the loop limit" in answer, answer)
        assertEquals(sentBefore, fired.size)
        val stopped = robots.pendingFor(other(who)).single()
        assertEquals("failed", stopped.state)
        assertTrue("and again" in call(other(who), "inbox_read"))

        // The owner can always wake it, and can send the stopped one from the website.
        chat.postMessage("alpha", "ella", "@${other(who)} go on", actorRole = "owner")
        assertEquals(sentBefore + 1, fired.size)
        val retried = client.post("/api/deliveries/${stopped.id}/retry") {
            cookie("__session", "ella")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, retried.status)
        assertEquals("sent", robots.findDelivery(stopped.id)!!.state)
    }

    @Test
    fun oneRobotWakesAnotherThreeTimesAnHourUntilAPersonWritesToIt() = robotTest { robots ->
        repeat(WakeLimits.PAIR_PER_HOUR) {
            assertTrue("woke $b" in say(a, "@$b $it"))
            now += 60_000
        }
        assertTrue("already woke $b 3 times" in say(a, "@$b more"))
        assertTrue("woke $b" in say(c, "@$b from someone else"))
        chat.postMessage("alpha", "ella", "@$b hello", actorRole = "owner")
        assertTrue("woke $b" in say(a, "@$b again"))
        now += 3_600_000
        assertTrue("woke $b" in say(a, "@$b later"))
        assertEquals(1, robots.listDeliveries().count { it.stopped })
    }

    @Test
    fun robotsTogetherStayWithinTheBudgetAndPeopleAreNotLimited() {
        val wakes = List(12) {
            WakeDelivery("w_$it", b, "alpha", 1, author = "robot-$it", preview = "", state = "sent", createdAt = "2026-12-22T10:00:00Z", byRobot = true)
        }
        val at = 1_797_934_000_000L // some minutes later
        assertTrue("12 times in the last hour" in WakeLimits.refusal(wakes, a, b, 1, WakeBudget(), at).orEmpty())
        assertEquals(null, WakeLimits.refusal(wakes, a, b, 1, WakeBudget(perHour = 20), at))
        assertTrue("last 24 hours" in WakeLimits.refusal(wakes, a, b, 1, WakeBudget(20, 12), at).orEmpty())
        assertEquals(null, WakeLimits.refusal(wakes.map { it.copy(byRobot = false) }, a, b, 1, WakeBudget(), at))
    }

    @Test
    fun budgetsAreReadInBothFormsOfTheConfig() {
        val budgets = WakeLimits.parseBudgets(
            """
            coordinators:
              - id: one
                budget: {wakes_per_hour: 5, wakes_per_day: 50, writes_per_hour: 120}
              - id: two
                budget:
                  wakes_per_hour: 7
              - id: three
            """.trimIndent(),
        )
        assertEquals(mapOf("one" to WakeBudget(5, 50), "two" to WakeBudget(7, 80), "three" to WakeBudget()), budgets)
    }

    @Test
    fun messagesRightAfterAWakeGoOutTogether() = robotTest(batchMs = 400) { robots ->
        say(a, "@$b one")
        withContext(Dispatchers.Default) {
            coroutineScope { listOf("two", "three").map { async { say(a, "@$b $it") } }.forEach { it.await() } }
        }
        assertEquals(2, fired.size, fired.toString())
        assertTrue("(2 events)" in fired.last())
        val lead = robots.pendingFor(b).drop(1).single { it.sentWith.isEmpty() }
        val read = call(b, "inbox_read", "wake_id" to lead.id)
        assertTrue("two" in read && "three" in read, read)
        assertEquals(1, robots.pendingFor(b).size)
    }

    @Test
    fun aPausedRobotGetsItsMessagesInOneWakeWhenResumed() = robotTest { robots ->
        robots.pause(b, "testing")
        assertTrue("NOT WOKEN: $b. $b is paused" in say(a, "@$b one"))
        chat.postMessage("alpha", "ella", "@$b two", actorRole = "owner")
        assertTrue(fired.isEmpty())
        assertEquals(2, robots.pendingFor(b).size)
        robots.resume(b)
        assertEquals(1, fired.size)
        assertTrue("(2 events)" in fired.single())
    }

    @Test
    fun assigningWakesTheRobotUnlessItAssignedItself() = robotTest { robots ->
        val item = backlog.createItem("alpha", "Fix the roof", actorId = "ella", assignees = listOf(b))
        assertEquals("Assigned to you: ${item.id}: Fix the roof", robots.pendingFor(b).single().text)
        call(a, "task_assign", "project" to "alpha", "id" to item.id, "assignee" to a)
        assertTrue(robots.pendingFor(a).isEmpty())
        call(a, "task_assign", "project" to "alpha", "id" to item.id, "assignee" to c)
        assertEquals("sent", robots.pendingFor(c).single().state)
        backlog.updateItem("alpha", item.id, "ella", priority = "P1")
        assertEquals(1, robots.pendingFor(c).size)
    }

    @Test
    fun peopleAndRobotsCanDmButRobotsCannotDmEachOther() = robotTest { robots ->
        // A person's DM wakes the robot without a mention.
        val dm = dms.openDm("ella", listOf(a), actorRole = "owner")
        chat.postMessage(dm.id, "ella", "are you there?", actorRole = "owner")
        assertEquals("sent", robots.pendingFor(a).single().state)

        // A robot can write to a person, in the same DM.
        assertEquals("posted #${dm.id} seq 2", call(a, "chat_post", "channel" to "@ella", "text" to "yes"))
        assertEquals(1, robots.listDeliveries().size)

        // Never to a robot, alone or in a group.
        for (to in listOf("@$b", "@ella,@$b")) {
            val refused = call(a, "chat_post", "channel" to to, "text" to "psst")
            assertTrue("post in a channel and @mention the robot" in refused, refused)
        }
        assertFailsWith<ChatException> { dms.openDm("ella", listOf(a, b), actorRole = "owner") }

        // An older DM between robots can be read but not written to.
        chatStore.saveChannel(dm.copy(id = "dm~$a~$b", owners = listOf(a, b)))
        assertTrue("@mention the robot" in call(a, "chat_post", "channel" to "dm~$a~$b", "text" to "psst"))
        assertFalse(call(a, "chat_read", "channel" to "dm~$a~$b").startsWith("error"))
        assertEquals(1, robots.listDeliveries().size)
    }

    @Test
    fun noPermissionLetsRobotsDmEachOther() = robotTest {
        val open = AccessControl(initialConfig = AccessConfig(AccessConfig.DEFAULT.roles.mapValues { Permission.entries.toSet() }))
        val store = InMemoryChatStore()
        val ext = ChatExtensions(ChatService(store, accessControl = open), store, accessControl = open)
        ext.addRobotTargetResolver { it.endsWith("claude-2") }
        assertFailsWith<ChatException> { ext.openDm(a, listOf(b), actorRole = "robot") }
    }
}
