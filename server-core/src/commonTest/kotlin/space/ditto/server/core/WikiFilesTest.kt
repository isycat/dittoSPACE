package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitHubWikiStore
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.git.gitBlobSha
import space.ditto.server.core.local.LocalVaultWikiStore
import space.ditto.server.core.wiki.WikiException
import space.ditto.server.core.wiki.WikiFile
import space.ditto.server.core.wiki.WikiPage
import space.ditto.server.core.wiki.WikiService
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What a wiki page keeps in its file, so that it is still there after a restart. */
class WikiFilesTest {
    private val page = WikiPage(
        space = "web", path = "design/menus", title = "Menus: open & \"close\"", bodyMd = "---\nnot: front matter\n---\n\n# Text\n",
        sha = "", updatedBy = "erin", updatedAt = "2026-12-30T04:00:00Z", kind = "decision", status = "accepted",
        tags = listOf("ui", "a: b", "- c", "[d], e", "2026"), createdAt = "2026-12-01T10:00:00Z", authors = listOf("remy", "erin"),
        extraFront = mapOf("aliases" to listOf("aliases:", "  - other name")),
    )

    @Test
    fun gitBlobShaIsWhatGitGives() {
        assertEquals("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391", gitBlobSha(""))
        assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", gitBlobSha("hello\n"))
        assertEquals("2cd7f6ab74f979fcc611fa211956757e4a50d156", gitBlobSha("é".repeat(100)))
        assertEquals("1cd935d1b8f8dd847ba253daca9506ce2fb0591e", gitBlobSha("a".repeat(3000)))
    }

    @Test
    fun aPageReadsBackAsItWasWritten() {
        val raw = WikiFile.render(page)
        assertEquals(page.copy(sha = "s"), WikiFile.parse("web", "design/menus", "s", raw))
        assertTrue("updated: 2026-12-30T04:00:00Z\n" in raw, raw)
    }

    @Test
    fun filesOfEarlierVersionsAreRead() {
        val old = "---\ntitle: Old\ncreated: 2026-12-19 01:16Z\nupdated: 2026-12-19 01:20Z\nauthors:\n  - erin\ntags: [a, 'b, c']\n---\nText"
        val read = WikiFile.parse("web", "x", "s", old)
        assertEquals("Old", read.title)
        assertEquals("Text", read.bodyMd)
        assertEquals("erin", read.updatedBy)
        assertEquals("2026-12-19 01:20Z", read.updatedAt)
        assertEquals(listOf("a", "b, c"), read.tags)

        val bare = WikiFile.parse("web", "some-page", "s", "```\n# not a title\n```\n# Title\nText")
        assertEquals("Title", bare.title)
        assertEquals("", bare.updatedAt)
        assertEquals("Some page", WikiFile.parse("web", "some-page", "s", "Text").title)

        // A line of dashes is a line, also when a second one follows.
        val dashes = "---\nHello there.\n---\nMore"
        assertEquals(dashes, WikiFile.parse("web", "x", "s", dashes).bodyMd)
    }

    @Test
    fun publicAndHomePagesHaveTheirOwnFiles() {
        for ((path, file) in listOf("home" to "web/_home.md", "public" to "public/web/home.md", "public/a/b" to "public/web/a/b.md", "a/b" to "web/a/b.md")) {
            assertEquals(file, WikiFile.pathOf("web", path))
            assertEquals("web" to path, WikiFile.pageAt(file))
        }
        assertEquals("web" to "home", WikiFile.pageAt("web/home.md"))
        assertEquals(null, WikiFile.pageAt("web/_order.yaml"))
    }

    private suspend fun waitFor(what: String, check: () -> Boolean) {
        val worker = GitWorker()
        repeat(200) {
            if (check()) return
            worker.pull("wait", 1.seconds) { delay(20) }
        }
        error("never happened: $what")
    }

    private fun service(repo: FakeDataRepo) = WikiService(GitHubWikiStore(repo.client, git = GitWorker()))

