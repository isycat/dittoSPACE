package space.ditto.server.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import space.ditto.server.core.SharedList
import space.ditto.server.core.SharedMap
import space.ditto.server.core.gcp.DocumentStore
import space.ditto.server.core.gcp.FirestoreDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A new wake prompt is asked for by itself: one wake for each robot and version, and one robot before the others. */
class PromptRollOutTest {
    /** Keeps the documents while servers come and go. */
    private class Docs : DocumentStore {
        val docs = SharedMap<String, JsonObject>()
        var refuseCoordinators = false

        override suspend fun getDocument(path: String) = docs[path]?.let { FirestoreDocument(path, it) }

        override suspend fun patchDocument(path: String, fields: JsonObject, updateMask: List<String>?, timestampFields: Set<String>): FirestoreDocument {
            check(!refuseCoordinators || !path.startsWith("coordinators/")) { "HTTP 503" }
            docs[path] = fields
            return FirestoreDocument(path, fields)
        }

        override suspend fun deleteDocument(path: String) = docs.remove(path) != null

        override suspend fun listDocuments(collectionPath: String, pageSize: Int) =
            docs.keys.filter { it.substringBeforeLast('/') == collectionPath }.mapNotNull { getDocument(it) }
    }

    private val saved = Docs()

    /** The robot of each wake that went out, with its text. */
    private val fired = SharedList<Pair<String, String>>()
    private val tasks = ClaudeWakeStore(fireOverride = { url, _, text -> fired += url.substringAfter("trig_").substringBefore('/') to text; Result.success("session_1") })

    private fun server() = CoordinatorRegistry(firestore = saved, claudeWakeStore = tasks, quietMs = 0, joinMs = 0)

    private suspend fun CoordinatorRegistry.add(name: String, prompt: String = "", paused: Boolean = false) {
        register(CoordinatorRecord(id = "$name-claude-2", project = name, runtime = "claude-2", paused = paused, wakePrompt = prompt, wakeTarget = ClaudeWakeSetup.MAIN_CHAT))
        tasks.saveCoordinatorWakeTask("$name-claude-2", "https://api.anthropic.com/v1/claude_code/routines/trig_$name/fire", "test-token")
    }

    private suspend fun CoordinatorRegistry.report(name: String) {
        register(get("$name-claude-2")!!.copy(wakePrompt = ClaudeWakeSetup.VERSION, wakeTarget = ClaudeWakeSetup.MAIN_CHAT))
    }

    private fun woken() = fired.toList().map { it.first }

    @Test
    fun theOthersWaitForTheFirstReportAlsoAfterRestarts() = runBlocking {
        server().run { for (name in listOf("alpha", "beta", "gamma")) add(name, prompt = "older") }
        repeat(3) { server().run { repeat(2) { askForCurrentPrompts() } } }
        assertEquals(1, fired.size, "only one robot before a report: ${woken()}")
        assertTrue("prompt for wake tasks has changed" in fired.toList().single().second)

        val first = woken().single()
        server().run { report(first); repeat(2) { askForCurrentPrompts() } }
        repeat(2) { server().askForCurrentPrompts() }
        assertEquals(listOf("alpha", "beta", "gamma"), woken().sorted(), "one wake each, also after restarts")
    }

    @Test
    fun aRobotOfAnotherVersionIsAskedAgainOnlyForTheNewOne() = runBlocking {
        val robots = server()
        robots.add("alpha", prompt = "older")
        robots.register(robots.get("alpha-claude-2")!!.copy(wakePromptAsked = "older"))
        repeat(2) { robots.askForCurrentPrompts() }
        assertEquals(listOf("alpha"), woken())
    }

    @Test
    fun aPausedRobotIsAskedOnlyAfterItIsResumed() = runBlocking {
        val robots = server()
        robots.add("alpha", prompt = ClaudeWakeSetup.VERSION)
        robots.add("beta", prompt = "older", paused = true)
        robots.askForCurrentPrompts()
        assertTrue(fired.toList().isEmpty(), woken().toString())
        robots.resume("beta-claude-2")
        withTimeout(20.seconds) { while (fired.size < 2) delay(10.milliseconds) }
        robots.askForCurrentPrompts()
        assertEquals(listOf("beta", "beta"), woken())
        assertEquals(1, fired.toList().count { "prompt for wake tasks has changed" in it.second }, "the other says that it was resumed")
    }

