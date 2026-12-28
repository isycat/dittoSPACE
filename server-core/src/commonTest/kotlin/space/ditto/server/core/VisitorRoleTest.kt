package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.parseMembersYaml
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatRoutes
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.ProfileRoutes
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiRoutes
import space.ditto.server.core.wiki.WikiService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "member" is called "contributor" now, and "visitor" is for people from outside (DS-105). */
class VisitorRoleTest {
    private val added = setOf(Permission.CHANNELS_POST_PRIVATE, Permission.REACTIONS_WRITE)
    private val trusted = added + Permission.ITEMS_CREATE_APPROVED

    @Test
    fun aSavedMemberRoleKeepsItsPermissionsAndPeopleUnderTheNewName() {
        val cfg = AccessControl.parseAccessYaml(
            """
            version: 2
            roles:
              default: [PROJECTS_READ]
              member: [PROJECTS_READ, ITEMS_WRITE]
              triage: [ITEMS_APPROVE]
              owner: [ADMIN]
            actors:
              sam: [member, triage]
              alex: [owner]
            projects:
              alpha:
                kim: [Member]
            private_projects: [alpha]
            """.trimIndent(),
        )
        assertEquals(setOf("default", "contributor", "triage", "owner", "visitor"), cfg.roles.keys)
        assertEquals(setOf(Permission.PROJECTS_READ, Permission.ITEMS_WRITE) + trusted, cfg.roles["contributor"])
        assertEquals(AccessConfig.DEFAULT.roles["visitor"], cfg.roles["visitor"])
        assertEquals(listOf("contributor", "triage"), cfg.actors["sam"])
        assertEquals(listOf("contributor"), cfg.projects["alpha"]?.get("kim"))
        assertEquals(setOf("alpha"), cfg.privateProjects)
        assertEquals(cfg, AccessControl.parseAccessYaml(AccessControl.renderAccessYaml(cfg)))

        // Once saved again, the file is as somebody left it.
        val edited = cfg.copy(roles = cfg.roles - "visitor" + ("contributor" to setOf(Permission.PROJECTS_READ)))
        assertEquals(edited, AccessControl.parseAccessYaml(AccessControl.renderAccessYaml(edited)))
    }

    @Test
    fun aRoleSomebodyAlreadyCalledContributorOrVisitorIsNotMixedUp() {
        val cfg = AccessControl.parseAccessYaml(
            """
            version: 2
            roles:
              member: [ITEMS_WRITE]
              contributor: [ITEMS_DELETE]
              visitor: [WIKI_WRITE]
              owner: [ADMIN]
            actors:
              sam: [member]
              kim: [contributor]
            """.trimIndent(),
        )
        assertEquals(setOf(Permission.ITEMS_WRITE) + trusted, cfg.permissionsOf(cfg.actors.getValue("sam").single()))
        assertEquals(setOf(Permission.ITEMS_DELETE) + added, cfg.permissionsOf(cfg.actors.getValue("kim").single()))
        assertEquals(setOf(Permission.WIKI_WRITE) + added, cfg.roles["visitor"])
    }

    @Test
    fun peopleSavedAsMembersAreContributors() {
        val people = parseMembersYaml("members:\n  - id: sam\n    role: member\n  - id: kim\n  - id: vera\n    role: visitor\n")
        assertEquals(listOf("contributor", "contributor", "visitor"), people.map { it.role })
    }

    @Test
    fun aPageFromBeforeTheRenameCanStillSaveRoles() = testApplication {
        val ac = AccessControl()
        application { routing { ac.install(this, people) } }
        val saved = client.send("alex", HttpMethod.Put, "/api/access", """{"roles":{"default":["PROJECTS_READ"],"member":["ITEMS_WRITE"],"owner":["ADMIN"]}}""")
        assertEquals(HttpStatusCode.OK, saved.first, saved.second)
        assertEquals(setOf("default", "contributor", "owner", "visitor"), ac.config().roles.keys)
        assertEquals(setOf(Permission.ITEMS_WRITE) + trusted, ac.config().roles["contributor"])
        assertEquals(HttpStatusCode.OK, client.send("alex", HttpMethod.Put, "/api/access", """{"projects":{"alpha":{"sam":["member"]}}}""").first)
        assertEquals(listOf("contributor"), ac.config().projects["alpha"]?.get("sam"))
    }

    private val people = SessionVerifier { id ->
        MemberPrincipal(Member(id = id, role = when (id) { "alex" -> "owner"; "vera" -> "visitor"; else -> "contributor" }))
    }

