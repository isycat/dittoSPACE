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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.core.SubscriptionCommand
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
import space.ditto.server.core.subscriptions.InMemorySubscriptionStore
import space.ditto.server.core.subscriptions.SubscriptionActor
import space.ditto.server.core.subscriptions.SubscriptionService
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
    private val tasks = ClaudeWakeStore(fireOverride = { _, _, text -> fired += text; Result.success("session_1") })

    private val subscriptions = SubscriptionService(
        store = InMemorySubscriptionStore(),
        chat = chat,
        members = { listOf(Member(id = "erin", role = "owner"), Member(id = "mina", role = "contributor")) },
        nowMillis = { now },
    )

    private fun robotTest(batchMs: Long = 0, block: suspend ApplicationTestBuilder.(CoordinatorRegistry) -> Unit) = testApplication {
        val robots = CoordinatorRegistry(nowMillis = { now }, chat = chat, claudeWakeStore = tasks, batchMs = batchMs)
        val plugin = AiServerPlugin(
            verifier = SessionVerifier { if (it == "erin") MemberPrincipal(Member(id = "erin", name = "Erin", role = "owner")) else null },
            mcpAuth = McpAuthenticator { it.removePrefix("tok:").takeIf { id -> id != it } },
            chat = chat,
            chatExtensions = dms,
            backlog = backlog,
            claudeWakeStore = tasks,
            coordinators = robots,
            subscriptions = subscriptions,
        )
        application { configureCoreServer(CoreServerConfig(version = "robot-wake-test"), listOf(plugin)) }
        startApplication()
        backlog.createProject("alpha", "AL")
        chat.createChannel("alpha", project = "alpha", actorRole = "owner")
        for (id in listOf(a, b, c)) {
            robots.register(CoordinatorRecord(id = id, project = id.substringBefore('-'), runtime = "claude-2"))
            tasks.saveCoordinatorWakeTask(id, "https://api.anthropic.com/v1/claude_code/routines/trig_test/fire", "test-token")
        }
        block(robots)
    }

    @Test
    fun aReleaseWakesOnlyTheRobotsItsSubscriptionMentions() = robotTest {
        val owner = SubscriptionActor("erin", "owner")
        subscriptions.addSource(owner, "repo.example", "")
        assertTrue("follows org.example:toolkit" in call(a, "chat_post", "channel" to "alpha", "text" to "/subscribe repo.example org.example:toolkit"))
        subscriptions.receive("repo.example", "org.example:toolkit", "1.0.0", "")
        assertEquals(0, fired.size)
        assertTrue("mention=@$a" in call(a, "chat_post", "channel" to "alpha", "text" to "/subscribe repo.example org.example:toolkit mention=@$a"))
        assertEquals(1, subscriptions.receive("repo.example", "org.example:toolkit", "1.1.0", "https://repo.example/1.1.0").posted)
        assertEquals(1, fired.size)
        assertTrue("org.example:toolkit 1.1.0 is out (before: 1.0.0)" in fired.single(), fired.single())
        subscriptions.receive("repo.example", "org.example:toolkit", "1.1.0", "")
        assertEquals(1, fired.size)
    }

    @Test
    fun aMemberWhoMayNotTalkToRobotsDoesNotWakeThemThroughASubscription() = robotTest {
        subscriptions.addSource(SubscriptionActor("erin", "owner"), "repo.example", "")
        val wanted = SubscriptionCommand.Subscribe("repo.example", "org.example:toolkit", mention = "all")
        subscriptions.subscribe(SubscriptionActor("mina", "contributor"), "alpha", wanted)
        assertEquals(1, subscriptions.receive("repo.example", "org.example:toolkit", "1.0.0", "").posted)
        assertEquals(0, fired.size)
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
    fun directMentionsAndAssignmentsMatchCoordinatorIdsCaseInsensitively() = robotTest { robots ->
        val mixedId = "Gamma-codex"
        robots.register(CoordinatorRecord(id = mixedId, project = "gamma", runtime = "claude-2"))
        tasks.saveCoordinatorWakeTask(mixedId, "https://api.anthropic.com/v1/claude_code/routines/trig_test/fire", "test-token")

        assertTrue(say(a, "@gamma-codex please check").endsWith("; woke $mixedId"))
        val chatWake = robots.pendingFor(mixedId).single()
        assertEquals(mixedId, chatWake.coordinator)
        assertEquals("sent", chatWake.state)

        // Backlog item direct mention and assignment with lowercase handle also resolve to mixedId
        backlog.createItem(
            project = "alpha",
            title = "Check mention routing",
            bodyMd = "@gamma-codex look at this",
            assignees = listOf("gamma-codex"),
            actorId = "erin",
            actorRole = "owner",
        )
        val itemWakes = robots.pendingFor(mixedId).filter { it.channel.startsWith("item:alpha/") }
        assertEquals(1, itemWakes.size)
        assertEquals(mixedId, itemWakes.single().coordinator)
    }

    @Test
    fun ofTwoIdsThatDifferOnlyByCaseTheExactOneIsWoken() = robotTest { robots ->
        for (id in listOf("beta-codex", "Beta-codex")) robots.register(CoordinatorRecord(id = id, project = "beta", runtime = "claude-2"))
        say(a, "@beta-codex please check")
        assertEquals(1, robots.pendingFor("beta-codex").size)
        assertTrue(robots.pendingFor("Beta-codex").isEmpty())
    }

    @Test
    fun aRobotsOwnersMentionWakesTheOtherRobotsOfTheProject() = robotTest { robots ->
        val d = "alpha-codex-2"
        robots.register(CoordinatorRecord(id = d, project = "alpha", runtime = "claude-2"))
        tasks.saveCoordinatorWakeTask(d, "https://api.anthropic.com/v1/claude_code/routines/trig_test/fire", "test-token")
        assertTrue(say(a, "@owners please look").endsWith("; woke $d"))
        assertEquals("sent", robots.pendingFor(d).single().state)
        assertTrue(say(b, "@owners one more").endsWith("; woke $a, $d"))
        // A person as the channel's owner does not shut the project's robots out.
        chat.patchChannel("alpha", "erin", owners = listOf("erin"), actorRole = "owner")
        assertTrue(say(b, "@owners and again").endsWith("; woke $a, $d"))
        // A robot that posts as its app, without naming its coordinator.
        assertTrue(say("claude-2", "@owners from the app").endsWith("; woke $a, $d"))
    }

    @Test
    fun aRobotThatOnlyJoinedAChannelIsNotAnOwnerOfIt() = robotTest { robots ->
        call(b, "chat_join", "channel" to "alpha")
        assertTrue(say(c, "@owners please look").endsWith("; woke $a"))
        assertTrue(robots.pendingFor(b).isEmpty())
        assertTrue("WOKE NOBODY" in say(a, "@owners anyone?"))
        // A person who owns the channel does not change that.
        chat.patchChannel("alpha", "erin", owners = listOf("erin"), actorRole = "owner")
        assertTrue(say(c, "@owners again").endsWith("; woke $a"))
        // Only a robot set as the channel's owner is one, also from another project.
        chat.patchChannel("alpha", "erin", owners = listOf("erin", c), actorRole = "owner")
        assertTrue(say(a, "@owners third").endsWith("; woke $c"))
        assertTrue(robots.pendingFor(b).isEmpty())
        // Those who joined still hear what is for everyone.
        assertTrue(b in say(a, "@all news"))
    }

    @Test
    fun aReleaseForTheOwnersDoesNotWakeARobotThatOnlyJoined() = robotTest { robots ->
        call(b, "chat_join", "channel" to "alpha")
        subscriptions.addSource(SubscriptionActor("erin", "owner"), "repo.example", "")
        subscriptions.subscribe(SubscriptionActor("erin", "owner"), "alpha", SubscriptionCommand.Subscribe("repo.example", "org.example:toolkit", mention = "@owners"))
        subscriptions.receive("repo.example", "org.example:toolkit", "1.0.0", "")
        assertEquals(listOf(a), robots.listDeliveries().map { it.coordinator })
    }

    @Test
    fun ownersOfAProjectWithoutRobotsWaitsForItsFirstRobotAlsoWhenOthersJoined() = robotTest { robots ->
        backlog.createProject("delta", "DE")
        chat.createChannel("delta", project = "delta", actorRole = "owner")
        call(b, "chat_join", "channel" to "delta")
        chat.postMessage("delta", "erin", "@owners set it up", actorRole = "owner")
        assertTrue(robots.pendingFor(b).isEmpty())
        robots.register(CoordinatorRecord(id = "delta-codex", project = "delta", runtime = "codex-local"))
        assertEquals("@owners set it up", robots.pendingFor("delta-codex").single().text)
    }

    @Test
    fun aGroupMentionThatReachesNobodySaysWhy() = robotTest { robots ->
        val answer = say(a, "@owners anyone?")
        assertTrue("WOKE NOBODY: you may use @owners" in answer, answer)
        assertTrue(robots.listDeliveries().isEmpty())
    }

    @Test
    fun aChannelNamedAfterAnAppHasNoImplicitRobotMembership() = robotTest { robots ->
        robots.register(CoordinatorRecord(id = "alpha-codex", project = "alpha", runtime = "codex-local"))
        chat.createChannel("claude", actorRole = "owner")
        val ownersAnswer = call(a, "chat_post", "channel" to "claude", "text" to "@owners news")
        assertTrue("WOKE NOBODY" in ownersAnswer, ownersAnswer)
        assertTrue(robots.listDeliveries().isEmpty())

        val allAnswer = call(a, "chat_post", "channel" to "claude", "text" to "@all news")
        assertTrue("; woke $b, $c" in allAnswer, allAnswer)
        assertEquals(1, robots.pendingFor("alpha-codex").size)
    }

    @Test
    fun textTheServerPostsForGitHubStillWakesNobody() = robotTest { robots ->
        chat.postMessage("alpha", "github", "@owners @$b look", actorRole = "owner", listenerRole = "robot")
        assertTrue(robots.listDeliveries().isEmpty())
    }

    @Test
    fun aPlainPostWakesNobody() = robotTest { robots ->
        assertEquals("posted #alpha seq 1", say(a, "done with the build"))
        assertTrue(robots.listDeliveries().isEmpty())
    }

    @Test
    fun robotsKeepAnsweringEachOtherUntilTheHourlyLimitAndTheStopIsShown() = robotTest { robots ->
        fun other(who: String) = if (who == a) b else a
        var who = a
        repeat(2 * WakeBudget().perHour) {
            assertTrue("; woke ${other(who)}" in say(who, "@${other(who)} over to you"))
            who = other(who)
            call(who, "inbox_read", "wake_id" to robots.pendingFor(who).single().id)
            now += 10_000
        }
        val sentBefore = fired.size
        val answer = say(a, "@$b and again")
        assertTrue("NOT WOKEN: $b. stopped by the loop limit: robots already woke $b 60 times" in answer, answer)
        assertEquals(sentBefore, fired.size)
        val stopped = robots.pendingFor(b).single()
        assertEquals("failed", stopped.state)

        // The website still says why after the robot has read the message.
        assertTrue("and again" in call(b, "inbox_read"))
        val listed = client.get("/api/deliveries?coordinator=$b") { cookie("__session", "erin") }.bodyAsText()
        val row = CoreJson.parseToJsonElement(listed).jsonObject["deliveries"]!!.jsonArray
            .map { it.jsonObject }.single { it["id"]!!.jsonPrimitive.content == stopped.id }
        assertEquals("true", row["stopped"]!!.jsonPrimitive.content)
        assertTrue("loop limit" in row["last_error"]!!.jsonPrimitive.content)

        // A person is never limited, and the limit frees up as the hour passes.
        chat.postMessage("alpha", "erin", "@$b go on", actorRole = "owner")
        assertEquals(sentBefore + 1, fired.size)
        now += 3_600_000
        assertTrue("; woke $b" in say(a, "@$b later"))
    }

    @Test
    fun aStoppedWakeCanBeSentFromTheWebsite() = robotTest { robots ->
        repeat(WakeBudget().perHour) {
            say(a, "@$b $it")
            now += 1_000
        }
        say(a, "@$b one more")
        val stopped = robots.listDeliveries().single { it.stopped }
        val retried = client.post("/api/deliveries/${stopped.id}/retry") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, retried.status)
        assertEquals("sent", robots.findDelivery(stopped.id)!!.state)
    }

    @Test
    fun onlyRobotWakesThatArrivedCount() {
        val sent = List(5) {
            WakeDelivery("w_$it", b, "alpha", 1, author = "robot-$it", preview = "", state = "sent", createdAt = "2026-12-22T10:00:00Z", sentAt = "2026-12-22T10:00:01Z", byRobot = true)
        }
        val at = 1_797_934_000_000L // some minutes later
        val five = WakeBudget(5)
        assertTrue("5 times in the last hour" in WakeLimits.refusal(sent, b, five, at).orEmpty())
        assertEquals(null, WakeLimits.refusal(sent, b, WakeBudget(6), at))
        assertEquals(null, WakeLimits.refusal(sent, a, five, at))
        assertEquals(null, WakeLimits.refusal(sent, b, five, at + 3_600_000))
        assertEquals(null, WakeLimits.refusal(sent.map { it.copy(byRobot = false) }, b, five, at))
        assertEquals(null, WakeLimits.refusal(sent.map { it.copy(state = "failed", sentAt = "") }, b, five, at))
    }

    @Test
    fun budgetsAreReadInBothFormsOfTheConfig() {
        val budgets = WakeLimits.parseBudgets(
            """
            coordinators:
              - id: one
                budget: {wakes_per_hour: 5, writes_per_hour: 120}
              - id: two
                budget:
                  wakes_per_hour: 7
              - id: three
            """.trimIndent(),
        )
        assertEquals(mapOf("one" to WakeBudget(5), "two" to WakeBudget(7), "three" to WakeBudget()), budgets)
    }

    @Test
    fun messagesRightAfterAWakeGoOutTogether() = robotTest(batchMs = 400) { robots ->
        say(a, "@$b one")
        withContext(Dispatchers.Default) {
            coroutineScope { listOf("two", "three").map { async { say(a, "@$b $it") } }.forEach { it.await() } }
        }
        assertEquals(2, fired.size, fired.toString())
        assertTrue(fired.last().endsWith(" and 1 more"), fired.last())
        val lead = robots.pendingFor(b).drop(1).single { it.sentWith.isEmpty() }
        val read = call(b, "inbox_read", "wake_id" to lead.id)
        assertTrue("two" in read && "three" in read, read)
        assertEquals(1, robots.pendingFor(b).size)
    }

    @Test
    fun readingOneMessageOfAWaitingWakeStillSendsTheOthers() = robotTest(batchMs = 1_500) { robots ->
        say(a, "@$b one")
        withContext(Dispatchers.Default) {
            coroutineScope {
                launch { say(a, "@$b two") }
                while (robots.listDeliveries().size < 2) delay(10)
                launch { say(a, "@$b three") }
                while (robots.listDeliveries().size < 3) delay(10)
                call(b, "chat_read", "channel" to "alpha", "seq" to "2") // the message that leads the waiting wake
            }
        }
        assertEquals(2, fired.size, fired.toString())
        assertTrue("\"three\"" in fired.last() && " more" !in fired.last(), fired.last())
        assertEquals(listOf("@$b one", "@$b three"), robots.pendingFor(b).map { it.text })
        assertTrue(robots.pendingFor(b).all { it.state == "sent" })
    }

    @Test
    fun aPausedRobotGetsItsMessagesInOneWakeWhenResumed() = robotTest { robots ->
        robots.pause(b, "testing")
        assertTrue("NOT WOKEN: $b. $b is paused" in say(a, "@$b one"))
        chat.postMessage("alpha", "erin", "@$b two", actorRole = "owner")
        assertTrue("$b is paused" in fired.single(), "only the news of the pause: $fired")
        assertEquals(3, robots.pendingFor(b).size)
        robots.resume(b)
        assertEquals(2, fired.size)
        assertTrue(fired.last().endsWith("): erin in #alpha: \"two\" and 2 more"), fired.last())
    }

    @Test
    fun assigningWakesTheRobotUnlessItAssignedItself() = robotTest { robots ->
        val item = backlog.createItem("alpha", "Fix the roof", actorId = "erin", assignees = listOf(b), actorRole = "owner")
        assertEquals("Assigned to you: ${item.id}: Fix the roof", robots.pendingFor(b).single().text)
        call(a, "task_assign", "project" to "alpha", "id" to item.id, "assignee" to a)
        assertTrue(robots.pendingFor(a).isEmpty())
        call(a, "task_assign", "project" to "alpha", "id" to item.id, "assignee" to c)
        assertEquals("sent", robots.pendingFor(c).single().state)
        backlog.updateItem("alpha", item.id, "erin", priority = "P1", actorRole = "owner")
        assertEquals(1, robots.pendingFor(c).size)
    }

    @Test
    fun peopleAndRobotsCanDmButRobotsCannotDmEachOther() = robotTest { robots ->
        // A person's DM wakes the robot without a mention.
        val dm = dms.openDm("erin", listOf(a), actorRole = "owner")
        chat.postMessage(dm.id, "erin", "are you there?", actorRole = "owner")
        assertEquals("sent", robots.pendingFor(a).single().state)

        // A robot can write to a person, in the same DM.
        assertEquals("posted #${dm.id} seq 2", call(a, "chat_post", "channel" to "@erin", "text" to "yes"))
        assertEquals(1, robots.listDeliveries().size)

        // Never to a robot, alone or in a group.
        for (to in listOf("@$b", "@erin,@$b")) {
            val refused = call(a, "chat_post", "channel" to to, "text" to "psst")
            assertTrue("post in a channel and @mention the robot" in refused, refused)
        }
        assertFailsWith<ChatException> { dms.openDm("erin", listOf(a, b), actorRole = "owner") }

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
