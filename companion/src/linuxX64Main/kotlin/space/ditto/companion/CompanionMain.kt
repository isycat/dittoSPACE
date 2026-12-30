package space.ditto.companion

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import platform.posix.EINTR
import platform.posix.SIGHUP
import platform.posix.SIGINT
import platform.posix.SIGTERM
import platform.posix.SIGUSR1
import platform.posix.SIGUSR2
import platform.posix.errno
import platform.posix.exit
import platform.posix.kill
import platform.posix.pipe
import platform.posix.read
import platform.posix.signal
import platform.posix.write
import space.ditto.server.core.getEnv

private const val HELP = """dittoSPACE companion. Runs dittoSPACE on this computer and opens it in your browser.

  dittospace-companion                starts it, or opens the active server if it already runs
  dittospace-companion --background   starts it without opening the browser
  dittospace-companion --preferences  opens Preferences
  dittospace-companion --restart      installs a newer build if there is one, and starts again
  dittospace-companion --quit         stops the one that runs
  dittospace-companion --update       installs a newer build if there is one
  dittospace-companion --serve-local <directory> [--port <port>]
                                      only runs the server, for that directory
  dittospace-companion --version

Your tasks, wiki and settings are in ~/.dittospace."""

/** The signals by which a second start tells the running companion what somebody asked for. */
private const val OPEN = SIGUSR1
private const val OPEN_PREFERENCES = SIGUSR2
private const val RESTART = 35 // the first signal without a meaning that the C library does not use itself

private fun fail(message: String): Nothing {
    CompanionLogger.log("ERROR $message")
    println(message)
    exit(1)
    error("unreachable")
}

private fun hasDesktop() = listOf("DISPLAY", "WAYLAND_DISPLAY").any { !getEnv(it).isNullOrBlank() }

/** The pipe that signal handlers write to. They may do little more than that. */
private var signalPipe = -1

