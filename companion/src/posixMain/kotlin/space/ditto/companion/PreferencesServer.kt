// Compiled into the Linux and macOS targets (see build.gradle.kts).
package space.ditto.companion

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.readByteArray
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import space.ditto.server.core.CoreJson
import space.ditto.server.core.LocalhostOnlyPlugin
import space.ditto.server.core.secureRandomBytes

/** All that the page shows. */
@Serializable
data class PreferencesState(
    val system: String,
    @SerialName("has_menu") val hasMenu: Boolean,
    val version: String,
    val active: String,
    val servers: List<ServerProfile>,
    @SerialName("launch_on_startup") val launchOnStartup: Boolean,
    @SerialName("show_servers_in_tray") val showServersInTray: Boolean,
    @SerialName("local_running") val localRunning: Boolean,
    @SerialName("local_error") val localError: String?,
    val directory: String,
    @SerialName("vault_directory") val vaultDirectory: String,
    @SerialName("activity_url") val activityUrl: String,
    @SerialName("update_problem") val updateProblem: String?,
)

@Serializable
private class Opened(val session: String, val at: String)

/** What a request carries. Each address uses the fields it needs. */
@Serializable
private class Ask(
    val id: String = "",
    val on: Boolean = false,
    val path: String = "",
    val name: String = "",
    val server: ServerProfile? = null,
)

@Serializable
private class Problem(val problem: String?, val url: String? = null)

/**
 * Preferences as a page in the browser. It listens on 127.0.0.1 only, on a free port, from the first time somebody opens
 * Preferences until the companion ends.
 *
 * The address holds a key that works once. The page swaps it for a session, which it keeps in its own tab and sends as a
 * header. So no other page or program can use it, unlike a cookie, which every port on 127.0.0.1 would get.
 */
class PreferencesServer(private val core: CompanionCore, private val desktop: Desktop) {
    private val lock = Mutex()
    private var engine: EmbeddedServer<*, *>? = null
    private var address = ""

    /** The keys not used yet, and the page each one opens. */
    private val keys = mutableMapOf<String, String>()
    private val sessions = mutableSetOf<String>()

