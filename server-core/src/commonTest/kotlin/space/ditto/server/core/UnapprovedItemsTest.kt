package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.patch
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.core.ProjectDto
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Who may count, read and approve unapproved items, and that missing or odd approval data means unapproved. */
class UnapprovedItemsTest {
    private val report = ItemRecord(
        id = "D3D-1", project = "example3d", title = "secret title", kind = "bug", state = "inbox", tags = listOf("bug-report"),
        bodyMd = "secret text", approved = false, createdBy = "anonymous",
    )

    private fun parse(vararg front: String): ItemRecord =
        GitHubBacklogStore.parseItemMarkdown("example3d", "D3D-1", "sha", "---\nid: D3D-1\n${front.joinToString("\n")}\n---\n\nText\n")

    @Test
    fun missingOrOddApprovalOfAReportMeansUnapproved() {
        assertFalse(parse("state: backlog", "created_by: anonymous").approved)
        assertFalse(parse("state: backlog", "tags: [bug-report]").approved, "the first reports have no author")
        for (approval in listOf(emptyArray(), arrayOf("approved: false"))) {
            val old = parse("state: triage", "created_by: bob", *approval)
            assertEquals("inbox" to false, old.state to old.approved, "waiting used to be a state")
            val saved = GitHubBacklogStore.parseItemMarkdown("example3d", "D3D-1", "s", GitHubBacklogStore.renderItemMarkdown(old))
            assertEquals("inbox" to false, saved.state to saved.approved)
        }
        for (odd in listOf("false", "yes", "maybe", "[true]", "\"false\"")) {
            assertFalse(parse("state: backlog", "created_by: erin", "approved: $odd").approved, odd)
        }
        assertFalse(parse("state: backlog", "created_by: erin", "approved:", "  - true").approved)
        assertFalse(GitHubBacklogStore.parseItemMarkdown("example3d", "D3D-1", "sha", "---\nstate: backlog\ntext").approved)
        assertFalse(GitHubBacklogStore.parseItemMarkdown("example3d", "D3D-1", "sha", "text").approved)
    }

    @Test
    fun ordinaryWorkNeedsNoApprovalData() {
        assertTrue(parse("state: backlog", "created_by: erin").approved)
        assertTrue(parse("state: done").approved)
        assertTrue(parse("state: ready", "created_by: erin", "tags: [bug-report]").approved)
    }

