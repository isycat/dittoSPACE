package space.ditto.companion

import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import space.ditto.server.core.LocalhostOnlyPlugin
import space.ditto.server.core.ServerPlugin
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.getEnv
import space.ditto.server.core.local.DEFAULT_ACTIVITY_PLUGIN_PORT
import space.ditto.server.core.local.LocalActivityRoutes
import space.ditto.server.core.local.LocalActivityStore
import space.ditto.server.core.local.createLocalVaultRuntime

/**
 * Manages the embedded localhost-only (`127.0.0.1`) Ktor CIO server lifecycle.
 * Starts ONLY when the active server profile has [ServerKind.LOCAL] and stops cleanly
 * whenever switching to a remote server, `None`, or another local vault/port.
 */
class LocalServerManager(
    private val activityStore: LocalActivityStore = LocalActivityStore(CompanionPaths.activityDir()),
) {
    private var engine: EmbeddedServer<*, *>? = null
    private var runningProfile: ServerProfile? = null
    private var runningActivityEnabled: Boolean = false
    var lastError: String? = null
        private set

    fun isRunning(): Boolean = engine != null

    fun activeUrl(): String? = runningProfile?.browserUrl()

    fun syncWith(activeServer: ServerProfile?, activityPluginEnabled: Boolean = true, activityPort: Int = DEFAULT_ACTIVITY_PLUGIN_PORT) {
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
            prev.port == activeServer.port &&
            runningActivityEnabled == activityPluginEnabled
        ) {
            return
        }
        stop()
        start(activeServer, activityPluginEnabled, activityPort)
    }

    private fun start(profile: ServerProfile, activityPluginEnabled: Boolean, activityPort: Int) {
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
            val plugins = if (activityPluginEnabled) {
                val routes = LocalActivityRoutes(activityStore, port = activityPort)
                listOf(object : ServerPlugin {
                    override val name: String = "activitywatch"
                    override fun install(routing: io.ktor.server.routing.Routing) = routes.install(routing)
                })
            } else {
                emptyList()
            }
            // STRICTLY 127.0.0.1 — never 0.0.0.0!
            val server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
                configureCoreServer(config = runtime.config, plugins = plugins, runtime = runtime)
            }
            server.start(wait = false)
            engine = server
            runningProfile = profile.copy(vaultDir = vaultDir, port = port)
            runningActivityEnabled = activityPluginEnabled
            lastError = null
            CompanionLogger.log("Local server started at http://127.0.0.1:$port (vault=$vaultDir, activityPlugin=$activityPluginEnabled)")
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

/**
 * Dedicated localhost-only (`127.0.0.1:18475`) local ActivityWatch plugin server.
 * Exposes MCP (`POST /mcp`) for external ActivityWatch processors and read API (`GET /api/local/activity`)
 * for the dittoSPACE web UI (both remote and local). Data lives privately in `~/.dittospace/activity/`.
 */
class ActivityPluginManager(
    val store: LocalActivityStore = LocalActivityStore(CompanionPaths.activityDir()),
) {
    private var engine: EmbeddedServer<*, *>? = null
    private var runningPort: Int = -1
    var lastError: String? = null
        private set

    fun isRunning(): Boolean = engine != null

    fun syncWith(enabled: Boolean, port: Int) {
        val cleanPort = port.coerceIn(1024, 65535)
        if (!enabled) {
            stop()
            lastError = null
            return
        }
        if (engine != null && runningPort == cleanPort) return
        stop()
        runCatching {
            val routes = LocalActivityRoutes(store, port = cleanPort)
            val server = embeddedServer(CIO, host = "127.0.0.1", port = cleanPort) {
                install(LocalhostOnlyPlugin)
                routing { routes.install(this) }
            }
            server.start(wait = false)
            engine = server
            runningPort = cleanPort
            lastError = null
            CompanionLogger.log("ActivityWatch local plugin listening on http://127.0.0.1:$cleanPort/mcp (storage=${store.entriesFile})")
        }.onFailure { err ->
            lastError = err.message ?: "Failed to bind ActivityWatch plugin on 127.0.0.1:$cleanPort"
            CompanionLogger.log("ERROR starting ActivityWatch plugin: $lastError")
            stop()
        }
    }

    fun stop() {
        val cur = engine ?: return
        engine = null
        runningPort = -1
        runCatching {
            cur.stop(gracePeriodMillis = 200, timeoutMillis = 800)
            CompanionLogger.log("ActivityWatch local plugin stopped")
        }
    }
}

