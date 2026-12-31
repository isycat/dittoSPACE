package space.ditto.companion.wake

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.companion.AiIntegrationConfig
import space.ditto.companion.CompanionConfig
import space.ditto.companion.FirebasePublicConfig
import space.ditto.companion.ServerProfile
import space.ditto.server.core.CoreJson
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun wake(session: String = "thread-1", route: String = "codex-app-server", text: String = "wake text") = Delivery(
    wakeId = "w_9",
    coordinator = "demo-codex",
    device = "pc-test",
    route = route,
    state = "pending",
    session = session,
    digest = text,
    created = "2026-12-22T10:00:00Z",
)

internal class FakeProcess(private val answer: (String) -> String?) : ChildProcess {
    override val lines = Channel<String>(Channel.UNLIMITED)
    val written = mutableListOf<String>()
    var killed = false

    override fun writeLine(line: String) {
        written += line
        answer(line)?.let { lines.trySend(it) }
    }

    override fun closeInput() = Unit

    override suspend fun exitCode(): Int = 0

    override fun kill() {
        killed = true
        lines.close()
    }
}

internal class FakePlatform(val alive: Set<Int> = emptySet(), val make: (List<String>) -> FakeProcess) : ProcessPlatform {
    val started = mutableListOf<Triple<String, List<String>, Map<String, String>>>()
    val processes = mutableListOf<FakeProcess>()

    override fun start(exe: String, args: List<String>, env: Map<String, String>): ChildProcess {
        started += Triple(exe, args, env)
        return make(args).also { processes += it }
    }

    override fun isRunning(pid: Int, exeName: String): Boolean = pid in alive
}

/** Answers each Codex request with [results] by method; a null result is an error. */
private fun codex(results: Map<String, String?>) = FakeProcess { line ->
    val request = CoreJson.parseToJsonElement(line) as JsonObject
    val id = request["id"]
    val method = request["method"]?.jsonPrimitive?.contentOrNull
    when {
        id == null -> null
        results[method] != null -> """{"id":$id,"result":${results[method]}}"""
        else -> """{"id":$id,"error":{"code":-32600,"message":"no $method"}}"""
    }
}

private fun FakeProcess.methods() = written.mapNotNull { (CoreJson.parseToJsonElement(it) as JsonObject)["method"]?.jsonPrimitive?.contentOrNull }

/** A `codex exec` that does not start a turn: the owner's app has the thread open. */
private fun refused() = FakeProcess { null }.also { it.lines.close() }

private const val EMPTY = """{"data":[]}"""

class WakeDeliveryTest {
    @Test
    fun theStreamIsReadWhereverItIsSplit() {
        val payload = "[[7,[{\"text\":\"å 🤖\"}]]]"
        val bytes = "${payload.length}\n$payload".encodeToByteArray()
        for (split in 0..bytes.size) {
            val decoder = ChannelDecoder()
            val messages = decoder.feed(bytes.copyOf(split)) + decoder.feed(bytes.copyOfRange(split, bytes.size)) + decoder.feed(bytes)
            assertEquals(listOf(7, 7), messages.map { it.id }, "split at $split")
        }
    }

    @Test
    fun anErrorTheServerReportsIsNotDropped() {
        val block = """[[1,{"__sm__":{"status":[[{"error":{"code":401,"message":"expired"}}]]}}],[2,["close"]]]"""
        val messages = ChannelDecoder().feed("${block.length}\n$block".encodeToByteArray())
        assertEquals(listOf(1, 2), messages.map { it.id })
        assertEquals("401", ((messages[0].payload[0] as JsonObject)["error"] as JsonObject)["code"].toString())
    }

    @Test
    fun aDeliveryIsReadFromAListenResponse() {
        val response = CoreJson.parseToJsonElement(
            """{"documentChange":{"document":{"name":"projects/p/databases/d/documents/deliveries/w_9","fields":{
            "coordinator":{"stringValue":"demo-codex"},"device":{"stringValue":"pc-test"},"route":{"stringValue":"codex-app-server"},
            "state":{"stringValue":"pending"},"session":{"stringValue":"thread-1"},"digest":{"stringValue":"wake text"},
            "attempts":{"integerValue":"1"},"created":{"timestampValue":"2026-12-22T10:00:00Z"}}},"targetIds":[2]}}""",
        )
        assertEquals(wake(), Delivery.from(response))
        assertNull(Delivery.from(CoreJson.parseToJsonElement("""{"targetChange":{"targetChangeType":"CURRENT"}}""")))
        assertNull(Delivery.from(CoreJson.parseToJsonElement("""{"documentRemove":{"document":"x"}}""")))
    }

