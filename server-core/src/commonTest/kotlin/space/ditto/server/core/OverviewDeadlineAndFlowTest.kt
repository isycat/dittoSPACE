package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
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
import space.ditto.server.core.git.GitHubBacklogStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OverviewDeadlineAndFlowTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun testVerifier(memberId: String = "erin", role: String = "owner"): SessionVerifier =
        SessionVerifier { token ->
            if (token == "ok") MemberPrincipal(Member(id = memberId, name = memberId, role = role)) else null
        }

    @Test
    fun deadlineValidationAndYamlRoundTrip() {
        val item = ItemRecord(
            id = "DS-10",
            project = "dittospace",
            title = "Ship deadlines",
            state = "in_progress",
            priority = "P1",
            deadline = "2026-12-24",
            completedAt = "",
            stateChangedAt = "2026-12-21T10:00:00Z",
            phaseHistory = listOf("2026-12-20T09:00:00Z||backlog|erin", "2026-12-21T10:00:00Z|backlog|in_progress|erin"),
            bodyMd = "Body text",
            createdAt = "2026-12-20T09:00:00Z",
            updatedAt = "2026-12-21T10:00:00Z",
        )
        val md = GitHubBacklogStore.renderItemMarkdown(item)
        // Unquoted ISO date for Obsidian Properties compatibility
        assertTrue(md.contains("deadline: 2026-12-24"), "Expected unquoted ISO deadline in:\n$md")
        val parsed = GitHubBacklogStore.parseItemMarkdown("dittospace", "DS-10", "sha1", md)
        assertEquals("2026-12-24", parsed.deadline)
        assertEquals("2026-12-21T10:00:00Z", parsed.stateChangedAt)
        assertEquals(2, parsed.phaseHistory.size)

        // Read alias `due:` (Obsidian Tasks / Dataview)
        val dueMd = "---\nid: DS-11\nproject: dittospace\ntitle: Due alias\ndue: 2026-12-30\n---\nHello"
        val parsedDue = GitHubBacklogStore.parseItemMarkdown("dittospace", "DS-11", "sha2", dueMd)
        assertEquals("2026-12-30", parsedDue.deadline)

        // Invalid calendar dates are rejected
        assertEquals("", BacklogService.validateDeadline("  "))
        assertEquals("2026-02-28", BacklogService.validateDeadline("2026-02-28"))
        assertFailsWith<Exception> { BacklogService.validateDeadline("2026-02-30") }
        assertFailsWith<Exception> { BacklogService.validateDeadline("not-a-date") }
    }

    @Test
    fun projectStatusCustomValuesAndYamlPersistence() {
        val originalYaml = """
            # Projects config
            projects:
              - key: DS
                id: dittospace
                name: dittoSPACE
                repos: [example-org/dittoSPACE]
                id_prefixes:
                  - {prefix: DS}
                icon: icons/dittospace.png
              - key: SYL
                id: robin
                name: Robin Board
                status: Parked
                custom_fields:
                  Azure DevOps: 'https://dev.azure.com/org/proj/_boards'
        """.trimIndent()

        val parsed = GitHubBacklogStore.parseProjectsYaml(originalYaml)
        assertEquals(2, parsed.size)
        assertEquals("active", parsed[0].dto.status)
        assertEquals("Parked", parsed[1].dto.status)
        assertEquals("https://dev.azure.com/org/proj/_boards", parsed[1].dto.customFields["Azure DevOps"])

        // Upsert updates status & custom_fields while keeping comments and id_prefixes intact
        val updatedDto = parsed[0].dto.copy(
            status = "Idea",
            customFields = mapOf("Azure DevOps" to "https://dev.azure.com/example-org/ds"),
        )
        val nextYaml = GitHubBacklogStore.upsertProjectInYaml(originalYaml, updatedDto)
        assertTrue(nextYaml.contains("# Projects config"))
        assertTrue(nextYaml.contains("id_prefixes:"))
        val reparsed = GitHubBacklogStore.parseProjectsYaml(nextYaml)
        assertEquals("Idea", reparsed[0].dto.status)
        assertEquals("https://dev.azure.com/example-org/ds", reparsed[0].dto.customFields["Azure DevOps"])
        assertEquals("Parked", reparsed[1].dto.status)

        // Markdown links & bare www links in project properties are accepted; dangerous schemes rejected
        val cleanedLinks = BacklogService.sanitizeCustomFields(
            mapOf(
                "Board" to "[potato](http://google.com)",
                "Docs" to "[docs](www.example.com/guide)",
                "Raw" to "https://dev.azure.com/example-org/ds",
            ),
        )
        assertEquals("[potato](http://google.com)", cleanedLinks["Board"])
        assertEquals("[docs](www.example.com/guide)", cleanedLinks["Docs"])
        assertEquals("https://dev.azure.com/example-org/ds", cleanedLinks["Raw"])

        // Unsafe javascript: URL in custom_fields must be rejected (both bare and inside markdown links)
        assertFailsWith<Exception> {
            BacklogService.sanitizeCustomFields(mapOf("Evil" to "javascript:alert(1)"))
        }
        assertFailsWith<Exception> {
            BacklogService.sanitizeCustomFields(mapOf("EvilMd" to "[click](javascript:alert(1))"))
        }
    }

    @Test
    fun highPriorityOrderingDeadlinesFirstAndOnePerProjectThenFill() {
        val today = parseIsoDateDays("2026-12-21")!!
        val items = listOf(
            // Project A: P0 with no deadline, P3 due today, P1 due tomorrow, P0 rank 2, P0 rank 1
            ItemRecord(id = "A-1", project = "a", title = "A P0 no deadline", state = "ready", priority = "P0", rank = "b"),
            ItemRecord(id = "A-2", project = "a", title = "A P3 due today", state = "in_progress", priority = "P3", deadline = "2026-12-21"),
            ItemRecord(id = "A-3", project = "a", title = "A P4 due tomorrow", state = "ready", priority = "P4", deadline = "2026-12-22"),
            ItemRecord(id = "A-4", project = "a", title = "A P0 rank a", state = "ready", priority = "P0", rank = "a"),
            // Project B: P2 no deadline, P1 no deadline
            ItemRecord(id = "B-1", project = "b", title = "B P2", state = "backlog", priority = "P2"),
            ItemRecord(id = "B-2", project = "b", title = "B P1", state = "in_progress", priority = "P1"),
            // Project C: P3 no deadline
            ItemRecord(id = "C-1", project = "c", title = "C P3", state = "blocked", priority = "P3"),
        )

        val sortedA = items.filter { it.project == "a" }.sortedWith(OverviewRoutes.highPriorityComparator(today))
        // Due today > Due tomorrow > P0 (rank a) > P0 (rank b)
        assertEquals(listOf("A-2", "A-3", "A-4", "A-1"), sortedA.map { it.id })

        // One per project first (A-2, B-2, C-1), then fill remaining up to 5 (A-3, A-4)
        val feed = OverviewRoutes.selectOnePerProjectThenFill(items, today, limit = 5)
        assertEquals(listOf("A-2", "B-2", "C-1", "A-3", "A-4"), feed.map { it.id })
    }

    @Test
    fun overviewEndpointReturnsStateSplitsComingUpAndCompleted14d() = testApplication {
        val nowMs = parseIsoTimestampMillis("2026-12-21T12:00:00Z")!!
        val store = InMemoryBacklogStore()
        store.saveProject(ProjectDto(id = "dittospace", key = "DS", name = "dittoSPACE", status = "active"))
        store.saveProject(ProjectDto(id = "examplecad", key = "CAD", name = "exampleCAD", status = "planning"))
        val backlog = BacklogService(store, nowMillis = { nowMs })
        val ac = AccessControl()

        store.saveItem(
            ItemRecord(
                id = "DS-1", project = "dittospace", title = "In progress urgent",
                state = "in_progress", priority = "P1", deadline = "2026-12-22",
                createdAt = "2026-12-19T10:00:00Z", updatedAt = "2026-12-21T10:00:00Z",
            ),
        )
        store.saveItem(
            ItemRecord(
                id = "DS-2", project = "dittospace", title = "Blocked task",
                state = "blocked", priority = "P0",
                createdAt = "2026-12-18T10:00:00Z", updatedAt = "2026-12-20T10:00:00Z",
            ),
        )
        store.saveItem(
            ItemRecord(
                id = "DS-3", project = "dittospace", title = "Recently done",
                state = "done", priority = "P2", completedAt = "2026-12-18T15:00:00Z",
                createdAt = "2026-12-10T10:00:00Z", updatedAt = "2026-12-18T15:00:00Z",
            ),
        )
        store.saveItem(
            ItemRecord(
                id = "DS-4", project = "dittospace", title = "Old done (>14d)",
                state = "done", priority = "P2", completedAt = "2026-11-01T15:00:00Z",
                createdAt = "2026-10-20T10:00:00Z", updatedAt = "2026-11-01T15:00:00Z",
            ),
        )

        application {
            routing {
                OverviewRoutes(testVerifier(), backlog, accessControl = ac, nowMillis = { nowMs }).install(this)
                BacklogRoutes(testVerifier(), backlog, ac).install(this)
                PhaseTimeRoutes(testVerifier(), backlog, ac, nowMillis = { nowMs }).install(this)
            }
        }

        // PATCH project status & custom_fields
        val patchRes = client.patch("/api/projects/examplecad") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"status":"Idea","custom_fields":{"Azure DevOps":"https://dev.azure.com/org/cad"}}""")
        }
        assertEquals(HttpStatusCode.OK, patchRes.status)
        val patchedProj = json.parseToJsonElement(patchRes.bodyAsText()).jsonObject
        assertEquals("Idea", patchedProj["status"]!!.jsonPrimitive.content)
        assertEquals("https://dev.azure.com/org/cad", patchedProj["custom_fields"]!!.jsonObject["Azure DevOps"]!!.jsonPrimitive.content)

        // GET /api/overview
        val ovRes = client.get("/api/overview") {
            cookie("__session", "ok")
        }
        assertEquals(HttpStatusCode.OK, ovRes.status)
        val ov = json.parseToJsonElement(ovRes.bodyAsText()).jsonObject
        val dsStates = ov["by_project_state"]!!.jsonObject["dittospace"]!!.jsonObject
        assertEquals(1, dsStates["in_progress"]!!.jsonPrimitive.int)
        assertEquals(1, dsStates["blocked"]!!.jsonPrimitive.int)

        // DS-1 is due tomorrow so it must appear BEFORE DS-2 (P0, no deadline)
        val dsTop = ov["project_priority_items"]!!.jsonObject["dittospace"]!!.jsonArray
        assertEquals("DS-1", dsTop[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("DS-2", dsTop[1].jsonObject["id"]!!.jsonPrimitive.content)

        // Coming up contains DS-1 with days_until = 1
        val comingUp = ov["coming_up"]!!.jsonArray
        assertEquals(1, comingUp.size)
        assertEquals(1, comingUp[0].jsonObject["days_until"]!!.jsonPrimitive.int)

        // Completed last 14d includes DS-3 and excludes DS-4
        val completed14d = ov["completed_14d"]!!.jsonArray
        assertEquals(1, completed14d.size)
        assertEquals("DS-3", completed14d[0].jsonObject["id"]!!.jsonPrimitive.content)

        // PATCH state to inbox and dropped must succeed, and DELETE must remove the item
        val inboxRes = client.patch("/api/items/dittospace/DS-2") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"state":"inbox"}""")
        }
        assertEquals(HttpStatusCode.OK, inboxRes.status)
        assertEquals("inbox", json.parseToJsonElement(inboxRes.bodyAsText()).jsonObject["state"]!!.jsonPrimitive.content)

        val droppedRes = client.patch("/api/items/dittospace/DS-2") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"state":"dropped"}""")
        }
        assertEquals(HttpStatusCode.OK, droppedRes.status)
        assertEquals("dropped", json.parseToJsonElement(droppedRes.bodyAsText()).jsonObject["state"]!!.jsonPrimitive.content)

        val delRes = client.delete("/api/items/dittospace/DS-2") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delRes.status)
        val afterDel = client.get("/api/items/dittospace/DS-2") {
            cookie("__session", "ok")
        }
        assertEquals(HttpStatusCode.NotFound, afterDel.status)
    }

    @Test
    fun phaseTimeCalculatesFromLogAndHistoryAndFiltersCleanly() = testApplication {
        val nowMs = parseIsoTimestampMillis("2026-12-21T12:00:00Z")!!
        val store = InMemoryBacklogStore()
        store.saveProject(ProjectDto(id = "dittospace", key = "DS", name = "dittoSPACE"))
        store.saveProject(ProjectDto(id = "secret", key = "SEC", name = "Secret", private = true))
        val backlog = BacklogService(store, nowMillis = { nowMs })
        val ac = AccessControl()

        // Item with legacy ## Log transitions (24h in backlog, 12h in in_progress)
        store.saveItem(
            ItemRecord(
                id = "DS-100",
                project = "dittospace",
                title = "Legacy logged task",
                state = "in_progress",
                priority = "P1",
                assignees = listOf("erin"),
                createdAt = "2026-12-20T00:00:00Z",
                updatedAt = "2026-12-21T00:00:00Z",
                bodyMd = "Spec\n\n## Log\n- c1 · 2026-12-21T00:00:00Z · erin · state backlog → in_progress\n- c0 · 2026-12-20T00:00:00Z · erin · created\n",
            ),
        )
        // Item created by erin but assigned to a coordinator (must match user filter via assigned-to OR created-by!)
        store.saveItem(
            ItemRecord(
                id = "DS-101",
                project = "dittospace",
                title = "Created by erin, assigned to bot",
                state = "done",
                priority = "P0",
                assignees = listOf("dittospace-antigravity"),
                createdBy = "erin",
                createdAt = "2026-12-19T10:00:00Z",
                completedAt = "2026-12-21T09:00:00Z",
                updatedAt = "2026-12-21T09:00:00Z",
            ),
        )
        // Private project item should be hidden from non-member
        store.saveItem(
            ItemRecord(
                id = "SEC-1",
                project = "secret",
                title = "Hidden secret",
                state = "blocked",
                assignees = listOf("erin"),
                createdAt = "2026-12-19T00:00:00Z",
                updatedAt = "2026-12-19T00:00:00Z",
            ),
        )

        application {
            routing {
                PhaseTimeRoutes(testVerifier("corin", "contributor"), backlog, ac, nowMillis = { nowMs }).install(this)
            }
        }

        val res = client.get("/api/metrics/phase-time?assignee=erin&range=7d") {
            cookie("__session", "ok")
        }
        assertEquals(HttpStatusCode.OK, res.status)
        val body = json.parseToJsonElement(res.bodyAsText()).jsonObject
        // Both DS-100 (assigned to erin) and DS-101 (created by erin, assigned to bot) match!
        assertEquals(2, body["item_count"]!!.jsonPrimitive.int)
        val phases = body["phases"]!!.jsonArray.associateBy { it.jsonObject["phase"]!!.jsonPrimitive.content }
        assertEquals("24.0", phases["backlog"]!!.jsonObject["avg_hours"]!!.jsonPrimitive.content)
        assertEquals("12.0", phases["in_progress"]!!.jsonObject["avg_hours"]!!.jsonPrimitive.content)
        assertEquals(1, phases["in_progress"]!!.jsonObject["currently_in"]!!.jsonPrimitive.int)
        assertEquals(0, phases["blocked"]!!.jsonObject["currently_in"]!!.jsonPrimitive.int)

        // Daily series must include 7 buckets for 7d range:
        // - Dec 19: DS-101 created (createdBy=erin, assigned to bot -> matched via OR!)
        // - Dec 20: DS-100 created, both DS-100 & DS-101 open at midnight (open == 2)
        // - Dec 21: DS-101 closed (closed == 1), DS-100 still open (open == 1)
        val series = body["series"]!!.jsonArray
        assertEquals(7, series.size)
        val dec19 = series.first { it.jsonObject["date"]!!.jsonPrimitive.content == "2026-12-19" }.jsonObject
        assertEquals(1, dec19["created"]!!.jsonPrimitive.int)
        assertEquals("DS-101", dec19["created_items"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
        val dec20 = series.first { it.jsonObject["date"]!!.jsonPrimitive.content == "2026-12-20" }.jsonObject
        assertEquals(1, dec20["created"]!!.jsonPrimitive.int)
        assertEquals(0, dec20["closed"]!!.jsonPrimitive.int)
        assertEquals(2, dec20["open"]!!.jsonPrimitive.int)
        assertEquals("DS-100", dec20["created_items"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
        val dec21 = series.last().jsonObject
        assertEquals(1, dec21["closed"]!!.jsonPrimitive.int)
        assertEquals("DS-101", dec21["closed_items"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(1, dec21["open"]!!.jsonPrimitive.int)
    }
}
