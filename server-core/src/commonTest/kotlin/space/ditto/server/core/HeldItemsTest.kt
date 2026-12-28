package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.reports.BugReportRoutes
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Unapproved items are in Firestore only, survive a restart there, and reach the data repo once approved. */
@OptIn(ExperimentalEncodingApi::class)
class HeldItemsTest {
    /** A data repo and a Firestore database that outlive the server. */
    private class World {
        val files = SharedMap<String, String>()
        val messages = SharedList<String>()
        val docs = SharedMap<String, JsonObject>()
        val down = SharedSet<String>()

        init {
            files["config/projects.yaml"] = "projects:\n  - id: demo\n    key: DEM\n    name: Demo\n"
        }

        private val github = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath.substringAfter("/contents/", "").decodeURLPart()
            when {
                "github" in down -> respond("{}", HttpStatusCode.ServiceUnavailable)
                "/git/trees/" in req.url.encodedPath -> respond(buildJsonObject {
                    put("tree", buildJsonArray {
                        for (f in files.keys) add(buildJsonObject { put("path", f); put("type", "blob"); put("sha", "s") })
                    })
                }.toString())
                req.method == HttpMethod.Put -> {
                    val body = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                    files[path] = Base64.decode(body["content"]!!.jsonPrimitive.content).decodeToString()
                    messages += body["message"]!!.jsonPrimitive.content
                    respond("""{"content":{"sha":"s"}}""")
                }
                req.method == HttpMethod.Delete -> {
                    files.remove(path)
                    respond("{}")
                }
                files[path] != null -> respond(buildJsonObject {
                    put("path", path); put("sha", "s"); put("encoding", "base64")
                    put("content", Base64.encode(files[path]!!.encodeToByteArray()))
                }.toString())
                else -> respond("{}", HttpStatusCode.NotFound)
            }
        })

        private fun doc(path: String) = buildJsonObject {
            put("name", "projects/test/databases/(default)/documents/$path")
            put("fields", docs[path]!!)
        }

        private val firestore = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath.substringAfter("/documents", "").trimStart('/').decodeURLPart()
            when {
                "firestore" in down -> respond("{}", HttpStatusCode.ServiceUnavailable)
                path.endsWith(":runQuery") -> {
                    val filter = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString())
                        .jsonObject["structuredQuery"]!!.jsonObject["where"]?.jsonObject?.get("fieldFilter")?.jsonObject
                    val field = filter?.get("field")?.jsonObject?.get("fieldPath")?.jsonPrimitive?.content
                    respond(buildJsonArray {
                        for (p in docs.keys.filter { it.startsWith("items/") && (field == null || docs[it]!![field] == filter["value"]) }) {
                            add(buildJsonObject { put("document", doc(p)) })
                        }
                    }.toString())
                }
                req.method == HttpMethod.Patch -> {
                    docs[path] = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject["fields"]!!.jsonObject
                    respond(doc(path).toString())
                }
                req.method == HttpMethod.Delete -> {
                    docs.remove(path)
                    respond("{}")
                }
                path == "boards" -> respond(buildJsonObject {
                    put("documents", buildJsonArray { for (p in docs.keys.filter { it.startsWith("boards/") }) add(doc(p)) })
                }.toString())
                docs[path] != null -> respond(doc(path).toString())
                else -> respond("{}", HttpStatusCode.NotFound)
            }
        })

        val database = FirestoreClient(firestore, object : TokenProvider { override suspend fun accessToken() = "t" }, "test")

        fun store() = GitHubBacklogStore(
            GitHubClient(http = github, owner = "o", repo = "r", tokenProvider = { "t" }),
            firestore = database,
            git = GitWorker(retryDelays = emptyList()),
        )

        /** A started server. Calling it again is a restart. */
        fun server() = BacklogService(store())

        fun file(id: String) = files["items/demo/$id.md"]
        fun held(id: String) = docs["items/demo~$id"]?.get("held") != null
        suspend fun until(what: () -> Boolean) = withTimeout(10.seconds) { while (!what()) delay(5) }
    }

    private suspend fun BacklogService.report(title: String = "SECRET title"): ItemRecord = createItem(
        project = "demo", title = title, actorId = "anonymous", actorRole = "default", kind = "bug",
        state = "triage", tags = listOf("bug-report"), bodyMd = "SECRET text",
    )

    private fun test(block: suspend World.() -> Unit) = runBlocking { World().block() }

    private suspend fun World.pushOrdinary(s: BacklogService, title: String): ItemRecord {
        val item = s.createItem(project = "demo", title = title, actorId = "erin", actorRole = "owner")
        until { file(item.id) != null }
        return item
    }

    @Test
    fun aReportIsNotInTheRepoWhateverHappensToItBeforeApproval() = test {
        val s = server()
        val id = s.report().id
        s.addComment("demo", id, "erin", "SECRET comment", actorRole = "owner")
        s.updateItem("demo", id, "erin", priority = "p1", actorRole = "owner")
        val other = s.report("SECRET other").id
        s.dismissItem("demo", other, "erin", actorRole = "owner")
        // Pushes are made in order, so the earlier ones would be done.
        pushOrdinary(s, "ordinary")
        assertEquals(1, messages.toList().size, "${messages.toList()}")
        assertFalse(files.values.any { "SECRET" in it })
        assertTrue(held(id) && held(other))
    }

    @Test
    fun itSurvivesARestartWhole() = test {
        val first = server()
        val id = first.report().id
        val before = first.addComment("demo", id, "erin", "a comment", actorRole = "owner")

        val restarted = server()
        val listed = restarted.listItems("demo").single()
        assertFalse(listed.approved)
        for (read in listOf(listed, restarted.getItem("demo", id), server().getItem("demo", id), server().findItemById(id)!!)) {
            assertEquals(listOf("SECRET title", "SECRET text", "triage", "anonymous"), listOf(read.title, read.bodyMd, read.state, read.createdBy))
            assertEquals(before.comments, read.comments)
        }
        assertEquals("DEM-2", restarted.report("next").id, "its number is taken")
    }

    @Test
    fun approvalWritesItToTheRepo() = test {
        server().report()
        val s = server()
        s.addComment("demo", "DEM-1", "erin", "a comment", actorRole = "owner")
        s.approveItem("demo", "DEM-1", "erin", actorRole = "owner")
        until { !held("DEM-1") && file("DEM-1") != null }
        val file = GitHubBacklogStore.parseItemMarkdown("demo", "DEM-1", "s", file("DEM-1")!!)
        assertTrue(file.approved)
        assertEquals(listOf("SECRET title", "SECRET text", "backlog"), listOf(file.title, file.bodyMd, file.state))
        assertEquals(1, file.comments.size)
        assertFalse("file_md" in docs["items/demo~DEM-1"]!!)
        assertFalse("held" in docs["boards/demo"].toString(), "${docs["boards/demo"]}")
        // From here on it is an ordinary item.
        s.updateItem("demo", "DEM-1", "erin", title = "renamed", actorRole = "owner")
        until { "renamed" in file("DEM-1")!! }
        assertEquals("renamed", server().getItem("demo", "DEM-1").title)
    }

    @Test
    fun anApprovalThatWasNotPushedIsPushedAfterARestart() = test {
        val s = server()
        s.report()
        down += "github"
        s.approveItem("demo", "DEM-1", "erin", actorRole = "owner")
        delay(100)
        assertTrue(held("DEM-1") && file("DEM-1") == null)
        down.remove("github")

        assertTrue(server().listItems("demo").single().approved)
        until { file("DEM-1") != null && !held("DEM-1") }
    }

    @Test
    fun aNewerFileInTheRepoWinsOverAnApprovedCopy() = test {
        val s = server()
        s.report()
        down += "github"
        s.approveItem("demo", "DEM-1", "erin", actorRole = "owner")
        delay(100)
        down.remove("github")
        // The push went through, but its answer and the release did not, and then someone edited the file.
        files["items/demo/DEM-1.md"] = "---\nid: DEM-1\ntitle: edited by hand\nstate: ready\napproved: true\n---\n\nText\n"
        assertEquals("edited by hand", server().listItems("demo").single().title)
        assertFalse(held("DEM-1"))
        assertTrue("edited by hand" in file("DEM-1")!!)
    }

    @Test
    fun aReportThatCannotBeStoredFailsAndLeavesNothing() = test {
        val s = server()
        s.listItems("demo")
        down += "firestore"
        assertFailsWith<BacklogException> { s.report() }
        assertEquals(emptyList(), s.listItems("demo"))
        assertEquals(emptyList(), messages.toList())
        down.remove("firestore")
        s.report()
        // Neither a change nor an approval counts unless it is stored.
        down += "firestore"
        assertFailsWith<BacklogException> { s.approveItem("demo", s.listItems("demo").single().id, "erin", actorRole = "owner") }
        assertFalse(s.listItems("demo").single().approved)
        assertEquals(emptyList(), messages.toList())
    }

    @Test
    fun noNumberIsGivenOutWhileTheHeldItemsAreUnknown() = test {
        val id = server().report().id
        down += "firestore"
        val s = server()
        assertFailsWith<Exception> { s.createItem(project = "demo", title = "ordinary", actorId = "erin", actorRole = "owner") }
        down.remove("firestore")
        assertEquals("DEM-2", s.createItem(project = "demo", title = "ordinary", actorId = "erin", actorRole = "owner").id)
        assertEquals("SECRET text", s.getItem("demo", id).bodyMd)
    }

    @Test
    fun pullsFromTheRepoKeepIt() = test {
        val first = server()
        pushOrdinary(first, "ordinary")
        val id = first.report().id
        for (store in listOf(store(), store())) {
            assertEquals(emptyList(), store.resyncAll().errors)
            store.resyncPaths(listOf("items/demo/$id.md", "items/demo/DEM-1.md"))
            assertEquals("SECRET text", store.getItem("demo", id)!!.bodyMd)
            assertTrue(held(id))
            assertTrue(id in docs["boards/demo"].toString(), "the website lists it from the board")
        }
        val s = store()
        down += "firestore"
        assertTrue(s.resyncAll().errors.isNotEmpty())
        down.remove("firestore")
        assertTrue(id in docs["boards/demo"].toString())
    }

    @Test
    fun aReportSavedByThePreviousRevisionIsFound() = test {
        val old = server()
        val new = server()
        new.listItems("demo")
        val id = old.report().id
        assertEquals("SECRET text", new.getItem("demo", id).bodyMd)
        new.approveItem("demo", id, "erin", actorRole = "owner")
        until { file(id) != null }
    }

    @Test
    fun itCanBeRenumberedAndDeletedWithoutTheRepo() = test {
        val s = server()
        val id = s.report().id
        val (_, moved) = s.migrateItemId("demo", id, explicitPrefix = "DEM-BUG", actorId = "erin", actorRole = "owner")
        assertTrue(held(moved.id) && !held(id))
        assertEquals("SECRET text", server().getItem("demo", moved.id).bodyMd)
        s.deleteItem("demo", moved.id, "erin", actorRole = "owner")
        assertEquals(emptyList(), server().listItems("demo"))
        pushOrdinary(s, "ordinary")
        assertEquals(1, messages.toList().size)
    }

    @Test
    fun aReportThatIsAlreadyInTheRepoStaysThere() = test {
        files["items/demo/DEM-1.md"] = GitHubBacklogStore.renderItemMarkdown(
            ItemRecord(id = "DEM-1", project = "demo", title = "old", state = "triage", bodyMd = "Text", approved = false, createdBy = "anonymous"),
        )
        val s = server()
        s.dismissItem("demo", "DEM-1", "erin", actorRole = "owner")
        until { "dropped" in file("DEM-1")!! }
        assertFalse(held("DEM-1"))
        assertNotNull(file("DEM-1"))
    }

    @Test
    fun theOverviewDoesNotReadItFromTheBoardEither() = testApplication {
        val world = World()
        val s = world.server()
        s.report()
        val verifier = SessionVerifier { id -> MemberPrincipal(Member(id = id, role = if (id == "erin") "owner" else "member")) }
        application { routing { OverviewRoutes(verifier, s, firestore = world.database).install(this) } }
        assertTrue("SECRET" in client.get("/api/overview") { cookie("__session", "erin") }.bodyAsText())
        val other = client.get("/api/overview") { cookie("__session", "bob") }
        assertEquals(HttpStatusCode.OK, other.status)
        assertFalse("SECRET" in other.bodyAsText() || "DEM-1" in other.bodyAsText())
    }

    @Test
    fun attachmentsAreCutBetweenCharacters() {
        assertEquals("ab", BugReportRoutes.takeBytes("abé", 3))
        assertEquals("abé", BugReportRoutes.takeBytes("abé", 4))
        assertEquals("", BugReportRoutes.takeBytes("é", 0))
        assertEquals(JsonPrimitive("a"), JsonPrimitive(BugReportRoutes.takeBytes("a😀", 4)))
    }
}