    @Test
    fun approvalSurvivesTheFile() {
        for (item in listOf(report, report.copy(approved = true, state = "backlog"), report.copy(createdBy = "", approved = true))) {
            val read = GitHubBacklogStore.parseItemMarkdown("example3d", "D3D-1", "sha", GitHubBacklogStore.renderItemMarkdown(item))
            assertEquals(item.approved, read.approved)
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun boardsSavedWithoutApprovalDoNotApproveReportsAfterARestart() = runTest {
        val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        val yaml = Base64.encode("projects:\n  - id: example3d\n    key: D3D\n    name: example3D\n".encodeToByteArray())
        val gh = HttpClient(MockEngine { req ->
            if (req.url.encodedPath.endsWith("config/projects.yaml")) {
                respond("""{"path":"config/projects.yaml","sha":"s","encoding":"base64","content":"$yaml"}""", HttpStatusCode.OK, json)
            } else {
                respond("{}", HttpStatusCode.NotFound)
            }
        })
        fun row(id: String, state: String, reporter: String) = buildJsonObject {
            put("id", id); put("title", id); put("state", state); put("reporter", reporter)
        }
        fun doc(path: String, fields: JsonObject) = buildJsonObject {
            put("name", "projects/test/databases/(default)/documents/$path")
            put("fields", FirestoreClient.encodeFields(fields))
        }
        val board = doc("boards/example3d", buildJsonObject {
            put("rows", buildJsonArray {
                add(row("D3D-1", "triage", "anonymous"))
                add(row("D3D-2", "backlog", "erin"))
                add(row("D3D-3", "backlog", "bob"))
            })
        })
        val item = doc("items/example3d~D3D-3", buildJsonObject {
            put("id", "D3D-3"); put("project", "example3d")
            put("front", JsonObject(row("D3D-3", "backlog", "bob") + ("approved" to JsonPrimitive(false))))
        })
        val fs = HttpClient(MockEngine { req ->
            respond(if (req.url.encodedPath.endsWith(":runQuery")) """[{"document":$item}]""" else board.toString(), HttpStatusCode.OK, json)
        })
        val store = GitHubBacklogStore(
            GitHubClient(http = gh, owner = "o", repo = "r", tokenProvider = { "t" }),
            firestore = FirestoreClient(fs, object : TokenProvider { override suspend fun accessToken() = "t" }, "test"),
        )
        assertEquals(mapOf("D3D-1" to false, "D3D-2" to true, "D3D-3" to false), store.listItems("example3d").associate { it.id to it.approved })
    }

    private suspend fun service(access: AccessControl = AccessControl()): BacklogService {
        val store = InMemoryBacklogStore()
        store.saveProject(ProjectDto(id = "example3d", key = "D3D", name = "example3D"))
        store.saveItem(report)
        store.saveItem(ItemRecord(id = "D3D-2", project = "example3d", title = "ordinary", createdBy = "erin"))
        return BacklogService(store, accessControl = access)
    }

    @Test
    fun eachPermissionGivesOnlyItsOwnPart() = runTest {
        val roles = AccessConfig.DEFAULT.roles + mapOf(
            "counter" to setOf(Permission.BACKLOG_READ, Permission.ITEMS_COUNT_UNAPPROVED),
            "reader" to setOf(Permission.BACKLOG_READ, Permission.ITEMS_READ_UNAPPROVED),
            "approver" to setOf(Permission.BACKLOG_READ, Permission.ITEMS_APPROVE),
            "reviewer" to setOf(Permission.BACKLOG_READ, Permission.ITEMS_READ_UNAPPROVED, Permission.ITEMS_APPROVE),
        )
        val s = service(AccessControl(initialConfig = AccessConfig(roles)))
        suspend fun sees(role: String) = s.seenBy("x", role).listItems().size == 2
        suspend fun counts(role: String) = s.seenBy("x", role).countUnapproved(listOf("example3d"))

        assertEquals(mapOf("robot" to false, "contributor" to false, "counter" to false, "reader" to true, "owner" to true),
            listOf("robot", "contributor", "counter", "reader", "owner").associateWith { sees(it) })
        for (role in listOf("robot", "counter", "owner")) assertEquals(mapOf("example3d" to 1), counts(role), role)
        for (role in listOf("contributor", "reader", "default")) assertEquals(emptyMap(), counts(role), role)

        for (role in listOf("robot", "contributor", "reader", "approver")) {
            assertFailsWith<AccessDeniedException>(role) { s.approveItem("example3d", "D3D-1", "x", role) }
            assertFailsWith<AccessDeniedException>(role) { s.dismissItem("example3d", "D3D-1", "x", role) }
        }
        s.approveItem("example3d", "D3D-1", "x", "reviewer")
        assertTrue(sees("robot"))
        assertEquals(mapOf("example3d" to 0), counts("robot"))
    }

    @Test
    fun aStateChangeIsNoWayAroundApproval() = runTest {
        val s = service()
        assertFalse(s.updateItem("example3d", "D3D-1", "erin", state = "ready", actorRole = "owner").approved)
        assertFailsWith<BacklogException> { s.seenBy("x", "robot").getItem("example3d", "D3D-1") }
        assertFalse(s.updateItem("example3d", "D3D-1", "erin", priority = "p1", actorRole = "owner").approved)
    }

    @Test
    fun theWebsiteAsksTheSamePermission() = testApplication {
        val access = AccessControl()
        val s = service(access)
        val verifier = SessionVerifier { id ->
            when (id) {
                "erin" -> MemberPrincipal(Member(id = "erin", role = "owner"))
                "bob" -> MemberPrincipal(Member(id = "bob", role = "contributor"))
                else -> null
            }
        }
        application { routing { BacklogRoutes(verifier, s, access).install(this) } }
        for (path in listOf("/api/items", "/api/items?project=example3d", "/api/items?q=secret", "/api/items/example3d/D3D-1", "/items/example3d/D3D-1.md")) {
            assertTrue("secret title" in client.get(path) { cookie("__session", "erin") }.bodyAsText(), path)
            assertFalse("secret t" in client.get(path) { cookie("__session", "bob") }.bodyAsText(), path)
        }
        val edit = client.patch("/api/items/example3d/D3D-1") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"priority":"p0"}""")
        }
        assertEquals(HttpStatusCode.NotFound, edit.status)
    }
}
