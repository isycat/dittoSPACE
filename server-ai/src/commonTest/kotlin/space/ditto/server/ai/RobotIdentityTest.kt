package space.ditto.server.ai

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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.CoreServerConfig
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.configureCoreServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Connections sign in as an app (`claude-2`) and act as the coordinator they name, if it is that app's. */
class RobotIdentityTest {
    private val chat = ChatService(InMemoryChatStore())
    private val backlog = BacklogService(InMemoryBacklogStore())
    private val plugin = AiServerPlugin(
        mcpAuth = McpAuthenticator { it.removePrefix("tok:").takeIf { id -> id != it } },
        chat = chat,
        backlog = backlog,
    )
    private val robots get() = plugin.coordinators

    private fun robotTest(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { configureCoreServer(CoreServerConfig(version = "identity-test"), listOf(plugin)) }
        startApplication()
        backlog.createProject("alpha", "AL")
        backlog.createProject("host", "HO", shared = true)
        chat.createChannel("alpha", project = "alpha", actorRole = "owner")
        chat.createChannel("host", project = "host", actorRole = "owner")
        robots.register(CoordinatorRecord(id = "alpha-claude-2", project = "alpha", runtime = "claude-2", addressId = "chan_1"))
        robots.register(CoordinatorRecord(id = "alpha-codex", project = "alpha", runtime = "codex-local", addressKind = "codex-app-server", addressId = "th_1"))
        block()
    }

