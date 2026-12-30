package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.git.GitHubWikiStore
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.local.LocalVaultWikiStore
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiException
import space.ditto.server.core.wiki.WikiOrderFile
import space.ditto.server.core.wiki.WikiRoutes
import space.ditto.server.core.wiki.WikiService
import space.ditto.server.core.wiki.WikiStore
import space.ditto.server.core.wiki.diffLines
import space.ditto.server.core.wiki.moved
import space.ditto.server.core.wiki.orderedPaths
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Versions, moves and page order, the same in each kind of storage and after a restart. */
class WikiHistoryTest {
    /** Runs [test] on every storage. `reopen` gives the service as it is after a restart. */
    private fun onEveryStore(test: suspend (name: String, reopen: suspend () -> WikiService) -> Unit) = runTest {
        var now = 1_798_000_000_000L
        fun service(store: WikiStore) = WikiService(store, nowMillis = { now += 60_000; now })
        val memory = InMemoryWikiStore()
        test("memory") { service(memory) }

        val repo = FakeDataRepo()
        var git = GitWorker()
        test("data repo") {
            git.runQueued("wait for pushes", 5.seconds) {}?.getOrThrow()
            git = GitWorker()
            service(GitHubWikiStore(repo.client, git = git))
        }

        val dir = "build/tmp/wiki-history-${Random.nextLong().toULong()}"
        try {
            test("vault") { service(LocalVaultWikiStore(dir)) }
        } finally {
            listFilesRecursive(dir).forEach { deleteFile("$dir/$it") }
        }
    }

    @Test
    fun versionsStayAndCanBeRestored() = onEveryStore { name, reopen ->
        var wiki = reopen()
        wiki.putPage("web", "plan", "One\nTwo", "erin", title = "The plan", tags = listOf("old"))
        wiki.putPage("web", "plan", "One\nThree", "remy", title = "A plan", tags = listOf("new"))
        wiki = reopen()
        val history = wiki.history("web", "plan")
        assertEquals(listOf("update" to "remy", "create" to "erin"), history.map { it.action to it.by }, name)
        assertEquals("One\nTwo", wiki.pageAt("web", "plan", history[1])?.bodyMd, name)

        val restored = wiki.restorePage("web", "plan", history[1], "remy", baseSha = wiki.getPage("web", "plan").sha)
        assertEquals("One\nTwo", restored.bodyMd, name)
        assertEquals("The plan", restored.title, name)
        assertEquals(listOf("old"), restored.tags, name)
        // Straight after the change, before it has to be in the repo.
        assertEquals(listOf("restore", "update", "create"), wiki.history("web", "plan").map { it.action }, name)
        assertFailsWith<WikiException>(name) { wiki.restorePage("web", "plan", history[0], "remy", baseSha = "older") }

        // A deleted page can come back too.
        wiki.deletePage("web", "plan", "erin")
        wiki = reopen()
        assertFailsWith<WikiException>(name) { wiki.getPage("web", "plan") }
        val after = wiki.history("web", "plan")
        assertEquals("delete", after.first().action, name)
        assertFailsWith<WikiException>(name) { wiki.restorePage("web", "plan", after.first(), "remy") }
        wiki.restorePage("web", "plan", after[1], "remy")
        assertEquals(restored.bodyMd, reopen().getPage("web", "plan").bodyMd, name)
    }

