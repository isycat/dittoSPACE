package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.core.ProjectDto
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.BacklogStore
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChannelRecord
import space.ditto.server.core.chat.ChatRoutes
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.ChatStore
import space.ditto.server.core.chat.InMemoryChatStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProjectChannelAndPrivateCreateTest {
    private val owner = Member(id = "remy", name = "Remy", role = "owner")
    private val bob = Member(id = "bob", name = "Bob", role = "contributor")
    private val guest = Member(id = "guest1", name = "Guest", role = "default")

    private val verifier = SessionVerifier { tok ->
        when (tok) {
            "remy" -> MemberPrincipal(owner)
            "bob" -> MemberPrincipal(bob)
            "guest" -> MemberPrincipal(guest)
            else -> null
        }
    }

    @Test
    fun creatingProjectImmediatelyCreatesChannelAndExistingProjectsBackfillOnListAndAccess() = testApplication {
        val ac = AccessControl()
        val backlogStore = InMemoryBacklogStore()
        // Pre-existing projects (like kotl and ditto) before chat channels exist.
        backlogStore.saveProject(ProjectDto(id = "kotl", key = "KOTL", name = "kotl"))
        backlogStore.saveProject(ProjectDto(id = "ditto", key = "DIT", name = "ditto"))
        val backlog = BacklogService(backlogStore, accessControl = ac)
        val chatStore = InMemoryChatStore()
        chatStore.saveChannel(ChannelRecord(id = "general", name = "general", public = true))
        val chat = ChatService(
            store = chatStore,
            accessControl = ac,
            projectPrivateResolver = { projId ->
                val dtoPriv = backlog.listProjects().firstOrNull { it.id.equals(projId, ignoreCase = true) }?.private == true
                ac.isProjectPrivate(projId, dtoPriv)
            },
        )

        application {
            routing {
                BacklogRoutes(verifier, backlog, ac, chat = chat).install(this)
                ChatRoutes(verifier, chat, accessControl = ac).install(this)
            }
        }

        // Creating a new project immediately creates its chat channel (no robot registration needed).
        val createResp = client.post("/api/projects") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Nova","key":"NOVA"}""")
        }
        assertEquals(HttpStatusCode.Created, createResp.status)
        val novaCh = chatStore.getChannel("nova")
        assertNotNull(novaCh, "Project channel #nova must exist immediately after POST /api/projects")
        assertEquals("nova", novaCh.project)
        assertTrue(novaCh.public)

        // Listing channels ensures pre-existing projects (kotl, ditto) also get channels, with no robot-app defaults.
        val listResp = client.get("/api/chat/channels") { cookie("__session", "bob") }
        assertEquals(HttpStatusCode.OK, listResp.status)
        val channelIds = CoreJson.parseToJsonElement(listResp.bodyAsText())
            .jsonObject["channels"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }
            .toSet()
        assertTrue(setOf("general", "kotl", "ditto", "nova").all { it in channelIds }, "channels=$channelIds")
        assertFalse("claude" in channelIds, "No default #claude channel should be created")
        assertFalse("codex" in channelIds, "No default #codex channel should be created")
        assertFalse("antigravity" in channelIds, "No default #antigravity channel should be created")

        // Posting directly into a pre-existing project channel works immediately.
        val postResp = client.post("/api/chat/channels/kotl/messages") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"hello #kotl"}""")
        }
        assertEquals(HttpStatusCode.Created, postResp.status)

        // Legacy channel JSON carrying an obsolete `runtime` field still deserializes cleanly.
        val decoded = CoreJson.decodeFromString<ChannelRecord>(
            """{"id":"legacy","name":"legacy","kind":"channel","runtime":"claude","public":true}""",
        )
        assertEquals("legacy", decoded.id)
    }

    @Test
    fun creatingPrivateProjectMarksAccessControlPrivateBeforeSavingProjectOrChannel() = testApplication {
        val ac = AccessControl()
        val backingBacklog = InMemoryBacklogStore()
        val events = mutableListOf<String>()
        val observingBacklogStore = object : BacklogStore by backingBacklog {
            override suspend fun saveProject(project: ProjectDto) {
                val acPrivateNow = ac.isProjectPrivate(project.id, dtoPrivate = false)
                events += "saveProject:${project.id}:dtoPrivate=${project.private}:acPrivate=$acPrivateNow"
                backingBacklog.saveProject(project)
            }
        }
        val backlog = BacklogService(observingBacklogStore, accessControl = ac)

        val backingChat = InMemoryChatStore()
        val observingChatStore = object : ChatStore by backingChat {
            override suspend fun saveChannel(channel: ChannelRecord) {
                val acPrivateNow = ac.isProjectPrivate(channel.project, dtoPrivate = false)
                val projDtoPriv = backingBacklog.getProject(channel.project)?.private == true
                events += "saveChannel:${channel.id}:acPrivate=$acPrivateNow:dtoPrivate=$projDtoPriv"
                backingChat.saveChannel(channel)
            }
        }
        val chat = ChatService(
            store = observingChatStore,
            accessControl = ac,
            projectPrivateResolver = { projId ->
                val dtoPriv = backlog.listProjects().firstOrNull { it.id.equals(projId, ignoreCase = true) }?.private == true
                ac.isProjectPrivate(projId, dtoPriv)
            },
        )

        application {
            routing {
                BacklogRoutes(verifier, backlog, ac, chat = chat).install(this)
                ChatRoutes(verifier, chat, accessControl = ac).install(this)
            }
        }

        // Create private project in a single POST /api/projects call.
        val createResp = client.post("/api/projects") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Vault","key":"VLT","private":true}""")
        }
        assertEquals(HttpStatusCode.Created, createResp.status)
        val createdObj = CoreJson.parseToJsonElement(createResp.bodyAsText()).jsonObject
        assertEquals(true, createdObj["private"]?.jsonPrimitive?.booleanOrNull)

        // AccessControl MUST already know vault is private BEFORE saveProject AND BEFORE saveChannel!
        assertEquals(
            listOf(
                "saveProject:vault:dtoPrivate=true:acPrivate=true",
                "saveChannel:vault:acPrivate=true:dtoPrivate=true",
            ),
            events,
        )

        // Non-members cannot see the private project or its chat channel; owner can.
        val bobProjects = CoreJson.parseToJsonElement(
            client.get("/api/projects") { cookie("__session", "bob") }.bodyAsText(),
        ).jsonObject["projects"]!!.jsonArray
        assertTrue(bobProjects.isEmpty(), "Bob must not see private project vault: $bobProjects")

        val bobChannels = CoreJson.parseToJsonElement(
            client.get("/api/chat/channels") { cookie("__session", "bob") }.bodyAsText(),
        ).jsonObject["channels"]!!.jsonArray
        assertTrue(bobChannels.isEmpty(), "Bob must not see private project channel #vault: $bobChannels")
        assertEquals(
            HttpStatusCode.Forbidden,
            client.get("/api/chat/channels/vault/messages") { cookie("__session", "bob") }.status,
        )

        val ownerChannels = CoreJson.parseToJsonElement(
            client.get("/api/chat/channels") { cookie("__session", "remy") }.bodyAsText(),
        ).jsonObject["channels"]!!.jsonArray
        val vaultChan = ownerChannels.single().jsonObject
        assertEquals("vault", vaultChan["id"]!!.jsonPrimitive.content)
        assertEquals("vault", vaultChan["project"]!!.jsonPrimitive.content)
        assertEquals(false, vaultChan["public"]!!.jsonPrimitive.booleanOrNull)

        // Failed creation (duplicate prefix) must NOT pollute AccessControl private_projects.
        val badCreate = client.post("/api/projects") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Ghost","key":"VLT","private":true}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badCreate.status)
        assertFalse(ac.isProjectPrivate("ghost", dtoPrivate = false))

        // Toggling private -> public re-syncs the channel and makes it visible to bob.
        val makePublic = client.patch("/api/projects/vault") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"private":false}""")
        }
        assertEquals(HttpStatusCode.OK, makePublic.status)
        assertTrue(events.last().startsWith("saveChannel:vault:acPrivate=false:dtoPrivate=false"), "events=$events")
        val bobChannelsAfter = CoreJson.parseToJsonElement(
            client.get("/api/chat/channels") { cookie("__session", "bob") }.bodyAsText(),
        ).jsonObject["channels"]!!.jsonArray
        assertEquals(listOf("vault"), bobChannelsAfter.map { it.jsonObject["id"]!!.jsonPrimitive.content })
    }
}