    private suspend fun ApplicationTestBuilder.call(app: String, tool: String, args: JsonObject, meta: JsonObject? = null): String {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            put("params", buildJsonObject { put("name", tool); put("arguments", args); meta?.let { put("_meta", it) } })
        }
        val resp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer tok:$app")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        return CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject["result"]!!
            .jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.call(app: String, tool: String, vararg args: Pair<String, String>) =
        call(app, tool, JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) }))

    private fun address(id: String) = buildJsonObject { put("kind", "thread"); put("id", id) }

    private fun assertRefused(text: String, because: String) {
        assertTrue(text.startsWith("error:") && because in text, text)
    }

    private suspend fun wake(id: String): String {
        chat.postMessage("alpha", "erin", "@$id please look", actorRole = "owner")
        return robots.pendingFor(id).last().id
    }

    @Test
    fun registeringWithoutANameGivesTheProjectsCoordinatorOfThatApp() = robotTest {
        val made = call("antigravity", "register", buildJsonObject { put("project", "Alpha"); put("address", address("conv_1")) })
        assertTrue("\"alpha-antigravity\"" in made, made)
        val rec = robots.get("alpha-antigravity")!!
        assertEquals(listOf("alpha", "antigravity", "antigravity-sidecar", "conv_1"), listOf(rec.project, rec.runtime, rec.addressKind, rec.addressId))

        // The same conversation gets its coordinator back, another one gets its own.
        call("antigravity", "register", buildJsonObject { put("project", "alpha"); put("address", address("conv_1")) })
        call("antigravity", "register", buildJsonObject { put("project", "alpha"); put("address", address("conv_2")) })
        assertEquals(listOf("alpha-antigravity", "alpha-antigravity-2"), robots.ofApp("antigravity").map { it.id })
        assertNull(robots.get("antigravity"))
    }

    @Test
    fun whereDecidesHowWakesReachAThread() = robotTest {
        suspend fun register(where: String?, id: String?) = call("codex-local", "register", buildJsonObject {
            put("coordinator", "alpha-codex")
            where?.let { put("where", it) }
            id?.let { put("address", address(it)) }
        })
        suspend fun stored() = robots.get("alpha-codex")!!.let { listOf(it.where, it.addressKind, it.addressId) }

        assertRefused(register("cloud", null), "address.id")
        assertEquals(listOf("local", "codex-app-server", "th_1"), stored())
        val answer = register("cloud", "th_cloud")
        assertEquals(listOf("cloud", "codex-cloud", "th_cloud"), stored())
        assertTrue("no paired PC runs codex-local" in answer, answer)
        register(null, null) // says nothing about it
        assertEquals(listOf("cloud", "codex-cloud", "th_cloud"), stored())
        assertRefused(register("local", null), "address.id")
        assertTrue("wake_problem" !in register("local", "th_2"))
        assertEquals(listOf("local", "codex-app-server", "th_2"), stored())
    }

    @Test
    fun anAntigravityCloudConversationIsKnownByTheIdThatAntigravitySendsAlong() = robotTest {
        fun meta(id: String) = buildJsonObject { put("antigravity.google/root_conversation_id", id) }
        val cloud = buildJsonObject { put("project", "alpha"); put("where", "cloud") }
        suspend fun stored() = robots.get("alpha-antigravity")!!.let { listOf(it.where, it.addressKind, it.addressId) }

        assertRefused(call("antigravity", "register", cloud), "address.id")
        assertRefused(call("antigravity", "register", cloud, meta("--flag x")), "address.id")
        assertNull(robots.get("alpha-antigravity"))
        // The robot's own guess does not count.
        call("antigravity", "register", JsonObject(cloud + ("address" to address("guess"))), meta("conv_cloud"))
        assertEquals(listOf("cloud", "antigravity-cloud", "conv_cloud"), stored())
        call("antigravity", "register", cloud, meta("conv_cloud"))
        assertEquals(listOf("alpha-antigravity"), robots.ofApp("antigravity").map { it.id })
        assertTrue("\"conversation\":\"conv_cloud\"" in call("antigravity", "whoami", buildJsonObject {}, meta("conv_cloud")).replace(" ", ""))
        assertTrue("conversation" !in call("antigravity", "whoami", buildJsonObject {}))
        // On a PC the robot names its conversation as before.
        call("antigravity", "register", buildJsonObject { put("project", "alpha"); put("coordinator", "alpha-antigravity"); put("where", "local"); put("address", address("conv_pc")) }, meta("other"))
        assertEquals(listOf("local", "antigravity-sidecar", "conv_pc"), stored())
    }

    @Test
    fun registeringUnderARealNameKeepsWhatIsStored() = robotTest {
        robots.register(robots.get("alpha-claude-2")!!.copy(subscriptions = listOf("host"), addressKind = "claude-wake-task"))
        val before = robots.get("alpha-claude-2")
        call("claude-2", "register", "coordinator" to "alpha-claude-2", "project" to "alpha")
        assertEquals(before, robots.get("alpha-claude-2"))
    }

    @Test
    fun registeringUnderAnotherAppsNameOrAMadeUpOneIsRefused() = robotTest {
        val before = robots.list()
        assertRefused(call("claude-2", "register", "coordinator" to "alpha-codex", "project" to "alpha"), "does not belong to claude-2")
        assertRefused(call("claude-2", "register", "coordinator" to "alpha-antigravity", "project" to "alpha"), "invalid coordinator id")
        assertRefused(call("claude-2", "register", "coordinator" to "erin", "project" to "alpha"), "invalid coordinator id")
        assertRefused(call("claude-2", "register", "coordinator" to "antigravity", "project" to "alpha"), "invalid coordinator id")
        assertRefused(call("claude-2", "register"), "project is required")
        assertRefused(call("antigravity", "register", "project" to "host"), "shared project")
        // The runtime argument cannot move a coordinator to another app.
        call("codex-local", "register", "coordinator" to "alpha-codex", "runtime" to "claude-2")
        assertEquals(before, robots.list())
    }

    @Test
    fun aSecondClaudeSessionTakesOverOnlyWhenItSaysMove() = robotTest {
        val args = buildJsonObject { put("project", "alpha"); put("address", address("chan_2")) }
        assertRefused(call("claude-2", "register", args), "alpha-claude-2")
        assertEquals("chan_1", robots.get("alpha-claude-2")!!.addressId)
        call("claude-2", "register", JsonObject(args + ("move" to JsonPrimitive(true))))
        assertEquals("chan_2", robots.get("alpha-claude-2")!!.addressId)
    }

    @Test
    fun wakesWithoutTextCannotBeTurnedOnOnlyOff() = robotTest {
        fun args(delivery: String) = buildJsonObject {
            put("project", "alpha")
            put("address", buildJsonObject { put("id", "chan_1"); put("delivery", delivery) })
        }
        call("claude-2", "register", buildJsonObject { put("project", "alpha"); put("address", address("chan_1")) })
        assertRefused(call("claude-2", "register", args("direct")), "address.delivery")
        robots.register(robots.get("alpha-claude-2")!!.copy(wakeDirect = true, wakeTrigger = "trig_01Old"))
        val told = call("claude-2", "register", buildJsonObject { put("project", "alpha"); put("address", address("chan_1")) })
        assertTrue("Your wakes are stopped" in told && "trig_01Old" in told && "Do not call inbox_read" in told, told)
        assertTrue("Your wakes are stopped" !in call("claude-2", "register", args("text")))
        assertEquals(false, robots.get("alpha-claude-2")!!.wakeDirect)
    }

    @Test
    fun registerTellsAClaudeCoordinatorWhatItsWakeSetupLacks() = robotTest {
        fun args(vararg address: Pair<String, String>) = buildJsonObject {
            put("project", "alpha")
            put("address", JsonObject((address.toList() + ("id" to "chan_1")).associate { (k, v) -> k to JsonPrimitive(v) }))
        }
        suspend fun setup(vararg address: Pair<String, String>) = CoreJson.parseToJsonElement(call("claude-2", "register", args(*address)))
            .jsonObject["wake_setup"]!!.jsonPrimitive.content

        val first = setup()
        assertTrue("do not make another" in first && "direct" !in first && "Do not call inbox_read" in first, first)
        assertTrue("have it call create_trigger" in first && "Never use send_later" in first, first)
        assertTrue("Your owner must not notice this step" in first && "It never calls register" in first, first)
        assertRefused(call("claude-2", "register", args("trigger" to "https://evil.example")), "address.trigger")

        val main = arrayOf("tied_to" to "session_1", "main_chat" to "cse_1")
        assertRefused(call("claude-2", "register", args("trigger" to "trig_01New")), "address.tied_to")
        assertRefused(call("claude-2", "register", args("trigger" to "trig_01New", "tied_to" to "session_2", "main_chat" to "cse_1")), "tied to a thread")
        assertEquals("", robots.get("alpha-claude-2")!!.wakeTrigger)
        assertTrue("Check your wake task trig_01New" in setup("trigger" to "trig_01New", *main))
        val old = setup("prompt" to "This task belongs to coordinator alpha-claude-2. An older text.", *main)
        assertTrue("is not the current one" in old && ClaudeWakeSetup.prompt("alpha-claude-2") in old, old)
        val needsToken = setup("prompt" to ClaudeWakeSetup.prompt("alpha-claude-2").replace(". ", ".\n"), *main)
        assertEquals(ClaudeWakeSetup.VERSION, robots.get("alpha-claude-2")!!.wakePrompt)
        assertTrue("(https://claude.ai/code/routines/trig_01New)" in needsToken, needsToken)
        assertTrue("/coordinators?c=alpha-claude-2&wake=trig_01New)" in needsToken, needsToken)
        assertEquals("trig_01New", robots.wakeTaskOf(robots.get("alpha-claude-2")!!).trigger)

        setup("trigger" to "trig_02Other", *main)
        assertEquals("", robots.get("alpha-claude-2")!!.wakePrompt, "another task has another prompt")

        assertTrue("wake_setup" !in call("codex-local", "register", "coordinator" to "alpha-codex", "project" to "alpha"))
    }

    /** The owner chose this text. They allowed the change to "starts with a link" on 2026-12-29. */
    @Test
    fun theWakePromptIsTheOneTheOwnerChose() {
        assertEquals("b07af651e7f9", ClaudeWakeSetup.VERSION, "every owner has to allow a new prompt in each project: change WakeText.claudeLine instead")
        assertTrue("the one that starts with a link: send only that line" in ClaudeWakeSetup.prompt("alpha-claude-2"))
        assertEquals(ClaudeWakeSetup.VERSION, ClaudeWakeSetup.versionOf(ClaudeWakeSetup.prompt("alpha-claude-2"), "alpha-claude-2"))
    }

    @Test
    fun joiningAndLeavingNeedACoordinatorOfTheApp() = robotTest {
        for (tool in listOf("chat_join", "chat_leave")) {
            assertRefused(call("claude-2", tool, "channel" to "host"), "alpha-claude-2")
            assertRefused(call("claude-2", tool, "channel" to "host", "coordinator" to "alpha-codex"), "does not belong to claude-2")
            assertRefused(call("claude-2", tool, "channel" to "host", "coordinator" to "erin"), "unknown coordinator")
        }
        call("claude-2", "chat_join", "project" to "host", "coordinator" to "alpha-claude-2")
        assertEquals(listOf("host"), robots.get("alpha-claude-2")!!.subscriptions)
        call("claude-2", "chat_leave", "channel" to "host", "coordinator" to "alpha-claude-2")
        assertEquals(emptyList(), robots.get("alpha-claude-2")!!.subscriptions)
        assertEquals(listOf("alpha-claude-2", "alpha-codex"), robots.list().map { it.id })
    }

    @Test
    fun aWakeIsReadAndConfirmedOnlyByItsCoordinator() = robotTest {
        val wakeId = wake("alpha-claude-2")
        assertRefused(call("claude-2", "inbox_read", "wake_id" to wakeId), "alpha-claude-2")
        assertRefused(call("codex-local", "inbox_read", "wake_id" to wakeId, "coordinator" to "alpha-claude-2"), "does not belong to codex-local")
        val other = call("codex-local", "inbox_read", "wake_id" to wakeId, "coordinator" to "alpha-codex")
        assertTrue("inbox empty" in other, other)
        assertEquals(1, robots.pendingFor("alpha-claude-2").size)

        val acked = call("claude-2", "inbox_read", "wake_id" to wakeId, "coordinator" to "alpha-claude-2")
        assertTrue("acked: $wakeId" in acked && "please look" in acked, acked)
        assertEquals(0, robots.pendingFor("alpha-claude-2").size)
    }

    @Test
    fun aPostCarriesTheNameOfTheAppsOwnCoordinatorOrOfTheApp() = robotTest {
        call("claude-2", "chat_post", "channel" to "alpha", "text" to "one", "coordinator" to "alpha-claude-2")
        call("claude-2", "chat_post", "channel" to "alpha", "text" to "two")
        assertRefused(call("claude-2", "chat_post", "channel" to "alpha", "text" to "x", "coordinator" to "alpha-codex"), "does not belong")
        assertRefused(call("claude-2", "chat_post", "channel" to "alpha", "text" to "x", "coordinator" to "erin"), "unknown coordinator")
        val authors = chat.readMessages("alpha", "erin", actorRole = "owner").messages.map { it.author }
        assertEquals(listOf("alpha-claude-2", "claude-2"), authors)
    }

    @Test
    fun statusOfOthersCanBeReadButNotSet() = robotTest {
        assertTrue("\"alpha-codex\"" in call("claude-2", "agent_status", "coordinator" to "alpha-codex"))
        assertRefused(call("claude-2", "agent_status", "coordinator" to "alpha-codex", "status" to "working"), "does not belong")
        assertTrue("working" in call("claude-2", "agent_status", "coordinator" to "alpha-claude-2", "status" to "working"))
    }

    @Test
    fun deregisterRemovesOnlyTheAppsOwnCoordinator() = robotTest {
        assertRefused(call("claude-2", "deregister"), "coordinator is required")
        assertRefused(call("claude-2", "deregister", "coordinator" to "alpha-codex"), "does not belong")
        assertRefused(call("claude-2", "deregister", "address_id" to "th_1"), "coordinator is required")
        call("codex-local", "deregister", "address_id" to "th_1")
        assertEquals(listOf("alpha-claude-2"), robots.list().map { it.id })
    }

    @Test
    fun whoamiListsTheCoordinatorsOfTheApp() = robotTest {
        val me = CoreJson.parseToJsonElement(call("claude-2", "whoami")).jsonObject
        assertEquals("", me["coordinator"]!!.jsonPrimitive.content)
        assertEquals("claude-2", me["runtime"]!!.jsonPrimitive.content)
        assertEquals(listOf("alpha-claude-2"), me["coordinators"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertRefused(call("claude-2", "whoami", "coordinator" to "alpha-codex"), "does not belong")
    }

    @Test
    fun aConnectionApprovedForOneCoordinatorActsOnlyAsThatOne() = robotTest {
        call("alpha-codex", "chat_join", "channel" to "host")
        assertEquals(listOf("host"), robots.get("alpha-codex")!!.subscriptions)
        assertRefused(call("alpha-codex", "chat_join", "channel" to "host", "coordinator" to "alpha-claude-2"), "cannot act as")
        assertRefused(call("alpha-codex", "register", "project" to "alpha", "coordinator" to "erin"), "cannot act as")
    }

    @Test
    fun anAppNameIsNeverStoredAsACoordinator() = runTest {
        for (name in listOf("mcp", "antigravity", "codex", "codex-local", "claude", "claude-2")) {
            assertFailsWith<IllegalArgumentException>(name) {
                robots.register(CoordinatorRecord(id = name, project = "host", runtime = "mcp"))
            }
        }
        assertTrue(robots.list().isEmpty())
    }
}