    @Test
    fun movedPagesTakeTheirChildrenAndHistoryAlong() = onEveryStore { name, reopen ->
        var wiki = reopen()
        wiki.putPage("web", "design", "Design", "erin")
        val menus = wiki.putPage("web", "design/menus", "Menus", "erin", title = "Menus!")
        wiki.putPage("web", "design/menus/keys", "Keys", "erin")
        wiki.putPage("web", "designs", "Another", "erin")
        wiki.setOrder("web", "", listOf("designs", "design"), "erin")
        wiki.setOrder("web", "design/menus", listOf("keys"), "erin")
        wiki = reopen()
        wiki.movePage("web", "design", "ui/look", "remy")
        wiki = reopen()
        assertEquals(listOf("designs", "ui/look", "ui/look/menus", "ui/look/menus/keys"), wiki.tree("web").map { it.path }, name)
        assertEquals(listOf(4), wiki.listSpaces().map { it.pageCount }, name)
        assertEquals("ui/look/menus", wiki.getPage("web", "design/menus").movedTo, name)
        val found = wiki.findPage("web", "design/menus")
        assertEquals("ui/look/menus", found.path, name)
        assertEquals("Menus!" to "erin", found.title to found.updatedBy, name)
        assertEquals(menus.updatedAt, found.updatedAt, name)
        assertEquals(mapOf("" to listOf("designs"), "ui/look/menus" to listOf("keys")), wiki.order("web"), name)
        assertEquals(emptyList(), wiki.search("moved"), name)

        val history = wiki.history("web", "ui/look/menus")
        assertEquals(listOf("move" to "ui/look/menus", "create" to "design/menus"), history.map { it.action to it.path }, name)
        assertEquals("Menus", wiki.pageAt("web", "ui/look/menus", history[1])?.bodyMd, name)

        // Back again: the old address holds the page, not a way to itself.
        wiki.movePage("web", "ui/look", "design", "remy")
        wiki = reopen()
        assertEquals("Menus", wiki.findPage("web", "design/menus").bodyMd, name)
        assertEquals("design/menus", wiki.findPage("web", "ui/look/menus").path, name)
        assertEquals(listOf("move", "move", "create"), wiki.history("web", "design/menus").map { it.action }, name)
        // A new page can take a left address.
        wiki.putPage("web", "ui/look", "New", "erin")
        assertEquals("New", wiki.getPage("web", "ui/look").bodyMd, name)
    }

    @Test
    fun movesThatCannotWorkChangeNothing() = onEveryStore { name, reopen ->
        val wiki = reopen()
        wiki.putPage("web", "a", "A", "erin")
        wiki.putPage("web", "a/x", "X", "erin")
        wiki.putPage("web", "b/x", "Other", "erin")
        wiki.putPage("web", "", "Home", "erin")
        for ((from, to) in listOf("a" to "b", "a" to "a", "a" to "a/x/y", "a" to "home", "home" to "c", "none" to "c")) {
            assertFailsWith<WikiException>("$name: $from to $to") { wiki.movePage("web", from, to, "erin") }
        }
        assertEquals(listOf("a", "a/x", "b/x", "home"), wiki.tree("web").map { it.path }, name)
        // Up one level, where the page's name is also that of its parent.
        wiki.putPage("web", "d/d", "Inner", "erin")
        wiki.putPage("web", "d/d/d", "Innermost", "erin")
        wiki.movePage("web", "d/d", "d", "erin")
        assertEquals(listOf("Inner", "Innermost"), wiki.tree("web", "d").map { it.bodyMd }, name)
    }

    @Test
    fun aPageThatIsNoLongerPublicLeavesNoAddressBehind() = onEveryStore { name, reopen ->
        val wiki = reopen()
        wiki.putPage("web", "secret", "Draft", "erin")
        wiki.movePage("web", "secret", "public/news", "erin")
        assertEquals(listOf("move"), wiki.history("web", "public/news", onlyPublic = true).map { it.action }, name)
        assertEquals(2, wiki.history("web", "public/news").size, name)
        wiki.movePage("web", "public/news", "hidden", "erin")
        assertFailsWith<WikiException>(name) { wiki.getPage("web", "public/news") }
    }

    @Test
    fun pagesStandInTheOrderPeopleGaveThem() = onEveryStore { name, reopen ->
        var wiki = reopen()
        for (p in listOf("a", "b", "c", "c/y", "c/z")) wiki.putPage("web", p, p, "erin")
        wiki.setOrder("web", "", listOf("c", "gone", "a", "b"), "erin")
        wiki.setOrder("web", "c", listOf("z", "y"), "erin")
        wiki = reopen()
        val order = wiki.order("web")
        assertEquals(listOf("c", "a", "b"), order[""], name)
        assertEquals(listOf("c", "c/z", "c/y", "a", "b"), orderedPaths(wiki.tree("web").map { it.path }, order), name)
        wiki.movePage("web", "b", "c/b", "erin", order = listOf("z", "b", "y"))
        wiki.movePage("web", "a", "first", "erin")
        wiki.putPage("web", "aa", "new", "erin")
        wiki = reopen()
        assertEquals(
            listOf("c", "c/z", "c/b", "c/y", "first", "aa"),
            orderedPaths(wiki.tree("web").map { it.path }, wiki.order("web")), name,
        )
    }