    @Test
    fun aRobotThatNeverSentItsPromptIsAskedOnlyToReportIt() = runBlocking {
        val robots = server()
        robots.add("alpha")
        robots.askForCurrentPrompts()
        val text = fired.toList().single().second
        assertTrue("Report it now" in text && "changed" !in text && "Update" !in text, text)

        val current = robots.get("alpha-claude-2")!!.copy(wakePrompt = ClaudeWakeSetup.VERSION, wakeTarget = ClaudeWakeSetup.MAIN_CHAT)
        val next = ClaudeWakeSetup.next(current, robots.wakeTaskOf(current), "https://hub.test", sent = true)
        assertTrue(next.startsWith("Ready") && "update_trigger" !in next, next)
    }

    @Test
    fun noWakeGoesOutWhenItCannotBeSavedThatTheRobotWasAsked() = runBlocking {
        val robots = server()
        robots.add("alpha", prompt = "older")
        saved.refuseCoordinators = true
        robots.askForCurrentPrompts()
        assertTrue(fired.toList().isEmpty(), woken().toString())
        saved.refuseCoordinators = false
        robots.askForCurrentPrompts()
        server().askForCurrentPrompts()
        assertEquals(listOf("alpha"), woken())
    }

    @Test
    fun aRegisterThatReadTheRobotBeforeItWasAskedKeepsTheMark() = runBlocking {
        val robots = server()
        robots.add("alpha", prompt = "older")
        val read = robots.get("alpha-claude-2")!!
        robots.askForCurrentPrompts()
        robots.register(read.copy(where = "elsewhere"))
        robots.askForCurrentPrompts()
        server().askForCurrentPrompts()
        assertEquals(listOf("alpha"), woken())
    }

    @Test
    fun parallelRollOutsSendOneWake() = runBlocking {
        val robots = server()
        robots.add("alpha", prompt = "older")
        val go = CompletableDeferred<Unit>()
        val calls = (1..8).map { async(Dispatchers.Default) { go.await(); robots.askForCurrentPrompts() } }
        go.complete(Unit)
        calls.awaitAll()
        assertEquals(listOf("alpha"), woken())
    }

    @Test
    fun aServerAsksWhenTheFirstRobotCallsAndNotWhenItStarts() = runBlocking {
        server().add("alpha", prompt = "older")
        val robots = server()
        robots.list()
        delay(200.milliseconds)
        assertTrue(fired.toList().isEmpty(), woken().toString())
        repeat(3) { robots.onRobotCall() }
        withTimeout(20.seconds) { while (fired.size == 0) delay(10.milliseconds) }
        robots.askForCurrentPrompts()
        assertEquals(listOf("alpha"), woken())
    }

    @Test
    fun aRobotWhoseWakeIsRefusedDoesNotHoldUpTheOthers() = runBlocking {
        val refusing = ClaudeWakeStore(fireOverride = { url, _, text ->
            fired += url.substringAfter("trig_").substringBefore('/') to text
            if (fired.size == 1) Result.failure(IllegalStateException("Anthropic routine fire failed: HTTP 403: closed")) else Result.success("session_1")
        })
        val robots = CoordinatorRegistry(firestore = saved, claudeWakeStore = refusing, quietMs = 0, joinMs = 0)
        for (name in listOf("alpha", "beta", "gamma")) {
            robots.register(CoordinatorRecord(id = "$name-claude-2", project = name, runtime = "claude-2", wakePrompt = "older"))
            refusing.saveCoordinatorWakeTask("$name-claude-2", "https://api.anthropic.com/v1/claude_code/routines/trig_$name/fire", "test-token")
        }
        robots.askForCurrentPrompts()
        withTimeout(20.seconds) { while (fired.size < 2) delay(10.milliseconds) }
        robots.askForCurrentPrompts()
        assertEquals(2, woken().distinct().size, "the next robot takes over, and only that one: ${woken()}")
        assertEquals(2, fired.size)
    }

    @Test
    fun aRobotWithTheRightPromptIsAskedOnceWhereItsTaskGoes() = runBlocking {
        val robots = server()
        robots.add("alpha", prompt = ClaudeWakeSetup.VERSION)
        robots.register(robots.get("alpha-claude-2")!!.copy(wakeTarget = "", wakePromptAsked = ClaudeWakeSetup.VERSION))
        repeat(2) { robots.askForCurrentPrompts() }
        assertTrue("goes to the project's main chat" in fired.toList().single().second, fired.toList().toString())
    }
}
