package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.BacklogStore
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.publicsite.PublicRoutes
import space.ditto.server.core.publicsite.PublicSite
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiService
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What strangers get to see at `/public`, and above all what they don't. Everything secret here has SECRET in it. */
class PublicSiteTest {
    private val verifier = SessionVerifier { token ->
        when (token) {
            "owner" -> MemberPrincipal(Member(id = "erin", name = "Erin SECRET", role = "owner"))
            "contrib" -> MemberPrincipal(Member(id = "alice", name = "Alice", role = "contributor"))
            "visitor" -> MemberPrincipal(Member(id = "guest", name = "Guest", role = "default"))
            else -> null
        }
    }
    private val shownPicture = "2026-" + "a".repeat(32) + ".png"
    private val otherPicture = "2026-" + "b".repeat(32) + ".png"
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    private inner class World {
        var now = 1_800_000_000_000L
        val access = AccessControl()
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = access, nowMillis = { now })
        val roadmap = RoadmapService()
        val wiki = WikiService(InMemoryWikiStore())
        val images = InMemoryImageStore()
        val site = PublicSite(backlog, roadmap, wiki, access, "https://example.test", nowMillis = { now })
        lateinit var public: String
        lateinit var secret: String
        lateinit var dropped: String
        lateinit var waiting: String

        suspend fun fill() {
            backlog.createProject("Alpha", "AL", description = "An open thing")
            backlog.createProject("Beta SECRET", "BE")
            backlog.updateProject("alpha", publicSite = true)
            roadmap.create("alpha", "first", "First release", "Next", "2027-02", "Team talk SECRET", "erin")
            public = item("Make it fast", "in_progress", "See ${"SECRETLINK"} [[private-plan]] and [plan](/p/alpha/wiki/private-plan).\n\n## Log\n- c1 · bot-SECRET · woke", roadmap = "first")
            secret = item("Hidden SECRET", "ready", "body", roadmap = "first", public = false)
            dropped = item("Dropped SECRET", "dropped", "body", roadmap = "first")
            waiting = backlog.createItem("alpha", "Waiting SECRET", "guest", actorRole = "default").id
            backlog.addComment("alpha", public, "Comment SECRET", "erin", actorRole = "owner")
            wiki.putPage("alpha", "public/guide", "# Guide\n\nRead $public, not $secret. See [[public/more/deep]], [[private-plan|the plan]].\n\n![shot](/img/$shownPicture)\n\n<script>alert(1)</script>", "erin")
            wiki.putPage("alpha", "public/more/deep", "Deep text", "erin")
            wiki.putPage("alpha", "private-plan", "Plan SECRET ![x](/img/$otherPicture)", "erin", title = "Plan SECRET")
            wiki.putPage("alpha", "publicity", "Not under it SECRET", "erin", title = "Publicity SECRET")
            for (p in listOf(shownPicture, otherPicture)) images.put("img/$p", "application/octet-stream", png)
        }