    @Test
    fun orderFilesReadBack() {
        val order = mapOf("" to listOf("b", "- a", "it's"), "x/y: z" to listOf("1", "true"))
        assertEquals(order.filterKeys { ':' !in it }, WikiOrderFile.parse(WikiOrderFile.render(order.filterKeys { ':' !in it })))
        assertEquals(emptyMap(), WikiOrderFile.parse("just text"))
        assertEquals(mapOf("" to listOf("z")), mapOf("" to listOf("a", "z")).moved("a", "z"))
    }

    @Test
    fun differencesShowOnlyWhatChanged() {
        fun show(a: String, b: String) = diffLines(a, b).joinToString("|") { "${it.op}${it.text}" }
        assertEquals("=a|-b|+x|=c|+d", show("a\nb\nc", "a\nx\nc\nd"))
        assertEquals("+a|+b", show("", "a\nb"))
        assertEquals("-a", show("a", ""))
        assertEquals("=a|=b", show("a\nb", "a\nb"))
        val big = diffLines((1..5000).joinToString("\n") { "a$it" }, (1..5000).joinToString("\n") { "b$it" })
        assertEquals(10_000, big.size)
    }

    @Test
    fun theWebsiteGetsHistoryDifferencesAndRestore() = testApplication {
        val people = mapOf("erin" to "owner", "vera" to "visitor").mapValues { MemberPrincipal(Member(id = it.key, name = it.key, role = it.value)) }
        val wiki = WikiService(InMemoryWikiStore())
        application { routing { WikiRoutes(SessionVerifier { people[it] }, wiki).install(this) } }
        wiki.putPage("web", "plan", "One", "erin")
        wiki.putPage("web", "plan", "One\nTwo", "erin", title = "Big plan")
        wiki.putPage("web", "notes", "See [[plan]].", "erin")
        wiki.movePage("web", "plan", "big/plan", "erin")

        suspend fun json(path: String, who: String = "erin"): JsonObject =
            CoreJson.parseToJsonElement(client.get("/api/wiki/web/$path") { cookie("__session", who) }.bodyAsText()).jsonObject
        val commits = json("history/big/plan")["commits"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Moved from plan", "Edited", "Created"), commits.map { it["message"]!!.jsonPrimitive.content })
        val edited = commits[1]["sha"]!!.jsonPrimitive.content
        val version = json("version/big/plan?commit=$edited")
        assertEquals("=One|+Two", version["diff"]!!.jsonArray.joinToString("|") { it.jsonObject["op"]!!.jsonPrimitive.content + it.jsonObject["text"]!!.jsonPrimitive.content })
        assertEquals("Big plan", version["details"]!!.jsonArray.single().jsonObject["to"]!!.jsonPrimitive.content)
        // Links to the old address still count.
        assertEquals("notes", json("pages/big/plan")["page"]!!.jsonObject["backlinks"]!!.jsonArray.single().jsonObject["path"]!!.jsonPrimitive.content)

        suspend fun restore(who: String, commit: String) = client.post("/api/wiki/web/restore") {
            cookie("__session", who)
            contentType(ContentType.Application.Json)
            setBody("""{"path":"big/plan","commit":"$commit"}""")
        }.status
        assertEquals(HttpStatusCode.Forbidden, restore("vera", edited))
        assertEquals(HttpStatusCode.NotFound, restore("erin", "nope"))
        assertEquals(HttpStatusCode.OK, restore("erin", commits[2]["sha"]!!.jsonPrimitive.content))
        assertEquals("One", wiki.getPage("web", "big/plan").bodyMd)

        suspend fun order(who: String) = client.put("/api/wiki/web/order") {
            cookie("__session", who)
            contentType(ContentType.Application.Json)
            setBody("""{"parent":"","names":["notes","big"]}""")
        }.status
        assertEquals(HttpStatusCode.Forbidden, order("vera"))
        assertEquals(HttpStatusCode.OK, order("erin"))
        assertEquals(listOf("notes", "big", "big/plan"), json("tree")["pages"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content })
        assertTrue(client.get("/api/wiki/web/history/big/plan") { cookie("__session", "vera") }.status == HttpStatusCode.Forbidden)
    }
}
