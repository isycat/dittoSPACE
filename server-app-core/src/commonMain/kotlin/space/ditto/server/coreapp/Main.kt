package space.ditto.server.coreapp

import space.ditto.server.core.CoreRuntime
import space.ditto.server.core.serve

/**
 * Pure core dittoSPACE binary — compiled and deployed with ZERO AI modules.
 */
fun main() {
    val runtime = CoreRuntime.fromEnv(defaultVersion = "kotlin-native-core")
    val cfg = runtime.config
    println("dittoSPACE core server (no AI module) listening on http://${cfg.host}:${cfg.port}")
    serve(cfg, plugins = emptyList(), runtime = runtime)
}
