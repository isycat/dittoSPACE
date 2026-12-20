package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatRoutes
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.git.GitHubClient
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccessControlTest {
    @Test
    fun defaultRoleIsReadOnlyCreatesUnapprovedIssuesAndOwnerApproves() = testApplication {
        val guest = Member(id = "guest1", name = "Guest", role = "default")
        val isy = Member(id = "isy", name = "Isy", role = "owner")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "guest" -> MemberPrincipal(guest)
                "isy" -> MemberPrincipal(isy)
                else -> null
            }
        }
        val ac = AccessControl()
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = ac)
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)
        chat.createChannel("dittospace", project = "dittospace") // defaults public = true

        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("dittoSPACE", "DS")

        application {
            routing {
                ac.install(this, verifier)
                ChatRoutes(verifier, chat, chatExt).install(this)
                BacklogRoutes(verifier, backlog).install(this)
            }
        }

        // 1. Default human cannot post to public channel (403 CHANNELS_POST_PUBLIC)
        val postForbid = client.post("/api/chat/channels/dittospace/messages") {
            cookie("__session", "guest")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"hello"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, postForbid.status)
        assertTrue(postForbid.bodyAsText().contains("CHANNELS_POST_PUBLIC"))

        // 2. Default human creates an UNAPPROVED issue (approved == false)
        val created = client.post("/api/items") {
            cookie("__session", "guest")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"dittospace","title":"Bug report from default user"}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        val createdObj = CoreJson.parseToJsonElement(created.bodyAsText()).jsonObject
        assertEquals(false, createdObj["approved"]?.jsonPrimitive?.booleanOrNull)
        val itemId = createdObj["id"]!!.jsonPrimitive.content

        // 3. Default human cannot approve own issue (403 ITEMS_APPROVE)
        val approveForbid = client.post("/api/items/dittospace/$itemId/approve") {
            cookie("__session", "guest")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Forbidden, approveForbid.status)
        assertTrue(approveForbid.bodyAsText().contains("ITEMS_APPROVE"))

        // 4. Owner approves issue -> approved == true
        val approveOk = client.post("/api/items/dittospace/$itemId/approve") {
            cookie("__session", "isy")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.OK, approveOk.status)
        assertEquals(true, CoreJson.parseToJsonElement(approveOk.bodyAsText()).jsonObject["approved"]?.jsonPrimitive?.booleanOrNull)
    }

    @Test
    fun robotPermissionsAllowPreApprovedIssuesAndPublicChatButBlockPrivateChannelsAndRobotDms() = runTest {
        val ac = AccessControl()
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = ac)
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)
        chatExt.addRobotTargetResolver { id -> id.startsWith("ds-") }
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("dittoSPACE", "DS")
        chat.createChannel("dittospace", project = "dittospace")

        // Robot creates pre-approved issue (ITEMS_CREATE_APPROVED)
        val item = backlog.createItem("dittospace", "Automated task", actorId = "ds-ag", actorRole = "robot")
        assertTrue(item.approved)

        // Robot can post in public channel (CHANNELS_POST_PUBLIC)
        val msg = chat.postMessage("dittospace", "ds-ag", "status update", actorRole = "robot")
        assertEquals(1L, msg.seq)

        // DS-29: Robot cannot create private channel (lacks CHANNELS_CREATE_PRIVATE)
        val privErr = assertFailsWith<AccessDeniedException> {
            chat.createChannel("secret-bot-room", public = false, actorId = "ds-ag", actorRole = "robot")
        }
        assertEquals(Permission.CHANNELS_CREATE_PRIVATE, privErr.permission)

        // DS-29: Robot cannot DM another robot (lacks CHAT_DM_ROBOT)
        val dmErr = assertFailsWith<AccessDeniedException> {
            chatExt.openDm("ds-ag", listOf("ds-claude"), actorRole = "robot")
        }
        assertEquals(Permission.CHAT_DM_ROBOT, dmErr.permission)

        // Owner CAN DM a robot (has CHAT_DM_ROBOT via owner role)
        val ownerDm = chatExt.openDm("isy", listOf("ds-ag"), actorRole = "owner")
        assertFalse(ownerDm.public)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun customAccessYamlOverridesAndApiEndpointsWork() = testApplication {
        val customYaml = """
            roles:
              default: [PROJECTS_READ, CHANNELS_READ_PUBLIC, ITEMS_CREATE]
              power_member: [PROJECTS_READ, CHANNELS_READ_PUBLIC, CHANNELS_POST_PUBLIC, ROBOTS_TALK, ITEMS_CREATE, ITEMS_CREATE_APPROVED]
              owner: [ADMIN]
            actors:
              alice: [power_member]
        """.trimIndent()
        val files = mutableMapOf("config/access.yaml" to ("sha-1" to customYaml))
        val mockHttp = HttpClient(MockEngine { req ->
            val rel = req.url.encodedPath.substringAfter("/contents/")
            when (req.method) {
                HttpMethod.Get -> {
                    val entry = files[rel] ?: return@MockEngine respond("{}", HttpStatusCode.NotFound)
                    val b64 = Base64.encode(entry.second.encodeToByteArray())
                    val body = buildJsonObject {
                        put("path", rel)
                        put("sha", entry.first)
                        put("encoding", "base64")
                        put("content", b64)
                    }
                    respond(CoreJson.encodeToString(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                }
                HttpMethod.Put -> {
                    val obj = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                    val decoded = Base64.decode(obj["content"]!!.jsonPrimitive.content).decodeToString()
                    files[rel] = "sha-2" to decoded
                    respond("""{"content":{"sha":"sha-2"}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                }
                else -> respond("", HttpStatusCode.MethodNotAllowed)
            }
        })
        val gh = GitHubClient(http = mockHttp, owner = "org", repo = "data", tokenProvider = { "tok" })
        val ac = AccessControl(github = gh)

        // Alice gets power_member permissions from config/access.yaml
        assertTrue(ac.can("alice", "member", Permission.ROBOTS_TALK))
        assertTrue(ac.can("alice", "member", Permission.ITEMS_CREATE_APPROVED))
        assertFalse(ac.can("alice", "member", Permission.ADMIN))

        val alice = Member(id = "alice", name = "Alice", role = "member")
        val isy = Member(id = "isy", name = "Isy", role = "owner")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "alice" -> MemberPrincipal(alice)
                "isy" -> MemberPrincipal(isy)
                else -> null
            }
        }
        application {
            routing { ac.install(this, verifier) }
        }

        // GET /api/access for non-admin returns own permissions without full config
        val aliceRes = client.get("/api/access") { cookie("__session", "alice") }
        assertEquals(HttpStatusCode.OK, aliceRes.status)
        val aliceJson = CoreJson.parseToJsonElement(aliceRes.bodyAsText()).jsonObject
        assertTrue(aliceJson["permissions"]!!.jsonArray.any { it.jsonPrimitive.content == "ROBOTS_TALK" })
        assertFalse("config" in aliceJson)

        // PUT /api/access forbidden for non-admin, allowed for owner
        val forbidPut = client.put("/api/access") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"roles":{"default":["PROJECTS_READ"]}}""")
        }
        assertEquals(HttpStatusCode.Forbidden, forbidPut.status)

        val okPut = client.put("/api/access") {
            cookie("__session", "isy")
            contentType(ContentType.Application.Json)
            setBody("""{"roles":{"default":["PROJECTS_READ","CHANNELS_READ_PUBLIC"],"owner":["ADMIN"]},"actors":{"bob":["owner"]}}""")
        }
        assertEquals(HttpStatusCode.OK, okPut.status)
        assertTrue(files["config/access.yaml"]!!.second.contains("bob: [owner]"))
        assertTrue(ac.can("bob", "member", Permission.ADMIN))
    }
}
