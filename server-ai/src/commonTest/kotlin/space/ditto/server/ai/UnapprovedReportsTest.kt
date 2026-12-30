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
import kotlinx.serialization.json.JsonElement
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
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.images.InMemoryImageStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A robot without `ITEMS_READ_UNAPPROVED` cannot tell a waiting report from one that does not exist. */
class UnapprovedReportsTest {
    private val bot = "alpha-codex-1"
    private val store = InMemoryBacklogStore()
    private val images = InMemoryImageStore()
    private val picture = "2026-0123456789abcdef0123456789abcdef.png"
    private val fired = mutableListOf<String>()
    private lateinit var robots: CoordinatorRegistry
    private lateinit var backlog: BacklogService

    private fun reportTest(config: AccessConfig = AccessConfig.DEFAULT, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val access = AccessControl(initialConfig = config)
        val tasks = ClaudeWakeStore(fireOverride = { _, _, text -> fired += text; Result.success("s") })
        backlog = BacklogService(store, accessControl = access)
        val roadmap = RoadmapService()
        robots = CoordinatorRegistry(accessControl = access, claudeWakeStore = tasks, quietMs = 0, joinMs = 0)
        val plugin = AiServerPlugin(
            mcpAuth = McpAuthenticator { it.removePrefix("tok:") },
            backlog = backlog,
            roadmap = roadmap,
            imageStore = images,
            accessControl = access,
            claudeWakeStore = tasks,
            coordinators = robots,
        )
        application { configureCoreServer(CoreServerConfig(version = "unapproved-test"), listOf(plugin)) }
        startApplication()
        robots.register(CoordinatorRecord(id = bot, project = "alpha", runtime = "claude-2"))
        tasks.saveCoordinatorWakeTask(bot, "https://api.anthropic.com/v1/claude_code/routines/trig_test/fire", "test-token")
        backlog.createProject("alpha", "AL")
        roadmap.create(project = "alpha", slug = "epic", title = "Epic", section = "Planned", target = "", bodyMd = "", actorId = "erin", subPrefix = "")
        images.put("img/$picture", "image/png", byteArrayOf(1, 2, 3))
        store.saveItem(
            ItemRecord(
                id = "AL-1", project = "alpha", title = "SECRET title", kind = "bug", state = "inbox", tags = listOf("bug-report"),
                roadmap = "epic", bodyMd = "SECRET text ![shot](/img/$picture)", approved = false, createdBy = "anonymous",
            ),
        )
        block()
    }

