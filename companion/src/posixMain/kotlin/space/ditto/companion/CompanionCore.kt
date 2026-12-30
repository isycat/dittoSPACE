// Compiled into the Linux and macOS targets (see build.gradle.kts).
package space.ditto.companion

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.ensureDir

/** What the companion needs from the system it runs on. */
interface Desktop {
    /** `linux` or `macos`. */
    val system: String

    /** Whether there is an icon whose menu people see. */
    val hasMenu: Boolean

    /** Runs [block] on the one thread that uses the companion's state. */
    fun onMain(block: () -> Unit)

    /** Opens an address in the browser, or a directory in the file manager. */
    fun open(target: String)

    /** Starts the companion at sign-in, or stops doing so. Returns why that failed, or null. */
    fun setStartup(on: Boolean): String?

    /** The menu or the icon has changed. */
    fun changed()

    suspend fun update(): UpdateOutcome

    /** Ends this program. With [startAgain] a new one takes its place. */
    fun quit(startAgain: Boolean)
}

/** The companion on Linux and macOS, apart from the icon and its menu, which each system does in its own way. */
class CompanionCore(private val desktop: Desktop, private val scope: CoroutineScope) {
    var config = CompanionConfigStore.load()
        private set

    /** Why the last update did not install. The Preferences page asks what to do about it. */
    var updateProblem: String? = null
        private set
    private val localServer = LocalServerManager()
    private val activityPlugin = ActivityPluginManager()
    private val preferences = PreferencesServer(this, desktop)
    private var noAnswer: String? = null
    private var restarting = false

    val localError: String? get() = localServer.lastError ?: noAnswer
    val localRunning: Boolean get() = localServer.isRunning() && localError == null

    /** With [quietly], as at sign-in, no browser opens. */
    fun start(quietly: Boolean) {
        sync()
        desktop.setStartup(config.launchOnStartup)?.let { CompanionLogger.log("start at sign-in: $it") }
        if (!quietly) openActiveServer()
    }

    fun stop() {
        preferences.stop()
        localServer.stop()
        activityPlugin.stop()
    }

    private fun sync() {
        noAnswer = null
        activityPlugin.syncWith(config.takesActivity(), config.activityPluginPort)
        localServer.syncWith(config.activeServer())
        desktop.changed()
    }

    /** Returns why the change could not be made, or null. */
    fun update(transform: (CompanionConfig) -> CompanionConfig): String? {
        val next = transform(config)
        if (next.launchOnStartup != config.launchOnStartup) desktop.setStartup(next.launchOnStartup)?.let { return it }
        if (!CompanionConfigStore.save(next)) return "Cannot write to ${CompanionPaths.configJsonPath()}."
        config = next
        sync()
        return null
    }

    /** Opens Preferences instead when there is no active server, or when it does not start. */
    fun openActiveServer() {
        val server = config.activeServer() ?: return openPreferences(if (config.servers.isEmpty()) "welcome" else "servers")
        if (server.kind == ServerKind.REMOTE) return desktop.open(server.browserUrl())
        sync()
        scope.launch {
            val up = answers(server)
            desktop.onMain {
                if (up) return@onMain desktop.open(server.browserUrl())
                if (localServer.lastError == null) noAnswer = "No answer on port ${server.port}"
                CompanionLogger.log("${server.browserUrl()}: $localError")
                desktop.changed()
                openPreferences()
            }
        }
    }

    private suspend fun answers(server: ServerProfile) =
        localServer.lastError == null && waitUntilUp(server.browserUrl(), SERVER_WAIT_MILLIS)

    /**
     * Starts [vault] and makes it the first server once it answers. Returns why it does not, or null.
     * [stopFirstVault] ends the wait.
     */
    suspend fun startFirstVault(vault: ServerProfile): String? {
        val entry = vault.copy(id = CompanionConfigStore.slugifyServerId(vault.name, config.servers))
        onMain { localServer.syncWith(entry) }
        val up = answers(entry)
        return onMain {
            if (up && localServer.activeUrl() == entry.browserUrl()) {
                update { it.copy(servers = it.servers + entry, activeServerId = entry.id) }
            } else {
                CompanionLogger.log("first run: no answer from ${entry.browserUrl()}, ${localServer.lastError ?: "stopped or timed out"}")
                sync()
                "No answer on port ${entry.port}. Try another port."
            }
        }
    }

    fun stopFirstVault() = sync()

    /** [at] is a page, or `welcome` for the dialog that asks for the first server. */
    fun openPreferences(at: String = "general") {
        scope.launch {
            try {
                val url = preferences.open(at)
                desktop.onMain { desktop.open(url) }
            } catch (e: Exception) {
                CompanionLogger.log("ERROR Preferences could not open: ${e.message}")
            }
        }
    }

    fun openLogs() {
        ensureDir(CompanionPaths.logsDir())
        desktop.open(CompanionPaths.logsDir())
    }

    /** Installs a newer build if there is one, then starts again. */
    fun restart() {
        if (restarting) return
        restarting = true
        updateProblem = null
        desktop.changed()
        scope.launch {
            val outcome = desktop.update()
            CompanionLogger.log("update: ${outcome.logLine}")
            desktop.onMain {
                if (outcome is UpdateOutcome.Failed) {
                    restarting = false
                    updateProblem = outcome.reason
                    desktop.changed()
                    openPreferences()
                } else {
                    desktop.quit(startAgain = true)
                }
            }
        }
    }

    /** The answer to [updateProblem]. */
    fun answerUpdateProblem(restart: Boolean) {
        updateProblem = null
        if (restart) desktop.quit(startAgain = true)
    }

    fun menu(): List<NativeMenuRow> = nativeMenu(
        TrayMenuBuilder.build(
            // This companion cannot pair with a server yet, so there is nothing that could wake robot apps.
            config = config.copy(aiEnabled = false),
            localServerRunning = localRunning,
            localServerError = localError,
            paired = false,
            nowEpochMs = currentEpochMillis(),
            formatClock = { "" },
        ),
    ).map { if (restarting) it.copy(action = null) else it }

    fun badge(): TrayBadge = TrayMenuBuilder.badge(config.copy(aiEnabled = false), localError, currentEpochMillis())

    fun tooltip(): String {
        val active = config.activeServer()
        return when {
            restarting -> "dittoSPACE — Restarting…"
            active == null -> "dittoSPACE — No active server"
            active.kind == ServerKind.LOCAL -> "dittoSPACE — ${active.name} (${active.browserUrl()})"
            else -> "dittoSPACE — ${active.name}"
        }
    }

    fun choose(action: TrayAction) {
        when (action) {
            TrayAction.OpenActiveServer -> openActiveServer()
            is TrayAction.SelectServer -> update { it.copy(activeServerId = action.serverId) }
            TrayAction.OpenPreferences -> openPreferences()
            TrayAction.OpenLogs -> openLogs()
            TrayAction.Restart -> restart()
            TrayAction.Quit -> desktop.quit(startAgain = false)
            else -> {}
        }
    }

    suspend fun <T> onMain(block: () -> T): T {
        val result = CompletableDeferred<T>()
        desktop.onMain { runCatching(block).fold(result::complete, result::completeExceptionally) }
        return result.await()
    }
}
