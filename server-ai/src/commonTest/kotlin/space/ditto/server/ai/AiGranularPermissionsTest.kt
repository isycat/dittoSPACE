package space.ditto.server.ai

import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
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
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.gcp.DocumentStore
import space.ditto.server.core.gcp.FirestoreDocument
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AiGranularPermissionsTest {
    private class InMemoryDocumentStore : DocumentStore {
        val docs = linkedMapOf<String, JsonObject>()

        override suspend fun getDocument(path: String): FirestoreDocument? =
            docs[path]?.let { FirestoreDocument(name = path, fields = it) }

        override suspend fun patchDocument(
            path: String,
            fields: JsonObject,
            updateMask: List<String>?,
            timestampFields: Set<String>,
        ): FirestoreDocument {
            val next = if (updateMask != null && path in docs) {
                val merged = docs[path]!!.toMutableMap()
                for ((k, v) in fields) merged[k] = v
                JsonObject(merged)
            } else {
                fields
            }
            docs[path] = next
            return FirestoreDocument(name = path, fields = next)
        }

        override suspend fun deleteDocument(path: String): Boolean = docs.remove(path) != null

        override suspend fun listDocuments(collectionPath: String, pageSize: Int): List<FirestoreDocument> {
            val prefix = "${collectionPath.trimEnd('/')}/"
            return docs.entries
                .filter { (k, _) -> k.startsWith(prefix) && '/' !in k.removePrefix(prefix) }
                .map { (k, v) -> FirestoreDocument(name = k, fields = v) }
        }
    }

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
    fun mcpProjectIconAndWikiMoveDeleteEnforceGranularPermissions() = testApplication {
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                roles = AccessConfig.DEFAULT.roles + mapOf(
                    "wiki-writer-only" to setOf(
                        Permission.PROJECTS_READ,
                        Permission.WIKI_READ_PUBLIC,
                        Permission.WIKI_READ_PRIVATE,
                        Permission.WIKI_WRITE,
                    ),
                    "wiki-mover" to setOf(
                        Permission.PROJECTS_READ,
                        Permission.WIKI_READ_PUBLIC,
                        Permission.WIKI_READ_PRIVATE,
                        Permission.WIKI_MOVE,
                    ),
                    "wiki-deleter" to setOf(
                        Permission.PROJECTS_READ,
                        Permission.WIKI_READ_PUBLIC,
                        Permission.WIKI_READ_PRIVATE,
                        Permission.WIKI_DELETE,
                    ),
                    "icon-editor" to setOf(
                        Permission.PROJECTS_READ,
                        Permission.PROJECT_ICON_WRITE,
                    ),
                ),
                actors = mapOf(
                    "bot-wiki-write" to listOf("wiki-writer-only"),
                    "bot-wiki-move" to listOf("wiki-mover"),
                    "bot-wiki-del" to listOf("wiki-deleter"),
                    "bot-icon" to listOf("icon-editor"),
                ),
            ),
        )
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject(name = "Demo", key = "DM")
        val wiki = WikiService(InMemoryWikiStore())
        val plugin = AiServerPlugin(
            mcpAuth = McpAuthenticator { tok ->
                when (tok) {
                    "tok-normal" -> "bot-normal"
                    "tok-icon" -> "bot-icon"
                    "tok-w-write" -> "bot-wiki-write"
                    "tok-w-move" -> "bot-wiki-move"
                    "tok-w-del" -> "bot-wiki-del"
                    else -> null
                }
            },
            backlog = backlog,
            wiki = wiki,
            accessControl = ac,
        )
        for (id in listOf("bot-normal", "bot-icon", "bot-wiki-write", "bot-wiki-move", "bot-wiki-del")) {
            plugin.coordinators.register(CoordinatorRecord(id = id, project = "demo", runtime = "claude"))
        }
        application {
            configureCoreServer(CoreServerConfig(version = "ds91-mcp"), listOf(plugin))
        }

        // 1. project_set_icon: denied for normal robot (has ITEMS_WRITE only), allowed with PROJECT_ICON_WRITE
        val denyIcon = mcpCall("tok-normal", "project_set_icon", buildJsonObject {
            put("project", "demo")
            put("icon", "🚀")
        })
        assertTrue(denyIcon.startsWith("error:") && "PROJECT_ICON_WRITE" in denyIcon, denyIcon)

        val okIcon = mcpCall("tok-icon", "project_set_icon", buildJsonObject {
            put("project", "demo")
            put("icon", "🚀")
        })
        assertFalse(okIcon.startsWith("error:"), okIcon)
        assertEquals("🚀", CoreJson.parseToJsonElement(okIcon).jsonObject["icon"]?.jsonPrimitive?.content)

        // 2. Seed a wiki page with WIKI_WRITE
        val created = mcpCall("tok-w-write", "wiki_set", buildJsonObject {
            put("space", "demo")
            put("path", "guides/start")
            put("title", "Start")
            put("body_md", "# Start")
        })
        assertFalse(created.startsWith("error:"), created)

        // 3. wiki_move: denied with WIKI_WRITE only, allowed with WIKI_MOVE
        val denyMove = mcpCall("tok-w-write", "wiki_move", buildJsonObject {
            put("space", "demo")
            put("from", "guides/start")
            put("to", "guides/v2")
        })
        assertTrue(denyMove.startsWith("error:") && "WIKI_MOVE" in denyMove, denyMove)

        val okMove = mcpCall("tok-w-move", "wiki_move", buildJsonObject {
            put("space", "demo")
            put("from", "guides/start")
            put("to", "guides/v2")
        })
        assertFalse(okMove.startsWith("error:"), okMove)
        assertEquals("guides/v2", CoreJson.parseToJsonElement(okMove).jsonObject["path"]?.jsonPrimitive?.content)

        // 4. wiki_delete: denied for normal robot and WIKI_WRITE-only robot, allowed with WIKI_DELETE
        val denyDelNormal = mcpCall("tok-normal", "wiki_delete", buildJsonObject {
            put("space", "demo")
            put("path", "guides/v2")
        })
        assertTrue(denyDelNormal.startsWith("error:") && "WIKI_DELETE" in denyDelNormal, denyDelNormal)

        val denyDelWrite = mcpCall("tok-w-write", "wiki_delete", buildJsonObject {
            put("space", "demo")
            put("path", "guides/v2")
        })
        assertTrue(denyDelWrite.startsWith("error:") && "WIKI_DELETE" in denyDelWrite, denyDelWrite)

        val okDel = mcpCall("tok-w-del", "wiki_delete", buildJsonObject {
            put("space", "demo")
            put("path", "guides/v2")
        })
        assertFalse(okDel.startsWith("error:"), okDel)
        assertEquals("true", CoreJson.parseToJsonElement(okDel).jsonObject["deleted"]?.jsonPrimitive?.content)
    }

    @Test
    fun httpCoordinatorManageWakeWriteOAuthApproveAndLawbookEnforceGranularPermissions() = testApplication {
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                roles = AccessConfig.DEFAULT.roles + mapOf(
                    "robot-mgr" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.ROBOTS_READ, Permission.DELIVERIES_READ, Permission.ROBOTS_MANAGE),
                    "wake-cfg" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.ROBOTS_READ, Permission.ROBOTS_WAKE_WRITE),
                    "app-approver" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.APPS_APPROVE),
                    "law-editor" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.ROBOTS_READ, Permission.LAWBOOK_WRITE),
                ),
                actors = mapOf(
                    "mgr" to listOf("robot-mgr"),
                    "waker" to listOf("wake-cfg"),
                    "approver" to listOf("app-approver"),
                    "lawyer" to listOf("law-editor"),
                ),
            ),
        )
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "member" -> MemberPrincipal(Member(id = "bob", name = "Bob", role = "contributor"))
                "mgr" -> MemberPrincipal(Member(id = "mgr", name = "Manager", role = "contributor"))
                "waker" -> MemberPrincipal(Member(id = "waker", name = "Wake Cfg", role = "contributor"))
                "approver" -> MemberPrincipal(Member(id = "approver", name = "Approver", role = "contributor"))
                "lawyer" -> MemberPrincipal(Member(id = "lawyer", name = "Lawyer", role = "contributor"))
                else -> null
            }
        }
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = ac)
        chat.createChannel("demo", project = "demo", owners = listOf("demo-claude"), actorRole = "owner")

        val wakeStore = ClaudeWakeStore(
            fireOverride = { _, _, _ -> Result.success("run_ok") },
        )
        val plugin = AiServerPlugin(
            verifier = verifier,
            chat = chat,
            accessControl = ac,
            publicOrigin = "https://dittospace.example.com",
            claudeWakeStore = wakeStore,
        )
        plugin.coordinators.register(
            CoordinatorRecord(
                id = "demo-claude",
                project = "demo",
                runtime = "claude-1",
                wakeTrigger = "trig_abc123",
                wakeTarget = ClaudeWakeSetup.MAIN_CHAT,
            ),
        )
        plugin.coordinators.registerRuntime(RuntimeInfo(id = "claude-1", kind = "claude", label = "Claude 1"))

        application {
            configureCoreServer(CoreServerConfig(version = "ds91-http"), listOf(plugin))
        }
        startApplication()

        // Create a failed wake so resend/retry/dismiss have an active delivery to operate on
        chat.postMessage("demo", "owner", "@demo-claude please check", actorRole = "owner")
        val initialWake = plugin.coordinators.listDeliveries("demo-claude").single()

        // --- 1. Coordinator management routes enforce ROBOTS_MANAGE ---
        val pauseDeny = client.post("/api/coordinators/demo-claude/pause") {
            cookie("__session", "member")
            contentType(ContentType.Application.Json)
            setBody("""{"reason":"nope"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, pauseDeny.status)
        assertEquals("ROBOTS_MANAGE", CoreJson.parseToJsonElement(pauseDeny.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)

        assertEquals(
            HttpStatusCode.OK,
            client.post("/api/coordinators/demo-claude/pause") {
                cookie("__session", "mgr")
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"maint"}""")
            }.status,
        )

        val resumeDeny = client.post("/api/coordinators/demo-claude/resume") {
            cookie("__session", "member")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Forbidden, resumeDeny.status)
        assertEquals("ROBOTS_MANAGE", CoreJson.parseToJsonElement(resumeDeny.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)

        assertEquals(
            HttpStatusCode.OK,
            client.post("/api/coordinators/demo-claude/resume") {
                cookie("__session", "mgr")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }.status,
        )

        val resendDeny = client.post("/api/coordinators/demo-claude/resend") {
            cookie("__session", "member")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, resendDeny.status)
        assertEquals("ROBOTS_MANAGE", CoreJson.parseToJsonElement(resendDeny.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)

        assertEquals(
            HttpStatusCode.OK,
            client.post("/api/coordinators/demo-claude/resend") {
                cookie("__session", "mgr")
                contentType(ContentType.Application.Json)
            }.status,
        )

        val retryDeny = client.post("/api/deliveries/${initialWake.id}/retry") {
            cookie("__session", "member")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, retryDeny.status)
        assertEquals("ROBOTS_MANAGE", CoreJson.parseToJsonElement(retryDeny.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)

        assertEquals(
            HttpStatusCode.OK,
            client.post("/api/deliveries/${initialWake.id}/retry") {
                cookie("__session", "mgr")
                contentType(ContentType.Application.Json)
            }.status,
        )

        val dismissDeny = client.post("/api/coordinators/demo-claude/dismiss") {
            cookie("__session", "member")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, dismissDeny.status)
        assertEquals("ROBOTS_MANAGE", CoreJson.parseToJsonElement(dismissDeny.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)

        assertEquals(
            HttpStatusCode.OK,
            client.post("/api/coordinators/demo-claude/dismiss") {
                cookie("__session", "mgr")
                contentType(ContentType.Application.Json)
            }.status,
        )

        // Runtime PATCH/DELETE enforce ROBOTS_MANAGE
        val rtPatchDeny = client.patch("/api/runtimes/claude-1") {
            cookie("__session", "member")
            contentType(ContentType.Application.Json)
            setBody("""{"label":"No"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, rtPatchDeny.status)
        assertEquals("ROBOTS_MANAGE", CoreJson.parseToJsonElement(rtPatchDeny.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)

        assertEquals(
            HttpStatusCode.OK,
            client.patch("/api/runtimes/claude-1") {
                cookie("__session", "mgr")
                contentType(ContentType.Application.Json)
                setBody("""{"label":"Claude Main"}""")
            }.status,
        )

        // --- 2. Wake-task PUT routes enforce ROBOTS_WAKE_WRITE ---
        val wakeBody = """{"fire_url":"https://api.anthropic.com/v1/claude_code/routines/trig_abc123/fire","token":"sk-ant-oat01-test-token"}"""
        for (deniedCookie in listOf("member", "mgr")) {
            val denyCoordWake = client.put("/api/coordinators/demo-claude/wake-task") {
                cookie("__session", deniedCookie)
                contentType(ContentType.Application.Json)
                setBody(wakeBody)
            }
            assertEquals(HttpStatusCode.Forbidden, denyCoordWake.status, "coordinator wake-task denied for $deniedCookie")
            assertEquals("ROBOTS_WAKE_WRITE", CoreJson.parseToJsonElement(denyCoordWake.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)

            val denyRtWake = client.put("/api/runtimes/claude-1/wake-task") {
                cookie("__session", deniedCookie)
                contentType(ContentType.Application.Json)
                setBody(wakeBody)
            }
            assertEquals(HttpStatusCode.Forbidden, denyRtWake.status, "runtime wake-task denied for $deniedCookie")
            assertEquals("ROBOTS_WAKE_WRITE", CoreJson.parseToJsonElement(denyRtWake.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)
        }

        val okCoordWake = client.put("/api/coordinators/demo-claude/wake-task") {
            cookie("__session", "waker")
            contentType(ContentType.Application.Json)
            setBody(wakeBody)
        }
        assertEquals(HttpStatusCode.OK, okCoordWake.status, okCoordWake.bodyAsText())

        val okRtWake = client.put("/api/runtimes/claude-1/wake-task") {
            cookie("__session", "waker")
            contentType(ContentType.Application.Json)
            setBody(wakeBody)
        }
        assertEquals(HttpStatusCode.OK, okRtWake.status, okRtWake.bodyAsText())

        // Coordinator DELETE enforces ROBOTS_MANAGE (denied for member and waker, allowed for mgr)
        for (deniedCookie in listOf("member", "waker")) {
            val denyDel = client.delete("/api/coordinators/demo-claude") {
                cookie("__session", deniedCookie)
                contentType(ContentType.Application.Json)
            }
            assertEquals(HttpStatusCode.Forbidden, denyDel.status, "delete denied for $deniedCookie")
            assertEquals("ROBOTS_MANAGE", CoreJson.parseToJsonElement(denyDel.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)
        }
        assertEquals(
            HttpStatusCode.OK,
            client.delete("/api/coordinators/demo-claude") {
                cookie("__session", "mgr")
                contentType(ContentType.Application.Json)
            }.status,
        )

        // --- 3. OAuth app approval enforces APPS_APPROVE ---
        val regResp = client.post("/oauth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"client_name":"Test App","redirect_uris":["http://127.0.0.1:4444/cb"]}""")
        }
        assertEquals(HttpStatusCode.Created, regResp.status)
        val clientId = CoreJson.parseToJsonElement(regResp.bodyAsText()).jsonObject["client_id"]!!.jsonPrimitive.content
        val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"

        // JSON POST /oauth/authorize
        for (deniedCookie in listOf("member", "mgr")) {
            val denyAuth = client.post("/oauth/authorize") {
                cookie("__session", deniedCookie)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"client_id":"$clientId","redirect_uri":"http://127.0.0.1:4444/cb","code_challenge":"$challenge","coordinator":"claude-1"}""",
                )
            }
            assertEquals(HttpStatusCode.Forbidden, denyAuth.status, "OAuth JSON authorize denied for $deniedCookie")
            assertEquals("APPS_APPROVE", CoreJson.parseToJsonElement(denyAuth.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)
        }
        val okAuth = client.post("/oauth/authorize") {
            cookie("__session", "approver")
            contentType(ContentType.Application.Json)
            setBody(
                """{"client_id":"$clientId","redirect_uri":"http://127.0.0.1:4444/cb","code_challenge":"$challenge","coordinator":"claude-1"}""",
            )
        }
        assertEquals(HttpStatusCode.OK, okAuth.status, okAuth.bodyAsText())
        assertTrue(CoreJson.parseToJsonElement(okAuth.bodyAsText()).jsonObject["code"]!!.jsonPrimitive.content.isNotBlank())

        // Form POST & GET consent page enforce APPS_APPROVE
        val consentUrl = "/oauth/authorize?response_type=code&client_id=$clientId&redirect_uri=http%3A%2F%2F127.0.0.1%3A4444%2Fcb&code_challenge=$challenge&code_challenge_method=S256"
        val memberGet = client.get(consentUrl) { cookie("__session", "member") }.bodyAsText()
        assertFalse("""type="submit">Approve</button>""" in memberGet)
        val approverGet = client.get(consentUrl) { cookie("__session", "approver") }.bodyAsText()
        assertTrue("""type="submit">Approve</button>""" in approverGet)

        val noRedirectClient = createClient { followRedirects = false }
        val formDeny = noRedirectClient.post("/oauth/authorize") {
            cookie("__session", "member")
            header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
            setBody("client_id=$clientId&redirect_uri=http%3A%2F%2F127.0.0.1%3A4444%2Fcb&code_challenge=$challenge&runtime=claude-1")
        }
        assertEquals(HttpStatusCode.Forbidden, formDeny.status)

        val formOk = noRedirectClient.post("/oauth/authorize") {
            cookie("__session", "approver")
            header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
            setBody("client_id=$clientId&redirect_uri=http%3A%2F%2F127.0.0.1%3A4444%2Fcb&code_challenge=$challenge&runtime=claude-1")
        }
        assertEquals(HttpStatusCode.Found, formOk.status)
        assertTrue(formOk.headers[HttpHeaders.Location].orEmpty().contains("code="))

        // --- 4. Lawbook PUT enforces LAWBOOK_WRITE ---
        for (deniedCookie in listOf("member", "mgr", "approver")) {
            val denyLaw = client.put("/api/lawbook") {
                cookie("__session", deniedCookie)
                contentType(ContentType.Application.Json)
                setBody("""{"text":"Denied"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, denyLaw.status, "lawbook PUT denied for $deniedCookie")
            assertEquals("LAWBOOK_WRITE", CoreJson.parseToJsonElement(denyLaw.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)
        }
        val okLaw = client.put("/api/lawbook") {
            cookie("__session", "lawyer")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"# Humans First"}""")
        }
        assertEquals(HttpStatusCode.OK, okLaw.status)
        assertEquals("# Humans First", CoreJson.parseToJsonElement(okLaw.bodyAsText()).jsonObject["text"]?.jsonPrimitive?.content)
    }

    @Test
    fun coordinatorRegistryResendAnnouncementWakeAndSetChannelSubscription() = testApplication {
        val store = InMemoryDocumentStore()
        var firedCount = 0
        val wakeStore = ClaudeWakeStore(
            firestore = store,
            fireOverride = { _, _, _ ->
                firedCount++
                Result.success("run_$firedCount")
            },
        )
        wakeStore.saveCoordinatorWakeTask(
            "demo-claude",
            "https://api.anthropic.com/v1/claude_code/routines/trig_ann1/fire",
            "sk-ant-oat01-ann-token",
        )
        val registry = CoordinatorRegistry(
            firestore = store,
            claudeWakeStore = wakeStore,
            quietMs = 0, joinMs = 0,
        )
        registry.register(
            CoordinatorRecord(
                id = "demo-claude",
                project = "demo",
                runtime = "claude-1",
                wakeTrigger = "trig_ann1",
                wakeTarget = ClaudeWakeSetup.MAIN_CHAT,
            ),
        )
        registry.register(
            CoordinatorRecord(
                id = "demo-paused",
                project = "demo",
                runtime = "antigravity",
                paused = true,
            ),
        )

        // 1. resendAnnouncementWake delivers to active Claude coordinator and returns receipt JSON
        val receipt1 = registry.resendAnnouncementWake(
            announcementId = "an_42",
            agentId = "demo-claude",
            text = "Deploy window starts in 10 minutes",
            author = "erin",
        )
        assertEquals("demo-claude", receipt1["user"]?.jsonPrimitive?.content)
        assertEquals("coordinator", receipt1["kind"]?.jsonPrimitive?.content)
        assertEquals("delivered", receipt1["state"]?.jsonPrimitive?.content)
        val wakeId1 = receipt1["wake_id"]?.jsonPrimitive?.content.orEmpty()
        assertTrue(wakeId1.startsWith("w_"), wakeId1)
        assertEquals(1, firedCount)

        // Dismiss/skip the first wake and resend again -> must still enqueue a fresh wake and deliver
        registry.dismiss("demo-claude")
        val receipt2 = registry.resendAnnouncementWake(
            announcementId = "an_42",
            agentId = "demo-claude",
            text = "Deploy window starts in 10 minutes",
            author = "erin",
        )
        val wakeId2 = receipt2["wake_id"]?.jsonPrimitive?.content.orEmpty()
        assertTrue(wakeId2.startsWith("w_") && wakeId2 != wakeId1, "expected new wake id: $wakeId2 vs $wakeId1")
        assertEquals("delivered", receipt2["state"]?.jsonPrimitive?.content)
        assertEquals(2, firedCount)

        // Paused coordinator gets queued receipt
        val pausedReceipt = registry.resendAnnouncementWake(
            announcementId = "an_42",
            agentId = "demo-paused",
            text = "Deploy window starts in 10 minutes",
            author = "erin",
        )
        assertEquals("demo-paused", pausedReceipt["user"]?.jsonPrimitive?.content)
        assertEquals("coordinator", pausedReceipt["kind"]?.jsonPrimitive?.content)
        assertEquals("queued", pausedReceipt["state"]?.jsonPrimitive?.content)
        val pausedWakeId = pausedReceipt["wake_id"]?.jsonPrimitive?.content.orEmpty()
        assertNotNull(registry.findDelivery(pausedWakeId))

        // 2. setChannelSubscription updates subscriptions and persists across reload
        registry.setChannelSubscription(project = "other-proj", agentId = "demo-claude", follow = true)
        assertTrue("other-proj" in registry.get("demo-claude")!!.subscriptions)

        // Idempotent add does not duplicate
        registry.setChannelSubscription(project = "other-proj", agentId = "demo-claude", follow = true)
        assertEquals(listOf("other-proj"), registry.get("demo-claude")!!.subscriptions)

        // Reload from DocumentStore verifies persistence
        val reloaded1 = CoordinatorRegistry(firestore = store, claudeWakeStore = wakeStore)
        assertEquals(listOf("other-proj"), reloaded1.get("demo-claude")!!.subscriptions)

        // Remove subscription persists too
        registry.setChannelSubscription(project = "other-proj", agentId = "demo-claude", follow = false)
        assertTrue(registry.get("demo-claude")!!.subscriptions.isEmpty())

        val reloaded2 = CoordinatorRegistry(firestore = store, claudeWakeStore = wakeStore)
        assertTrue(reloaded2.get("demo-claude")!!.subscriptions.isEmpty())
    }
}
