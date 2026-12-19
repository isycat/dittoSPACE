package space.ditto.server.coreapp

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import space.ditto.server.core.CoreRuntime
import space.ditto.server.core.configureCoreServer

/**
 * Pure core dittoSPACE binary — compiled and deployed with ZERO AI modules.
 */
fun main() {
    val runtime = CoreRuntime.fromEnv(defaultVersion = "kotlin-native-core")
    val cfg = runtime.config
    println("dittoSPACE core server (no AI module) listening on http://${cfg.host}:${cfg.port}")
    embeddedServer(CIO, host = cfg.host, port = cfg.port) {
        configureCoreServer(cfg, plugins = emptyList(), runtime = runtime)
    }.start(wait = true)
}
