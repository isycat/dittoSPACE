package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiRoutes
import space.ditto.server.core.wiki.WikiService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BacklogWikiTest {
    @Test
    fun backlogProjectsItemsShaConflictsCommentsAndEvents() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")
        val verifier = SessionVerifier { token ->
            when (token) {
                "remy" -> MemberPrincipal(remy)
                "bob" -> MemberPrincipal(bob)
                else -> null
            }
        }
        val events = mutableListOf<String>()
        val backlog = BacklogService(InMemoryBacklogStore()).apply {
            addListener { ev, item, _, _, _, _, _ -> events += "$ev:${item.id}" }
        }
        application { routing { BacklogRoutes(verifier, backlog).install(this) } }

        // Non-owner cannot create project
        val forbid = client.post("/api/projects") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"dittoSPACE","key":"DS"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, forbid.status)

        // Owner creates project
        val proj = client.post("/api/projects") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"dittoSPACE","key":"DS"}""")
        }
        assertEquals(HttpStatusCode.Created, proj.status)

        // Create item -> DS-1
        val created = client.post("/api/items") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"dittospace","title":"Migrate backend","state":"in_progress","assignees":["remy"]}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        val itemJson = CoreJson.parseToJsonElement(created.bodyAsText()).jsonObject
        assertEquals("DS-1", itemJson["id"]?.jsonPrimitive?.content)
        val sha = itemJson["sha"]!!.jsonPrimitive.content

        // Stale base_sha -> 409 Conflict
        val stale = client.patch("/api/items/dittospace/DS-1") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"base_sha":"wrong-sha","state":"done"}""")
        }
        assertEquals(HttpStatusCode.Conflict, stale.status)

        // Valid base_sha -> 200 OK
        val okPatch = client.patch("/api/items/dittospace/DS-1") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"base_sha":"$sha","state":"review"}""")
        }
        assertEquals(HttpStatusCode.OK, okPatch.status)

        // Add comment
        val comment = client.post("/api/items/dittospace/DS-1/comments") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"text_md":"LGTM!"}""")
        }
        assertEquals(HttpStatusCode.Created, comment.status)
        assertEquals(listOf("created:DS-1", "updated:DS-1", "commented:DS-1"), events)
    }

    @Test
    fun wikiCrudSearchMoveAndShaConflict() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val wiki = WikiService(InMemoryWikiStore())
        application { routing { WikiRoutes(verifier, wiki).install(this) } }

        val put = client.put("/api/wiki/dittospace/pages/arch/split") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"body_md":"# Hard Core Split\nZero AI in core binary."}""")
        }
        assertEquals(HttpStatusCode.OK, put.status)
        val sha = CoreJson.parseToJsonElement(put.bodyAsText()).jsonObject["sha"]!!.jsonPrimitive.content

        // Search finds it
        val search = client.get("/api/wiki/search?q=Zero%20AI&space=dittospace") {
            cookie("__session", "remy")
        }
        assertEquals(HttpStatusCode.OK, search.status)
        assertEquals(1, CoreJson.parseToJsonElement(search.bodyAsText()).jsonObject["pages"]!!.jsonArray.size)

        // Move page
        val move = client.post("/api/wiki/dittospace/move") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"path":"arch/split","new_path":"arch/core-split","base_sha":"$sha"}""")
        }
        assertEquals(HttpStatusCode.OK, move.status)
        assertTrue(move.bodyAsText().contains("arch/core-split"))

        // The old path leads to the new one
        val old = client.get("/api/wiki/dittospace/pages/arch/split") { cookie("__session", "remy") }
        val front = CoreJson.parseToJsonElement(old.bodyAsText()).jsonObject["page"]!!.jsonObject["front"]!!.jsonObject
        assertEquals("arch/core-split", front["moved_to"]!!.jsonPrimitive.content)

        // Delete moved page
        val del = client.delete("/api/wiki/dittospace/pages/arch/core-split") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, del.status)
    }
}
