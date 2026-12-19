package space.ditto.server.ai

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import space.ditto.ai.AiStatusDto
import space.ditto.server.core.CoreJson
import space.ditto.server.core.ServerPlugin
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.chat.ChatService

/**
 * Isolated AI add-on module for dittoSPACE (MCP, coordinators, wakes, lawbook).
 * Mounted ONLY in full builds (:server-app); completely absent from :server-app-core.
 */
class AiServerPlugin(
    private val verifier: SessionVerifier? = null,
    private val mcpAuth: McpAuthenticator? = null,
    private val companionAuth: CompanionAuthenticator? = null,
    private val chat: ChatService? = null,
    private val backlog: BacklogService? = null,
    private val publicOrigin: String = "https://dittospace.isy.cat",
    val coordinators: CoordinatorRegistry = CoordinatorRegistry(),
    val lawbook: LawbookService = LawbookService(),
) : ServerPlugin {
    override val name: String = "ai"

    override fun install(routing: Routing) {
        chat?.addListener(coordinators)

        routing.get("/api/ai/status") {
            val payload = CoreJson.encodeToString(AiStatusDto(enabled = true, module = "server-ai"))
            call.respondText(payload, ContentType.Application.Json, HttpStatusCode.OK)
        }

        OAuthMetadataRoutes(publicOrigin).install(routing)

        if (verifier != null) {
            lawbook.install(routing, verifier)
            coordinators.install(routing, verifier)
            CompanionRoutes(verifier, companionAuth, coordinators).install(routing)
        }

        if (mcpAuth != null) {
            McpHandler(
                auth = mcpAuth,
                coordinators = coordinators,
                lawbook = lawbook,
                chat = chat,
                backlog = backlog,
            ).install(routing)
        }
    }
}
