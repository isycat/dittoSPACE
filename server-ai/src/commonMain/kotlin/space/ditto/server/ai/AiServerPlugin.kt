package space.ditto.server.ai

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.serialization.json.JsonPrimitive
import space.ditto.ai.AiStatusDto
import space.ditto.server.core.CoreJson
import space.ditto.server.core.OverviewRoutes
import space.ditto.server.core.ServerPlugin
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.git.GitHubClient

/**
 * Isolated AI add-on module for dittoSPACE (MCP, coordinators, wakes, lawbook, OAuth).
 * Mounted ONLY in full builds (:server-app); completely absent from :server-app-core.
 */
class AiServerPlugin(
    private val verifier: SessionVerifier? = null,
    private val mcpAuth: McpAuthenticator? = null,
    private val companionAuth: CompanionAuthenticator? = null,
    private val chat: ChatService? = null,
    private val chatExtensions: ChatExtensions? = null,
    private val backlog: BacklogService? = null,
    private val overview: OverviewRoutes? = null,
    private val publicOrigin: String = "https://dittospace.example.com",
    private val github: GitHubClient? = null,
    private val firestore: FirestoreClient? = null,
    private val signingKeyPem: String = "",
    val coordinators: CoordinatorRegistry = CoordinatorRegistry(github = github, firestore = firestore),
    val lawbook: LawbookService = LawbookService(github = github),
) : ServerPlugin {
    override val name: String = "ai"

    override fun install(routing: Routing) {
        chat?.addListener(coordinators)
        backlog?.addListener(coordinators)
        overview?.addContributor {
            mapOf(
                "coordinators_total" to JsonPrimitive(coordinators.list().size),
                "deliveries_recent" to JsonPrimitive(coordinators.listDeliveries(limit = 50).size),
            )
        }

        routing.get("/api/ai/status") {
            val payload = CoreJson.encodeToString(AiStatusDto(enabled = true, module = "server-ai"))
            call.respondText(payload, ContentType.Application.Json, HttpStatusCode.OK)
        }

        OAuthMetadataRoutes(publicOrigin).install(routing)

        val oauthServer = if (verifier != null) {
            OAuthServer(verifier, firestore = firestore, signingKeyPem = signingKeyPem).also { it.install(routing) }
        } else {
            null
        }

        if (verifier != null) {
            lawbook.install(routing, verifier)
            coordinators.install(routing, verifier)
            CompanionRoutes(verifier, companionAuth, coordinators).install(routing)
        }

        val combinedMcpAuth = McpAuthenticator { tok ->
            oauthServer?.authenticate(tok) ?: mcpAuth?.authenticate(tok)
        }
        if (oauthServer != null || mcpAuth != null) {
            McpHandler(
                auth = combinedMcpAuth,
                coordinators = coordinators,
                lawbook = lawbook,
                chat = chat,
                chatExtensions = chatExtensions,
                backlog = backlog,
                publicOrigin = publicOrigin,
            ).install(routing)
        }
    }
}
