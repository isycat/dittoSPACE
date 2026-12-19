package space.ditto.server.ai

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import space.ditto.ai.AiStatusDto
import space.ditto.server.core.CoreJson
import space.ditto.server.core.ServerPlugin

/**
 * Isolated AI add-on module for dittoSPACE (MCP, coordinators, wakes, lawbook).
 * Mounted onto :server-core only when DS_ENABLE_AI is enabled.
 */
class AiServerPlugin : ServerPlugin {
    override val name: String = "ai"

    override fun install(routing: Routing) {
        routing.get("/api/ai/status") {
            val payload = CoreJson.encodeToString(AiStatusDto(enabled = true, module = "server-ai"))
            call.respondText(payload, ContentType.Application.Json, HttpStatusCode.OK)
        }
    }
}
