package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.images.FileAccessPolicy
import space.ditto.server.core.images.FileAccessResult
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.reports.BugReportRoutes
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiService
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FileAttachmentPermissionsTest {

    private val validPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    private val erin = Member(id = "erin", name = "Erin", role = "owner")
    private val alice = Member(id = "alice", name = "Alice", role = "contributor")
    private val bob = Member(id = "bob", name = "Bob", role = "contributor")
    private val charlie = Member(id = "charlie", name = "Charlie", role = "contributor")
    private val guest = Member(id = "guest", name = "Guest", role = "default")
    private val secBot = Member(id = "sec-bot", name = "Sec Bot", role = "robot")
    private val pubBot = Member(id = "pub-bot", name = "Pub Bot", role = "robot")
    private val noRead = Member(id = "noread", name = "No Read", role = "restricted")

    private val verifier = SessionVerifier { tok ->
        when (tok) {
            "erin" -> MemberPrincipal(erin)
            "alice" -> MemberPrincipal(alice)
            "bob" -> MemberPrincipal(bob)
            "charlie" -> MemberPrincipal(charlie)
            "guest" -> MemberPrincipal(guest)
            "sec-bot" -> MemberPrincipal(secBot)
            "pub-bot" -> MemberPrincipal(pubBot)
            "noread" -> MemberPrincipal(noRead)
            else -> null
        }
    }

    private fun testAccessControl(): AccessControl = AccessControl(
        initialConfig = AccessConfig(
            roles = AccessConfig.DEFAULT.roles + ("restricted" to setOf(Permission.ITEMS_CREATE)),
            projects = mapOf(
                "secret" to mapOf(
                    "alice" to listOf("contributor"),
                    "sec-bot" to listOf("robot"),
                ),
            ),
            privateProjects = setOf("secret"),
        ),
    )

    @Test
    fun publicProjectImageEnforcesReadPermissionsAndRecordsMetadata() = testApplication {
        val ac = testAccessControl()
        val backlogStore = InMemoryBacklogStore()
        val backlog = BacklogService(backlogStore, accessControl = ac)
        backlog.createProject("Alpha", "AL")
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = ac)
        val imageStore = InMemoryImageStore()
        val fixedNow = 1_797_740_569_000L

        val images = ImagesRoutes(verifier, imageStore, nowMillis = { fixedNow }, accessControl = ac, chat = chat, backlog = backlog)
        application { routing { images.install(this) } }

        val up = client.post("/api/images?project=alpha") {
            cookie("__session", "alice")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, up.status)
        val meta = CoreJson.parseToJsonElement(up.bodyAsText()).jsonObject
        val id = meta["id"]!!.jsonPrimitive.content
        val url = meta["url"]!!.jsonPrimitive.content
        assertEquals("alpha", meta["project"]?.jsonPrimitive?.content)

        val storedMeta = imageStore.getMetadata("img/$id")
        assertNotNull(storedMeta)
        assertEquals("alpha", storedMeta.project)
        assertEquals("alice", storedMeta.uploadedBy)

        // Unauthenticated -> 401
        assertEquals(HttpStatusCode.Unauthorized, client.get(url).status)
        // Owner, member, robot -> 200
        assertEquals(HttpStatusCode.OK, client.get(url) { cookie("__session", "erin") }.status)
        assertEquals(HttpStatusCode.OK, client.get(url) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get(url) { cookie("__session", "pub-bot") }.status)
        // Default user (no BACKLOG_READ) and restricted user (no PROJECTS_READ) -> 403
        assertEquals(HttpStatusCode.Forbidden, client.get(url) { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(url) { cookie("__session", "noread") }.status)
    }

    @Test
    fun privateProjectImageAndReportFilesDenyNonMembersAndAvoidCrossScopeAliasing() = testApplication {
        val ac = testAccessControl()
        val backlogStore = InMemoryBacklogStore()
        val backlog = BacklogService(backlogStore, accessControl = ac)
        backlog.createProject("Alpha", "AL")
        backlog.createProject("Secret", "SEC")
        backlog.updateProject("secret", private = true)
        val chat = ChatService(InMemoryChatStore(), accessControl = ac)
        val imageStore = InMemoryImageStore()
        var now = 1_797_740_569_000L

        val images = ImagesRoutes(verifier, imageStore, nowMillis = { now }, accessControl = ac, chat = chat, backlog = backlog)
        val reports = BugReportRoutes(verifier, backlog, imageStore, ac, nowMillis = { now }, chat = chat)
        application {
            routing {
                images.install(this)
                reports.install(this)
            }
        }

        // Non-member cannot upload to private project
        val deniedUp = client.post("/api/images?project=secret") {
            cookie("__session", "bob")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Forbidden, deniedUp.status)

        // Upload SAME PNG bytes to public "alpha" and private "secret" -> distinct IDs, zero leakage
        val upPub = client.post("/api/images?project=alpha") {
            cookie("__session", "alice")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, upPub.status)
        val pubUrl = CoreJson.parseToJsonElement(upPub.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content

        val upPriv = client.post("/api/images?project=secret") {
            cookie("__session", "alice")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, upPriv.status)
        val privUrl = CoreJson.parseToJsonElement(upPriv.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content
        assertNotEquals(pubUrl, privUrl, "Identical bytes in different projects must have distinct IDs")

        // Private project image: owner, allowed member (alice), allowed robot (sec-bot) -> 200
        assertEquals(HttpStatusCode.OK, client.get(privUrl) { cookie("__session", "erin") }.status)
        assertEquals(HttpStatusCode.OK, client.get(privUrl) { cookie("__session", "alice") }.status)
        assertEquals(HttpStatusCode.OK, client.get(privUrl) { cookie("__session", "sec-bot") }.status)
        // Non-members (bob, pub-bot, guest) -> 403
        assertEquals(HttpStatusCode.Forbidden, client.get(privUrl) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(privUrl) { cookie("__session", "pub-bot") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(privUrl) { cookie("__session", "guest") }.status)

        // Bug report submitted to private project "secret" with screenshot + attached file
        val stageResp = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            header("X-Forwarded-For", "198.51.100.1")
            setBody("""{"project":"secret","title":"Private crash"}""")
        }
        assertEquals(HttpStatusCode.Created, stageResp.status)
        val token = CoreJson.parseToJsonElement(stageResp.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        val logBytes = "stacktrace secret".encodeToByteArray()
        assertEquals(
            HttpStatusCode.Created,
            client.post("/api/reports/stage/$token/files?name=crash.log") { setBody(logBytes) }.status,
        )
        assertEquals(
            HttpStatusCode.Created,
            client.post("/api/reports/stage/$token/screenshot") { setBody(validPng) }.status,
        )
        val submitResp = client.post("/api/reports/stage/$token/submit") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"bug","project":"secret"}""")
        }
        assertEquals(HttpStatusCode.Created, submitResp.status)
        val itemId = CoreJson.parseToJsonElement(submitResp.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
        val body = backlog.getItem("secret", itemId).bodyMd
        val fileUrl = Regex("""\((/api/files/[0-9a-f]{32}/crash\.log)\)""").find(body)!!.groupValues[1]
        val shotUrl = Regex("""\((/img/2026-[0-9a-f]{32}\.png)\)""").find(body)!!.groupValues[1]

        // Attached file & screenshot follow private project "secret"
        assertEquals(HttpStatusCode.OK, client.get(fileUrl) { cookie("__session", "erin") }.status)
        assertContentEquals(logBytes, client.get(fileUrl) { cookie("__session", "alice") }.readRawBytes())
        assertEquals(HttpStatusCode.OK, client.get(fileUrl) { cookie("__session", "sec-bot") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(fileUrl) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(fileUrl) { cookie("__session", "pub-bot") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(fileUrl) { cookie("__session", "guest") }.status)

        assertEquals(HttpStatusCode.OK, client.get(shotUrl) { cookie("__session", "alice") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(shotUrl) { cookie("__session", "bob") }.status)
    }

    @Test
    fun channelAndDmImagesEnforceChannelPermissionsAndMembership() = testApplication {
        val ac = testAccessControl()
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Alpha", "AL")
        backlog.createProject("Secret", "SEC")
        backlog.updateProject("secret", private = true)
        val chatStore = InMemoryChatStore()
        val chat = ChatService(
            chatStore,
            accessControl = ac,
            projectPrivateResolver = { id -> backlog.listProjects().firstOrNull { it.id == id }?.private == true },
        )
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)

        chat.createChannel("general", topic = "Public", public = true, actorId = "erin", actorRole = "owner")
        chat.createChannel("secret-chan", project = "secret", public = true, actorId = "erin", actorRole = "owner")
        chat.createChannel(
            "priv-room",
            project = "alpha",
            owners = listOf("alice", "bob"),
            public = false,
            actorId = "erin",
            actorRole = "owner",
        )
        val dm = chatExt.openDm("alice", listOf("bob"), actorRole = "contributor")

        val imageStore = InMemoryImageStore()
        val images = ImagesRoutes(verifier, imageStore, accessControl = ac, chat = chat, backlog = backlog)
        application { routing { images.install(this) } }

        // 1. Public channel image
        val pubUp = client.post("/api/chat/channels/general/images") {
            cookie("__session", "alice")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, pubUp.status)
        val pubChatUrl = CoreJson.parseToJsonElement(pubUp.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, client.get(pubChatUrl) { cookie("__session", "erin") }.status)
        assertEquals(HttpStatusCode.OK, client.get(pubChatUrl) { cookie("__session", "charlie") }.status)
        assertEquals(HttpStatusCode.OK, client.get(pubChatUrl) { cookie("__session", "pub-bot") }.status)
        // Default user lacks CHANNELS_READ_PUBLIC -> 403
        assertEquals(HttpStatusCode.Forbidden, client.get(pubChatUrl) { cookie("__session", "guest") }.status)

        // 2. Public channel attached to a private project
        val secChanUp = client.post("/api/chat/channels/secret-chan/images") {
            cookie("__session", "alice")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, secChanUp.status)
        val secChanUrl = CoreJson.parseToJsonElement(secChanUp.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, client.get(secChanUrl) { cookie("__session", "erin") }.status)
        assertEquals(HttpStatusCode.OK, client.get(secChanUrl) { cookie("__session", "alice") }.status)
        assertEquals(HttpStatusCode.OK, client.get(secChanUrl) { cookie("__session", "sec-bot") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(secChanUrl) { cookie("__session", "charlie") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(secChanUrl) { cookie("__session", "pub-bot") }.status)

        // 3. Private channel inside a public project: ONLY channel members & owner (NOT other members of "alpha"!)
        val privUp = client.post("/api/chat/channels/priv-room/images") {
            cookie("__session", "alice")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, privUp.status)
        val privChatUrl = CoreJson.parseToJsonElement(privUp.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, client.get(privChatUrl) { cookie("__session", "alice") }.status)
        assertEquals(HttpStatusCode.OK, client.get(privChatUrl) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get(privChatUrl) { cookie("__session", "erin") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(privChatUrl) { cookie("__session", "charlie") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(privChatUrl) { cookie("__session", "pub-bot") }.status)

        // 4. DM image: ONLY DM participants (alice, bob) & owner (erin), denied to outsider (charlie)
        val dmUp = client.post("/api/chat/channels/${dm.id}/images") {
            cookie("__session", "alice")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, dmUp.status)
        val dmUrl = CoreJson.parseToJsonElement(dmUp.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, client.get(dmUrl) { cookie("__session", "alice") }.status)
        assertEquals(HttpStatusCode.OK, client.get(dmUrl) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get(dmUrl) { cookie("__session", "erin") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(dmUrl) { cookie("__session", "charlie") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(dmUrl) { cookie("__session", "pub-bot") }.status)
    }

    @Test
    fun legacyFilesBackfillOwnershipAndUnknownFilesFailClosedToOwnersOnly() = testApplication {
        val ac = testAccessControl()
        val backlogStore = InMemoryBacklogStore()
        val backlog = BacklogService(backlogStore, accessControl = ac)
        backlog.createProject("Alpha", "AL")
        backlog.createProject("Secret", "SEC")
        backlog.updateProject("secret", private = true)
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = ac)
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)
        val dm = chatExt.openDm("alice", listOf("bob"), actorRole = "contributor")

        val imageStore = InMemoryImageStore()
        // Pre-seed legacy files WITHOUT any FileMetadata sidecars:
        // 1. Referenced in a public project item
        imageStore.put("img/2026-publegacy.png", "image/png", validPng)
        backlogStore.saveItem(
            ItemRecord(id = "AL-1", project = "alpha", title = "Pub", bodyMd = "See ![shot](/img/2026-publegacy.png)"),
        )
        // 2. Referenced in a private project item
        imageStore.put("img/2026-seclegacy.png", "image/png", validPng)
        backlogStore.saveItem(
            ItemRecord(id = "SEC-1", project = "secret", title = "Sec", bodyMd = "See ![shot](/img/2026-seclegacy.png)"),
        )
        // 3. Legacy report file referenced in a private project item
        val legacyFileId = "0123456789abcdef0123456789abcdef"
        val legacyFileBytes = "legacy-secret-log".encodeToByteArray()
        imageStore.put("files/$legacyFileId/dump.log", "application/octet-stream", legacyFileBytes)
        backlogStore.saveItem(
            ItemRecord(
                id = "SEC-2",
                project = "secret",
                title = "Sec File",
                bodyMd = "- [dump.log](/api/files/$legacyFileId/dump.log)",
            ),
        )
        // 4. Referenced in a private DM message
        imageStore.put("img/2026-dmlegacy.png", "image/png", validPng)
        chat.postMessage(dm.id, "alice", "Look ![img](/api/chat/images/2026-dmlegacy.png)", actorRole = "contributor")
        // 5. Completely unknown / orphan legacy files with NO references anywhere
        imageStore.put("img/2026-orphan.png", "image/png", validPng)
        val orphanFileId = "fedcba9876543210fedcba9876543210"
        imageStore.put("files/$orphanFileId/unknown.bin", "application/octet-stream", "orphan".encodeToByteArray())

        val images = ImagesRoutes(verifier, imageStore, accessControl = ac, chat = chat, backlog = backlog)
        val reports = BugReportRoutes(verifier, backlog, imageStore, ac, chat = chat)
        application {
            routing {
                images.install(this)
                reports.install(this)
            }
        }

        // 1. Legacy public item image -> backfilled to alpha
        assertEquals(HttpStatusCode.OK, client.get("/img/2026-publegacy.png") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/img/2026-publegacy.png") { cookie("__session", "guest") }.status)
        assertEquals("alpha", imageStore.getMetadata("img/2026-publegacy.png")?.project)

        // 2. Legacy private item image -> backfilled to secret, denied to outsider
        assertEquals(HttpStatusCode.Forbidden, client.get("/img/2026-seclegacy.png") { cookie("__session", "bob") }.status)
        assertEquals("secret", imageStore.getMetadata("img/2026-seclegacy.png")?.project)
        assertEquals(HttpStatusCode.OK, client.get("/img/2026-seclegacy.png") { cookie("__session", "alice") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/img/2026-seclegacy.png") { cookie("__session", "erin") }.status)

        // 3. Legacy private /api/files attachment -> backfilled to secret, denied to outsider
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/files/$legacyFileId/dump.log") { cookie("__session", "bob") }.status)
        assertEquals("secret", imageStore.getMetadata("files/$legacyFileId/dump.log")?.project)
        assertContentEquals(
            legacyFileBytes,
            client.get("/api/files/$legacyFileId/dump.log") { cookie("__session", "alice") }.readRawBytes(),
        )

        // 4. Legacy DM image -> denied to outsider, allowed to DM member & owner, without advancing bob's read cursor
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/chat/images/2026-dmlegacy.png") { cookie("__session", "charlie") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/chat/images/2026-dmlegacy.png") { cookie("__session", "bob") }.status)
        assertEquals(0L, chatStore.getCursor(dm.id, "bob").lastReadSeq, "Backfill scan must not advance read cursor")
        assertEquals(dm.id, imageStore.getMetadata("img/2026-dmlegacy.png")?.channel)

        // 5. Unknown/orphan legacy image & file -> restricted to owners (Permission.ADMIN) ONLY
        assertEquals(HttpStatusCode.Forbidden, client.get("/img/2026-orphan.png") { cookie("__session", "alice") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/img/2026-orphan.png") { cookie("__session", "sec-bot") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/img/2026-orphan.png") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/img/2026-orphan.png") { cookie("__session", "erin") }.status)

        assertEquals(HttpStatusCode.Forbidden, client.get("/api/files/$orphanFileId/unknown.bin") { cookie("__session", "alice") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/files/$orphanFileId/unknown.bin") { cookie("__session", "sec-bot") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/files/$orphanFileId/unknown.bin") { cookie("__session", "erin") }.status)

        // 6. Legacy project icon path derived directly from path prefix
        imageStore.put("img/project-icons/secret.png", "image/png", validPng)
        assertEquals(
            FileAccessResult.FORBIDDEN,
            FileAccessPolicy.authorizeRead("bob", "contributor", "img/project-icons/secret.png", emptyList(), imageStore, ac, backlog),
        )
        assertEquals(
            FileAccessResult.ALLOWED,
            FileAccessPolicy.authorizeRead("alice", "contributor", "img/project-icons/secret.png", emptyList(), imageStore, ac, backlog),
        )
    }

    @Test
    fun unapprovedReportAttachmentsStayHiddenUntilApproved() = testApplication {
        val ac = testAccessControl()
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Alpha", "AL")
        val imageStore = InMemoryImageStore()
        val reports = BugReportRoutes(verifier, backlog, imageStore, ac)
        val images = ImagesRoutes(verifier, imageStore, accessControl = ac, backlog = backlog)
        application {
            routing {
                reports.install(this)
                images.install(this)
            }
        }

        val stageResp = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            header("X-Forwarded-For", "198.51.100.2")
            setBody("""{"project":"alpha","title":"Anon report"}""")
        }
        val token = CoreJson.parseToJsonElement(stageResp.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        client.post("/api/reports/stage/$token/files?name=diag.txt") { setBody("diag".encodeToByteArray()) }
        client.post("/api/reports/stage/$token/screenshot") { setBody(validPng) }
        val submitResp = client.post("/api/reports/stage/$token/submit") {
            contentType(ContentType.Application.Json)
            header("X-Forwarded-For", "198.51.100.2")
            setBody("""{"type":"bug"}""")
        }
        assertEquals(HttpStatusCode.Created, submitResp.status)
        val itemId = CoreJson.parseToJsonElement(submitResp.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
        val body = backlog.getItem("alpha", itemId).bodyMd
        val fileUrl = Regex("""\((/api/files/[0-9a-f]{32}/diag\.txt)\)""").find(body)!!.groupValues[1]
        val shotUrl = Regex("""\((/img/2026-[0-9a-f]{32}\.png)\)""").find(body)!!.groupValues[1]

        // Unapproved: hidden (404) from regular member, visible (200) to owner
        assertEquals(HttpStatusCode.NotFound, client.get(fileUrl) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get(shotUrl) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get(fileUrl) { cookie("__session", "erin") }.status)
        assertEquals(HttpStatusCode.OK, client.get(shotUrl) { cookie("__session", "erin") }.status)

        // Approved: readable by member, still forbidden for default role (no BACKLOG_READ)
        backlog.approveItem("alpha", itemId, "erin", actorRole = "owner")
        assertEquals(HttpStatusCode.OK, client.get(fileUrl) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get(shotUrl) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(fileUrl) { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(shotUrl) { cookie("__session", "guest") }.status)
    }

    @Test
    fun wikiSpaceImagesEnforcePublicAndPrivateWikiPermissions() = testApplication {
        val ac = testAccessControl()
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Alpha", "AL")
        backlog.createProject("Secret", "SEC")
        backlog.updateProject("secret", private = true)
        val wiki = WikiService(InMemoryWikiStore())
        val imageStore = InMemoryImageStore()
        val images = ImagesRoutes(verifier, imageStore, accessControl = ac, backlog = backlog, wiki = wiki)
        application { routing { images.install(this) } }

        val pubWikiUp = client.post("/api/images?space=alpha&wiki_path=public/intro") {
            cookie("__session", "alice")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, pubWikiUp.status)
        val pubWikiUrl = CoreJson.parseToJsonElement(pubWikiUp.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content
        // Default role has WIKI_READ_PUBLIC -> allowed on public/ wiki page
        assertEquals(HttpStatusCode.OK, client.get(pubWikiUrl) { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(pubWikiUrl) { cookie("__session", "noread") }.status)

        val privWikiUp = client.post("/api/images?space=alpha&wiki_path=internal/design") {
            cookie("__session", "alice")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, privWikiUp.status)
        val privWikiUrl = CoreJson.parseToJsonElement(privWikiUp.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content
        // Internal wiki page requires WIKI_READ_PRIVATE -> member OK, guest 403
        assertEquals(HttpStatusCode.OK, client.get(privWikiUrl) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get(privWikiUrl) { cookie("__session", "guest") }.status)
        assertTrue(client.get(privWikiUrl) { cookie("__session", "bob") }.bodyAsBytes().contentEquals(validPng))
    }

    @Test
    fun waitingItemNamingExistingPictureDoesNotHideItFromOthers() = testApplication {
        val ac = testAccessControl()
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Alpha", "AL")
        val imageStore = InMemoryImageStore()
        val images = ImagesRoutes(verifier, imageStore, accessControl = ac, backlog = backlog)
        application { routing { images.install(this) } }

        // 1. Trusted member uploads an existing project picture.
        val trustedUp = client.post("/api/images?project=alpha") {
            cookie("__session", "alice")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, trustedUp.status)
        val trustedUrl = CoreJson.parseToJsonElement(trustedUp.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content

        // 2. Legacy unscoped picture referenced by an approved item.
        val legacyPath = "img/2026-legacy123456.png"
        imageStore.put(legacyPath, "image/png", validPng)
        backlog.createItem(
            project = "alpha",
            title = "Approved item using legacy pic",
            actorId = "alice",
            bodyMd = "See ![legacy](/img/2026-legacy123456.png)",
            actorRole = "contributor",
        )

        // 3. Untrusted user uploads their own picture and puts both existing pictures + their own into a waiting item.
        val guestUp = client.post("/api/images?project=alpha") {
            cookie("__session", "guest")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, guestUp.status)
        val guestUrl = CoreJson.parseToJsonElement(guestUp.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content
        backlog.createItem(
            project = "alpha",
            title = "Waiting report referencing existing pictures",
            actorId = "guest",
            bodyMd = "Existing: $trustedUrl and /img/2026-legacy123456.png and mine: $guestUrl",
            actorRole = "default",
        )

        // Existing trusted and legacy approved pictures MUST stay visible to bob (regular contributor).
        assertEquals(HttpStatusCode.OK, client.get(trustedUrl) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/img/2026-legacy123456.png") { cookie("__session", "bob") }.status)
        // Untrusted user's own unapproved picture stays hidden (404) from bob, visible to guest (uploader) & erin (owner).
        assertEquals(HttpStatusCode.NotFound, client.get(guestUrl) { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get(guestUrl) { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.OK, client.get(guestUrl) { cookie("__session", "erin") }.status)
    }

    @Test
    fun aPictureThatOnlyWaitingItemsShowIsNotOpenedByLookingAtIt() = testApplication {
        val store = InMemoryImageStore()
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                roles = AccessConfig.DEFAULT.roles + ("reviewer" to setOf(Permission.PROJECTS_READ, Permission.BACKLOG_READ, Permission.ITEMS_READ_UNAPPROVED)),
                actors = mapOf("alice" to listOf("reviewer")),
            ),
        )
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Alpha", "AL")
        application { routing { ImagesRoutes(verifier, store, accessControl = ac, backlog = backlog).install(this) } }
        store.put("img/2026-waiting123456.png", "image/png", validPng)
        repeat(2) {
            backlog.createItem("alpha", "Waiting $it", bodyMd = "/img/2026-waiting123456.png", actorId = "guest", actorRole = "default")
        }

        suspend fun seenBy(who: String) = client.get("/img/2026-waiting123456.png") { cookie("__session", who) }.status
        assertEquals(HttpStatusCode.NotFound, seenBy("bob"))
        assertEquals(HttpStatusCode.OK, seenBy("alice"))
        assertEquals(HttpStatusCode.NotFound, seenBy("bob"))
    }
}
