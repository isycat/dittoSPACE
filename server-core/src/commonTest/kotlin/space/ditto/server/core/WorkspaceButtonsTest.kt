package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.request.cookie
import io.ktor.client.request.get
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
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class WorkspaceButtonsTest {
    private val docs = WorkspaceButton("Team docs: \"how we work\" # 1", "https://docs.example.com/a?b=c#d")
    private val mail = WorkspaceButton("Don't panic", "mailto:help@example.com", "mail")

    @Test
    fun theFileReadsBackAsItWasWritten() {
        val buttons = listOf(docs, mail, WorkspaceButton("Board", "/p/website/board"))
        assertEquals(buttons, WorkspaceButtonsService.parse(WorkspaceButtonsService.render(buttons)))
        assertEquals(emptyList(), WorkspaceButtonsService.parse(WorkspaceButtonsService.render(emptyList())))
    }

    @Test
    fun aFileWrittenByHandKeepsOnlyWhatIsSafe() {
        val raw = "buttons:\n- url: https://a.example.com\n  name: A\n\n- name: Bad\n  url: javascript:alert(1)\n- name: No address\n"
        assertEquals(listOf(WorkspaceButton("A", "https://a.example.com")), WorkspaceButtonsService.parse(raw))
    }

    @Test
    fun aSaveIsOneCommitAndAnOlderPageCannotUndoIt() = runTest {
        val repo = FakeDataRepo()
        val service = WorkspaceButtonsService(github = repo.client)
        assertEquals(WorkspaceButtons(), service.current())
        val first = service.save(listOf(docs), "", "erin")
        assertEquals(WorkspaceButtonsService.render(listOf(docs)), repo.files[WorkspaceButtonsService.PATH])
        assertEquals("stale", assertFailsWith<ButtonsException> { service.save(listOf(mail), "", "erin") }.code)
        service.save(listOf(mail, docs), first.sha, "erin")
        assertEquals(2, repo.commits.size)
        assertEquals(listOf(mail, docs), WorkspaceButtonsService(github = repo.client).current()?.buttons)
    }

    @Test
    fun aFileChangedElsewhereIsNotOverwritten() = runTest {
        val repo = FakeDataRepo()
        val service = WorkspaceButtonsService(github = repo.client)
        val first = service.save(listOf(docs), "", "erin")
        val theirs = WorkspaceButtonsService.render(listOf(mail))
        repo.commit(WorkspaceButtonsService.PATH, theirs, "by hand")
        assertEquals("stale", assertFailsWith<ButtonsException> { service.save(emptyList(), first.sha, "erin") }.code)
        assertEquals(theirs, repo.files[WorkspaceButtonsService.PATH])
        assertEquals(listOf(mail), service.current()?.buttons)
    }

    @Test
    fun adminsChangeThemTheTeamSeesThemVisitorsDoNot() = testApplication {
        val roles = mapOf("erin" to "owner", "bob" to "contributor", "vera" to "visitor")
        val verifier = SessionVerifier { who -> roles[who]?.let { MemberPrincipal(Member(id = who, name = who, role = it)) } }
        val access = AccessControl()
        application { routing { OverviewRoutes(verifier, BacklogService(InMemoryBacklogStore(), accessControl = access), access).install(this) } }
        suspend fun HttpClient.seen(who: String): JsonObject? =
            CoreJson.parseToJsonElement(get("/api/overview") { cookie("__session", who) }.bodyAsText()).jsonObject["workspace_buttons"]?.jsonObject
        suspend fun HttpClient.save(who: String, buttons: String) = put("/api/overview/buttons") {
            cookie("__session", who)
            contentType(ContentType.Application.Json)
            setBody("""{"base_sha":"${seen("erin")!!["sha"]!!.jsonPrimitive.content}","buttons":$buttons}""")
        }.status

        val one = """[{"name":" Docs ","url":"https://docs.example.com"}]"""
        assertEquals(0, client.seen("bob")!!["buttons"]!!.jsonArray.size)
        assertEquals(HttpStatusCode.Forbidden, client.save("bob", one))
        assertEquals(HttpStatusCode.Forbidden, client.save("vera", one))
        assertEquals(HttpStatusCode.BadRequest, client.save("erin", """[{"name":"x","url":"javascript:alert(1)"}]"""))
        assertEquals(HttpStatusCode.BadRequest, client.save("erin", """[{"name":" ","url":"https://docs.example.com"}]"""))
        assertEquals(HttpStatusCode.OK, client.save("erin", one))
        assertEquals("Docs", client.seen("bob")!!["buttons"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
        assertNull(client.seen("vera"))
        assertEquals(HttpStatusCode.OK, client.get("/api/overview/buttons") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/overview/buttons") { cookie("__session", "vera") }.status)
    }
}
