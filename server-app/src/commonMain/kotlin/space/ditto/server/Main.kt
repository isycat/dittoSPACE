package space.ditto.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import space.ditto.server.ai.AiServerPlugin
import space.ditto.server.ai.McpAuthenticator
import space.ditto.server.core.CoreRuntime
import space.ditto.server.core.ServerPlugin
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.getEnv
import space.ditto.server.core.images.GcsImageStore
import space.ditto.server.core.images.ImageStore
import space.ditto.server.core.images.InMemoryImageStore

/**
 * Full dittoSPACE binary — mounts the isolated :server-ai plugin onto :server-core.
 * Hosts that want a core-only deploy without AI build :server-app-core / Dockerfile.core.
 */
fun main() {
    val runtime = CoreRuntime.fromEnv(defaultVersion = "kotlin-native-dev")
    val cfg = runtime.config
    val staticMcpToken = getEnv("DS_MCP_STATIC_TOKEN")?.takeIf { it.isNotBlank() }
    val staticMcpCoord = getEnv("DS_MCP_STATIC_COORDINATOR")?.takeIf { it.isNotBlank() } ?: "coordinator"
    val mcpAuth = McpAuthenticator { token ->
        if (staticMcpToken != null && token == staticMcpToken) staticMcpCoord else null
    }
    val publicOrigin = getEnv("DS_PUBLIC_URL")?.takeIf { it.isNotBlank() } ?: "https://dittospace.example.com"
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
    val imagesBucket = getEnv("DS_IMAGES_BUCKET")?.trim().orEmpty()
    val mcpImageStore: ImageStore = if (imagesBucket.isNotBlank() && gcpTok != null) {
        GcsImageStore(http = runtime.http, bucket = imagesBucket, tokenProvider = gcpTok)
    } else {
        InMemoryImageStore()
    }
    val aiPlugin = AiServerPlugin(
        verifier = runtime.verifier,
        mcpAuth = mcpAuth,
        chat = runtime.chat,
        chatExtensions = runtime.chatExtensions,
        backlog = runtime.backlog,
        roadmap = runtime.roadmap,
        wiki = runtime.wiki,
        imageStore = mcpImageStore,
        overview = runtime.overviewRoutes,
        publicOrigin = publicOrigin,
        github = runtime.githubClient,
        firestore = runtime.firestoreClient,
        http = runtime.http,
        signingKeyPem = runtime.signingKeyPem,
        legacyStateLoader = legacyStateLoader,
        accessControl = runtime.accessControl,
    )
    val plugins: List<ServerPlugin> = listOf(aiPlugin)

    println("dittoSPACE Kotlin/Native server listening on http://${cfg.host}:${cfg.port} (plugins=${plugins.map { it.name }})")
    embeddedServer(CIO, host = cfg.host, port = cfg.port) {
        configureCoreServer(cfg, plugins = plugins, runtime = runtime)
    }.start(wait = true)
}