    @Test
    fun codexGetsTheWakeOnTheThreadsQueueWhenItsAppServerIsNotReachable() = runTest {
        val platform = FakePlatform { args ->
            if ("proxy" in args || "exec" in args) {
                refused()
            } else {
                codex(mapOf("initialize" to "{}", "thread/queue/list" to EMPTY, "thread/queue/add" to "{}"))
            }
        }
        CodexSender(platform, { "codex.exe" }, "1", {}, backgroundScope).send(wake())
        assertEquals(listOf("proxy", "app-server", "exec", "app-server"), platform.started.map { (_, args) -> if ("proxy" in args) "proxy" else args.first() })
        assertEquals(listOf("initialize", "initialized", "thread/queue/list", "thread/queue/add"), platform.processes.last().methods())
        assertTrue("wake text" in platform.processes.last().written.last())
        assertTrue(platform.processes.all { it.killed })
    }

    @Test
    fun aWakeAlreadyOnTheQueueIsNotAddedAgain() = runTest {
        // It cannot be taken off either, so it stays where it is.
        val platform = FakePlatform { args ->
            if ("exec" in args) error("must not run it a second time")
            codex(mapOf("initialize" to "{}", "thread/queue/list" to """{"data":[{"id":"q","clientUserMessageId":"w_9"}]}"""))
        }
        CodexSender(platform, { "codex.exe" }, "1", {}, backgroundScope).send(wake())
        assertTrue("thread/queue/add" !in platform.processes.flatMap { it.methods() })
    }

    @Test
    fun aReadWakeIsTakenOffTheQueue() = runTest {
        val answers = mapOf(
            "initialize" to "{}",
            "thread/queue/list" to """{"data":[{"id":"q8","clientUserMessageId":"w_8"},{"id":"q9","clientUserMessageId":"w_9"}]}""",
            "thread/queue/delete" to """{"deleted":true}""",
        )
        val platform = FakePlatform { codex(answers) }
        val sender = CodexSender(platform, { "codex.exe" }, "1", {}, backgroundScope)
        sender.withdraw(wake())
        val process = platform.processes.single()
        assertEquals("thread/queue/delete", process.methods().last())
        assertTrue("\"q9\"" in process.written.last() && "q8" !in process.written.last())
        assertTrue(process.killed)

        sender.withdraw(wake().copy(wakeId = "w_1")) // it ran already
        assertEquals("thread/queue/list", platform.processes.last().methods().last())
    }

