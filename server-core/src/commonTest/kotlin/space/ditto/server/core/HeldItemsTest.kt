package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogRoutes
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
        state = "inbox", tags = listOf("bug-report"), bodyMd = "SECRET text",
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
            assertEquals(listOf("SECRET title", "SECRET text", "inbox", "anonymous"), listOf(read.title, read.bodyMd, read.state, read.createdBy))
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
        assertEquals(listOf("SECRET title", "SECRET text", "inbox"), listOf(file.title, file.bodyMd, file.state))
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
            assertFalse(id in docs["boards/demo"].toString(), "everyone who may read the backlog reads the board")
        }
        val s = store()
        down += "firestore"
        assertTrue(s.resyncAll().errors.isNotEmpty())
        down.remove("firestore")
        assertTrue("DEM-1" in docs["boards/demo"].toString())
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
            ItemRecord(id = "DEM-1", project = "demo", title = "old", state = "inbox", bodyMd = "Text", approved = false, createdBy = "anonymous"),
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
        val verifier = SessionVerifier { id -> MemberPrincipal(Member(id = id, role = if (id == "erin") "owner" else "contributor")) }
        application { routing { OverviewRoutes(verifier, s, firestore = world.database).install(this) } }
        assertTrue("SECRET" in client.get("/api/overview") { cookie("__session", "erin") }.bodyAsText())
        val other = client.get("/api/overview") { cookie("__session", "bob") }
        assertEquals(HttpStatusCode.OK, other.status)
        assertFalse("SECRET" in other.bodyAsText() || "DEM-1" in other.bodyAsText())
    }

    private fun board(world: World) = world.docs["boards/demo"]!!
    private fun rev(world: World) = board(world)["waiting_rev"].toString()

    private val people = SessionVerifier { id -> MemberPrincipal(Member(id = id, role = if (id == "erin") "owner" else "contributor")) }

    /** The board document is read straight from Firestore, so it is what a member sees whatever the server says. */
    @Test
    fun aMemberCanOpenEveryItemTheBoardAndTheListsShow() = testApplication {
        val world = World()
        val s = world.server()
        world.pushOrdinary(s, "ordinary")
        s.report()
        // Someone without a role can create an item in an ordinary state, which is unapproved as well.
        val inbox = s.createItem(project = "demo", title = "SECRET inbox", actorId = "guest", actorRole = "default", state = "inbox")
        assertFalse(inbox.approved)
        application { routing { BacklogRoutes(people, s).install(this) } }

        suspend fun ids(path: String, who: String) = CoreJson.parseToJsonElement(client.get(path) { cookie("__session", who) }.bodyAsText())
            .jsonObject["rows"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }.toSet()

        assertFalse("SECRET" in board(world).toString() , "${board(world)}")
        val onBoard = Regex("DEM-\\d+").findAll(board(world)["rows"].toString()).map { it.value }.toSet()
        val waiting = "/api/items?project=demo&approval=waiting"
        assertEquals(setOf("DEM-1"), onBoard)
        assertEquals(emptySet(), ids(waiting, "carol"))
        assertEquals(setOf("DEM-2", "DEM-3"), ids(waiting, "erin"))
        for (who in listOf("carol", "erin")) {
            val shown = onBoard + ids(waiting, who)
            assertEquals(shown, ids("/api/items?project=demo", who), who)
            assertEquals(shown, ids("/api/items", who), who)
            for (id in listOf("DEM-1", "DEM-2", "DEM-3")) {
                val expected = if (id in shown) HttpStatusCode.OK else HttpStatusCode.NotFound
                assertEquals(expected, client.get("/api/items/demo/$id") { cookie("__session", who) }.status, "$who $id")
            }
        }

        s.approveItem("demo", "DEM-3", "erin", actorRole = "owner")
        assertTrue("DEM-3" in board(world)["rows"].toString())
        assertEquals("inbox", s.getItem("demo", "DEM-3").state)
        assertEquals(HttpStatusCode.OK, client.get("/api/items/demo/DEM-3") { cookie("__session", "carol") }.status)
        assertEquals(setOf("DEM-2"), ids(waiting, "erin"))
    }

    @Test
    fun aMembersOwnItemNeedsNoApproval() = testApplication {
        val world = World()
        val s = world.server()
        application { routing { BacklogRoutes(people, s).install(this) } }
        val created = client.post("/api/items") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"demo","title":"from a member","state":"inbox"}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        assertTrue("DEM-1" in board(world)["rows"].toString())
        for (who in listOf("bob", "carol")) {
            assertEquals(HttpStatusCode.OK, client.get("/api/items/demo/DEM-1") { cookie("__session", who) }.status, who)
        }
        assertEquals("DEM-1", s.seenBy("a-robot", "robot").getItem("demo", "DEM-1").id)
        assertFalse(s.report().approved, "strangers still need approval")
    }

    @Test
    fun theWaitingListOfAPrivateProjectIsRefusedToOutsiders() = testApplication {
        val world = World()
        world.files["config/projects.yaml"] = "projects:\n  - id: demo\n    key: DEM\n    name: Demo\n    private: true\n"
        val s = world.server()
        s.report()
        application { routing { BacklogRoutes(people, s).install(this) } }
        for (path in listOf("/api/items?project=demo&approval=waiting", "/api/items?project=demo", "/api/items/demo/DEM-1")) {
            val answer = client.get(path) { cookie("__session", "bob") }
            assertEquals(HttpStatusCode.Forbidden, answer.status, path)
            assertFalse("SECRET" in answer.bodyAsText(), path)
        }
        assertEquals(HttpStatusCode.OK, client.get("/api/items?project=demo&approval=waiting") { cookie("__session", "erin") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/items?approval=waiting") { cookie("__session", "erin") }.status)
    }

    @Test
    fun anUnapprovedItemInAnyStateCanBeDismissed() = test {
        val s = server()
        val item = s.createItem(project = "demo", title = "SECRET", actorId = "guest", actorRole = "default", state = "inbox")
        assertEquals("dropped", s.dismissItem("demo", item.id, "erin", actorRole = "owner").state)
        val ordinary = pushOrdinary(s, "ordinary")
        assertFailsWith<BacklogException> { s.dismissItem("demo", ordinary.id, "erin", actorRole = "owner") }
    }

    @Test
    fun openBoardsAreToldWhenUnapprovedItemsChange() = test {
        val s = server()
        val ordinary = pushOrdinary(s, "ordinary")
        s.updateItem("demo", ordinary.id, "erin", priority = "p1", actorRole = "owner")
        var last = rev(this)
        s.updateItem("demo", ordinary.id, "erin", priority = "p0", actorRole = "owner")
        assertEquals(last, rev(this), "an ordinary change needs no question")
        suspend fun tells(what: String, change: suspend () -> Unit) {
            change()
            assertTrue(rev(this) != last, what)
            last = rev(this)
        }
        tells("sent in") { s.report() }
        tells("changed") { s.updateItem("demo", "DEM-2", "erin", priority = "p0", actorRole = "owner") }
        tells("approved") { s.approveItem("demo", "DEM-2", "erin", actorRole = "owner") }
        tells("sent in") { s.report() }
        tells("dismissed") { s.dismissItem("demo", "DEM-3", "erin", actorRole = "owner") }
        tells("deleted") { s.deleteItem("demo", "DEM-3", "erin", actorRole = "owner") }
    }

    @Test
    fun rowsThatAnOlderVersionPutOnTheBoardAreRemovedAtTheFirstRead() {
        for (project in listOf("demo", null)) test {
            val s = server()
            pushOrdinary(s, "ordinary")
            s.report()
            fun row(id: String, title: String, state: String, approved: Boolean) = buildJsonObject {
                put("id", id); put("title", title); put("state", state); put("approved", approved); if (!approved) put("held", true)
            }
            docs["boards/demo"] = FirestoreClient.encodeFields(buildJsonObject {
                put("rows", buildJsonArray {
                    add(row("DEM-1", "ordinary", "backlog", true))
                    add(row("DEM-2", "SECRET title", "inbox", false))
                })
            })
            val restarted = server()
            assertEquals(2, restarted.listItems(project).size)
            assertFalse("SECRET" in docs["boards/demo"].toString() || "DEM-2" in docs["boards/demo"].toString())
            assertTrue("DEM-1" in docs["boards/demo"].toString())
            assertEquals("SECRET text", server().getItem("demo", "DEM-2").bodyMd)
        }
    }

    @Test
    fun attachmentsAreCutBetweenCharacters() {
        assertEquals("ab", BugReportRoutes.takeBytes("abé", 3))
        assertEquals("abé", BugReportRoutes.takeBytes("abé", 4))
        assertEquals("", BugReportRoutes.takeBytes("é", 0))
        assertEquals(JsonPrimitive("a"), JsonPrimitive(BugReportRoutes.takeBytes("a😀", 4)))
    }
}
