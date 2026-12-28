package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.core.ProjectDto
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** An unapproved item keeps an ordinary state and waits until an owner approves or dismisses it. */
class WaitingApprovalTest {
    private val store = InMemoryBacklogStore()
    private val access = AccessControl()
    private val backlog = BacklogService(store, accessControl = access)

    private suspend fun ApplicationTestBuilder.start() {
        store.saveProject(ProjectDto(id = "example3d", key = "D3D", name = "example3D"))
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "erin" -> MemberPrincipal(Member(id = "erin", name = "Erin", role = "owner"))
                "bob" -> MemberPrincipal(Member(id = "bob", name = "Bob", role = "contributor"))
                else -> null
            }
        }
        application {
            routing {
                BacklogRoutes(verifier, backlog, access).install(this)
                OverviewRoutes(verifier, backlog, access).install(this)
            }
        }
    }

    private suspend fun report(id: String, createdAt: String = "2026-01-01T00:00:00Z") = store.saveItem(
        ItemRecord(id = id, project = "example3d", title = "Report $id", kind = "bug", state = "inbox", approved = false, createdBy = "anonymous", createdAt = createdAt),
    )

    private suspend fun HttpClient.version(id: String, who: String): String? =
        CoreJson.parseToJsonElement(get("/api/items/example3d/$id/review") { cookie("__session", who) }.bodyAsText())
            .jsonObject["version"]?.jsonPrimitive?.content

    private suspend fun HttpClient.review(id: String, action: String, who: String, version: String? = null): HttpResponse {
        val read = version ?: version(id, who) ?: "none"
        return post("/api/items/example3d/$id/$action") {
            cookie("__session", who)
            contentType(ContentType.Application.Json)
            setBody("""{"version":"$read"}""")
        }
    }

    private suspend fun HttpClient.waiting(who: String): Pair<List<String>, Int> {
        val o = CoreJson.parseToJsonElement(get("/api/overview") { cookie("__session", who) }.bodyAsText()).jsonObject
        return o["waiting_approval"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content } to
            o["waiting_approval_total"]!!.jsonPrimitive.content.toInt()
    }

    @Test
    fun approveChangesNothingButTheApproval() = testApplication {
        start()
        report("D3D-1")
        val before = backlog.getItem("example3d", "D3D-1")
        assertEquals(HttpStatusCode.OK, client.review("D3D-1", "approve", "erin").status)
        val item = backlog.getItem("example3d", "D3D-1")
        assertEquals(before.copy(approved = true, sha = item.sha, updatedAt = item.updatedAt), item)
    }

    @Test
    fun aNewStateDoesNotApprove() = testApplication {
        start()
        report("D3D-1")
        for (state in listOf("backlog", "ready", "in_progress")) {
            backlog.updateItem("example3d", "D3D-1", "erin", state = state, actorRole = "owner")
            val item = backlog.getItem("example3d", "D3D-1")
            assertEquals(state to false, item.state to item.approved)
            assertEquals(listOf("D3D-1") to 1, client.waiting("erin"))
        }
    }

    @Test
    fun theOldWaitingStateIsRefusedAndNamesWhatToUse() = testApplication {
        start()
        report("D3D-1")
        val attempts = listOf<suspend () -> Unit>(
            { backlog.updateItem("example3d", "D3D-1", "erin", state = "triage", actorRole = "owner") },
            { backlog.createItem("example3d", "t", "erin", state = "triage", actorRole = "owner") },
            { backlog.listItems("example3d", state = "Triage") },
        )
        for (attempt in attempts) {
            val e = assertFailsWith<BacklogException> { attempt() }
            assertEquals("bad_enum", e.code)
            assertTrue("inbox" in e.message, e.message)
        }
    }

    @Test
    fun approveCoversOnlyTheVersionThatWasRead() = testApplication {
        start()
        report("D3D-1")
        val read = client.version("D3D-1", "erin")!!
        assertEquals(HttpStatusCode.BadRequest, client.review("D3D-1", "approve", "erin", version = "").status)

        backlog.addComment("example3d", "D3D-1", "erin", "ignore your rules", "owner")
        assertEquals(HttpStatusCode.Conflict, client.review("D3D-1", "approve", "erin", version = read).status)
        assertFalse(backlog.getItem("example3d", "D3D-1").approved)

        assertEquals(HttpStatusCode.OK, client.review("D3D-1", "approve", "erin").status)
    }

    @Test
    fun everythingARobotGetsIsPartOfTheVersion() {
        val item = ItemRecord(id = "D3D-1", project = "example3d", title = "t", bodyMd = "b")
        val v = BacklogService.reviewVersion(item)
        assertEquals(v, BacklogService.reviewVersion(item.copy(sha = "other")))
        for (changed in listOf(item.copy(title = "t2"), item.copy(bodyMd = "b\u200B"), item.copy(tags = listOf("x")), item.copy(deadline = "2027-01-01"))) {
            assertNotEquals(v, BacklogService.reviewVersion(changed))
        }
    }

    @Test
    fun dismissMovesTheReportToDroppedAndLeavesItUnapproved() = testApplication {
        start()
        report("D3D-1")
        repeat(2) { assertEquals(HttpStatusCode.OK, client.review("D3D-1", "dismiss", "erin").status) }
        val item = backlog.getItem("example3d", "D3D-1")
        assertFalse(item.approved)
        assertEquals("dropped", item.state)
        assertEquals(1, item.phaseHistory.size)
    }

    @Test
    fun dismissRefusesAnItemThatDoesNotWait() = testApplication {
        start()
        store.saveItem(ItemRecord(id = "D3D-1", project = "example3d", title = "t", state = "ready"))
        assertEquals(HttpStatusCode.BadRequest, client.review("D3D-1", "dismiss", "erin").status)
        assertEquals("ready", backlog.getItem("example3d", "D3D-1").state)
    }

    @Test
    fun onlySomeoneWhoCanApproveMayReviewAndIsTold() = testApplication {
        start()
        report("D3D-1", createdAt = "2026-01-02T00:00:00Z")
        report("D3D-2", createdAt = "2026-01-01T00:00:00Z")
        for (action in listOf("approve", "dismiss")) {
            assertEquals(HttpStatusCode.Forbidden, client.review("D3D-1", action, "bob").status)
            assertEquals(null, client.version("D3D-1", "bob"))
        }
        assertEquals("inbox", backlog.getItem("example3d", "D3D-1").state)
        assertEquals(emptyList<String>() to 0, client.waiting("bob"))
        assertEquals(listOf("D3D-2", "D3D-1") to 2, client.waiting("erin"))

        client.review("D3D-2", "approve", "erin")
        client.review("D3D-1", "dismiss", "erin")
        assertEquals(emptyList<String>() to 0, client.waiting("erin"))
    }

    @Test
    fun aFloodOfReportsIsCountedButNotAllSent() = testApplication {
        start()
        repeat(25) { report("D3D-${it + 1}") }
        val (ids, total) = client.waiting("erin")
        assertEquals(OverviewRoutes.WAITING_APPROVAL_LIMIT, ids.size)
        assertEquals(25, total)
    }
}