/** Call it again after a server started: each one sets handlers of its own, which would leave the program running. */
@OptIn(ExperimentalForeignApi::class)
private fun catchSignals() {
    for (s in listOf(SIGINT, SIGTERM, SIGHUP, OPEN, OPEN_PREFERENCES, RESTART)) {
        signal(s, staticCFunction<Int, Unit> { number -> write(signalPipe, number.toChar().toString().cstr, 1.convert()) })
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun listenForSignals(scope: CoroutineScope, on: (Int) -> Unit) {
    val from = memScoped {
        val ends = allocArray<IntVar>(2)
        check(pipe(ends) == 0) { "pipe failed: $errno" }
        signalPipe = ends[1]
        ends[0]
    }
    catchSignals()
    scope.launch(Dispatchers.IO) {
        memScoped {
            val byte = alloc<ByteVar>()
            while (true) {
                if (read(from, byte.ptr, 1.convert()) == 1L) on(byte.value.toInt()) else if (errno != EINTR) break
            }
        }
    }
}

private class LinuxDesktop(private val lock: SingleInstance) : Desktop {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val work = Channel<() -> Unit>(Channel.UNLIMITED)
    private val core = CompanionCore(this, scope)

    // Read now, because the path of a program that has been replaced can't be told any more.
    private val program = currentExecutablePath()
    private val entries = DesktopEntries(program)
    private var tray: StatusIcon? = null
    private var ended = false
    private var startAgain = false

    override val system = "linux"
    override var hasMenu = false
        private set

    override fun onMain(block: () -> Unit) {
        work.trySend(block)
    }

    override fun open(target: String) {
        runProgram(listOf("xdg-open", target), wait = false)
    }

    /** Without a desktop there is no sign-in to start at, and nothing that would read the entry. */
    override fun setStartup(on: Boolean): String? = if (hasDesktop()) entries.setStartup(on) else null

    private fun look() = StatusIcon.Look(core.menu(), core.tooltip(), core.badge())

    override fun changed() {
        val icon = tray ?: return
        val look = look()
        scope.launch { runCatching { icon.update(look) } }
    }

    override suspend fun update() = checkAndInstallUpdate { installLinuxUpdate(program, it) }

    override fun quit(startAgain: Boolean) {
        this.startAgain = startAgain
        ended = true
    }

    private suspend fun showTray() {
        val bus = DBus.connect(scope) ?: return
        val icon = StatusIcon(bus, { action -> onMain { core.choose(action) } }) { shown -> onMain { hasMenu = shown } }
        try {
            icon.show(core.onMain(::look))
            core.onMain {
                tray = icon
                changed()
            }
        } catch (e: Exception) {
            CompanionLogger.log("tray icon: ${e.message}")
        }
    }

    private fun onSignal(signal: Int) = onMain {
        when (signal) {
            OPEN -> core.openActiveServer()
            OPEN_PREFERENCES -> core.openPreferences()
            RESTART -> core.restart()
            SIGHUP -> {} // the terminal it was started from has closed
            else -> quit(startAgain = false)
        }
    }

    fun run(argument: String?) {
        CompanionLogger.log("dittoSPACE companion $COMPANION_VERSION build $COMPANION_BUILD starting")
        val preferences = argument == DesktopEntries.PREFERENCES
        core.start(quietly = preferences || argument == DesktopEntries.BACKGROUND)
        if (preferences) core.openPreferences()
        listenForSignals(scope, ::onSignal)
        entries.showInMenu(EmbeddedWebAssets.read("favicon.png"))
        scope.launch { showTray() }
        core.config.activeServer()?.let { println("dittoSPACE is at ${it.browserUrl()}") }
        println("You can close this window. To stop it, press Ctrl+C or run: dittospace-companion --quit")
        runBlocking {
            while (!ended) {
                work.receive()()
                catchSignals()
            }
        }
        core.stop()
        if (startAgain) {
            lock.release()
            runProgram(listOf(program, DesktopEntries.BACKGROUND), wait = false)
        }
        exit(0) // the threads that wait for signals and for the session bus would keep it running
    }
}

/** Without a desktop there is nobody to ask, so the vault in the home directory is used if there is no server yet. */
private fun runWithoutDesktop() {
    var config = CompanionConfigStore.load()
    if (config.servers.isEmpty()) config = firstVault().let { CompanionConfig(servers = listOf(it), activeServerId = it.id) }
    val server = config.activeServer() ?: fail("There is no active server. Set active_server in ${CompanionPaths.configJsonPath()}.")
    if (server.kind == ServerKind.REMOTE) return println("dittoSPACE is at ${server.browserUrl()}")
    CompanionLogger.log("dittoSPACE companion $COMPANION_VERSION build $COMPANION_BUILD starting without a desktop")
    val stopped = Channel<Unit>(Channel.CONFLATED)
    val local = LocalServerManager()
    local.syncWith(server)
    if (local.lastError != null || !runBlocking { waitUntilUp(server.browserUrl(), SERVER_WAIT_MILLIS) }) {
        val reason = local.lastError ?: "no answer"
        local.stop()
        fail("dittoSPACE could not start on port ${server.port}: $reason")
    }
    listenForSignals(CoroutineScope(Dispatchers.Default)) { if (it == SIGINT || it == SIGTERM || it == SIGHUP) stopped.trySend(Unit) }
    CompanionConfigStore.save(config)
    println("dittoSPACE is at ${server.browserUrl()}")
    println("It runs until you press Ctrl+C or run: dittospace-companion --quit")
    runBlocking { stopped.receive() }
    local.stop()
    exit(0)
}

private fun update() {
    val program = currentExecutablePath()
    val outcome = runBlocking { checkAndInstallUpdate { installLinuxUpdate(program, it) } }
    CompanionLogger.log("update: ${outcome.logLine}")
    if (outcome is UpdateOutcome.Failed) fail("Update failed: ${outcome.reason}")
    println("Update: ${outcome.logLine}")
    if (outcome is UpdateOutcome.Installed) println("Quit dittoSPACE and start it again to use the new build.")
}

private fun quit() {
    val lock = SingleInstance()
    if (lock.take()) return
    lock.owner()?.let { kill(it, SIGTERM) }
    if (!lock.take(RESTART_WAIT_MILLIS)) fail("dittoSPACE did not stop")
}

fun main(args: Array<String>) {
    val argument = args.firstOrNull()
    when {
        serveLocal(args) -> {}
        args.size > 1 -> println(HELP)
        argument == "--version" -> println("$COMPANION_VERSION build $COMPANION_BUILD")
        argument == "--update" -> update()
        argument == DesktopEntries.QUIT -> quit()
        argument in setOf(null, DesktopEntries.BACKGROUND, DesktopEntries.PREFERENCES, DesktopEntries.RESTART) -> {
            val lock = SingleInstance()
            if (!lock.take()) {
                val ask = mapOf(null to OPEN, DesktopEntries.PREFERENCES to OPEN_PREFERENCES, DesktopEntries.RESTART to RESTART)[argument]
                if (ask != null) lock.owner()?.let { kill(it, ask) }
                CompanionConfigStore.load().activeServer()?.let { println("dittoSPACE is at ${it.browserUrl()}") }
            } else if (hasDesktop()) {
                LinuxDesktop(lock).run(argument)
            } else {
                runWithoutDesktop()
            }
        }
        else -> println(HELP)
    }
}
