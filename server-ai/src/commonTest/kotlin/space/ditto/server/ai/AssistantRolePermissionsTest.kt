package space.ditto.server.ai

import io.ktor.client.request.cookie
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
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

class AssistantRolePermissionsTest {
    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.mcpCall(
        token: String,
        tool: String,
        args: JsonObject = JsonObject(emptyMap()),
    ): String {
        val reqBody = CoreJson.encodeToString(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "tools/call")
                put("params", buildJsonObject {
                    put("name", tool)
                    put("arguments", args)
                })
            },
        )
        val resp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(reqBody)
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        return CoreJson.parseToJsonElement(resp.bodyAsText())
            .jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
    }

    @Test
    fun dittospaceAssistantCanPauseOtherRobotsAndUpdateLawbookWhileNormalRobotCannot() = testApplication {
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                actors = mapOf("ds-helper" to listOf("dittospace assistant")),
            ),
        )
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject(name = "dittoSPACE", key = "DS")

        val plainMember = Member(id = "plain-bot", name = "Plain Bot", role = "robot")
        val helperMember = Member(id = "ds-helper", name = "Helper Bot", role = "robot")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "plain" -> MemberPrincipal(plainMember)
                "helper" -> MemberPrincipal(helperMember)
                else -> null
            }
        }
        val plugin = AiServerPlugin(
            verifier = verifier,
            mcpAuth = McpAuthenticator { tok ->
                when (tok) {
                    "plain-tok" -> "plain-bot"
                    "helper-tok" -> "ds-helper"
                    else -> null
                }
            },
            backlog = backlog,
            accessControl = ac,
            publicOrigin = "https://dittospace.example.com",
        )
        plugin.coordinators.register(CoordinatorRecord(id = "plain-bot", project = "dittospace", runtime = "claude"))
        plugin.coordinators.register(CoordinatorRecord(id = "ds-helper", project = "dittospace", runtime = "antigravity"))
        plugin.coordinators.register(CoordinatorRecord(id = "other-bot", project = "dittospace", runtime = "codex"))
        application {
            configureCoreServer(
                CoreServerConfig(version = "assistant-role-test"),
                listOf(plugin),
            )
        }

        // 1. Normal robot CANNOT pause another robot via MCP
        val denyPause = mcpCall("plain-tok", "pause", buildJsonObject {
            put("target", "other-bot")
            put("reason", "nope")
        })
        assertTrue(denyPause.startsWith("error:") && "ROBOTS_MANAGE" in denyPause, denyPause)
        assertFalse(plugin.coordinators.get("other-bot")!!.paused)

        // 2. Normal robot CANNOT update lawbook via MCP
        val denyLaw = mcpCall("plain-tok", "lawbook_set", buildJsonObject {
            put("body_md", "# Unauthorized")
        })
        assertTrue(denyLaw.startsWith("error:") && "LAWBOOK_WRITE" in denyLaw, denyLaw)

        // 3. dittospace assistant CAN pause & unpause another robot via MCP
        val okPause = mcpCall("helper-tok", "pause", buildJsonObject {
            put("target", "other-bot")
            put("reason", "maintenance")
        })
        assertFalse(okPause.startsWith("error:"), okPause)
        assertTrue(plugin.coordinators.get("other-bot")!!.paused)
        assertEquals("maintenance", plugin.coordinators.get("other-bot")!!.pauseReason)

        // Normal robot CANNOT unpause another robot
        val denyUnpause = mcpCall("plain-tok", "unpause", buildJsonObject {
            put("target", "other-bot")
            put("owner_asked", true)
        })
        assertTrue(denyUnpause.startsWith("error:") && "ROBOTS_MANAGE" in denyUnpause, denyUnpause)
        assertTrue(plugin.coordinators.get("other-bot")!!.paused)

        // dittospace assistant CAN unpause another robot
        val okUnpause = mcpCall("helper-tok", "unpause", buildJsonObject {
            put("target", "other-bot")
        })
        assertFalse(okUnpause.startsWith("error:"), okUnpause)
        assertFalse(plugin.coordinators.get("other-bot")!!.paused)

        // 4. dittospace assistant CAN update lawbook via MCP
        val okLaw = mcpCall("helper-tok", "lawbook_set", buildJsonObject {
            put("body_md", "# New Lawbook\nHumans first.")
        })
        assertFalse(okLaw.startsWith("error:"), okLaw)
        val readLaw = mcpCall("plain-tok", "lawbook_read")
        assertEquals("# New Lawbook\nHumans first.", readLaw)

        // 5. HTTP endpoints also enforce ROBOTS_MANAGE and LAWBOOK_WRITE
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/coordinators/other-bot/pause") {
                cookie("__session", "plain")
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"nope"}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.OK,
            client.post("/api/coordinators/other-bot/pause") {
                cookie("__session", "helper")
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"via http"}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.OK,
            client.post("/api/coordinators/other-bot/resume") {
                cookie("__session", "helper")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            client.put("/api/lawbook") {
                cookie("__session", "plain")
                contentType(ContentType.Application.Json)
                setBody("""{"text":"blocked"}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.OK,
            client.put("/api/lawbook") {
                cookie("__session", "helper")
                contentType(ContentType.Application.Json)
                setBody("""{"text":"updated via http"}""")
            }.status,
        )
    }

    @Test
    fun onlyARobotWithThePermissionTakesRobotsOffAProjectAndChoosesItsOwners() = testApplication {
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(actors = mapOf("ds-helper" to listOf("dittospace assistant"))),
        )
        val store = InMemoryChatStore()
        val chat = ChatService(store, accessControl = ac)
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        val plugin = AiServerPlugin(
            verifier = SessionVerifier { null },
            mcpAuth = McpAuthenticator { it.removePrefix("tok:").takeIf { id -> id != it } },
            backlog = backlog,
            chat = chat,
            chatExtensions = ChatExtensions(chat, store, accessControl = ac),
            accessControl = ac,
        )
        val robots = plugin.coordinators
        application { configureCoreServer(CoreServerConfig(version = "robot-owners-test"), listOf(plugin)) }
        startApplication()
        backlog.createProject("shop", "SH")
        chat.patchChannel("shop", "erin", owners = listOf("erin", "guest-codex"), actorRole = "owner")
        for ((id, project) in listOf("ds-helper" to "tools", "shop-codex" to "shop", "shop-claude" to "shop", "design-claude" to "design")) {
            robots.register(CoordinatorRecord(id = id, project = project, runtime = id.substringAfter('-')))
        }
        robots.register(CoordinatorRecord(id = "guest-codex", project = "guest", runtime = "codex", subscriptions = listOf("shop")))

        fun remove(robot: String, deregister: Boolean = false) = buildJsonObject {
            put("robot", robot)
            put("channel", "shop")
            if (deregister) put("deregister", true)
        }
        fun owners(vararg ids: String) = buildJsonObject {
            put("channel", "shop")
            put("robots", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
        }
        suspend fun ownersNow() = chat.getChannel("shop")!!.owners

        // A robot without the permission changes nothing, not even for its own project.
        for ((tool, args) in listOf("robot_remove" to remove("guest-codex"), "robot_remove" to remove("shop-claude", true), "channel_set_robots" to owners("shop-codex"))) {
            val denied = mcpCall("tok:shop-codex", tool, args)
            assertTrue(denied.startsWith("error:") && "ROBOTS_MANAGE" in denied, denied)
        }
        assertEquals(listOf("erin", "guest-codex"), ownersNow())
        assertEquals(listOf("shop"), robots.get("guest-codex")!!.subscriptions)

        // One that joined, and was an owner too, is neither any more. It stays registered for its own project.
        val removed = mcpCall("tok:ds-helper", "robot_remove", remove("Guest-Codex"))
        assertTrue("@owners in #shop is for shop-codex, shop-claude." in removed, removed)
        assertEquals(listOf("erin"), ownersNow())
        assertTrue(robots.get("guest-codex")!!.subscriptions.isEmpty())

        // The people who own the channel stay.
        val set = mcpCall("tok:ds-helper", "channel_set_robots", owners("design-claude", "shop-codex"))
        assertEquals("@owners in #shop is for design-claude, shop-codex.", set)
        assertEquals(listOf("erin", "design-claude", "shop-codex"), ownersNow())
        assertTrue(mcpCall("tok:ds-helper", "channel_set_robots", owners("nobody")).startsWith("error:"))
        assertTrue(mcpCall("tok:ds-helper", "channel_set_robots", owners("erin")).startsWith("error:"))
        assertEquals(listOf("erin", "design-claude", "shop-codex"), ownersNow())

        // The project's own robot goes only when deregistering it is what was asked for.
        val asked = mcpCall("tok:ds-helper", "robot_remove", remove("shop-codex"))
        assertTrue(asked.startsWith("error:") && "deregister" in asked, asked)
        assertTrue(robots.get("shop-codex") != null)
        mcpCall("tok:ds-helper", "robot_remove", remove("shop-codex", true))
        assertEquals(null, robots.get("shop-codex"))
        assertEquals(listOf("erin", "design-claude"), ownersNow())
        assertEquals("@owners in #shop is for shop-claude.", mcpCall("tok:ds-helper", "channel_set_robots", owners()))

        // A robot that is no longer registered can still be on the list. A person's name is not a robot's.
        store.saveChannel(chat.getChannel("shop")!!.copy(coordinators = listOf("gone-claude")))
        assertEquals("gone-claude is off #shop. @owners in #shop is for shop-claude.", mcpCall("tok:ds-helper", "robot_remove", remove("gone-claude")))
        assertTrue(chat.getChannel("shop")!!.coordinators.isEmpty())
        assertTrue(mcpCall("tok:ds-helper", "robot_remove", remove("erin")).startsWith("error:"))
        assertEquals(listOf("erin"), ownersNow())

        // Who owns a private channel decides who may read it, so it is out of reach.
        chat.createChannel("secret", owners = listOf("erin"), public = false, actorId = "erin", actorRole = "owner")
        val hidden = mcpCall("tok:ds-helper", "channel_set_robots", buildJsonObject {
            put("channel", "secret")
            put("robots", buildJsonArray { add(JsonPrimitive("ds-helper")) })
        })
        assertTrue(hidden.startsWith("error:"), hidden)
        assertEquals(listOf("erin"), chat.getChannel("secret")!!.owners)
    }
}
