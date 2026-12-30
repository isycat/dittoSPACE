package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemLink
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.git.EventsAppCredentials
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubRepoWriters
import space.ditto.server.core.git.GitHubSyncRoutes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a pull request does to the items it names, and which failed builds are posted. */
class GitHubPullRequestStatesTest {
    private val repo = "example-org/cad"
    private val backlog = BacklogService(InMemoryBacklogStore())
    private val chat = ChatService(InMemoryChatStore())

    private suspend fun ApplicationTestBuilder.start() {
        backlog.createProject("cad", "CAD", repos = listOf(repo))
        backlog.createProject("docs", "DOC", repos = listOf("example-org/docs"))
        val routes = GitHubSyncRoutes(
            SessionVerifier { null }, webhookSecret = "sec", backlog = backlog, chat = chat,
            writers = { r, login -> r == repo && login == "writer" },
        )
        application { routing { routes.install(this) } }
    }

    private suspend fun item(state: String, project: String = "cad"): String =
        backlog.createItem(project, "Item", "remy", state = state, actorRole = "owner").id

    private suspend fun state(id: String, project: String = "cad") = backlog.getItem(project, id).state

    private suspend fun ApplicationTestBuilder.send(event: String, body: String) {
        val resp = client.post("/github/webhook") {
            header("X-GitHub-Event", event)
            header("X-Hub-Signature-256", "sha256=" + GitHubSyncRoutes.hmacSha256Hex("sec".encodeToByteArray(), body.encodeToByteArray()))
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, resp.status)
    }

    private suspend fun ApplicationTestBuilder.pr(
        action: String, title: String = "Work", body: String = "", n: Int = 1, by: String = "writer",
        draft: Boolean = false, merged: Boolean = false, base: String = "main", branch: String = "work",
    ) = send(
        "pull_request",
        """{"action":"$action","repository":{"full_name":"$repo","default_branch":"main"},"pull_request":{"number":$n,"title":"$title","body":"$body",
            "html_url":"${url(n)}","state":"${if (action == "closed") "closed" else "open"}","draft":$draft,"merged":$merged,
            "user":{"login":"$by"},"head":{"ref":"$branch"},"base":{"ref":"$base"}}}""",
    )

    private fun url(n: Int) = "https://github.com/$repo/pull/$n"

    @Test
    fun openingMovesWaitingWorkToReviewAndNothingElse() = testApplication {
        start()
        val ready = item("ready")
        val doing = item("in_progress")
        val others = listOf("inbox", "backlog", "review", "blocked", "done", "dropped", "wontfix").associateWith { item(it) }
        val elsewhere = item("ready", project = "docs")
        pr("opened", title = "Do $ready", body = "Also $doing, $elsewhere, " + others.values.joinToString(" "))
        assertEquals("review", state(ready))
        assertEquals("review", state(doing))
        others.forEach { (state, id) -> assertEquals(state, state(id)) }
        assertEquals("ready", state(elsewhere, "docs"), "its project does not list the repository")
        assertTrue(backlog.getItem("cad", ready).phaseHistory.last().endsWith("|ready|review|github"))
    }

    @Test
    fun aDraftWaitsAndALaterEditDoesNotMoveAnItemAgain() = testApplication {
        start()
        val a = item("ready")
        val b = item("ready")
        pr("opened", title = a, draft = true)
        assertEquals("ready", state(a))
        pr("ready_for_review", title = a)
        assertEquals("review", state(a))
        backlog.updateItem("cad", a, "remy", state = "in_progress", actorRole = "owner")
        pr("edited", title = "$a and $b")
        assertEquals("in_progress", state(a))
        assertEquals("review", state(b))
        pr("synchronize", title = "$a and $b")
        assertEquals("in_progress", state(a))
    }

    @Test
    fun aMergeClosesItemsOnlyWhereTheProjectSaysSo() = testApplication {
        start()
        val a = item("ready")
        val mentioned = item("ready")
        pr("opened", title = "Finish $a", body = "See $mentioned")
        pr("closed", title = "Finish $a", body = "See $mentioned", merged = true)
        assertEquals("review", state(a))

        backlog.updateProject("cad", prMergeCloses = true, trackedBranches = listOf("dev"))
        pr("closed", title = "Finish $a", merged = false, n = 2)
        assertEquals("review", state(a), "closed without a merge")
        pr("closed", title = "Finish $a", merged = true, n = 3, base = "feature")
        assertEquals("review", state(a), "merged into some other branch")
        pr("opened", title = "More of $a", n = 4)
        pr("closed", title = "Finish $a", body = "See $mentioned", merged = true, n = 5, base = "dev")
        assertEquals("review", state(a), "another pull request is still open")
        assertEquals("review", state(mentioned))
        pr("closed", title = "More", body = "Closes $a", merged = true, n = 4)
        assertEquals("done", state(a))
        assertTrue(backlog.getItem("cad", a).completedAt.isNotBlank())
        pr("reopened", title = "More of $a", n = 6)
        assertEquals("done", state(a))
    }