    @Test
    fun everythingAboutAPageIsStillThereAfterARestart() = runTest {
        val repo = FakeDataRepo(mapOf("wiki/web/notes.md" to "# Notes\nOld words, see [[design/menus]]."))
        val wiki = service(repo)
        val saved = wiki.putPage("web", "design/menus", "Words", "erin", title = "All menus", kind = "decision", status = "accepted", tags = listOf("ui"))
        val home = wiki.putPage("web", "", "Welcome", "remy")
        waitFor("both pushed") { repo.commits.size == 3 }
        assertEquals("wiki(web): create design/menus\n\nWiki-Author: erin", repo.commits[1].message)

        val restarted = service(repo)
        assertEquals(saved, restarted.getPage("web", "design/menus"))
        assertEquals(listOf(saved, home), restarted.tree("web").filter { it.path != "notes" })
        assertEquals(listOf("notes"), restarted.search("old words").map { it.path })

        // The sha did not change with the push or the restart, so an open editor can still save.
        val again = restarted.putPage("web", "design/menus", "More words", "remy", baseSha = saved.sha)
        assertEquals("All menus", again.title)
        assertEquals(listOf("erin", "remy"), again.authors)
        assertEquals("decision", again.kind)
        waitFor("pushed") { repo.commits.size == 4 }
        assertEquals(again, service(repo).getPage("web", "design/menus"))
        assertFailsWith<WikiException> { restarted.putPage("web", "design/menus", "x", "erin", baseSha = saved.sha) }
    }

    @Test
    fun allPagesAreReadInOneRequestOrOneByOne() = runTest {
        val repo = FakeDataRepo((1..30).associate { "wiki/web/p$it.md" to "Word$it" })
        assertEquals(1, service(repo).search("word17").size)
        assertEquals(listOf("GET git/trees/main", "POST /graphql"), repo.requests.toList())

        val without = FakeDataRepo((1..30).associate { "wiki/web/p$it.md" to "Word$it" }).apply { graphQl = false }
        assertEquals(1, service(without).search("word17").size)
    }

    @Test
    fun changesMadeInTheRepoShowUp() = runTest {
        val repo = FakeDataRepo(mapOf("wiki/web/a.md" to "One", "wiki/web/b.md" to "Two"))
        val store = GitHubWikiStore(repo.client, git = GitWorker())
        val wiki = WikiService(store)
        assertEquals(2, wiki.tree("web").size)
        repo.commit("wiki/web/a.md", "Changed", "by hand")
        repo.commit("wiki/web/b.md", null, "by hand")
        store.refreshPaths(listOf("wiki/web/a.md", "wiki/web/b.md", "items/web/WEB-1.md"))
        assertEquals(listOf("Changed"), wiki.tree("web").map { it.bodyMd })
        repo.commit("wiki/web/c.md", "Three", "by hand")
        store.reload()
        assertEquals(listOf("a", "c"), wiki.tree("web").map { it.path })
    }

    @Test
    fun aWikiThatCannotBeReadIsNotShownAsEmpty() = runTest {
        val broken = GitHubClient(
            http = HttpClient(MockEngine { respondError(HttpStatusCode.BadGateway) }),
            owner = "org", repo = "data", tokenProvider = { "tok" },
        )
        val e = assertFailsWith<WikiException> { WikiService(GitHubWikiStore(broken, git = GitWorker())).tree("web") }
        assertEquals("unavailable", e.code)
    }

    @Test
    fun aVaultKeepsEverythingAndReadsOlderFiles() = runTest {
        val dir = "build/tmp/wiki-vault-${Random.nextLong().toULong()}"
        try {
            writeFileBytes("$dir/wiki/web/home.md", "Old home".encodeToByteArray())
            writeFileBytes("$dir/wiki/web/public/faq.md", "Old faq".encodeToByteArray())
            writeFileBytes("$dir/wiki/public/web/guide.md", "Guide".encodeToByteArray())
            val wiki = WikiService(LocalVaultWikiStore(dir))
            assertEquals(listOf("home", "public/faq", "public/guide"), wiki.tree("web").map { it.path })
            val home = wiki.putPage("web", "", "New home", "erin", title = "Start", tags = listOf("t"))
            val faq = wiki.putPage("web", "public/faq", "New faq", "erin")
            val restarted = WikiService(LocalVaultWikiStore(dir))
            assertEquals(home, restarted.getPage("web", ""))
            assertEquals(faq, restarted.getPage("web", "public/faq"))
            assertEquals(listOf("wiki/public/web/faq.md", "wiki/public/web/guide.md", "wiki/web/_home.md"), listFilesRecursive("$dir/wiki").map { "wiki/" + it.replace('\\', '/') }.sorted())
        } finally {
            listFilesRecursive(dir).forEach { deleteFile("$dir/$it") }
        }
    }

    @Test
    fun aPageOverTheLimitIsRefused() = runTest {
        val e = assertFailsWith<WikiException> { service(FakeDataRepo()).putPage("web", "big", "é".repeat(33_000), "erin") }
        assertEquals("too_large", e.code)
    }
}
