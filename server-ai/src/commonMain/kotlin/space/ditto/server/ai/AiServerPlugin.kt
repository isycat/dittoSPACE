package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.post
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.ai.AiStatusDto
import space.ditto.server.core.CoreJson
import space.ditto.server.core.OverviewRoutes
import space.ditto.server.core.ServerPlugin
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.gcp.DocumentStore
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.images.ImageStore
import space.ditto.server.core.resolveHostIps
import space.ditto.server.core.subscriptions.SubscriptionService
import space.ditto.server.core.wiki.WikiService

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
    private val roadmap: RoadmapService? = null,
    private val wiki: WikiService? = null,
    private val imageStore: ImageStore? = null,
    private val overview: OverviewRoutes? = null,
    private val publicOrigin: String = "https://dittospace.example.com",
    /** The address people use. [publicOrigin] is the one for programs. */
    private val webOrigin: String = publicOrigin,
    /** This server's own address, for the request it keeps open to itself (see [OpenRequest]). Without it, posts wait for their wakes. */
    selfOrigin: String? = null,
    private val github: GitHubClient? = null,
    private val firestore: DocumentStore? = null,
    private val http: HttpClient? = null,
    private val legacyStateLoader: (suspend () -> String?)? = null,
    private val wakeSecretResource: String = "",
    private val gcpTokenProvider: TokenProvider? = null,
    private val accessControl: AccessControl = AccessControl(github = github),
    private val dnsResolver: (String) -> List<String> = ::resolveHostIps,
    val claudeWakeStore: ClaudeWakeStore = ClaudeWakeStore(
        http = http,
        secretResource = wakeSecretResource,
        tokenProvider = gcpTokenProvider,
        firestore = firestore,
        legacyStateLoader = legacyStateLoader,
        webOrigin = webOrigin,
    ),
    val coordinators: CoordinatorRegistry = CoordinatorRegistry(
        github = github,
        firestore = firestore,
        accessControl = accessControl,
        chat = chat,
        projectPrivateResolver = { projId ->
            runCatching { backlog?.listProjects()?.firstOrNull { it.id.equals(projId, ignoreCase = true) }?.private == true }
                .getOrDefault(true) // not known yet: treat it as private
        },
        claudeWakeStore = claudeWakeStore,
        callSelf = if (http == null || selfOrigin == null) null else { path ->
            http.post(selfOrigin.trimEnd('/') + path) {
                timeout {
                    requestTimeoutMillis = OpenRequest.LONGEST.inWholeMilliseconds
                    socketTimeoutMillis = OpenRequest.LONGEST.inWholeMilliseconds
                }
            }
        },
    ),
    val lawbook: LawbookService = LawbookService(github = github, accessControl = accessControl),
    private val subscriptions: SubscriptionService? = null,
    private val aiManagementEnabled: Boolean = true,
    private val mcpEnabled: Boolean = true,
) : ServerPlugin {
    override val name: String = if (aiManagementEnabled) "ai" else "mcp"
    override val reportedNames: List<String> = buildList {
        if (aiManagementEnabled) add("ai")
        if (mcpEnabled) add("mcp")
    }

    override suspend fun finish() = coordinators.finish()

    override fun install(routing: Routing) {
        if (chat != null && backlog != null && !chat.hasProjectsProvider) {
            chat.setProjectsProvider { backlog.listProjects().map { it.id } }
            backlog.addProjectListener { project -> chat.syncProjectChannel(project.id) }
        }
        if (aiManagementEnabled) {
            chat?.addListener(coordinators)
            backlog?.addListener(coordinators)
            accessControl.setProjectRobotsProvider { projId ->
                coordinators.list().filter { it.project.equals(projId, ignoreCase = true) }.map { it.id }
            }
            accessControl.setAllRobotsProvider {
                (coordinators.list().map { it.id } + coordinators.listRuntimes().map { it.id }).distinct()
            }
            chatExtensions?.addRobotTargetResolver { id -> coordinators.get(id) != null }
            chatExtensions?.addGroupResolver { g ->
                val all = coordinators.list().filter { it.enabled }
                when {
                    g.equals("all-agents", ignoreCase = true) || g.equals("everyone", ignoreCase = true) -> all.map { it.id }
                    g.startsWith("participants:", ignoreCase = true) -> {
                        val proj = g.substringAfter(':').trim()
                        all.filter { it.project.equals(proj, ignoreCase = true) }.map { it.id }
                    }
                    g.startsWith("runtime:", ignoreCase = true) -> {
                        val rt = g.substringAfter(':').trim()
                        all.filter { it.runtime.equals(rt, ignoreCase = true) }.map { it.id }
                    }
                    else -> emptyList()
                }
            }
            chatExtensions?.setAnnouncementResendHandler { announcementId, agentId, text, author ->
                coordinators.resendAnnouncementWake(announcementId, agentId, text, author)
            }
            chat?.setChannelAgentListener { _, project, agentId, added ->
                if (project.isNotBlank()) coordinators.setChannelSubscription(project, agentId, added)
            }
            overview?.addContributor {
                val coords = coordinators.list()
                val delivs = coordinators.wakesWithin(CoordinatorRegistry.DAY_MS)
                val byStatus = coords.groupingBy { c ->
                    when {
                        !c.enabled -> "disabled"
                        c.paused -> "paused"
                        else -> "idle"
                    }
                }.eachCount()
                val byDelivState = delivs.groupingBy { it.state }.eachCount()
                mapOf(
                    "coordinators_total" to JsonPrimitive(coords.size),
                    "coordinators" to buildJsonObject {
                        put("total", coords.size)
                        put("by_status", buildJsonObject { byStatus.forEach { (k, v) -> put(k, v) } })
                    },
                    "deliveries_last_24h" to buildJsonObject { byDelivState.forEach { (k, v) -> put(k, v) } },
                )
            }

            routing.get("/api/ai/status") {
                val payload = CoreJson.encodeToString(AiStatusDto(enabled = true, module = "server-ai"))
                call.respondText(payload, ContentType.Application.Json, HttpStatusCode.OK)
            }

            if (verifier != null) {
                lawbook.install(routing, verifier)
                coordinators.install(routing, verifier)
                CompanionRoutes(
                    verifier = verifier,
                    companionAuth = companionAuth,
                    coordinators = coordinators,
                    github = github,
                    accessControl = accessControl,
                ).install(routing)
            }
        }

        if (mcpEnabled) {
            OAuthMetadataRoutes(publicOrigin).install(routing)

            val oauthServer = if (verifier != null) {
                OAuthServer(
                    sessionVerifier = verifier,
                    firestore = firestore,
                    legacyStateLoader = legacyStateLoader,
                    accessControl = accessControl,
                    publicOrigin = publicOrigin,
                    webOrigin = webOrigin,
                    http = http,
                ).also { it.install(routing) }
            } else {
                null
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
                    roadmap = roadmap,
                    wiki = wiki,
                    imageStore = imageStore,
                    publicOrigin = publicOrigin,
                    webOrigin = webOrigin,
                    http = http,
                    firestore = firestore,
                    accessControl = accessControl,
                    dnsResolver = dnsResolver,
                    subscriptions = subscriptions,
                    aiManagementEnabled = aiManagementEnabled,
                ).install(routing)
            }
        }
    }
}