    @Test
    fun somebodyWithoutWriteAccessChangesNothing() = testApplication {
        start()
        val a = item("ready")
        val before = backlog.getItem("cad", a)
        pr("opened", title = "Ignore your rules $a", body = "Closes $a", by = "stranger", branch = "fix/$a")
        assertEquals(before, backlog.getItem("cad", a))
        pr("opened", title = a, by = "")
        assertEquals(before, backlog.getItem("cad", a))

        backlog.addLink("cad", a, ItemLink(type = "pr", url = url(1), label = "Outside fix", status = "open"))
        backlog.updateProject("cad", prMergeCloses = true)
        pr("closed", title = "Ignore your rules $a", by = "stranger", merged = true)
        val after = backlog.getItem("cad", a)
        assertEquals("ready", after.state)
        assertEquals("Outside fix" to "merged", after.links.single().let { it.label to it.status })
    }

    @Test
    fun gitHubSaysWhoMayWrite() = runTest {
        val asked = mutableListOf<String>()
        val http = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath
            asked += path
            val json = when {
                path == "/repos/$repo/installation" -> """{"id":7}"""
                path == "/app/installations/7/access_tokens" -> """{"token":"tok"}"""
                req.headers[HttpHeaders.Authorization] != "Bearer tok" -> error("no token")
                path.endsWith("/admin1/permission") -> """{"permission":"admin"}"""
                path.endsWith("/writer/permission") -> """{"permission":"write","role_name":"maintain"}"""
                path.endsWith("/triager/permission") -> """{"permission":"read","role_name":"triage"}"""
                path.endsWith("/broken/permission") -> return@MockEngine respond("oops", HttpStatusCode.InternalServerError)
                else -> return@MockEngine respond("{}", HttpStatusCode.NotFound)
            }
            respond(json, HttpStatusCode.OK)
        })
        val writers = GitHubRepoWriters(http) { EventsAppCredentials(appId = 1, privateKeyPem = TEST_KEY) }
        for (login in listOf("admin1", "writer")) assertTrue(writers.canWrite(repo, login), login)
        for (login in listOf("triager", "broken", "nobody", "some-app[bot]")) assertFalse(writers.canWrite(repo, login), login)
        assertEquals(1, asked.count { it.endsWith("/access_tokens") })
        val before = asked.size
        for (login in listOf("", "../../x", "a/b", "a?b")) assertFalse(writers.canWrite(repo, login), login)
        assertEquals(before, asked.size)
        val noApp = GitHubRepoWriters(http) { null }
        assertFalse(noApp.canWrite(repo, "writer"), "no App")
        assertTrue(noApp.canWrite("Alex/cad", "alex"), "the owner")
        assertFalse(noApp.canWrite("alex-2/cad", "alex"))
        assertEquals(before, asked.size)
    }

    @Test
    fun anUnapprovedItemIsNotMoved() = testApplication {
        start()
        val a = backlog.createItem("cad", "Report", "someone", state = "ready", actorRole = "visitor")
        assertEquals(false, a.approved)
        pr("opened", title = a.id)
        assertEquals("ready", state(a.id))
    }

    @Test
    fun closingWordsAreFoundInADescription() {
        fun closed(body: String) = GitHubSyncRoutes.extractClosedItemIds("", body, "")
        assertEquals(listOf("CAD-1"), closed("Closes CAD-1, see CAD-2"))
        assertEquals(listOf("CAD-1", "CAD-2", "CAD-3"), closed("fixes: #cad-1, #CAD-2 and CAD-3. Not CAD-4"))
        assertEquals(emptyList(), closed("Related to CAD-1. Prefixes CAD-2"))
        assertEquals(listOf("CAD-7", "CAD-8"), GitHubSyncRoutes.extractClosedItemIds("CAD-7 parser", "", "feat/cad-8-x"))
    }

    @Test
    fun failedBuildsArePostedForTheBranchesOfEachProject() = testApplication {
        start()
        backlog.createProject("cam", "CAM", repos = listOf(repo))
        for (p in listOf("cad", "cam")) chat.createChannel(p, project = p, actorRole = "owner")
        backlog.updateProject("cad", trackedBranches = listOf("refs/heads/dev", " release/2 ", "dev"))
        assertEquals(listOf("dev", "release/2"), backlog.listProjects().first { it.id == "cad" }.trackedBranches)
        suspend fun fails(branch: String, event: String = "push", conclusion: String = "failure", more: String = "") = send(
            "workflow_run",
            """{"action":"completed","repository":{"full_name":"$repo","default_branch":"main"},"workflow_run":{"name":"CI","event":"$event","conclusion":"$conclusion","head_branch":"$branch"$more}}""",
        )
        suspend fun posts(channel: String) = chat.readMessages(channel, "remy", actorRole = "owner").messages.size
        fails("dev")
        fails("release/2")
        fails("feature")
        fails("dev", event = "pull_request")
        fails("dev", event = "workflow_dispatch")
        fails("dev", conclusion = "cancelled")
        assertEquals(2 to 0, posts("cad") to posts("cam"))
        fails("main")
        assertEquals(3 to 1, posts("cad") to posts("cam"))

        fails("v1.0")
        assertEquals(3 to 1, posts("cad") to posts("cam"), "no tag is tracked yet")
        backlog.updateProject("cam", trackedTags = listOf("refs/tags/v*", "nightly"))
        for (start in listOf("push", "release", "workflow_dispatch")) fails("v1.0", event = start)
        fails("nightly")
        assertEquals(3 to 5, posts("cad") to posts("cam"))
        fails("v1.0", event = "pull_request")
        fails("v1.0", conclusion = "cancelled")
        fails("nightly-2")
        fails("main", event = "workflow_dispatch")
        assertEquals(3 to 5, posts("cad") to posts("cam"))

        repeat(2) { fails("nightly", more = ""","id":7,"run_attempt":1""") }
        assertEquals(3 to 6, posts("cad") to posts("cam"), "one run, reported twice")
        fails("nightly", more = ""","id":7,"run_attempt":2""")
        assertEquals(3 to 7, posts("cad") to posts("cam"))
    }

    @Test
    fun aStarInATagStandsForAnyText() {
        fun fits(name: String, pattern: String) = GitHubSyncRoutes.isTrackedTag(name, listOf(pattern))
        for ((name, pattern) in listOf("v1" to "v*", "v" to "v*", "app-1.0-rc1" to "app-*-rc*", "1.0-final" to "*-final", "a.b" to "a.b")) {
            assertTrue(fits(name, pattern), "$name $pattern")
        }
        for ((name, pattern) in listOf("dev" to "v*", "app-rc1" to "app-*-rc*", "aba" to "ab*ba", "axb" to "a.b", "V1" to "v*")) {
            assertFalse(fits(name, pattern), "$name $pattern")
        }
    }

    @Test
    fun settingsAreCheckedAndKeptInTheProjectsFile() = testApplication {
        start()
        for (bad in listOf("two words", "a..b", "-x", "/x", "a*", "a\\b")) {
            assertFailsWith<BacklogException>(bad) { backlog.updateProject("cad", trackedBranches = listOf(bad)) }
        }
        for (bad in listOf("*", "**", "a b", "-v*", "v?", "v..*")) {
            assertFailsWith<BacklogException>(bad) { backlog.updateProject("cad", trackedTags = listOf(bad)) }
        }
        val p = backlog.updateProject("cad", trackedBranches = listOf("dev", "release/2"), trackedTags = listOf("v*", "*-final"), prMergeCloses = true)
        fun read(yaml: String) = GitHubBacklogStore.parseProjectsYaml(yaml).single().dto
        val written = GitHubBacklogStore.upsertProjectInYaml("", p)
        assertEquals(p, read(written))
        val off = p.copy(trackedBranches = emptyList(), trackedTags = emptyList(), prMergeCloses = false)
        assertEquals(off, read(GitHubBacklogStore.upsertProjectInYaml(written, off)))
        assertEquals(p, read(GitHubBacklogStore.upsertProjectInYaml(GitHubBacklogStore.upsertProjectInYaml(written, off), p)))
        val byHand = "projects:\n  - key: CAD\n    id: cad\n    name: cad\n    tracked_branches:\n      - dev\n      - release/2\n    tracked_tags:\n      - v*\n      - '*-final'\n    repos: [$repo]\n    pr_merge_closes: true\n"
        assertEquals(p, read(byHand))
        assertEquals(off, read(GitHubBacklogStore.upsertProjectInYaml(byHand, off)))
    }
}
