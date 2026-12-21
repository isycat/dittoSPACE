package space.ditto.companion

import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.getEnv
import space.ditto.server.core.local.createLocalVaultRuntime

/**
 * Manages the embedded localhost-only (`127.0.0.1`) Ktor CIO server lifecycle.
 * Starts ONLY when the active server profile has [ServerKind.LOCAL] and stops cleanly
 * whenever switching to a remote server, `None`, or another local vault/port.
 */
class LocalServerManager {
    private var engine: EmbeddedServer<*, *>? = null
    private var runningProfile: ServerProfile? = null
    var lastError: String? = null
        private set

    fun isRunning(): Boolean = engine != null

    fun activeUrl(): String? = runningProfile?.browserUrl()

    fun syncWith(activeServer: ServerProfile?) {
        if (activeServer == null || activeServer.kind != ServerKind.LOCAL) {
            stop()
            lastError = null
            return
        }
        val prev = runningProfile
        if (engine != null &&
            prev != null &&
            prev.id == activeServer.id &&
            prev.vaultDir == activeServer.vaultDir &&
            prev.port == activeServer.port
        ) {
            return
        }
        stop()
        start(activeServer)
    }

    private fun start(profile: ServerProfile) {
        val vaultDir = profile.vaultDir.trim().ifBlank { CompanionPaths.defaultVaultDir() }
        val port = profile.port.coerceIn(1024, 65535)
        val webDirOverride = getEnv("DS_WEB_DIR")?.takeIf { it.isNotBlank() }

        runCatching {
            val runtime = createLocalVaultRuntime(
                vaultDir = vaultDir,
                port = port,
                version = COMPANION_VERSION,
                webDir = webDirOverride,
                embeddedWebReader = EmbeddedWebAssets::read,
                serverName = profile.name.ifBlank { "dittoSPACE Local" },
            )
            // STRICTLY 127.0.0.1 — never 0.0.0.0!
            val server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
                configureCoreServer(config = runtime.config, runtime = runtime)
            }
            server.start(wait = false)
            engine = server
            runningProfile = profile.copy(vaultDir = vaultDir, port = port)
            lastError = null
            CompanionLogger.log("Local server started at http://127.0.0.1:$port (vault=$vaultDir)")
        }.onFailure { err ->
            lastError = err.message ?: "Failed to start local server on 127.0.0.1:$port"
            CompanionLogger.log("ERROR starting local server: $lastError")
            stop()
        }
    }

    fun stop() {
        val cur = engine ?: return
        engine = null
        val prev = runningProfile
        runningProfile = null
        runCatching {
            cur.stop(gracePeriodMillis = 250, timeoutMillis = 1000)
            CompanionLogger.log("Local server stopped (${prev?.browserUrl() ?: "local"})")
        }
    }
}