    /** Returns an address that opens the page [at] once. */
    suspend fun open(at: String): String = lock.withLock {
        if (engine == null) {
            val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                install(LocalhostOnlyPlugin)
                routing { routes() }
            }
            server.start(wait = false)
            address = "http://127.0.0.1:${server.engine.resolvedConnectors().first().port}"
            engine = server
        }
        val key = secret()
        keys[key] = at
        "$address/#$key"
    }

    fun stop() {
        engine?.stop(gracePeriodMillis = 100, timeoutMillis = 500)
        engine = null
    }

    private fun secret(): String = secureRandomBytes(24).toHexString()

    private fun Routing.routes() {
        for ((path, type) in FILES) {
            get(path) {
                call.response.header(
                    "Content-Security-Policy",
                    "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; " +
                        "base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
                )
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header("Referrer-Policy", "no-referrer")
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondBytes(EmbeddedPreferences.read(if (path == "/") "/index.html" else path), type)
            }
        }
        get("/icon.png") { call.respondBytes(EmbeddedWebAssets.read("favicon.png") ?: ByteArray(0), ContentType.Image.PNG) }
        post("/api/open") {
            val key = ask(call).id
            val opened = lock.withLock { keys.remove(key)?.let { at -> Opened(secret().also(sessions::add), at) } }
            if (opened == null) call.respondText("", status = HttpStatusCode.Forbidden) else answer(call, CoreJson.encodeToString(opened))
        }
        action("state") { CoreJson.encodeToString(core.onMain(::state)) }
        action("active") { ask -> changed { it.copy(activeServerId = ask.id) } }
        action("startup") { ask -> changed { it.copy(launchOnStartup = ask.on) } }
        action("menu-servers") { ask -> changed { it.copy(showServersInTray = ask.on) } }
        action("save") { ask -> save(ask.server) }
        action("remove") { ask ->
            changed { config ->
                config.copy(
                    servers = config.servers.filterNot { it.id == ask.id },
                    activeServerId = if (config.activeServerId == ask.id) "" else config.activeServerId,
                )
            }
        }
        action("first") { ask -> first(ask.server) }
        action("first-cancel") { core.onMain(core::stopFirstVault).let { DONE } }
        action("logs") { core.onMain(core::openLogs).let { DONE } }
        action("restart-anyway") { ask -> core.onMain { core.answerUpdateProblem(ask.on) }.let { DONE } }
        action("places") { CoreJson.encodeToString(Directories.places()) }
        action("nearest") { ask -> CoreJson.encodeToString(Directories.list(Directories.nearest(ask.path))) }
        action("list") { ask -> CoreJson.encodeToString(Directories.list(ask.path)) }
        action("make") { ask -> CoreJson.encodeToString(Directories.make(ask.path, ask.name)) }
    }

    private fun Routing.action(name: String, run: suspend (Ask) -> String) {
        post("/api/$name") {
            val session = call.request.header(HttpHeaders.Authorization)?.removePrefix("Bearer ").orEmpty()
            if (lock.withLock { session !in sessions }) return@post call.respondText("", status = HttpStatusCode.Forbidden)
            answer(call, run(ask(call)))
        }
    }

    private suspend fun ask(call: ApplicationCall): Ask =
        CoreJson.decodeFromString(call.receiveChannel().readBuffer(MAX_ASK_BYTES).readByteArray().decodeToString().ifBlank { "{}" })

    private suspend fun answer(call: ApplicationCall, json: String) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText(json, ContentType.Application.Json)
    }

    private fun state(): PreferencesState {
        val config = core.config
        return PreferencesState(
            system = desktop.system,
            hasMenu = desktop.hasMenu,
            version = COMPANION_VERSION,
            active = config.activeServer()?.id.orEmpty(),
            servers = config.servers,
            launchOnStartup = config.launchOnStartup,
            showServersInTray = config.showServersInTray,
            localRunning = core.localRunning,
            localError = core.localError,
            directory = CompanionPaths.rootDir(),
            vaultDirectory = CompanionPaths.defaultVaultDir(),
            activityUrl = "http://127.0.0.1:${config.activityPluginPort}/mcp",
            updateProblem = core.updateProblem,
        )
    }

    private fun problem(text: String?, url: String? = null): String = CoreJson.encodeToString(Problem(text, url))

    private suspend fun changed(transform: (CompanionConfig) -> CompanionConfig): String = problem(core.onMain { core.update(transform) })

    /** Adds [server] when it has no id, else changes the one with its id. */
    private suspend fun save(server: ServerProfile?): String {
        if (server == null) return problem("No server.")
        problemWith(server)?.let { return problem(it) }
        return changed { config ->
            if (server.id.isNotEmpty()) {
                config.copy(servers = config.servers.map { if (it.id == server.id) server else it })
            } else {
                val new = server.copy(id = CompanionConfigStore.slugifyServerId(server.name, config.servers))
                config.copy(servers = config.servers + new, activeServerId = config.activeServerId.ifBlank { new.id })
            }
        }
    }

    /** Adds the first server, and answers with the address to go on to. */
    private suspend fun first(server: ServerProfile?): String {
        if (server == null) return problem("No server.")
        problemWith(server)?.let { return problem(it) }
        val problem = if (server.kind == ServerKind.LOCAL) core.startFirstVault(server) else {
            core.onMain {
                core.update { config ->
                    val new = server.copy(id = CompanionConfigStore.slugifyServerId(server.name, config.servers))
                    config.copy(servers = config.servers + new, activeServerId = new.id)
                }
            }
        }
        return problem(problem, server.browserUrl().takeIf { problem == null })
    }

    companion object {
        private const val MAX_ASK_BYTES = 65_536L
        private const val DONE = "{}"
        private val FILES = mapOf(
            "/" to ContentType.Text.Html,
            "/preferences.css" to ContentType.Text.CSS,
            "/preferences.js" to ContentType.Text.JavaScript,
        )

        /** What the server editor on Windows refuses too. The page asks the same first, to mark the field. */
        fun problemWith(server: ServerProfile): String? = when {
            server.kind == ServerKind.LOCAL && !server.vaultDir.startsWith('/') -> "Choose a local vault directory."
            server.kind == ServerKind.LOCAL && server.port !in 1024..65535 -> "Enter a port between 1024 and 65535."
            server.kind == ServerKind.REMOTE && !Regex("^https?://[^/]+.*", RegexOption.IGNORE_CASE).matches(server.url) ->
                "Enter a valid https:// or http:// server URL."
            else -> null
        }
    }
}