    private suspend fun HttpClient.send(who: String, method: HttpMethod, path: String, body: String = "{}"): Pair<HttpStatusCode, String> {
        val r = request(path) {
            this.method = method
            cookie("__session", who)
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        return r.status to r.bodyAsText()
    }

    @Test
    fun aPersonWhoseItemsNeedApprovalKeepsOnlyWhatIsApartFromRobotsAndChat() {
        val given = Permission.entries.toSet() - Permission.ADMIN - Permission.ITEMS_CREATE_APPROVED
        assertEquals(
            setOf(
                Permission.PROJECTS_READ, Permission.BACKLOG_READ, Permission.OVERVIEW_READ, Permission.ITEMS_CREATE,
                Permission.ITEMS_APPROVE, Permission.ITEMS_COUNT_UNAPPROVED, Permission.ITEMS_READ_UNAPPROVED,
                Permission.WIKI_READ_PUBLIC, Permission.WIKI_READ_PRIVATE,
            ),
            AccessConfig.effectiveForPerson(given),
        )
        assertEquals(given + Permission.ITEMS_CREATE_APPROVED, AccessConfig.effectiveForPerson(given + Permission.ITEMS_CREATE_APPROVED))

        // The live reads from the browser follow the same line.
        val (roles, _) = AccessControl.firestoreAccessSummary(AccessConfig.DEFAULT.copy(roles = AccessConfig.DEFAULT.roles + ("odd" to given)))
        for (role in listOf("visitor", "default", "odd")) {
            assertEquals(false, roles.getValue(role)["trusted"], role)
            assertEquals(false, roles.getValue(role)["channels_read_public"], role)
        }
        for (role in listOf("contributor", "member", "owner")) assertEquals(true, roles.getValue(role)["trusted"], role)
    }

    @Test
    fun aVisitorSeesWhatIsPublicAndOnlySendsInItems() = testApplication {
        val ac = AccessControl(initialConfig = AccessConfig.DEFAULT.copy(privateProjects = setOf("closed")))
        val store = InMemoryChatStore()
        val chat = ChatService(store, accessControl = ac)
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        val wiki = WikiService(InMemoryWikiStore())
        for (p in listOf("open", "closed")) {
            backlog.createProject(p, p.take(2).uppercase())
            backlog.createItem(p, "item of $p", actorId = "sam", actorRole = "contributor")
        }
        val held = backlog.createItem("open", "SECRET", actorId = "guest", actorRole = "default")
        wiki.putPage("open", "internal/plan", "# Plan HIDDENWORD", "sam")
        wiki.putPage("open", "public/intro", "# Intro", "sam")
        chat.createChannel("talk", actorRole = "owner")
        chat.postMessage("talk", "sam", "hello", actorRole = "contributor")
        // Even added to it by name, a visitor gets no chat.
        chat.createChannel("team", public = false, owners = listOf("alex", "vera", "sam"), actorId = "alex", actorRole = "owner")
        chat.postMessage("team", "sam", "hello", actorRole = "contributor")
        val images = InMemoryImageStore()
        val overview = OverviewRoutes(people, backlog, ac).apply { addContributor { mapOf("robots_total" to JsonPrimitive(3)) } }
        application {
            routing {
                ac.install(this, people)
                ChatRoutes(people, chat, ChatExtensions(chat, store, accessControl = ac), ac).install(this)
                BacklogRoutes(people, backlog, ac).install(this)
                WikiRoutes(people, wiki, ac, backlog).install(this)
                ImagesRoutes(people, images, accessControl = ac, chat = chat, backlog = backlog, wiki = wiki).install(this)
                overview.install(this)
                ProfileRoutes(people, { listOf(Member(id = "alex", name = "Alex", role = "owner"), Member(id = "vera", role = "visitor")) }, InMemoryProfileStore(), accessControl = ac).install(this)
            }
        }
        suspend fun get(path: String, who: String = "vera") = client.get(path) { cookie("__session", who) }

        val open = backlog.listItems("open").first { it.id != held.id }.id
        val closed = backlog.listItems("closed").single().id
        for (path in listOf("/api/items/open/$open", "/api/items?project=open", "/api/wiki/open/pages/public/intro", "/api/overview")) {
            assertEquals(HttpStatusCode.OK, get(path).status, path)
        }
        for (path in listOf(
            "/api/items/closed/$closed", "/api/items/open/${held.id}", "/api/wiki/open/pages/internal/plan",
            "/api/chat/channels", "/api/chat/channels/talk/messages", "/api/chat/channels/team/messages",
            "/api/chat/search?q=hello", "/api/chat/mentions", "/api/chat/threads", "/api/announcements",
        )) assertTrue(get(path).status in setOf(HttpStatusCode.Forbidden, HttpStatusCode.NotFound), path)
        for (path in listOf("/api/items?project=open", "/api/items?project=open&approval=waiting", "/api/items", "/api/overview")) {
            val text = get(path).bodyAsText()
            assertFalse("SECRET" in text || "item of closed" in text, path)
        }
        for (path in listOf("/api/wiki/recent", "/api/wiki/search?q=HIDDENWORD", "/api/wiki/open/tree", "/api/wiki/open/pages")) {
            assertFalse("internal/plan" in get(path).bodyAsText(), path)
        }
        assertFalse("robots_total" in get("/api/overview").bodyAsText())
        assertTrue("robots_total" in get("/api/overview", "sam").bodyAsText())
        val alex = CoreJson.parseToJsonElement(get("/api/members").bodyAsText()).jsonObject["members"]!!.jsonArray.first().jsonObject
        assertEquals("Alex", alex["name"]?.jsonPrimitive?.content)
        assertFalse("role" in alex || "status" in alex)

        val item = "/api/items/open/$open"
        val post = HttpMethod.Post
        for ((method, path, body) in listOf(
            Triple(post, "/api/items", """{"project":"open","title":"x","assignees":["sam"]}"""),
            Triple(post, "/api/items", """{"project":"open","title":"x","priority":"p0"}"""),
            Triple(post, "/api/items", """{"project":"closed","title":"x"}"""),
            Triple(HttpMethod.Patch, item, """{"title":"x"}"""),
            Triple(HttpMethod.Delete, item, "{}"),
            Triple(post, "$item/comments", """{"text_md":"x"}"""),
            Triple(post, "$item/reactions", """{"part":"body","emoji":"+1","on":true}"""),
            Triple(post, "$item/links", """{"type":"url","url":"https://example.com"}"""),
            Triple(post, "$item/approve", "{}"),
            Triple(post, "/api/projects", """{"name":"x"}"""),
            Triple(HttpMethod.Put, "/api/wiki/open/pages/public/intro", """{"body_md":"x"}"""),
            Triple(post, "/api/wiki/open/move", """{"path":"public/intro","new_path":"x"}"""),
            Triple(post, "/api/chat/channels", """{"name":"x"}"""),
            Triple(HttpMethod.Patch, "/api/chat/channels/talk", """{"topic":"x"}"""),
            Triple(HttpMethod.Patch, "/api/chat/channels/team", """{"owners":["alex","vera","kim"]}"""),
            Triple(post, "/api/chat/channels/talk/messages", """{"text":"x"}"""),
            Triple(post, "/api/chat/channels/team/messages", """{"text":"x"}"""),
            Triple(post, "/api/chat/channels/talk/messages/1/reactions", """{"emoji":"+1","add":true}"""),
            Triple(post, "/api/chat/channels/team/messages/1/reactions", """{"emoji":"+1","add":true}"""),
            Triple(post, "/api/chat/channels/talk/read", """{"seq":1}"""),
            Triple(post, "/api/chat/channels/talk/pins", """{"seq":1,"pin":true}"""),
            Triple(post, "/api/chat/dms", """{"users":["sam"]}"""),
        )) {
            val (status, text) = client.send("vera", method, path, body)
            assertEquals(HttpStatusCode.Forbidden, status, "$method $path: $text")
        }

        // What they send in waits. They follow it, and can't change it before or after it is approved.
        val (status, text) = client.send("vera", post, "/api/items", """{"project":"open","title":"from outside"}""")
        assertEquals(HttpStatusCode.Created, status, text)
        val sent = CoreJson.parseToJsonElement(text).jsonObject.let { "/api/items/open/" + it["id"]!!.jsonPrimitive.content }
        assertTrue("from outside" in get("/api/items?project=open&approval=waiting").bodyAsText())
        assertEquals(HttpStatusCode.OK, get(sent).status)
        assertEquals(HttpStatusCode.NotFound, get(sent, "sam").status)
        assertEquals(HttpStatusCode.Forbidden, client.send("vera", HttpMethod.Patch, sent, """{"body_md":"other"}""").first)
        val version = CoreJson.parseToJsonElement(get("$sent/review", "alex").bodyAsText()).jsonObject["version"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, client.send("alex", post, "$sent/approve", """{"version":"$version"}""").first)
        assertEquals(HttpStatusCode.OK, get(sent, "sam").status)
        for (path in listOf("$sent/comments" to """{"text_md":"x"}""", "$sent/reactions" to """{"part":"body","emoji":"+1","on":true}""")) {
            assertEquals(HttpStatusCode.Forbidden, client.send("vera", post, path.first, path.second).first, path.first)
        }
        assertEquals(HttpStatusCode.Forbidden, client.send("vera", HttpMethod.Patch, sent, """{"body_md":"other"}""").first)
    }
}