    @Test
    fun theHookTellsARunningTurnOnceAndOnlyItsOwnThread() = runTest {
        val dir = "build/test-codex-wakes"
        val hook = CodexHook(dir)
        val answers = mapOf("initialize" to "{}", "thread/queue/list" to """{"data":[]}""", "thread/queue/add" to "{}")
        val sender = CodexSender(FakePlatform { if ("exec" in it) refused() else codex(answers) }, { "codex.exe" }, "1", {}, backgroundScope, hook)
        fun event(name: String, session: String = "thread-1", more: String = "") =
            hook.answer("""{"hook_event_name":"$name","session_id":"$session","tool_response":"å"$more}""")

        sender.send(wake())
        assertNull(event("PostToolUse", session = "thread-2"))
        assertNull(event("PostToolUse", more = ""","agent_id":"sub-1""""))
        assertNull(event("PostToolUse", session = "..\\\\thread-1"))
        val told = assertNotNull(event("PostToolUse"))
        assertTrue("wake w_9 for demo-codex" in told && "additionalContext" in told, told)
        assertTrue("wake text" !in told) // other people's words come from inbox_read only
        assertNull(event("PostToolUse"))

        sender.send(wake()) // the queue ran it before a tool call did
        assertNull(event("UserPromptSubmit", more = ""","prompt":"dittoSPACE wake w_9 for demo-codex. Coordinator""""))
        assertNull(event("PostToolUse"))

        sender.send(wake()) // the start since 2026-12-29
        assertNull(event("UserPromptSubmit", more = ""","prompt":"wake w_9 for demo-codex. Coordinator""""))
        assertNull(event("PostToolUse"))

        sender.send(wake())
        sender.withdraw(wake())
        assertNull(event("PostToolUse"))
        assertNull(hook.answer("not json"))
    }

    @Test
    fun aWakeCodexRefusedIsNotToldByTheHook() = runTest {
        val hook = CodexHook("build/test-codex-wakes-refused")
        val platform = FakePlatform { if ("exec" in it) refused() else codex(mapOf("initialize" to "{}", "thread/queue/list" to EMPTY)) }
        assertFailsWith<WakeFailed> { CodexSender(platform, { "codex.exe" }, "1", {}, backgroundScope, hook).send(wake()) }
        assertNull(hook.answer("""{"hook_event_name":"PostToolUse","session_id":"thread-1"}"""))
    }

    @Test
    fun theHookIsAddedToHooksJsonWithoutTouchingOthers() {
        val exe = "C:\\u\\dittospace-companion.exe"
        val other = """{"note":1,"hooks":{"PostToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"mine"}]}]}}"""
        val added = assertNotNull(CodexHook.configure(other, exe))
        assertTrue("mine" in added && "note" in added && "UserPromptSubmit" in added)
        // Runs in cmd and in PowerShell, whichever Codex uses.
        assertTrue("cmd.exe /d /c call \\\"C:" in added, added)
        assertNull(CodexHook.configure(added, exe))
        val moved = assertNotNull(CodexHook.configure(added, "D:\\dittospace-companion.exe"))
        assertTrue("C:" !in moved)
        assertEquals(CoreJson.parseToJsonElement(other), CoreJson.parseToJsonElement(assertNotNull(CodexHook.configure(moved, null))))
        assertNull(CodexHook.configure(null, null))
        assertFailsWith<Exception> { CodexHook.configure("{broken", exe) }
    }

    @Test
    fun codexJoinsARunningTurn() = runTest {
        val platform = FakePlatform {
            codex(mapOf("initialize" to "{}", "thread/turns/list" to """{"data":[{"id":"t1","status":"inProgress"}]}""", "turn/steer" to "{}"))
        }
        CodexSender(platform, { "codex.exe" }, "1", {}, backgroundScope).send(wake())
        assertEquals("turn/steer", platform.processes.single().methods().last())
    }

    /** A thread that no app has open: `codex exec` runs one turn at a time in it, until the test ends that turn. */
    private class FreeThread {
        val turns = mutableListOf<FakeProcess>()
        var running = 0
        val platform = FakePlatform { args ->
            when {
                "proxy" in args -> refused()
                "exec" !in args -> codex(mapOf("initialize" to "{}", "thread/queue/list" to EMPTY))
                else -> FakeProcess { null }.also {
                    check(running++ == 0) { "two programs in one thread" }
                    it.lines.trySend("""{"type":"thread.started","thread_id":"thread-1"}""")
                    it.lines.trySend("""{"type":"turn.started"}""")
                    turns += it
                }
            }
        }

        fun end(turn: Int) {
            running--
            turns[turn].lines.trySend("""{"type":"turn.completed"}""")
            turns[turn].lines.close()
        }

        fun texts() = platform.started.filter { "exec" in it.second }.map { it.second.last() }
    }

    @Test
    fun aFreeThreadGetsOneShortTurn() = runTest {
        val thread = FreeThread()
        val log = mutableListOf<String>()
        val sender = CodexSender(thread.platform, { "codex.exe" }, "1", log::add, backgroundScope)
        val text = "a & b | c\nsecond line"
        sender.send(wake(text = text))
        assertEquals(
            listOf("exec", "resume", "--json", "--skip-git-repo-check", "--", "thread-1", text),
            thread.platform.started.last().second,
        )
        assertFalse(thread.turns.single().killed)
        thread.end(0)
        runCurrent()
        assertTrue(thread.turns.single().killed)
        assertTrue(log.none { "second line" in it }, log.toString())
    }

    @Test
    fun aWakeDuringOurOwnTurnIsToldByTheHookAndRunsAfterItOnlyWhenUnread() = runTest {
        val thread = FreeThread()
        val hook = CodexHook("build/test-codex-wakes-own-turn")
        val sender = CodexSender(thread.platform, { "codex.exe" }, "1", {}, backgroundScope, hook)
        sender.send(wake(text = "first"))
        val read = wake(text = "read meanwhile").copy(wakeId = "w_10")
        val unread = wake(text = "unread").copy(wakeId = "w_11")
        val sending = listOf(async { sender.send(read) }, async { sender.send(unread) })
        runCurrent()
        val told = assertNotNull(hook.answer("""{"hook_event_name":"PostToolUse","session_id":"thread-1"}"""))
        assertTrue("w_10" in told && "w_11" in told, told)

        sender.withdraw(read)
        runCurrent()
        assertEquals(listOf(true, false), sending.map { it.isCompleted })
        assertEquals(listOf("first"), thread.texts())
        thread.end(0)
        sending.forEach { it.await() }
        assertEquals(listOf("first", "unread"), thread.texts())
        assertNull(hook.answer("""{"hook_event_name":"PostToolUse","session_id":"thread-1"}"""))
    }

    @Test
    fun aThreadWithSomethingOnItsQueueGetsNoTurnOfOurs() = runTest {
        // `codex exec` would take that message off the queue and close before it is done.
        val platform = FakePlatform { args ->
            when {
                "proxy" in args -> refused()
                "exec" in args -> error("must not run")
                else -> codex(mapOf("initialize" to "{}", "thread/queue/list" to """{"data":[{"id":"q1"}]}""", "thread/queue/add" to "{}"))
            }
        }
        CodexSender(platform, { "codex.exe" }, "1", {}, backgroundScope).send(wake())
        assertEquals("thread/queue/add", platform.processes.last().methods().last())
    }

    @Test
    fun aRefusedCodexWakeSaysWhy() = runTest {
        val platform = FakePlatform { codex(mapOf("initialize" to "{}")) }
        val failure = assertFailsWith<WakeFailed> { CodexSender(platform, { "codex.exe" }, "1", {}, backgroundScope).send(wake()) }
        assertTrue("thread/queue/list" in failure.message.orEmpty(), failure.message)
        assertFailsWith<WakeFailed> { CodexSender(platform, { "codex.exe" }, "1", {}, backgroundScope).send(wake(session = "")) }
        assertFailsWith<WakeFailed> { CodexSender(platform, { null }, "1", {}, backgroundScope).send(wake()) }
    }

    @Test
    fun antigravityTextNeverPassesThroughTheBatchFile() = runTest {
        val platform = FakePlatform(alive = setOf(2)) { FakeProcess { null }.also { it.lines.close() } }
        val hubs = listOf(AntigravityHub("old", 1, 1), AntigravityHub("secret", 5000, 2))
        val launcher = "@echo off\r\n\"C:\\ag\\language_server.exe\" agentapi %*"
        val text = "a & b | c\nsecond line"
        AntigravitySender(platform, "C:\\u", { null }, { hubs }, { launcher }).send(wake("conv-1", "antigravity-sidecar", text))
        val (exe, args, env) = platform.started.single()
        assertEquals("C:\\ag\\language_server.exe", exe)
        assertEquals(listOf("agentapi", "send-message", "--", "conv-1", text), args)
        assertEquals("127.0.0.1:5000", env["ANTIGRAVITY_LS_ADDRESS"])
        assertEquals("secret", env["ANTIGRAVITY_CSRF_TOKEN"])

        val closed = AntigravitySender(platform, "C:\\u", { null }, { hubs.take(1) }, { launcher })
        assertEquals("Antigravity is not running on this PC", assertFailsWith<WakeFailed> { closed.send(wake("conv-1")) }.message)
        assertFailsWith<WakeFailed> { closed.send(wake("--flag x")) }
    }

    @Test
    fun nothingConnectsUnlessAiIsOnAndThePcIsPaired() {
        val config = CompanionConfig(
            activeServerId = "s",
            servers = listOf(ServerProfile("s", "demo", url = "https://demo.test/")),
            aiEnabled = true,
            ai = AiIntegrationConfig(device = "pc-test", firebase = FirebasePublicConfig("p", "d", "k")),
        )
        assertEquals("https://demo.test", assertNotNull(WakeTarget.of(config, paired = true)).server)
        assertNull(WakeTarget.of(config, paired = false))
        val cloud = config.copy(ai = config.ai.copy(antigravityCloud = true))
        assertEquals(
            listOf(false, true, true),
            listOf(config to "antigravity-cloud", cloud to "antigravity-cloud", config to "codex-cloud").map { (c, route) -> WakeTarget.of(c, true)!!.offers(route) },
        )
        assertNull(WakeTarget.of(config.copy(aiEnabled = false), paired = true))
        assertNull(WakeTarget.of(config.copy(ai = config.ai.copy(device = "")), paired = true))
    }
}
