package space.ditto.server.core

import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogService

/**
 * Optional plugin hook for contributing extra sections to `GET /api/overview`
 * without leaking AI concepts into `:server-core`.
 */
fun interface OverviewContributor {
    suspend fun contribute(): Map<String, JsonElement>
}

class OverviewRoutes(
    private val verifier: SessionVerifier,
    private val backlog: BacklogService,
    private val contributors: MutableList<OverviewContributor> = mutableListOf(),
) {
    fun addContributor(c: OverviewContributor) {
        contributors += c
    }

    fun install(routing: Routing) {
        routing.get("/api/overview") {
            call.requireMember(verifier) {
                val items = backlog.listItems(limit = 200)
                val open = items.filter { it.state != "done" && it.state != "wontfix" }
                val byProject = open.groupingBy { it.project }.eachCount()
                val byState = open.groupingBy { it.state }.eachCount()
                val extra = linkedMapOf<String, JsonElement>()
                for (c in contributors) {
                    extra.putAll(c.contribute())
                }
                val byProjectObj = buildJsonObject { byProject.forEach { (k, v) -> put(k, v) } }
                val byStateObj = buildJsonObject { byState.forEach { (k, v) -> put(k, v) } }
                val payload = buildJsonObject {
                    put("open_total", open.size)
                    put("by_project", byProjectObj)
                    put("by_state", byStateObj)
                    put("items", buildJsonObject {
                        put("open", open.size)
                        put("by_project", byProjectObj)
                        put("by_state", byStateObj)
                    })
                    put("recent", buildJsonArray {})
                    extra.forEach { (k, v) -> put(k, v) }
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(payload))
            }
        }
    }
}
