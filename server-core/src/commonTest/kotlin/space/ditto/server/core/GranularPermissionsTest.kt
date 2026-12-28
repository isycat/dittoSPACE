package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.auth.AccessConfig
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
import space.ditto.server.core.git.DataRepoSetupRoutes
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitHubEventsAppStore
import space.ditto.server.core.git.GitHubSyncRoutes
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.subscriptions.InMemorySubscriptionStore
import space.ditto.server.core.subscriptions.SubscriptionRoutes
import space.ditto.server.core.subscriptions.SubscriptionService
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiRoutes
import space.ditto.server.core.wiki.WikiService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GranularPermissionsTest {

    private fun memberVerifier(vararg members: Member): SessionVerifier {
        val byId = members.associateBy { it.id }
        return SessionVerifier { tok -> byId[tok]?.let { MemberPrincipal(it) } }
    }

    @Test
    fun backlogProjectAndWikiGranularPermissionsAreEnforced() = testApplication {
        val owner = Member(id = "owner1", name = "Owner", role = "owner")
        val itemsWriter = Member(id = "items_writer", name = "Items Writer", role = "items_writer")
        val itemsDeleter = Member(id = "items_deleter", name = "Items Deleter", role = "items_deleter")
        val prefixWriter = Member(id = "prefix_writer", name = "Prefix Writer", role = "prefix_writer")
        val projWriter = Member(id = "proj_writer", name = "Proj Writer", role = "proj_writer")
        val projVis = Member(id = "proj_vis", name = "Proj Vis", role = "proj_vis")
        val projIcon = Member(id = "proj_icon", name = "Proj Icon", role = "proj_icon")
        val wikiWriter = Member(id = "wiki_writer", name = "Wiki Writer", role = "wiki_writer")
        val wikiMover = Member(id = "wiki_mover", name = "Wiki Mover", role = "wiki_mover")
        val wikiDeleter = Member(id = "wiki_deleter", name = "Wiki Deleter", role = "wiki_deleter")

        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                roles = AccessConfig.DEFAULT.roles + mapOf(
                    "items_writer" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.PROJECTS_READ, Permission.ITEMS_WRITE),
                    "items_deleter" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.PROJECTS_READ, Permission.ITEMS_DELETE),
                    "prefix_writer" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.PROJECTS_READ, Permission.ITEMS_PREFIX_WRITE),
                    "proj_writer" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.PROJECTS_WRITE),
                    "proj_vis" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.PROJECTS_VISIBILITY),
                    "proj_icon" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.PROJECT_ICON_WRITE),
                    "wiki_writer" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.PROJECTS_READ, Permission.WIKI_WRITE),
                    "wiki_mover" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.PROJECTS_READ, Permission.WIKI_MOVE),
                    "wiki_deleter" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.PROJECTS_READ, Permission.WIKI_DELETE),
                ),
            ),
        )
        val verifier = memberVerifier(
            owner, itemsWriter, itemsDeleter, prefixWriter,
            projWriter, projVis, projIcon,
            wikiWriter, wikiMover, wikiDeleter,
        )
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Alpha", "AL")
        val i1 = backlog.createItem("alpha", "Item 1", "owner1", actorRole = "owner")
        val i2 = backlog.createItem("alpha", "Item 2", "owner1", actorRole = "owner")
        val i3 = backlog.createItem("alpha", "Item 3", "owner1", actorRole = "owner")
        val i4 = backlog.createItem("alpha", "Item 4", "owner1", actorRole = "owner")

        val wiki = WikiService(InMemoryWikiStore())
        wiki.putPage("alpha", "doc-a", "# Doc A", "owner1")
        wiki.putPage("alpha", "doc-b", "# Doc B", "owner1")
        wiki.putPage("alpha", "doc-c", "# Doc C", "owner1")

        application {
            routing {
                BacklogRoutes(verifier, backlog, ac).install(this)
                WikiRoutes(verifier, wiki, ac, backlog).install(this)
            }
        }

        // 1. ITEMS_DELETE: ITEMS_WRITE alone denied, ITEMS_DELETE allowed, ADMIN allowed
        val delDenied = client.delete("/api/items/alpha/${i1.id}") {
            cookie("__session", "items_writer")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, delDenied.status)
        assertTrue(delDenied.bodyAsText().contains("ITEMS_DELETE"))

        val delAllowed = client.delete("/api/items/alpha/${i1.id}") {
            cookie("__session", "items_deleter")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delAllowed.status)

        val delAdmin = client.delete("/api/items/alpha/${i2.id}") {
            cookie("__session", "owner1")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delAdmin.status)

        // 2. ITEMS_PREFIX_WRITE: ITEMS_WRITE alone denied, ITEMS_PREFIX_WRITE allowed, ADMIN allowed
        val migDenied = client.post("/api/items/alpha/${i3.id}/migrate") {
            cookie("__session", "items_writer")
            contentType(ContentType.Application.Json)
            setBody("""{"prefix":"AL-HAND"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, migDenied.status)
        assertTrue(migDenied.bodyAsText().contains("ITEMS_PREFIX_WRITE"))

        val migAllowed = client.post("/api/items/alpha/${i3.id}/migrate") {
            cookie("__session", "prefix_writer")
            contentType(ContentType.Application.Json)
            setBody("""{"prefix":"AL-HAND"}""")
        }
        assertEquals(HttpStatusCode.OK, migAllowed.status)
        assertEquals("AL-HAND-1", CoreJson.parseToJsonElement(migAllowed.bodyAsText()).jsonObject["id"]?.jsonPrimitive?.content)

        val migAdmin = client.post("/api/items/alpha/${i4.id}/migrate") {
            cookie("__session", "owner1")
            contentType(ContentType.Application.Json)
            setBody("""{"prefix":"AL-ADM"}""")
        }
        assertEquals(HttpStatusCode.OK, migAdmin.status)

        // 3. PROJECTS_WRITE: ITEMS_WRITE denied; PROJECTS_WRITE creates public project and edits fields, but NOT private or icon
        val createDenied = client.post("/api/projects") {
            cookie("__session", "items_writer")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Beta","key":"BT"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, createDenied.status)
        assertTrue(createDenied.bodyAsText().contains("PROJECTS_WRITE"))

        val createPublicOk = client.post("/api/projects") {
            cookie("__session", "proj_writer")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Beta","key":"BT"}""")
        }
        assertEquals(HttpStatusCode.Created, createPublicOk.status)

        val createPrivDenied = client.post("/api/projects") {
            cookie("__session", "proj_writer")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"SecretBeta","key":"SB","private":true}""")
        }
        assertEquals(HttpStatusCode.Forbidden, createPrivDenied.status)
        assertTrue(createPrivDenied.bodyAsText().contains("PROJECTS_VISIBILITY"))

        val patchNameOk = client.patch("/api/projects/beta") {
            cookie("__session", "proj_writer")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Beta Renamed","description":"Updated"}""")
        }
        assertEquals(HttpStatusCode.OK, patchNameOk.status)

        // 4. PROJECTS_VISIBILITY: PROJECTS_WRITE denied on private toggle; PROJECTS_VISIBILITY allowed on private toggle, denied on name
        val patchPrivDenied = client.patch("/api/projects/beta") {
            cookie("__session", "proj_writer")
            contentType(ContentType.Application.Json)
            setBody("""{"private":true}""")
        }
        assertEquals(HttpStatusCode.Forbidden, patchPrivDenied.status)
        assertTrue(patchPrivDenied.bodyAsText().contains("PROJECTS_VISIBILITY"))

        val patchPrivOk = client.patch("/api/projects/beta") {
            cookie("__session", "proj_vis")
            contentType(ContentType.Application.Json)
            setBody("""{"private":true}""")
        }
        assertEquals(HttpStatusCode.OK, patchPrivOk.status)
        assertEquals(true, CoreJson.parseToJsonElement(patchPrivOk.bodyAsText()).jsonObject["private"]?.jsonPrimitive?.booleanOrNull)

        val visNameDenied = client.patch("/api/projects/beta") {
            cookie("__session", "proj_vis")
            contentType(ContentType.Application.Json)
            setBody("""{"private":false,"name":"Sneaky"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, visNameDenied.status)
        assertTrue(visNameDenied.bodyAsText().contains("PROJECTS_WRITE"))

        // 5. PROJECT_ICON_WRITE: PROJECTS_WRITE denied on icon change; PROJECT_ICON_WRITE allowed on icon/icon_value, denied on name
        val patchIconDenied = client.patch("/api/projects/alpha") {
            cookie("__session", "proj_writer")
            contentType(ContentType.Application.Json)
            setBody("""{"icon":"🚀"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, patchIconDenied.status)
        assertTrue(patchIconDenied.bodyAsText().contains("PROJECT_ICON_WRITE"))

        val patchIconOk = client.patch("/api/projects/alpha") {
            cookie("__session", "proj_icon")
            contentType(ContentType.Application.Json)
            setBody("""{"icon":"🚀"}""")
        }
        assertEquals(HttpStatusCode.OK, patchIconOk.status)
        assertEquals("🚀", CoreJson.parseToJsonElement(patchIconOk.bodyAsText()).jsonObject["icon"]?.jsonPrimitive?.content)

        val patchIconKindOk = client.patch("/api/projects/alpha") {
            cookie("__session", "proj_icon")
            contentType(ContentType.Application.Json)
            setBody("""{"icon_kind":"emoji","icon_value":"⚡"}""")
        }
        assertEquals(HttpStatusCode.OK, patchIconKindOk.status)
        assertEquals("⚡", CoreJson.parseToJsonElement(patchIconKindOk.bodyAsText()).jsonObject["icon"]?.jsonPrimitive?.content)

        val iconAndNameDenied = client.patch("/api/projects/alpha") {
            cookie("__session", "proj_icon")
            contentType(ContentType.Application.Json)
            setBody("""{"icon":"✨","name":"Renamed"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, iconAndNameDenied.status)
        assertTrue(iconAndNameDenied.bodyAsText().contains("PROJECTS_WRITE"))

        // 6. WIKI_MOVE and WIKI_DELETE: WIKI_WRITE alone denied; dedicated permission allowed; ADMIN allowed
        val moveDenied = client.post("/api/wiki/alpha/move") {
            cookie("__session", "wiki_writer")
            contentType(ContentType.Application.Json)
            setBody("""{"path":"doc-a","new_path":"doc-a-moved"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, moveDenied.status)
        assertTrue(moveDenied.bodyAsText().contains("WIKI_MOVE"))

        val moveOk = client.post("/api/wiki/alpha/move") {
            cookie("__session", "wiki_mover")
            contentType(ContentType.Application.Json)
            setBody("""{"path":"doc-a","new_path":"doc-a-moved"}""")
        }
        assertEquals(HttpStatusCode.OK, moveOk.status)

        val wikiDelDenied = client.delete("/api/wiki/alpha/pages/doc-b") {
            cookie("__session", "wiki_writer")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, wikiDelDenied.status)
        assertTrue(wikiDelDenied.bodyAsText().contains("WIKI_DELETE"))

        val wikiDelOk = client.delete("/api/wiki/alpha/pages/doc-b") {
            cookie("__session", "wiki_deleter")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, wikiDelOk.status)

        val wikiDelAdmin = client.delete("/api/wiki/alpha/pages/doc-c") {
            cookie("__session", "owner1")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, wikiDelAdmin.status)

        // WIKI_WRITE stays allowed for page edits
        val wikiPutOk = client.put("/api/wiki/alpha/pages/doc-new") {
            cookie("__session", "wiki_writer")
            contentType(ContentType.Application.Json)
            setBody("""{"body_md":"# New page"}""")
        }
        assertEquals(HttpStatusCode.OK, wikiPutOk.status)
    }

    @Test
    fun chatAnnouncementsSubscriptionsAndGithubGranularPermissionsAreEnforced() = testApplication {
        val owner = Member(id = "owner1", name = "Owner", role = "owner")
        val poster = Member(id = "poster", name = "Poster", role = "poster")
        val announcer = Member(id = "announcer", name = "Announcer", role = "announcer")
        val chCreator = Member(id = "ch_creator", name = "Ch Creator", role = "ch_creator")
        val topicMgr = Member(id = "topic_mgr", name = "Topic Mgr", role = "topic_mgr")
        val pinner = Member(id = "pinner", name = "Pinner", role = "pinner")
        val chDeleter = Member(id = "ch_deleter", name = "Ch Deleter", role = "ch_deleter")
        val ownersMgr = Member(id = "owners_mgr", name = "Owners Mgr", role = "owners_mgr")
        val msgDeleter = Member(id = "msg_deleter", name = "Msg Deleter", role = "msg_deleter")
        val subMgr = Member(id = "sub_mgr", name = "Sub Mgr", role = "sub_mgr")
        val srcWriter = Member(id = "src_writer", name = "Src Writer", role = "src_writer")
        val ghAdmin = Member(id = "gh_admin", name = "GH Admin", role = "gh_admin")
        val plainMember = Member(id = "bob", name = "Bob", role = "contributor")

        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                roles = AccessConfig.DEFAULT.roles + mapOf(
                    "poster" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.CHANNELS_READ_PUBLIC, Permission.CHANNELS_POST_PUBLIC),
                    "announcer" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.ANNOUNCEMENTS_SEND),
                    "ch_creator" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.CHANNELS_CREATE_PUBLIC),
                    "topic_mgr" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.CHANNELS_TOPIC_WRITE),
                    "pinner" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.CHANNELS_PIN),
                    "ch_deleter" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.CHANNELS_DELETE),
                    "owners_mgr" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.CHANNELS_OWNERS_WRITE),
                    "msg_deleter" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.MESSAGES_DELETE_OTHERS),
                    "sub_mgr" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.SUBSCRIPTIONS_MANAGE),
                    "src_writer" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.SOURCES_WRITE),
                    "gh_admin" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.GITHUB_ADMIN),
                ),
            ),
        )
        val allMembers = listOf(
            owner, poster, announcer, chCreator, topicMgr, pinner,
            chDeleter, ownersMgr, msgDeleter, subMgr, srcWriter, ghAdmin, plainMember,
        )
        val verifier = memberVerifier(*allMembers.toTypedArray())

        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = ac)
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)
        chat.createChannel("general", owners = listOf("owner1"), actorId = "owner1", actorRole = "owner")
        chat.createChannel("temp-a", owners = listOf("owner1"), actorId = "owner1", actorRole = "owner")
        chat.createChannel("temp-b", owners = listOf("owner1"), actorId = "owner1", actorRole = "owner")
        val ownerMsg1 = chat.postMessage("general", "owner1", "Hello 1", actorRole = "owner")
        val ownerMsg2 = chat.postMessage("general", "owner1", "Hello 2", actorRole = "owner")

        val subService = SubscriptionService(InMemorySubscriptionStore(), chat, accessControl = ac, members = { allMembers })

        val mockHttp = HttpClient(MockEngine {
            respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        })
        val fakeToken = object : TokenProvider { override suspend fun accessToken(): String = "tok" }
        val evStore = GitHubEventsAppStore(mockHttp, "projects/p/secrets/s", fakeToken)
        val ghClient = GitHubClient(mockHttp, "org", "data", tokenProvider = { "tok" })
        val ghSyncRoutes = GitHubSyncRoutes(
            verifier = verifier,
            publicOrigin = "https://space.example",
            accessControl = ac,
            http = mockHttp,
            eventsAppStore = evStore,
            git = GitWorker(retryDelays = emptyList()),
        )
        val setupRoutes = DataRepoSetupRoutes(
            verifier = verifier,
            accessControl = ac,
            http = mockHttp,
            store = evStore,
            gh = ghClient,
            dataRepo = "org/data",
            publicOrigin = "https://space.example",
            firstOwner = owner,
            firstProject = null,
        )

        application {
            routing {
                ChatRoutes(verifier, chat, chatExt, ac).install(this)
                SubscriptionRoutes(verifier, subService, "https://space.example").install(this)
                ghSyncRoutes.install(this)
                setupRoutes.install(this)
            }
        }

        // 1. ANNOUNCEMENTS_SEND
        val annDenied = client.post("/api/announcements") {
            cookie("__session", "poster")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"hello","recipients":["owner1"]}""")
        }
        assertEquals(HttpStatusCode.Forbidden, annDenied.status)
        assertTrue(annDenied.bodyAsText().contains("ANNOUNCEMENTS_SEND"))

        val annOk = client.post("/api/announcements") {
            cookie("__session", "announcer")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"hello","recipients":["owner1"]}""")
        }
        assertEquals(HttpStatusCode.Created, annOk.status)
        val annOkJson = CoreJson.parseToJsonElement(annOk.bodyAsText()).jsonObject
        val firstReceipt = annOkJson["receipts"]!!.jsonArray.single().jsonObject
        assertEquals("owner1", firstReceipt["user"]?.jsonPrimitive?.content)
        assertEquals("owner1", firstReceipt["target"]?.jsonPrimitive?.content)
        assertEquals("delivered", firstReceipt["state"]?.jsonPrimitive?.content)

        // 2. CHANNELS_CREATE_PUBLIC
        val createChDenied = client.post("/api/chat/channels") {
            cookie("__session", "poster")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"pub-room","public":true}""")
        }
        assertEquals(HttpStatusCode.Forbidden, createChDenied.status)
        assertTrue(createChDenied.bodyAsText().contains("CHANNELS_CREATE_PUBLIC"))

        val createChOk = client.post("/api/chat/channels") {
            cookie("__session", "ch_creator")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"pub-room","public":true}""")
        }
        assertEquals(HttpStatusCode.Created, createChOk.status)

        // 3. CHANNELS_TOPIC_WRITE
        val topicDenied = client.patch("/api/chat/channels/general") {
            cookie("__session", "poster")
            contentType(ContentType.Application.Json)
            setBody("""{"topic":"Hijack"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, topicDenied.status)
        assertTrue(topicDenied.bodyAsText().contains("CHANNELS_TOPIC_WRITE"))

        val topicOk = client.patch("/api/chat/channels/general") {
            cookie("__session", "topic_mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"topic":"Official topic"}""")
        }
        assertEquals(HttpStatusCode.OK, topicOk.status)
        assertEquals("Official topic", CoreJson.parseToJsonElement(topicOk.bodyAsText()).jsonObject["topic"]?.jsonPrimitive?.content)

        // 4. CHANNELS_PIN
        val pinDenied = client.post("/api/chat/channels/general/pins") {
            cookie("__session", "poster")
            contentType(ContentType.Application.Json)
            setBody("""{"seq":${ownerMsg1.seq},"pin":true}""")
        }
        assertEquals(HttpStatusCode.Forbidden, pinDenied.status)
        assertTrue(pinDenied.bodyAsText().contains("CHANNELS_PIN"))

        val pinOk = client.post("/api/chat/channels/general/pins") {
            cookie("__session", "pinner")
            contentType(ContentType.Application.Json)
            setBody("""{"seq":${ownerMsg1.seq},"pin":true}""")
        }
        assertEquals(HttpStatusCode.OK, pinOk.status)

        // 5. CHANNELS_DELETE
        val delChDenied = client.delete("/api/chat/channels/temp-a") {
            cookie("__session", "poster")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, delChDenied.status)
        assertTrue(delChDenied.bodyAsText().contains("CHANNELS_DELETE"))

        val delChOk = client.delete("/api/chat/channels/temp-a") {
            cookie("__session", "ch_deleter")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delChOk.status)

        val delChAdmin = client.delete("/api/chat/channels/temp-b") {
            cookie("__session", "owner1")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delChAdmin.status)

        // 6. CHANNELS_OWNERS_WRITE
        val ownersDenied = client.patch("/api/chat/channels/general") {
            cookie("__session", "poster")
            contentType(ContentType.Application.Json)
            setBody("""{"owners":["poster"]}""")
        }
        assertEquals(HttpStatusCode.Forbidden, ownersDenied.status)
        assertTrue(ownersDenied.bodyAsText().contains("CHANNELS_OWNERS_WRITE"))

        val ownersOk = client.patch("/api/chat/channels/general") {
            cookie("__session", "owners_mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"owners":["owner1","bob"]}""")
        }
        assertEquals(HttpStatusCode.OK, ownersOk.status)
        assertEquals(
            listOf("owner1", "bob"),
            CoreJson.parseToJsonElement(ownersOk.bodyAsText()).jsonObject["owners"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        // 7. MESSAGES_DELETE_OTHERS
        val delOtherDenied = client.delete("/api/chat/channels/general/messages/${ownerMsg1.seq}") {
            cookie("__session", "poster")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, delOtherDenied.status)
        assertTrue(delOtherDenied.bodyAsText().contains("MESSAGES_DELETE_OTHERS"))

        val delOtherOk = client.delete("/api/chat/channels/general/messages/${ownerMsg1.seq}") {
            cookie("__session", "msg_deleter")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delOtherOk.status)

        val delOtherAdmin = client.delete("/api/chat/channels/general/messages/${ownerMsg2.seq}") {
            cookie("__session", "owner1")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delOtherAdmin.status)

        // 8. SOURCES_WRITE & SUBSCRIPTIONS_MANAGE
        val addSrcDenied = client.post("/api/sources") {
            cookie("__session", "sub_mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"builds","description":"CI"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, addSrcDenied.status)
        assertTrue(addSrcDenied.bodyAsText().contains("SOURCES_WRITE"))

        val addSrcOk = client.post("/api/sources") {
            cookie("__session", "src_writer")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"builds","description":"CI"}""")
        }
        assertEquals(HttpStatusCode.Created, addSrcOk.status)

        val renewDenied = client.post("/api/sources/builds/secret") {
            cookie("__session", "poster")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, renewDenied.status)
        assertEquals(
            HttpStatusCode.OK,
            client.post("/api/sources/builds/secret") {
                cookie("__session", "src_writer")
                contentType(ContentType.Application.Json)
            }.status,
        )

        val subDenied = client.put("/api/chat/channels/general/subscriptions") {
            cookie("__session", "poster")
            contentType(ContentType.Application.Json)
            setBody("""{"source":"builds","package":"org.example:app"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, subDenied.status)
        assertTrue(subDenied.bodyAsText().contains("SUBSCRIPTIONS_MANAGE"))

        val subOk = client.put("/api/chat/channels/general/subscriptions") {
            cookie("__session", "sub_mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"source":"builds","package":"org.example:app"}""")
        }
        assertEquals(HttpStatusCode.OK, subOk.status)

        val unsubDenied = client.delete("/api/chat/channels/general/subscriptions?source=builds&package=org.example:app") {
            cookie("__session", "poster")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, unsubDenied.status)

        val unsubOk = client.delete("/api/chat/channels/general/subscriptions?source=builds&package=org.example:app") {
            cookie("__session", "sub_mgr")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, unsubOk.status)

        assertEquals(
            HttpStatusCode.Forbidden,
            client.delete("/api/sources/builds") {
                cookie("__session", "poster")
                contentType(ContentType.Application.Json)
            }.status,
        )
        assertEquals(
            HttpStatusCode.OK,
            client.delete("/api/sources/builds") {
                cookie("__session", "src_writer")
                contentType(ContentType.Application.Json)
            }.status,
        )

        // 9. GITHUB_ADMIN
        assertEquals(HttpStatusCode.Forbidden, client.post("/api/github/resync") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }.status)
        val resyncOk = client.post("/api/github/resync") {
            cookie("__session", "gh_admin")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.OK, resyncOk.status)

        assertEquals(HttpStatusCode.Forbidden, client.get("/github/app-manifest/start") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/github/app-manifest/start") { cookie("__session", "gh_admin") }.status)

        assertEquals(HttpStatusCode.Forbidden, client.get("/github/setup") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/github/setup") { cookie("__session", "gh_admin") }.status)
    }

    @Test
    fun staysAsIsRulesAndV1VsV2YamlBackwardCompatibilityWork() = testApplication {
        val owner = Member(id = "owner1", name = "Owner", role = "owner")
        val alice = Member(id = "alice", name = "Alice", role = "contributor")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")
        val verifier = memberVerifier(owner, alice, bob)
        val ac = AccessControl()
        val store = InMemoryChatStore()
        val chat = ChatService(store, accessControl = ac)
        chat.createChannel("team", owners = listOf("alice"), actorId = "owner1", actorRole = "owner")
        val aliceMsg = chat.postMessage("team", "alice", "My own note", actorRole = "contributor")
        val ownerMsg = chat.postMessage("team", "owner1", "Owner note", actorRole = "owner")

        application {
            routing {
                ChatRoutes(verifier, chat, accessControl = ac).install(this)
            }
        }

        // 1. Own message delete stays allowed without MESSAGES_DELETE_OTHERS; other's message denied
        assertEquals(
            HttpStatusCode.OK,
            client.delete("/api/chat/channels/team/messages/${aliceMsg.seq}") {
                cookie("__session", "alice")
                contentType(ContentType.Application.Json)
            }.status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            client.delete("/api/chat/channels/team/messages/${ownerMsg.seq}") {
                cookie("__session", "alice")
                contentType(ContentType.Application.Json)
            }.status,
        )

        // 2. Channel owner can edit their own channel's owners without CHANNELS_OWNERS_WRITE; non-owner denied
        val ownerEditOk = client.patch("/api/chat/channels/team") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"owners":["alice","bob"]}""")
        }
        assertEquals(HttpStatusCode.OK, ownerEditOk.status)

        // After removing bob, bob (non-owner) is denied
        client.patch("/api/chat/channels/team") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"owners":["alice"]}""")
        }
        val nonOwnerEditDenied = client.patch("/api/chat/channels/team") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"owners":["bob"]}""")
        }
        assertEquals(HttpStatusCode.Forbidden, nonOwnerEditDenied.status)

        // 3. v1 config/access.yaml backward compatibility auto-grants split permissions; v2 respects unchecked ones
        val v1Yaml = """
            roles:
              legacy_member: [WIKI_WRITE, CHANNELS_POST_PUBLIC]
              owner: [ADMIN]
        """.trimIndent()
        val v1Cfg = AccessControl.parseAccessYaml(v1Yaml)
        val v1Perms = v1Cfg.roles["legacy_member"].orEmpty()
        assertTrue(Permission.WIKI_MOVE in v1Perms)
        assertTrue(Permission.CHANNELS_CREATE_PUBLIC in v1Perms)
        assertTrue(Permission.CHANNELS_TOPIC_WRITE in v1Perms)
        assertTrue(Permission.CHANNELS_PIN in v1Perms)
        assertTrue(Permission.SUBSCRIPTIONS_MANAGE in v1Perms)
        // High-impact permissions are NOT auto-granted in v1 migration
        assertFalse(Permission.WIKI_DELETE in v1Perms)
        assertFalse(Permission.CHANNELS_DELETE in v1Perms)
        assertFalse(Permission.ANNOUNCEMENTS_SEND in v1Perms)

        val v2Yaml = """
            version: 2
            roles:
              strict_member: [WIKI_WRITE, CHANNELS_POST_PUBLIC]
              owner: [ADMIN]
        """.trimIndent()
        val v2Cfg = AccessControl.parseAccessYaml(v2Yaml)
        val v2Perms = v2Cfg.roles["strict_member"].orEmpty()
        assertFalse(Permission.WIKI_MOVE in v2Perms)
        assertFalse(Permission.CHANNELS_CREATE_PUBLIC in v2Perms)
        assertFalse(Permission.CHANNELS_TOPIC_WRITE in v2Perms)
        assertFalse(Permission.CHANNELS_PIN in v2Perms)
        assertFalse(Permission.SUBSCRIPTIONS_MANAGE in v2Perms)

        // renderAccessYaml emits version: 3
        val rendered = AccessControl.renderAccessYaml(v2Cfg)
        assertTrue(rendered.lineSequence().first().trim() == "version: 3")
        val reparsed = AccessControl.parseAccessYaml(rendered)
        assertFalse(Permission.WIKI_MOVE in reparsed.roles["strict_member"].orEmpty())
    }

    @Test
    fun putAccessEscalationGuardPreventsUnheldGrantsRevokesAndSelfRoleChange() = testApplication {
        val owner = Member(id = "owner1", name = "Owner", role = "owner")
        val mgr = Member(id = "mgr", name = "Manager", role = "access_mgr")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")

        val initialRoles = AccessConfig.DEFAULT.roles + mapOf(
            "access_mgr" to setOf(
                Permission.ITEMS_CREATE_APPROVED,
                Permission.ACCESS_WRITE,
                Permission.PROJECTS_READ,
                Permission.BACKLOG_READ,
                Permission.ITEMS_WRITE,
            ),
            "deleter" to setOf(
                Permission.PROJECTS_READ,
                Permission.ITEMS_DELETE,
            ),
            "reader" to setOf(
                Permission.PROJECTS_READ,
            ),
        )
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                roles = initialRoles,
                actors = mapOf("mgr" to listOf("access_mgr"), "bob" to listOf("reader")),
            ),
            membersProvider = { listOf(owner, mgr, bob) },
        )
        val verifier = memberVerifier(owner, mgr, bob)
        application { routing { ac.install(this, verifier) } }

        // 1. Non-admin with ACCESS_WRITE CANNOT grant unheld ADMIN to a role
        val grantAdmin = client.put("/api/access") {
            cookie("__session", "mgr")
            contentType(ContentType.Application.Json)
            setBody(
                CoreJson.encodeToString(
                    buildJsonObject {
                        put(
                            "roles",
                            AccessControl.encodeConfigJson(
                                ac.config().copy(roles = ac.config().roles + ("reader" to setOf(Permission.PROJECTS_READ, Permission.ADMIN))),
                            )["roles"]!!,
                        )
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.Forbidden, grantAdmin.status)
        assertEquals("privilege_escalation", CoreJson.parseToJsonElement(grantAdmin.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content)

        // 2. Non-admin CANNOT grant unheld ITEMS_DELETE to a role
        val grantDelete = client.put("/api/access") {
            cookie("__session", "mgr")
            contentType(ContentType.Application.Json)
            setBody(
                CoreJson.encodeToString(
                    buildJsonObject {
                        put(
                            "roles",
                            AccessControl.encodeConfigJson(
                                ac.config().copy(roles = ac.config().roles + ("reader" to setOf(Permission.PROJECTS_READ, Permission.ITEMS_DELETE))),
                            )["roles"]!!,
                        )
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.Forbidden, grantDelete.status)
        assertEquals("privilege_escalation", CoreJson.parseToJsonElement(grantDelete.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content)

        // 3. Non-admin CANNOT revoke unheld ITEMS_DELETE from a role that holds it
        val revokeDelete = client.put("/api/access") {
            cookie("__session", "mgr")
            contentType(ContentType.Application.Json)
            setBody(
                CoreJson.encodeToString(
                    buildJsonObject {
                        put(
                            "roles",
                            AccessControl.encodeConfigJson(
                                ac.config().copy(roles = ac.config().roles + ("deleter" to setOf(Permission.PROJECTS_READ))),
                            )["roles"]!!,
                        )
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.Forbidden, revokeDelete.status)
        assertEquals("privilege_escalation", CoreJson.parseToJsonElement(revokeDelete.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content)

        // 4. Non-admin CANNOT assign a role holding an unheld permission (deleter / owner) to another user
        val assignDeleter = client.put("/api/access") {
            cookie("__session", "mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"actors":{"mgr":["access_mgr"],"bob":["deleter"]}}""")
        }
        assertEquals(HttpStatusCode.Forbidden, assignDeleter.status)
        assertEquals("privilege_escalation", CoreJson.parseToJsonElement(assignDeleter.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content)

        // 5. Non-admin CANNOT change their own role
        val selfChange = client.put("/api/access") {
            cookie("__session", "mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"actors":{"mgr":["reader"],"bob":["reader"]}}""")
        }
        assertEquals(HttpStatusCode.Forbidden, selfChange.status)
        assertEquals("cannot_change_own_role", CoreJson.parseToJsonElement(selfChange.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content)

        // 6. Non-admin CAN edit roles and assignments strictly within permissions they hold
        val allowedEdit = client.put("/api/access") {
            cookie("__session", "mgr")
            contentType(ContentType.Application.Json)
            setBody(
                CoreJson.encodeToString(
                    buildJsonObject {
                        put(
                            "roles",
                            AccessControl.encodeConfigJson(
                                ac.config().copy(
                                    roles = ac.config().roles + ("editor" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.PROJECTS_READ, Permission.BACKLOG_READ, Permission.ITEMS_WRITE)),
                                ),
                            )["roles"]!!,
                        )
                        put(
                            "actors",
                            AccessControl.encodeConfigJson(
                                ac.config().copy(actors = mapOf("mgr" to listOf("access_mgr"), "bob" to listOf("editor"))),
                            )["actors"]!!,
                        )
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, allowedEdit.status)
        assertTrue(ac.can("bob", "contributor", Permission.ITEMS_WRITE))
        assertFalse(ac.can("bob", "contributor", Permission.ITEMS_DELETE))
    }

    @Test
    fun ds90AnnouncementResendAndChannelAgentRoutesEnforceRobotsManage() = testApplication {
        val owner = Member(id = "owner1", name = "Owner", role = "owner")
        val assistant = Member(id = "bot_mgr", name = "Bot Manager", role = "bot_mgr")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")

        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                roles = AccessConfig.DEFAULT.roles + mapOf(
                    "bot_mgr" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.ROBOTS_MANAGE, Permission.CHANNELS_READ_PUBLIC),
                ),
            ),
        )
        val verifier = memberVerifier(owner, assistant, bob)
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = ac)
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)
        chatExt.addRobotTargetResolver { it.startsWith("coord-") }

        val listenerEvents = mutableListOf<String>()
        chat.setChannelAgentListener { channelId, project, agentId, added ->
            listenerEvents += "$channelId:$project:$agentId:$added"
        }

        chat.createChannel("alpha", project = "alpha", actorId = "owner1", actorRole = "owner")
        val ann = chatExt.createAnnouncement(
            author = "owner1",
            kind = "message",
            text = "Deploy check",
            recipients = listOf("coord-1", "bob"),
        )

        application {
            routing {
                ChatRoutes(verifier, chat, chatExt, ac).install(this)
            }
        }

        // 1. dry_run preview includes people & paused_agents, and GET announcement receipts include user + delivered
        val previewRes = client.post("/api/announcements") {
            cookie("__session", "owner1")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"Dry run","recipients":["coord-1","bob"],"dry_run":true}""")
        }
        assertEquals(HttpStatusCode.OK, previewRes.status)
        val previewJson = CoreJson.parseToJsonElement(previewRes.bodyAsText()).jsonObject
        assertEquals(1, previewJson["people"]?.jsonPrimitive?.intOrNull)
        assertEquals(1, previewJson["coordinators"]?.jsonPrimitive?.intOrNull)
        assertTrue("paused_agents" in previewJson)
        assertTrue("paused" in previewJson)

        val getAnn = client.get("/api/announcements/${ann.id}") { cookie("__session", "owner1") }
        assertEquals(HttpStatusCode.OK, getAnn.status)
        val receipts = CoreJson.parseToJsonElement(getAnn.bodyAsText()).jsonObject["receipts"]!!.jsonArray
        assertEquals(2, receipts.size)
        assertTrue(receipts.all { it.jsonObject["user"] == it.jsonObject["target"] })
        assertTrue(receipts.all { it.jsonObject["state"]?.jsonPrimitive?.content == "delivered" })

        // 2. POST /api/announcements/{id}/resend: 403 for plain member; 503 before handler; 400/404 validation; 200 with handler
        val resendForbid = client.post("/api/announcements/${ann.id}/resend") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"agent":"coord-1"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, resendForbid.status)
        assertTrue(resendForbid.bodyAsText().contains("ROBOTS_MANAGE"))

        val resendEmptyAgent = client.post("/api/announcements/${ann.id}/resend") {
            cookie("__session", "bot_mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"agent":"  "}""")
        }
        assertEquals(HttpStatusCode.BadRequest, resendEmptyAgent.status)

        val resendMissingAnn = client.post("/api/announcements/an_999/resend") {
            cookie("__session", "bot_mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"agent":"coord-1"}""")
        }
        assertEquals(HttpStatusCode.NotFound, resendMissingAnn.status)

        val resendNotRecipient = client.post("/api/announcements/${ann.id}/resend") {
            cookie("__session", "bot_mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"agent":"coord-other"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, resendNotRecipient.status)

        val resendUnavail = client.post("/api/announcements/${ann.id}/resend") {
            cookie("__session", "bot_mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"agent":"coord-1"}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, resendUnavail.status)

        val resentCalls = mutableListOf<String>()
        chatExt.setAnnouncementResendHandler { annId, agentId, text, author ->
            resentCalls += "$annId:$agentId:$text:$author"
            buildJsonObject {
                put("ok", true)
                put("user", agentId)
                put("state", "woken")
                put("wake_id", "w_123")
            }
        }
        val resendOk = client.post("/api/announcements/${ann.id}/resend") {
            cookie("__session", "bot_mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"agent":"coord-1"}""")
        }
        assertEquals(HttpStatusCode.OK, resendOk.status)
        val resendJson = CoreJson.parseToJsonElement(resendOk.bodyAsText()).jsonObject
        assertEquals("coord-1", resendJson["user"]?.jsonPrimitive?.content)
        assertEquals("woken", resendJson["state"]?.jsonPrimitive?.content)
        assertEquals("w_123", resendJson["wake_id"]?.jsonPrimitive?.content)
        assertEquals(listOf("${ann.id}:coord-1:Deploy check:owner1"), resentCalls)

        // Null return from handler falls back to default delivered receipt
        chatExt.setAnnouncementResendHandler { _, _, _, _ -> null }
        val resendFallback = client.post("/api/announcements/${ann.id}/resend") {
            cookie("__session", "bot_mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"agent":"coord-1"}""")
        }
        assertEquals(HttpStatusCode.OK, resendFallback.status)
        val fbJson = CoreJson.parseToJsonElement(resendFallback.bodyAsText()).jsonObject
        assertEquals(true, fbJson["ok"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("coord-1", fbJson["user"]?.jsonPrimitive?.content)
        assertEquals("delivered", fbJson["state"]?.jsonPrimitive?.content)

        // 3. POST & DELETE /api/chat/channels/{c}/agents
        val addAgentForbid = client.post("/api/chat/channels/alpha/agents") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"agent":"coord-1"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, addAgentForbid.status)
        assertTrue(addAgentForbid.bodyAsText().contains("ROBOTS_MANAGE"))

        val addAgentOk = client.post("/api/chat/channels/alpha/agents") {
            cookie("__session", "bot_mgr")
            contentType(ContentType.Application.Json)
            setBody("""{"agent":"coord-1"}""")
        }
        assertEquals(HttpStatusCode.OK, addAgentOk.status)
        assertEquals(listOf("coord-1"), chat.getChannel("alpha")?.coordinators)

        val listedCh = client.get("/api/chat/channels") { cookie("__session", "bot_mgr") }
        assertEquals(HttpStatusCode.OK, listedCh.status)
        val alphaView = CoreJson.parseToJsonElement(listedCh.bodyAsText()).jsonObject["channels"]!!.jsonArray
            .single().jsonObject
        assertEquals(listOf("coord-1"), alphaView["coordinators"]!!.jsonArray.map { it.jsonPrimitive.content })

        val delAgentForbid = client.delete("/api/chat/channels/alpha/agents/coord-1") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, delAgentForbid.status)

        val delAgentOk = client.delete("/api/chat/channels/alpha/agents/coord-1") {
            cookie("__session", "bot_mgr")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delAgentOk.status)
        assertEquals(emptyList(), chat.getChannel("alpha")?.coordinators)
        assertEquals(
            listOf("alpha:alpha:coord-1:true", "alpha:alpha:coord-1:false"),
            listenerEvents,
        )
    }

    @Test
    fun directServiceCallsEnforceExactGranularPermissions() = runTest {
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                roles = AccessConfig.DEFAULT.roles + mapOf(
                    "only_delete" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.ITEMS_DELETE),
                    "only_prefix" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.ITEMS_PREFIX_WRITE),
                    "only_write" to setOf(Permission.ITEMS_CREATE_APPROVED, Permission.ITEMS_WRITE),
                ),
            ),
        )
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Demo", "DM")
        val item1 = backlog.createItem("demo", "One", "owner1", actorRole = "owner")
        val item2 = backlog.createItem("demo", "Two", "owner1", actorRole = "owner")

        assertEquals(
            Permission.ITEMS_DELETE,
            assertFailsWith<AccessDeniedException> {
                backlog.deleteItem("demo", item1.id, "u1", actorRole = "only_write")
            }.permission,
        )
        assertEquals(item1.id, backlog.deleteItem("demo", item1.id, "u2", actorRole = "only_delete").id)

        assertEquals(
            Permission.ITEMS_PREFIX_WRITE,
            assertFailsWith<AccessDeniedException> {
                backlog.migrateItemId("demo", item2.id, explicitPrefix = "DM-XX", actorId = "u1", actorRole = "only_write")
            }.permission,
        )
        val (_, moved) = backlog.migrateItemId("demo", item2.id, explicitPrefix = "DM-XX", actorId = "u3", actorRole = "only_prefix")
        assertEquals("DM-XX-1", moved.id)
    }
}
