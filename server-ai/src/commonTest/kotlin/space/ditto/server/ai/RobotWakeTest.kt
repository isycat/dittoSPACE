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
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
    private val selfCalls = mutableListOf<Int>()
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

    private fun robotTest(quietMs: Long = 0, maxWaitMs: Long = 60_000, joinMs: Long = 0, reachable: Boolean? = null, block: suspend ApplicationTestBuilder.(CoordinatorRegistry) -> Unit) = testApplication {
        val robots = CoordinatorRegistry(nowMillis = { now }, chat = chat, claudeWakeStore = tasks, quietMs = quietMs, maxWaitMs = maxWaitMs, joinMs = joinMs,
            callSelf = reachable?.let { works -> { path -> selfCalls += client.post(if (works) path else "/elsewhere").status.value } })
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
    fun ownersReachesRobotsSubscribedToTheChannelUntilRobotsAreSetAsItsOwners() = robotTest { robots ->
        call(b, "chat_join", "channel" to "alpha")
        assertTrue(say(c, "@owners please look").endsWith("; woke $a, $b"))
        assertTrue(say(a, "@owners again").endsWith("; woke $b"))
        chat.patchChannel("alpha", "erin", owners = listOf("erin", c), actorRole = "owner")
        assertTrue(say(a, "@owners third").endsWith("; woke $c"))
        assertEquals(2, robots.listDeliveries().count { it.coordinator == b })
        chat.patchChannel("alpha", "erin", owners = listOf("erin"), actorRole = "owner")
        call(b, "chat_leave", "channel" to "alpha")
        assertTrue("WOKE NOBODY" in say(a, "@owners last"))
    }

    @Test
    fun aReleaseForTheOwnersWakesARobotSubscribedToTheChannel() = robotTest { robots ->
        call(b, "chat_join", "channel" to "alpha")
        subscriptions.addSource(SubscriptionActor("erin", "owner"), "repo.example", "")
        subscriptions.subscribe(SubscriptionActor("erin", "owner"), "alpha", SubscriptionCommand.Subscribe("repo.example", "org.example:toolkit", mention = "@owners"))
        subscriptions.receive("repo.example", "org.example:toolkit", "1.0.0", "")
        assertEquals(setOf(a, b), robots.listDeliveries().map { it.coordinator }.toSet())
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
        repeat(2 * RobotBudget().wakes) {
            assertTrue("; woke ${other(who)}" in say(who, "@${other(who)} over to you"))
            who = other(who)
            call(who, "inbox_read", "wake_id" to robots.pendingFor(who).single().id)
            now += 10_000
        }
        val sentBefore = fired.size
        val answer = say(c, "@$b and again")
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
        assertTrue("; woke $b" in say(c, "@$b later"))
    }

    @Test
    fun aStoppedWakeCanBeSentFromTheWebsite() = robotTest { robots ->
        repeat(RobotBudget().wakes) {
            say(a, "@$b $it")
            now += 1_000
        }
        say(c, "@$b one more")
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
        val five = RobotBudget(5)
        assertTrue("5 times in the last hour" in WakeLimits.refusal(sent, b, five, at).orEmpty())
        assertEquals(null, WakeLimits.refusal(sent, b, RobotBudget(6), at))
        assertEquals(null, WakeLimits.refusal(sent, a, five, at))
        assertEquals(null, WakeLimits.refusal(sent, b, five, at + 3_600_000))
        assertEquals(null, WakeLimits.refusal(sent.map { it.copy(byRobot = false) }, b, five, at))
        assertEquals(null, WakeLimits.refusal(sent.map { it.copy(state = "failed", sentAt = "") }, b, five, at))
    }

    @Test
    fun budgetsAreReadInBothFormsOfTheConfig() {
        val budgets = WakeLimits.parseBudgets(
            """
            budget: {posts_per_hour: 40}
            coordinators:
              - id: one
                budget: {wakes_per_hour: 5, changes_per_hour: 120}
              - id: two
                budget:
                  wakes_per_hour: 7
              - id: three
            """.trimIndent(),
        )
        assertEquals(mapOf(
                WakeLimits.FOR_ALL to RobotBudget(posts = 40),
                "one" to RobotBudget(wakes = 5, changes = 120, posts = 40),
                "two" to RobotBudget(wakes = 7, posts = 40),
                "three" to RobotBudget(posts = 40),
            ), budgets)
    }

    @Test
    fun messagesCloseTogetherGoOutAsOneWake() = robotTest(quietMs = 600) { robots ->
        withContext(Dispatchers.Default) {
            coroutineScope {
                // Each one comes before the wait after the one before it is over.
                for (n in 1..4) {
                    launch { say(a, "@$b $n") }
                    while (robots.listDeliveries().size < n) delay(10)
                    delay(300)
                    assertEquals(0, fired.size, "sent before it was quiet")
                }
            }
        }
        assertTrue(fired.single().endsWith(" and 3 more"), fired.single())
        val lead = robots.pendingFor(b).single { it.sentWith.isEmpty() }
        val read = call(b, "inbox_read", "wake_id" to lead.id)
        for (n in 1..4) assertTrue("@$b $n" in read, read)
        assertTrue(robots.pendingFor(b).isEmpty())
        say(a, "@$b later")
        assertEquals(2, fired.size)
    }

    @Test
    fun aSteadyStreamCannotHoldAWakeBackForever() = robotTest(quietMs = 60_000, maxWaitMs = 1_000) { robots ->
        withContext(Dispatchers.Default) {
            coroutineScope {
                launch { say(a, "@$b one") }
                while (robots.listDeliveries().isEmpty()) delay(10)
                now += 700 // of the longest wait, 300 are left
                say(a, "@$b two")
                assertEquals(1, fired.size, fired.toString())
                assertTrue(fired.single().endsWith(" and 1 more"), fired.single())
                coroutineContext.cancelChildren()
            }
        }
    }

    @Test
    fun readingOneMessageOfAWaitingWakeStillSendsTheOthers() = robotTest(quietMs = 1_500) { robots ->
        withContext(Dispatchers.Default) {
            coroutineScope {
                launch { say(a, "@$b two") }
                while (robots.listDeliveries().isEmpty()) delay(10)
                launch { say(a, "@$b three") }
                while (robots.listDeliveries().size < 2) delay(10)
                call(b, "chat_read", "channel" to "alpha", "seq" to "1") // the message that leads the waiting wake
            }
        }
        assertTrue("\"three\"" in fired.single() && " more" !in fired.single(), fired.single())
        assertEquals(listOf("@$b three"), robots.pendingFor(b).map { it.text })
        assertTrue(robots.pendingFor(b).all { it.state == "sent" })
    }

    @Test
    fun messagesJoinAWakeThatIsStillUnread() = robotTest(joinMs = 120_000) { robots ->
        say(a, "@$b one")
        now += 60_000
        assertTrue("woke $b" in say(a, "@$b two"))
        assertEquals(1, fired.size)
        val lead = robots.pendingFor(b).single { it.sentWith.isEmpty() }
        val read = call(b, "inbox_read", "wake_id" to lead.id)
        assertTrue("one" in read && "two" in read, read)
        assertTrue(robots.pendingFor(b).isEmpty())
        // It was read, so the next message needs a wake of its own.
        say(a, "@$b three")
        assertEquals(2, fired.size)
    }

    @Test
    fun aWakeThatStaysUnreadTakesNoMoreMessages() = robotTest(joinMs = 120_000) { robots ->
        say(a, "@$b one")
        now += 121_000
        say(a, "@$b two")
        assertEquals(2, fired.size)
        robots.pause(b, "testing")
        say(a, "@$b three")
        assertEquals("paused", robots.pendingFor(b).last().state)
    }

    @Test
    fun aPersonGetsTheAnswerBeforeTheWakeIsSent() = robotTest(quietMs = 1_000, reachable = true) { robots ->
        chat.postMessage("alpha", "erin", "@$b one", actorRole = "owner")
        assertEquals(0, fired.size, "the answer came only after the wake")
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (selfCalls.isEmpty()) delay(10) } }
        assertEquals(1, fired.size, "the request of the server to itself ended before the wake was sent")
        assertEquals(listOf(204), selfCalls)
        assertEquals("sent", robots.pendingFor(b).single().state)
        assertEquals(404, client.post("/api/wakes/hold/guess").status.value)
        // A robot is told who it woke, so its call waits.
        say(a, "@$c two")
        assertEquals(2, fired.size)
    }

    @Test
    fun postsCloseTogetherShareOneOpenRequest() = robotTest(quietMs = 1_000, reachable = true) { _ ->
        for (robot in listOf(b, c, a)) chat.postMessage("alpha", "erin", "@$robot hello", actorRole = "owner")
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (selfCalls.isEmpty()) delay(10) } }
        assertEquals(3, fired.size, "the request ended before every wake was sent")
        assertEquals(listOf(204), selfCalls)
        chat.postMessage("alpha", "erin", "@$b again", actorRole = "owner")
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (selfCalls.size < 2) delay(10) } }
        assertEquals(4, fired.size, "a post after the request ended needs a new one")
    }

    @Test
    fun aServerThatCannotReachItselfStillSendsTheWake() = robotTest(quietMs = 300, reachable = false) {
        chat.postMessage("alpha", "erin", "@$b one", actorRole = "owner")
        assertEquals(1, fired.size)
    }

    @Test
    fun aServerThatStopsSendsWaitingWakesAtOnce() = robotTest(quietMs = 10_000, reachable = true) { robots ->
        chat.postMessage("alpha", "erin", "@$b one", actorRole = "owner")
        chat.postMessage("alpha", "erin", "@$b two", actorRole = "owner")
        assertEquals(0, fired.size)
        withContext(Dispatchers.Default) { withTimeout(5_000) { robots.finish() } }
        assertEquals(1, fired.size, fired.toString())
        // Saved as sent, or the next server would send it again.
        assertEquals(listOf("sent", "sent"), robots.pendingFor(b).map { it.state })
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
        assertTrue(fired.last().endsWith("): erin @YOU in #alpha: \"two\" and 2 more"), fired.last())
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
