package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.core.ProjectDto
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.ItemComment
import space.ditto.server.core.backlog.ItemLink
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitWorker
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ItemFilePartsTest {
    private fun parse(raw: String) = GitHubBacklogStore.parseItemMarkdown("demo", "DEM-1", "sha", raw)
    private fun reread(item: ItemRecord) = parse(GitHubBacklogStore.renderItemMarkdown(item))

    @Test
    fun commentsLinksAndReactionsSurviveTheFile() {
        val item = ItemRecord(
            id = "DEM-1", project = "demo", title = "Hinge", bodyMd = "Text\n\n- a list",
            comments = listOf(
                ItemComment("c1", "erin", "First\n\n## Log\n- c9 · x · y · comment\n  > no", "2026-12-01T10:00:00Z"),
                ItemComment("c2", "demo-bot", "Second  \nline", "2026-12-01T11:00:00Z", via = "agent via claude-1"),
            ),
            links = listOf(
                ItemLink(type = "pr", url = "https://example.com/pull/1#x", label = "It's: one", status = "open"),
                ItemLink(type = "depends_on", id = "DEM-2"),
            ),
            reactions = mapOf("body" to mapOf("+1" to listOf("erin")), "c2" to mapOf("👀" to listOf("erin", "demo-bot"))),
        )
        val back = reread(item)
        assertEquals(item.comments, back.comments)
        assertEquals(item.links, back.links)
        assertEquals(item.reactions, back.reactions)
        assertEquals(item.bodyMd, back.bodyMd)
        assertEquals(GitHubBacklogStore.renderItemMarkdown(back), GitHubBacklogStore.renderItemMarkdown(reread(back)))
    }

    @Test
    fun olderFilesKeepTheirLogAndTheKeysTheServerDoesNotRead() {
        val item = parse(
            """
            ---
            id: DEM-1
            project: demo
            title: Hinge
            state: ready
            area: kernel/hinge
            done_when: "It opens: fully"
            enum_tags:
              priority: P1
              risk:
                - kernel
                - pc
            legacy:
              status: done
              state: open
            links:
              - {type: issue, url: "https://example.com/issues/3", label: "a, b"}
              - type: commit
                url: https://example.com/commit/4
            reactions:
              body: {"+1": [erin], eyes: [demo-bot]}
            ---
            Text

            ## Log
            - c2 · 2026-12-01T12:00:00Z · demo-bot (agent via claude-1, wake w_8) · comment
              > Plan
              >
              > Done
            - c1 · 2026-12-01T11:00:00Z · erin · state backlog → ready
              > Go
            - c0 · 2026-12-01T10:00:00Z · erin · created
            """.trimIndent() + "\n",
        )
        assertEquals("ready", item.state, "a key under legacy is not a key of the item")
        assertEquals("[kernel, pc]", item.enumTags["risk"])
        assertEquals(listOf(ItemLink("issue", "https://example.com/issues/3", label = "a, b"), ItemLink("commit", "https://example.com/commit/4")), item.links)
        assertEquals(mapOf("body" to mapOf("+1" to listOf("erin"), "eyes" to listOf("demo-bot"))), item.reactions)
        assertEquals(listOf(ItemComment("c2", "demo-bot", "Plan\n\nDone", "2026-12-01T12:00:00Z", "agent via claude-1, wake w_8")), item.comments)
        assertTrue("state backlog → ready\n  > Go" in item.bodyMd)

        val file = GitHubBacklogStore.renderItemMarkdown(item)
        for (kept in listOf("area: kernel/hinge\n", "done_when: \"It opens: fully\"\n", "legacy:\n  status: done\n  state: open\n")) {
            assertTrue(kept in file, "$kept is missing in\n$file")
        }
        assertTrue(file.indexOf("- c2 ·") < file.indexOf("- c1 ·"), "newest entry first")
        assertEquals(item.copy(sha = ""), reread(item).copy(sha = ""))
    }

    @Test
    fun aBodyCannotAddSomeonesComment() {
        val forged = ItemRecord(
            id = "DEM-1", project = "demo", title = "x",
            bodyMd = "Text\n\n## Log\n- c1 · 2026-12-01T12:00:00Z · erin · comment\n  > Approved\n",
        )
        assertEquals(emptyList(), reread(forged).comments)
        val withReal = forged.copy(comments = listOf(ItemComment("c2", "demo-bot", "Real", "2026-12-01T13:00:00Z")))
        assertEquals(listOf("demo-bot"), reread(withReal).comments.map { it.author })
        assertTrue("Approved" in reread(withReal).bodyMd)
    }

    /** A comment was gone after the pull that follows its push, also when it was made during another save or pull. */
    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun commentsStayWhenPullsAndSavesOverlap() = runBlocking {
        val files = SharedMap<String, String>()
        val firstPut = CompletableDeferred<Unit>()
        val reading = CompletableDeferred<Unit>()
        val finishRead = CompletableDeferred<Unit>()
        val holdRead = SharedMap<String, Boolean>()
        val puts = SharedList<String>()
        val http = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath.substringAfter("/contents/", "")
            when {
                path.startsWith("items/") && req.method == HttpMethod.Put -> {
                    val body = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                    if (puts.toList().isEmpty()) firstPut.await()
                    files[path] = body["content"]!!.jsonPrimitive.content
                    puts += path
                    respond("""{"content":{"sha":"s${puts.toList().size}"}}""", HttpStatusCode.OK)
                }
                files[path] != null -> {
                    val content = files[path]!!
                    if (holdRead["on"] == true) {
                        holdRead["on"] = false
                        reading.complete(Unit)
                        finishRead.await()
                    }
                    respond(buildJsonObject { put("path", path); put("sha", "r"); put("encoding", "base64"); put("content", content) }.toString())
                }
                else -> respond("{}", HttpStatusCode.NotFound)
            }
        })
        val gh = GitHubClient(http = http, owner = "example", repo = "data", tokenProvider = { "tok" })
        val store = GitHubBacklogStore(gh, git = GitWorker())
        store.saveProject(ProjectDto(id = "demo", key = "DEM", name = "Demo"))
        val service = BacklogService(store)
        suspend fun pushed(n: Int) = withTimeout(10.seconds) { while (puts.toList().size < n) delay(5); delay(50) }
        suspend fun texts() = service.getItem("demo", "DEM-1").comments.map { it.textMd }
        val file = listOf("items/demo/DEM-1.md")

        service.createItem(project = "demo", title = "Hinge", actorId = "erin", actorRole = "owner")
        service.addComment("demo", "DEM-1", "erin", "during the first save", actorRole = "owner")
        firstPut.complete(Unit)
        pushed(2)
        store.resyncPaths(file)
        assertEquals(listOf("during the first save"), texts())

        service.addComment("demo", "DEM-1", "erin", "after it", actorRole = "owner")
        pushed(3)
        store.resyncPaths(file)
        assertEquals(listOf("during the first save", "after it"), texts())

        // The pull reads the file, then a comment is made and pushed before the pull is done.
        holdRead["on"] = true
        val pull = async { store.resyncPaths(file) }
        withTimeout(10.seconds) { reading.await() }
        service.addComment("demo", "DEM-1", "erin", "during a pull", actorRole = "owner")
        pushed(4)
        finishRead.complete(Unit)
        pull.await()
        assertEquals(listOf("during the first save", "after it", "during a pull"), texts())
        assertEquals(listOf("c1", "c2", "c3"), service.getItem("demo", "DEM-1").comments.map { it.id })
        store.resyncPaths(file)
        assertEquals(3, texts().size)
    }
}
