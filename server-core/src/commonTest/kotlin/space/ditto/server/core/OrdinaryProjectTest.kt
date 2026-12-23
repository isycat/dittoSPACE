package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.RoadmapRoutes
import space.ditto.server.core.backlog.RoadmapService
import kotlin.test.Test
import kotlin.test.assertEquals

/** No project name is special: "ditto" counts its own items only, like any other project. */
class OrdinaryProjectTest {
    @Test
    fun roadmapOfAProjectNamedDittoCountsOnlyItsOwnItems() = testApplication {
        val owner = Member(id = "alex", name = "Alex", role = "owner")
        val roadmap = RoadmapService()
        val backlog = BacklogService(InMemoryBacklogStore())
        for (name in listOf("ditto", "other")) {
            backlog.createProject(name)
            backlog.createItem(name, "Work", "alex", roadmap = "goal")
        }
        roadmap.create(project = "ditto", slug = "goal", title = "Goal", section = "Now", target = "", bodyMd = "", actorId = "alex")
        application {
            routing { RoadmapRoutes(SessionVerifier { MemberPrincipal(owner) }, roadmap, backlog).install(this) }
        }

        val body = client.get("/api/roadmap/ditto") { cookie("__session", "alex") }.bodyAsText()
        val entry = CoreJson.parseToJsonElement(body).jsonObject["entries"]!!.jsonArray.single().jsonObject
        assertEquals(1, entry["progress"]!!.jsonObject["total"]!!.jsonPrimitive.int)
    }
}