    private suspend fun ApplicationTestBuilder.call(tool: String, vararg args: Pair<String, Any>): String {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            put("params", buildJsonObject {
                put("name", tool)
                put("arguments", JsonObject(args.associate { (k, v) -> k to (v as? JsonElement ?: JsonPrimitive(v.toString())) }))
            })
        }
        val resp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer tok:$bot")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        return CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject["result"]!!
            .jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
    }

    @Test
    fun noStateLetsARobotSeeIt() = reportTest {
        for (state in listOf("inbox", "backlog", "ready", "in_progress", "review", "blocked", "done", "dropped")) {
            store.saveItem(store.getItem("alpha", "AL-1")!!.copy(state = state))
            assertEquals("[]", call("task_list", "project" to "alpha"), state)
            assertEquals("[]", call("task_list", "state" to state), state)
            assertEquals(call("task_get", "id" to "AL-9").replace("AL-9", "AL-1"), call("task_get", "id" to "AL-1"), state)
            assertFalse("AL-1" in call("roadmap_list", "project" to "alpha", "items" to JsonPrimitive(true)), state)
        }
        val old = call("task_list", "state" to "triage")
        assertTrue("inbox" in old && "SECRET" !in old, old)
    }

    @Test
    fun noListOrCountShowsIt() = reportTest {
        for (filter in listOf(emptyArray(), arrayOf("state" to "inbox"), arrayOf("q" to "SECRET"), arrayOf("kind" to "bug"))) {
            assertEquals("[]", call("task_list", *filter))
            assertEquals("[]", call("task_list", "project" to "alpha", *filter))
        }
        val roadmap = call("roadmap_list", "project" to "alpha", "items" to JsonPrimitive(true))
        assertTrue("\"total\":0" in roadmap, roadmap)
        assertFalse("AL-1" in roadmap || "SECRET" in roadmap, roadmap)
    }

    @Test
    fun waitingReportsDoNotPushOrdinaryTasksOutOfAList() = reportTest {
        store.saveItem(ItemRecord(id = "AL-2", project = "alpha", title = "ordinary"))
        val list = call("task_list", "limit" to 1)
        assertTrue("AL-2" in list && "SECRET" !in list, list)
    }

    @Test
    fun everyToolAnswersAsForAnUnknownId() = reportTest {
        val before = store.getItem("alpha", "AL-1")
        val calls: List<Pair<String, List<Pair<String, Any>>>> = listOf(
            "task_get" to emptyList(),
            "task_set_state" to listOf("state" to "backlog"),
            "task_set_fields" to listOf("priority" to "p0"),
            "task_set_fields" to listOf("title" to "x", "approved" to "true"),
            "task_set_body" to listOf("body_md" to "x"),
            "task_assign" to listOf("assignee" to bot),
            "task_comment" to listOf("text_md" to "x"),
            "link_add" to listOf("url" to "https://example.com"),
            "link_remove" to listOf("url" to "https://example.com"),
            "link_remove" to listOf("index" to 0),
            "claim_acquire" to emptyList(),
            "claim_renew" to emptyList(),
        )
        for ((tool, args) in calls) {
            for (place in listOf(arrayOf("project" to "alpha"), emptyArray())) {
                val waiting = call(tool, "id" to "AL-1", *place, *args.toTypedArray())
                val unknown = call(tool, "id" to "AL-9", *place, *args.toTypedArray())
                assertEquals(unknown.replace("AL-9", "AL-1").replace(Regex("\"until\":\\d+"), ""), waiting.replace(Regex("\"until\":\\d+"), ""), tool)
                assertFalse("SECRET" in waiting, tool)
            }
        }
        assertEquals(before, store.getItem("alpha", "AL-1"))
    }

    @Test
    fun itsPictureIsNotFoundUntilItIsApproved() = reportTest {
        for (id in listOf(picture, "/img/$picture", "/img/${picture.replaceFirst('-', '/')}")) {
            assertTrue("not found" in call("image_get", "id" to id), id)
        }
        backlog.approveItem("alpha", "AL-1", "erin", actorRole = "owner")
        assertTrue("data_base64" in call("image_get", "id" to picture))
    }

    @Test
    fun aRobotIsNotWokenWithIt() = reportTest {
        backlog.updateItem("alpha", "AL-1", "erin", assignAdd = listOf(bot), actorRole = "owner")
        backlog.addComment("alpha", "AL-1", "erin", "@$bot see the SECRET", actorRole = "owner")
        assertTrue(fired.isEmpty(), "$fired")
        val held = robots.pendingFor(bot)
        assertEquals(listOf("failed", "failed"), held.map { it.state })
        assertFalse(held.any { "SECRET" in it.text || "SECRET" in it.preview })
        assertFalse("AL-1" in call("inbox_read"))
        assertFalse("AL-1" in call("inbox_read", "wake_id" to held.first().id).substringBefore("LAWBOOK"))
        assertEquals("failed", robots.findDelivery(held.first().id)!!.state)
    }

    @Test
    fun robotsGetOnlyTheNumberAndHaveNoToolToApprove() = reportTest {
        assertEquals("""{"alpha":1}""", call("task_count_unapproved"))
        assertEquals("""{"alpha":1}""", call("task_count_unapproved", "project" to "alpha"))
        for (tool in listOf("task_approve", "approve", "item_approve", "task_dismiss")) assertTrue("unknown tool" in call(tool, "id" to "AL-1"))
        assertFalse(McpHandler.ALL_TOOL_NAMES.any { "approve" in it.replace("unapproved", "") || "access" in it || "permission" in it })
    }

    @Test
    fun withoutTheCountPermissionThereIsNoNumber() = reportTest(
        AccessConfig(AccessConfig.DEFAULT.roles.mapValues { it.value - Permission.ITEMS_COUNT_UNAPPROVED }),
    ) {
        assertEquals("{}", call("task_count_unapproved"))
        assertTrue("ITEMS_COUNT_UNAPPROVED" in call("task_count_unapproved", "project" to "alpha"))
    }

    @Test
    fun aRobotGivenTheReadPermissionReadsIt() = reportTest(
        AccessConfig(AccessConfig.DEFAULT.roles + ("robot" to AccessConfig.DEFAULT.roles["robot"]!! + Permission.ITEMS_READ_UNAPPROVED)),
    ) {
        assertTrue("SECRET text" in call("task_get", "id" to "AL-1"))
        assertTrue("SECRET title" in call("task_list"))
    }

    @Test
    fun approvedItIsAnOrdinaryTaskAndRobotTasksNeedNoApproval() = reportTest {
        backlog.approveItem("alpha", "AL-1", "erin", actorRole = "owner")
        assertEquals(CoreJson.encodeToString(ItemRecord.serializer(), backlog.getItem("alpha", "AL-1")), call("task_get", "id" to "AL-1"))
        assertTrue("AL-1" in call("task_list", "state" to "inbox"))

        call("task_create", "project" to "alpha", "title" to "mine")
        val mine = CoreJson.parseToJsonElement(call("task_get", "id" to "AL-2")).jsonObject
        assertEquals("backlog", mine["state"]!!.jsonPrimitive.content)
        assertEquals("true", mine["approved"]!!.jsonPrimitive.content)
    }
}
