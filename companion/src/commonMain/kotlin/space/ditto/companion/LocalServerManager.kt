package space.ditto.companion

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.Routing
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import space.ditto.server.ai.createLocalAiPlugin
import space.ditto.server.core.CoreRuntime
import space.ditto.server.core.createHttpClient
import space.ditto.server.core.LocalhostOnlyPlugin
import space.ditto.server.core.ServerPlugin
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.getEnv
import space.ditto.server.core.local.LocalActivityPushRoutes
import space.ditto.server.core.local.LocalActivityReadRoutes
import space.ditto.server.core.local.LocalActivityStore
import space.ditto.server.core.local.createLocalVaultRuntime

/** What [profile] turns on. Nothing of a module that is off is mounted. */
internal fun localServerPlugins(
    profile: ServerProfile,
    runtime: CoreRuntime,
    activityStore: LocalActivityStore,
): List<ServerPlugin> = buildList {
    if (profile.aiEnabled || profile.mcpEnabled) {
        add(
            createLocalAiPlugin(
                runtime = runtime,
                vaultDir = profile.vaultDir,
                origin = profile.browserUrl(),
                aiManagementEnabled = profile.aiEnabled,
                mcpEnabled = profile.mcpEnabled,
            ),
        )
    }
    if (profile.activityWatchEnabled) {
        val routes = LocalActivityReadRoutes(activityStore)
        add(
            object : ServerPlugin {
                override val name: String = "activitywatch"
                override fun install(routing: Routing) = routes.install(routing)
            },
        )
    }
}

/** True once the server at [url] answers over HTTP, false when it doesn't within [timeoutMillis]. */
suspend fun waitUntilUp(url: String, timeoutMillis: Long): Boolean {
    val http = createHttpClient()
    try {
        return withTimeoutOrNull(timeoutMillis) {
            while (true) {
                val status = try {
                    http.get("$url/api/health").status
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (status == HttpStatusCode.OK) break
                delay(100)
            }
            true
        } ?: false
    } finally {
        http.close()
    }
}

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
        val profile = activeServer.copy(
            vaultDir = activeServer.vaultDir.trim().ifBlank { CompanionPaths.defaultVaultDir() },
            port = activeServer.port.coerceIn(1024, 65535),
        )
        if (engine != null && runningProfile == profile) return
        stop()
        start(profile)
    }

    private fun start(profile: ServerProfile) {
        val port = profile.port
        runCatching {
            val runtime = createLocalVaultRuntime(
                vaultDir = profile.vaultDir,
                port = port,
                version = COMPANION_VERSION,
                webDir = getEnv("DS_WEB_DIR")?.takeIf { it.isNotBlank() },
                embeddedWebReader = EmbeddedWebAssets::read,
                serverName = profile.name.ifBlank { "dittoSPACE Local" },
            )
            val plugins = localServerPlugins(profile, runtime, activityStore)
            // STRICTLY 127.0.0.1 — never 0.0.0.0!
            val server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
                configureCoreServer(config = runtime.config, plugins = plugins, runtime = runtime)
            }
            server.start(wait = false)
            engine = server
            runningProfile = profile
            lastError = null
            CompanionLogger.log("Local server started at http://127.0.0.1:$port (vault=${profile.vaultDir}, plugins=${plugins.map { it.name }})")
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
 * Its only call is `POST /mcp` with the `activity_push` tool. The data stays in `~/.dittospace/activity/activity.md`.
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
            val routes = LocalActivityPushRoutes(store)
            val server = embeddedServer(CIO, host = "127.0.0.1", port = cleanPort) {
                install(LocalhostOnlyPlugin)
                routing { routes.install(this) }
            }
            server.start(wait = false)
            engine = server
            runningPort = cleanPort
            lastError = null
            CompanionLogger.log("ActivityWatch local plugin listening on http://127.0.0.1:$cleanPort/mcp (storage=${store.activityFile})")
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