        suspend fun item(title: String, state: String, body: String, roadmap: String = "", public: Boolean = true): String {
            val id = backlog.createItem("alpha", title, "erin", state = state, bodyMd = body, roadmap = roadmap, actorRole = "owner").id
            if (public) backlog.setItemPublic("alpha", id, true, "erin", "owner")
            return id
        }
    }

    private fun world(block: suspend World.(HttpClient) -> Unit) = testApplication {
        val w = World()
        application {
            routing {
                PublicRoutes(w.site, verifier, w.access, w.backlog, w.images, OutsideLimits()).install(this)
                BacklogRoutes(verifier = verifier, service = w.backlog, accessControl = w.access).install(this)
            }
        }
        w.fill()
        w.block(client)
    }

    private val allPages = listOf("", "/alpha", "/alpha/wiki", "/alpha/wiki/guide", "/alpha/wiki/more/deep", "/alpha/roadmap", "/alpha/roadmap-dark.svg")

    @Test
    fun pagesShowWhatIsPublicAndNothingElse() = world { client ->
        for (path in allPages + "/alpha/items/$public") {
            val r = client.get("/public$path")
            val html = r.bodyAsText()
            assertEquals(HttpStatusCode.OK, r.status, path)
            assertFalse("SECRET" in html.replace("SECRETLINK", ""), "$path: $html")
            assertFalse("Log" in html || "erin" in html || "guest" in html || "private-plan\"" in html, "$path: $html")
        }
        val projects = client.get("/public").bodyAsText()
        assertContains(projects, "Projects</h1>")
        assertFalse("Nothing is public" in projects)
        val home = client.get("/public/alpha").bodyAsText()
        assertContains(home, "First release")
        assertContains(client.get("/public/alpha/roadmap").bodyAsText(), "Make it fast")
        assertFalse("Make it fast" in home, "It is in the roadmap, under its entry")
        assertContains(home, "href=\"/public/alpha/wiki/guide\"")

        val guide = client.get("/public/alpha/wiki/guide").bodyAsText()
        assertContains(guide, "<a href=\"/public/alpha/items/$public\">$public</a>, not $secret.")
        assertContains(guide, "<a href=\"/public/alpha/wiki/more/deep\">")
        assertContains(guide, "the plan")
        assertContains(guide, "src=\"/public/alpha/img/$shownPicture\"")
        assertContains(guide, "&lt;script&gt;alert(1)&lt;/script&gt;")

        val item = client.get("/public/alpha/items/$public").bodyAsText()
        assertContains(item, "private-plan and plan.")
    }

    @Test
    fun everythingElseIsTheSamePageNotFound() = world { client ->
        val expected = client.get("/public/nosuchproject")
        assertEquals(HttpStatusCode.NotFound, expected.status)
        val text = expected.bodyAsText()
        backlog.createProject("Gone", "GO")
        backlog.updateProject("gone", publicSite = true)
        backlog.deleteProject("gone", "erin")
        val hidden = listOf(
            "/beta-secret", "/beta-secret/roadmap", "/beta-secret/roadmap-dark.svg", "/gone", "/alpha/items/$secret", "/alpha/items/$dropped", "/alpha/items/$waiting", "/alpha/items/AL-999",
            "/alpha/items", "/alpha/wiki/private-plan", "/alpha/wiki/publicity", "/alpha/wiki/../private-plan", "/alpha/wiki/%2E%2E/private-plan", "/alpha/wiki/more", "/alpha/wiki/nope",
            "/alpha/img/$otherPicture", "/alpha/img/nope.png", "/alpha/icon", "/alpha/other", "/_shared", "/_shared/wiki",
        )
        for (path in hidden) for (who in listOf(null, "owner")) {
            val r = client.get("/public$path") { if (who != null) cookie("__session", who) }
            assertEquals(HttpStatusCode.NotFound, r.status, path)
            assertEquals(text, r.bodyAsText(), path)
            assertEquals(expected.headers[HttpHeaders.CacheControl], r.headers[HttpHeaders.CacheControl], path)
        }
    }

    @Test
    fun signingInChangesNothingSoThatAnswersCanBeKept() = world { client ->
        for (path in allPages) {
            val nobody = client.get("/public$path")
            val owner = client.get("/public$path") { cookie("__session", "owner") }
            assertEquals(nobody.bodyAsText(), owner.bodyAsText(), path)
            assertNull(owner.headers[HttpHeaders.SetCookie])
            assertEquals("public, max-age=60, s-maxage=300", owner.headers[HttpHeaders.CacheControl])
            val again = client.get("/public$path") { header(HttpHeaders.IfNoneMatch, nobody.headers[HttpHeaders.ETag].orEmpty()) }
            assertEquals(HttpStatusCode.NotModified, again.status, path)
        }
        assertEquals(HttpStatusCode.OK, client.get("/public/alpha/img/$shownPicture").status)
    }

    @Test
    fun textsWithEitherAddressOfTheInstallationWork() = runTest {
        val w = World()
        w.fill()
        val site = PublicSite(w.backlog, w.roadmap, w.wiki, w.access, "https://example.com/space", "https://old.example.org", nowMillis = { w.now })
        val alpha = site.project("alpha")!!
        val links = site.links(alpha, "/space/public")
        for (address in listOf("", "https://example.com/space", "https://old.example.org")) {
            assertEquals("/space/public/alpha/items/${w.public}", links.link("$address/p/alpha/items/${w.public}"), address)
            assertEquals("/space/public/alpha/wiki/guide", links.link("$address/public/alpha/wiki/guide"), address)
            assertEquals("/space/public/alpha/img/$shownPicture", links.picture("$address/img/$shownPicture"), address)
        }
        assertEquals("https://old.example.org.evil.example/p/alpha", links.link("https://old.example.org.evil.example/p/alpha"))
        w.wiki.putPage("alpha", "public/old", "![x](https://old.example.org/img/$otherPicture)", "erin")
        assertTrue(site.showsPicture(alpha, otherPicture))
    }

    @Test
    fun whatIsTakenOffIsGoneAtOnce() = world { client ->
        suspend fun status(path: String) = client.get("/public$path").status
        assertEquals(HttpStatusCode.OK, status("/alpha/items/$public"))
        backlog.setItemPublic("alpha", public, false, "erin", "owner")
        assertEquals(HttpStatusCode.NotFound, status("/alpha/items/$public"))

        assertEquals(HttpStatusCode.OK, status("/alpha/roadmap"))
        backlog.updateProject("alpha", roadmapEnabled = false)
        assertEquals(HttpStatusCode.NotFound, status("/alpha/roadmap"))
        assertEquals(HttpStatusCode.NotFound, status("/alpha/roadmap-dark.svg"))

        assertEquals(HttpStatusCode.OK, status("/alpha/wiki/guide"))
        wiki.deletePage("alpha", "public/guide", "erin")
        assertEquals(HttpStatusCode.NotFound, status("/alpha/wiki/guide"))
        assertEquals(HttpStatusCode.NotFound, status("/alpha/img/$shownPicture"))

        assertEquals(HttpStatusCode.OK, status("/alpha"))
        access.setProjectPrivate("alpha", true, "erin")
        assertEquals(HttpStatusCode.NotFound, status("/alpha"))
        now += 31_000
        val empty = client.get("/public").bodyAsText()
        assertFalse("Alpha" in empty || "Projects</h1>" in empty)
        assertContains(empty, "Nothing is public here yet.")
    }

    @Test
    fun aPrivateProjectIsNeverOnTheSiteAndDoesNotComeBack() = world { client ->
        suspend fun patchProject(json: String): HttpResponse = client.patch("/api/projects/alpha") {
            cookie("__session", "owner"); contentType(ContentType.Application.Json); setBody(json)
        }
        assertEquals(HttpStatusCode.OK, patchProject("""{"private":true}""").status)
        assertFalse(backlog.listProjects().single { it.id == "alpha" }.publicSite)
        assertFalse(patchProject("""{"public_site":true}""").status == HttpStatusCode.OK)
        assertEquals(HttpStatusCode.OK, patchProject("""{"private":false}""").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/public/alpha").status)
        assertEquals(HttpStatusCode.OK, patchProject("""{"public_site":true}""").status)
        assertEquals(HttpStatusCode.OK, client.get("/public/alpha").status)
    }

    @Test
    fun previewIsForThoseWhoMaySwitchTheSiteOn() = world { client ->
        backlog.updateProject("alpha", publicSite = false)
        assertEquals(HttpStatusCode.NotFound, client.get("/public/alpha").status)
        for (who in listOf("contrib", "visitor", "nobody")) {
            assertEquals(HttpStatusCode.NotFound, client.get("/public-preview/alpha") { cookie("__session", who) }.status, who)
            assertFalse(client.get("/api/projects/alpha/public-site") { cookie("__session", who) }.status == HttpStatusCode.OK, who)
        }
        val r = client.get("/public-preview/alpha") { cookie("__session", "owner") }
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("private, no-store", r.headers[HttpHeaders.CacheControl])
        assertEquals("noindex", r.headers["X-Robots-Tag"])
        val html = r.bodyAsText()
        assertContains(html, "/public-preview/alpha/wiki/guide")
        assertFalse("SECRET" in html, html)
        val counts = client.get("/api/projects/alpha/public-site") { cookie("__session", "owner") }.bodyAsText()
        assertEquals("""{"on":false,"pages":2,"roadmap":1,"items":1,"url":"https://example.test/public/alpha"}""", counts)
    }

    @Test
    fun onlyAnOwnerMakesAnItemPublic() = world { client ->
        suspend fun make(who: String, id: String) = client.post("/api/items/alpha/$id/public") {
            cookie("__session", who); contentType(ContentType.Application.Json); setBody("""{"public":true}""")
        }.status
        assertEquals(HttpStatusCode.Forbidden, make("contrib", secret))
        assertFalse(make("visitor", secret) == HttpStatusCode.OK)
        assertFalse(backlog.getItem("alpha", secret).isPublic)
        // Something that waits for approval can't be public, not even by an owner.
        assertFalse(make("owner", waiting) == HttpStatusCode.OK)
        assertFalse(backlog.getItem("alpha", waiting).isPublic)
        assertEquals(HttpStatusCode.OK, make("owner", secret))
        assertEquals(HttpStatusCode.OK, client.get("/public/alpha/items/$secret").status)
        for ((role, may) in AccessConfig.DEFAULT.roles) {
            assertEquals(role == "owner", Permission.ITEMS_PUBLISH in may || Permission.ADMIN in may, role)
        }
        assertFailsWith<Exception> { backlog.setItemPublic("alpha", secret, false, "bot", "robot") }
    }

    @Test
    fun theMarkIsKeptInTheItemsFile() = runTest {
        val w = World().apply { fill() }
        val item = w.backlog.getItem("alpha", w.public)
        val file = GitHubBacklogStore.renderItemMarkdown(item)
        assertContains(file, "\npublic: true\n")
        assertTrue(GitHubBacklogStore.parseItemMarkdown("alpha", w.public, "s", file).isPublic)
        assertFalse(GitHubBacklogStore.parseItemMarkdown("alpha", w.public, "s", file.replace("public: true\n", "")).isPublic)
    }

    @Test
    fun aLogoIsShownOnlyFromItsOwnDirectory() = runTest {
        val yaml = "projects:\n  - id: alpha\n    name: Alpha\n    logo: config/logos/alpha.svg\n    public_site: true\n"
        val project = GitHubBacklogStore.parseProjectsYaml(yaml).single().dto
        assertEquals("config/logos/alpha.svg", project.logo)
        for (bad in listOf("config/access.yaml", "../config/a.svg", "config/../wiki/a.svg", "config/a.svg.yaml", "wiki/alpha/a.png", "/config/a.png", "config//a.png")) {
            assertEquals("", BacklogService.logoPath(bad), bad)
        }
        val store = object : BacklogStore by InMemoryBacklogStore() {
            override suspend fun listProjects() = listOf(project.copy(iconImage = "x"), project.copy(id = "beta", name = "dataHub", logo = ""))
            override suspend fun getProjectLogo(projectId: String) = png to "image/svg+xml"
        }
        testApplication {
            val access = AccessControl()
            val backlog = BacklogService(store, accessControl = access)
            val site = PublicSite(backlog, RoadmapService(), WikiService(InMemoryWikiStore()), access, "https://example.test")
            application { routing { PublicRoutes(site, verifier, access, backlog, images = InMemoryImageStore(), limits = OutsideLimits(), privacy = true).install(this) } }
            val logo = client.get("/public/alpha/logo")
            assertEquals(HttpStatusCode.OK, logo.status)
            assertContains(logo.headers["Content-Security-Policy"].orEmpty(), "sandbox")
            assertEquals(HttpStatusCode.NotFound, client.get("/public/beta/logo").status)
            val home = client.get("/public/alpha").bodyAsText()
            assertContains(home, "<img class=\"art\" alt=\"\" src=\"/public/alpha/logo\">")
            assertContains(home, "<footer><a href=\"/privacy\">Privacy</a></footer>")
        }
    }
}
