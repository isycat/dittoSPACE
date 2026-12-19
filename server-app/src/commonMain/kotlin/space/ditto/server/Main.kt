package space.ditto.server

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import space.ditto.server.ai.AiServerPlugin
import space.ditto.server.core.CoreServerConfig
import space.ditto.server.core.ServerPlugin
import space.ditto.server.core.configureCoreServer

@OptIn(ExperimentalForeignApi::class)
private fun env(name: String, default: String): String =
    getenv(name)?.toKString()?.takeIf { it.isNotBlank() } ?: default

fun main() {
    val host = env("HOST", "0.0.0.0")
    val port = env("PORT", "8080").toIntOrNull() ?: 8080
    val webDir = env("DS_WEB_DIR", "").ifBlank { null }
    val aiEnabled = env("DS_ENABLE_AI", "true").lowercase() !in setOf("false", "0", "no", "off")
    val plugins: List<ServerPlugin> = if (aiEnabled) listOf(AiServerPlugin()) else emptyList()

    val cfg = CoreServerConfig(
        host = host,
        port = port,
        version = env("DS_VERSION", "kotlin-native-dev"),
        webDir = webDir,
    )
    println("dittoSPACE Kotlin/Native server listening on http://$host:$port (ai=$aiEnabled)")
    embeddedServer(CIO, host = host, port = port) {
        configureCoreServer(cfg, plugins)
    }.start(wait = true)
}
