package space.ditto.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import space.ditto.server.ai.AiServerPlugin
import space.ditto.server.ai.CompanionIdTokenAuthenticator
import space.ditto.server.ai.McpAuthenticator
import space.ditto.server.core.CoreRuntime
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.ServerPlugin
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.envFlag
import space.ditto.server.core.getEnv
import space.ditto.server.core.images.GcsImageStore
import space.ditto.server.core.updates.CompanionUpdateRoutes

/**
 * Full dittoSPACE binary. The isolated :server-ai plugin (robots, MCP, wakes) is mounted only when the
 * deployment sets `DS_AI_ENABLED=true`. It is off by default.
 * Hosts that want a core-only deploy without AI build :server-app-core / Dockerfile.core.
 */
fun main() {
    val aiEnabled = envFlag("DS_AI_ENABLED")
    val runtime = CoreRuntime.fromEnv(defaultVersion = "kotlin-native-dev")
    runtime.chat.setProjectsProvider { runtime.backlog.listProjects().map { it.id } }
    runtime.backlog.addProjectListener { project -> runtime.chat.syncProjectChannel(project.id) }
    CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
        try {
            runtime.accessControl.syncConfigListeners()
        } catch (_: Exception) {
            // Startup sys/access sync is best-effort; also runs on every config load/save.
        }
        try {
            runtime.chat.ensureProjectChannels()
        } catch (_: Exception) {
            // Startup backfill is best-effort; channel listing also ensures missing project channels.
        }
    }
    val cfg = runtime.config
    val staticMcpToken = getEnv("DS_MCP_STATIC_TOKEN")?.takeIf { it.isNotBlank() }
    val staticMcpCoord = getEnv("DS_MCP_STATIC_COORDINATOR")?.takeIf { it.isNotBlank() } ?: "coordinator"
    val mcpAuth = McpAuthenticator { token ->
        if (staticMcpToken != null && SecurityValidators.constantTimeEquals(token, staticMcpToken)) staticMcpCoord else null
    }
    val publicUrl = getEnv("DS_PUBLIC_URL")?.takeIf { it.isNotBlank() }
    val publicOrigin = publicUrl ?: "https://dittospace.example.com"
    val stateGcs = getEnv("DS_STATE_GCS")?.trim().orEmpty()
    val gcpTok = runtime.gcpTokenProvider
    val legacyStateLoader: (suspend () -> String?)? = if (stateGcs.isNotBlank() && gcpTok != null) {
        val clean = stateGcs.removePrefix("gs://")
        val slash = clean.indexOf('/')
        if (slash > 0 && slash < clean.lastIndex) {
            val bucket = clean.substring(0, slash)
            val obj = clean.substring(slash + 1)
            suspend {
                val tok = gcpTok.accessToken()
                val url = "https://storage.googleapis.com/storage/v1/b/$bucket/o/${obj.encodeURLParameter()}?alt=media"
                val resp = runtime.http.get(url) {
                    header(HttpHeaders.Authorization, "Bearer $tok")
                }
                if (resp.status == HttpStatusCode.OK) resp.bodyAsText() else null
            }
        } else {
            null
        }
    } else {
        null
    }
    val firebaseProjectId = getEnv("DS_FIREBASE_PROJECT_ID")?.trim().orEmpty()
    val companionAuth = if (firebaseProjectId.isNotBlank()) {
        CompanionIdTokenAuthenticator(
            http = runtime.http,
            projectId = firebaseProjectId,
            firestore = runtime.firestoreClient,
        )
    } else {
        null
    }
    val wakeSecretResource = getEnv("DS_WAKE_SECRET")?.trim().orEmpty()
    val aiPlugin = if (!aiEnabled) null else AiServerPlugin(
        verifier = runtime.verifier,
        mcpAuth = mcpAuth,
        companionAuth = companionAuth,
        chat = runtime.chat,
        chatExtensions = runtime.chatExtensions,
        backlog = runtime.backlog,
        roadmap = runtime.roadmap,
        wiki = runtime.wiki,
        imageStore = runtime.imageStore,
        overview = runtime.overviewRoutes,
        publicOrigin = publicOrigin,
        selfOrigin = publicUrl,
        github = runtime.githubClient,
        firestore = runtime.firestoreClient,
        http = runtime.http,
        legacyStateLoader = legacyStateLoader,
        wakeSecretResource = wakeSecretResource,
        gcpTokenProvider = gcpTok,
        accessControl = runtime.accessControl,
        subscriptions = runtime.subscriptions,
    )
    val updates = getEnv("DS_UPDATE_GCS")?.trim()?.removePrefix("gs://")?.takeIf { '/' in it }?.let { location ->
        gcpTok?.let { tokens ->
            val prefix = location.substringAfter('/')
            val bucket = GcsImageStore(runtime.http, location.substringBefore('/'), tokens)
            CompanionUpdateRoutes({ name -> bucket.get(prefix + name)?.second })
        }
    }
    val plugins: List<ServerPlugin> = listOfNotNull(aiPlugin, updates)

    println("dittoSPACE Kotlin/Native server listening on http://${cfg.host}:${cfg.port} (plugins=${plugins.map { it.name }})")
    embeddedServer(CIO, host = cfg.host, port = cfg.port) {
        configureCoreServer(cfg, plugins = plugins, runtime = runtime)
    }.start(wait = true)
}
