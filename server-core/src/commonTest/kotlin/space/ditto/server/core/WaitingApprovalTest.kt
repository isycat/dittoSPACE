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
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A report from outside waits in `triage` until an owner approves or dismisses it. */
class WaitingApprovalTest {
    private val store = InMemoryBacklogStore()
    private val access = AccessControl()
    private val backlog = BacklogService(store, accessControl = access)

    private suspend fun ApplicationTestBuilder.start() {
        store.saveProject(ProjectDto(id = "ditto3d", key = "D3D", name = "ditto3D"))
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "ella" -> MemberPrincipal(Member(id = "ella", name = "Ella", role = "owner"))
                "bob" -> MemberPrincipal(Member(id = "bob", name = "Bob", role = "member"))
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
        ItemRecord(id = id, project = "ditto3d", title = "Report $id", kind = "bug", state = "triage", approved = false, createdBy = "anonymous", createdAt = createdAt),
    )

    private suspend fun HttpClient.review(id: String, action: String, who: String): HttpResponse =
        post("/api/items/ditto3d/$id/$action") {
            cookie("__session", who)
            contentType(ContentType.Application.Json)
            setBody("{}")
        }

    private suspend fun HttpClient.waiting(who: String): Pair<List<String>, Int> {
        val o = CoreJson.parseToJsonElement(get("/api/overview") { cookie("__session", who) }.bodyAsText()).jsonObject
        return o["waiting_approval"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content } to
            o["waiting_approval_total"]!!.jsonPrimitive.content.toInt()
    }

    @Test
    fun approveMovesTheReportToBacklog() = testApplication {
        start()
        report("D3D-1")
        assertEquals(HttpStatusCode.OK, client.review("D3D-1", "approve", "ella").status)
        val item = backlog.getItem("ditto3d", "D3D-1")
        assertTrue(item.approved)
        assertEquals("backlog", item.state)
        assertTrue(item.phaseHistory.last().endsWith("|triage|backlog|ella"))
    }

    @Test
    fun approveLeavesTheStateOfAnItemThatDoesNotWait() = testApplication {
        start()
        store.saveItem(ItemRecord(id = "D3D-1", project = "ditto3d", title = "t", state = "ready", approved = false))
        client.review("D3D-1", "approve", "ella")
        val item = backlog.getItem("ditto3d", "D3D-1")
        assertTrue(item.approved)
        assertEquals("ready", item.state)
    }

    @Test
    fun dismissMovesTheReportToDroppedAndLeavesItUnapproved() = testApplication {
        start()
        report("D3D-1")
        repeat(2) { assertEquals(HttpStatusCode.OK, client.review("D3D-1", "dismiss", "ella").status) }
        val item = backlog.getItem("ditto3d", "D3D-1")
        assertFalse(item.approved)
        assertEquals("dropped", item.state)
        assertEquals(1, item.phaseHistory.size)
    }

    @Test
    fun dismissRefusesAnItemThatDoesNotWait() = testApplication {
        start()
        store.saveItem(ItemRecord(id = "D3D-1", project = "ditto3d", title = "t", state = "ready"))
        assertEquals(HttpStatusCode.BadRequest, client.review("D3D-1", "dismiss", "ella").status)
        assertEquals("ready", backlog.getItem("ditto3d", "D3D-1").state)
    }

    @Test
    fun onlySomeoneWhoCanApproveMayReviewAndIsTold() = testApplication {
        start()
        report("D3D-1", createdAt = "2026-01-02T00:00:00Z")
        report("D3D-2", createdAt = "2026-01-01T00:00:00Z")
        for (action in listOf("approve", "dismiss")) {
            assertEquals(HttpStatusCode.Forbidden, client.review("D3D-1", action, "bob").status)
        }
        assertEquals("triage", backlog.getItem("ditto3d", "D3D-1").state)
        assertEquals(emptyList<String>() to 0, client.waiting("bob"))
        assertEquals(listOf("D3D-2", "D3D-1") to 2, client.waiting("ella"))

        client.review("D3D-2", "approve", "ella")
        client.review("D3D-1", "dismiss", "ella")
        assertEquals(emptyList<String>() to 0, client.waiting("ella"))
    }

    @Test
    fun aFloodOfReportsIsCountedButNotAllSent() = testApplication {
        start()
        repeat(25) { report("D3D-${it + 1}") }
        val (ids, total) = client.waiting("ella")
        assertEquals(OverviewRoutes.WAITING_APPROVAL_LIMIT, ids.size)
        assertEquals(25, total)
    }
}
