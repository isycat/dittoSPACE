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
import kotlin.test.Test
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

private class FakeProcess(private val answer: (String) -> String?) : ChildProcess {
    override val lines = Channel<String>(Channel.UNLIMITED)
    val written = mutableListOf<String>()
    var killed = false

    override fun writeLine(line: String) {
        written += line
        answer(line)?.let { lines.trySend(it) }
    }

    override suspend fun exitCode(): Int = 0

    override fun kill() {
        killed = true
        lines.close()
    }
}

private class FakePlatform(val alive: Set<Int> = emptySet(), val make: (List<String>) -> FakeProcess) : ProcessPlatform {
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
            if ("proxy" in args) {
                FakeProcess { null }.also { it.lines.close() }
            } else {
                codex(mapOf("initialize" to "{}", "thread/queue/list" to """{"data":[]}""", "thread/queue/add" to "{}"))
            }
        }
        CodexSender(platform, { "codex.exe" }, "1", {}).send(wake())
        assertEquals(listOf("initialize", "initialized", "thread/queue/list", "thread/queue/add"), platform.processes[1].methods())
        assertTrue("wake text" in platform.processes[1].written.last())
        assertTrue(platform.processes.all { it.killed })
    }

    @Test
    fun aWakeAlreadyOnTheQueueIsNotAddedAgain() = runTest {
        val platform = FakePlatform {
            codex(mapOf("initialize" to "{}", "thread/queue/list" to """{"data":[{"id":"q","clientUserMessageId":"w_9"}]}"""))
        }
        CodexSender(platform, { "codex.exe" }, "1", {}).send(wake())
        assertTrue("thread/queue/add" !in platform.processes.flatMap { it.methods() })
    }

    @Test
    fun codexJoinsARunningTurn() = runTest {
        val platform = FakePlatform {
            codex(mapOf("initialize" to "{}", "thread/turns/list" to """{"data":[{"id":"t1","status":"inProgress"}]}""", "turn/steer" to "{}"))
        }
        CodexSender(platform, { "codex.exe" }, "1", {}).send(wake())
        assertEquals("turn/steer", platform.processes.single().methods().last())
    }

    @Test
    fun aRefusedCodexWakeSaysWhy() = runTest {
        val platform = FakePlatform { codex(mapOf("initialize" to "{}")) }
        val failure = assertFailsWith<WakeFailed> { CodexSender(platform, { "codex.exe" }, "1", {}).send(wake()) }
        assertTrue("thread/queue/list" in failure.message.orEmpty(), failure.message)
        assertFailsWith<WakeFailed> { CodexSender(platform, { "codex.exe" }, "1", {}).send(wake(session = "")) }
        assertFailsWith<WakeFailed> { CodexSender(platform, { null }, "1", {}).send(wake()) }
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
        assertNull(WakeTarget.of(config.copy(aiEnabled = false), paired = true))
        assertNull(WakeTarget.of(config.copy(ai = config.ai.copy(device = "")), paired = true))
    }
}
