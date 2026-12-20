package space.ditto.server

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import space.ditto.server.ai.AiServerPlugin
import space.ditto.server.ai.McpAuthenticator
import space.ditto.server.core.CoreRuntime
import space.ditto.server.core.ServerPlugin
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.getEnv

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
    val aiPlugin = AiServerPlugin(
        verifier = runtime.verifier,
        mcpAuth = mcpAuth,
        chat = runtime.chat,
        chatExtensions = runtime.chatExtensions,
        backlog = runtime.backlog,
        overview = runtime.overviewRoutes,
        publicOrigin = publicOrigin,
        github = runtime.githubClient,
        firestore = runtime.firestoreClient,
        signingKeyPem = runtime.signingKeyPem,
        accessControl = runtime.accessControl,
    )
    val plugins: List<ServerPlugin> = listOf(aiPlugin)

    println("dittoSPACE Kotlin/Native server listening on http://${cfg.host}:${cfg.port} (plugins=${plugins.map { it.name }})")
    embeddedServer(CIO, host = cfg.host, port = cfg.port) {
        configureCoreServer(cfg, plugins = plugins, runtime = runtime)
    }.start(wait = true)
}
