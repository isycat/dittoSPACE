package space.ditto.companion

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.staticCFunction
import kotlinx.coroutines.runBlocking
import platform.posix.SIGINT
import platform.posix.SIGTERM
import platform.posix.exit
import platform.posix.kill
import platform.posix.signal
import platform.posix.usleep
import kotlin.concurrent.Volatile

@Volatile
private var stopAsked = false

private const val HELP = """dittoSPACE companion. Starts dittoSPACE on this computer and opens it in your browser.

  dittospace-companion            starts it, or opens the one that already runs
  dittospace-companion --quit     stops the one that runs
  dittospace-companion --update   installs a newer build if there is one
  dittospace-companion --serve-local <directory> [--port <port>]
                                  only runs the server, for that directory
  dittospace-companion --version

Your tasks, wiki and settings are in ~/.dittospace/local-vault."""

private fun stopRunning(lock: SingleInstance): Boolean {
    lock.owner()?.let { kill(it, SIGTERM) }
    return lock.take(RESTART_WAIT_MILLIS)
}

private fun openInBrowser(url: String) {
    println("dittoSPACE is at $url")
    runProgram(listOf("xdg-open", url), wait = false)
}

private fun fail(message: String): Nothing {
    CompanionLogger.log("ERROR $message")
    println(message)
    exit(1)
    error("unreachable")
}

@OptIn(ExperimentalForeignApi::class)
private fun runUntilStopped(lock: SingleInstance) {
    var config = CompanionConfigStore.load()
    val isFirst = config.servers.isEmpty()
    val server = config.activeServer() ?: config.servers.firstOrNull() ?: firstVault()
    if (server.kind == ServerKind.REMOTE) return openInBrowser(server.browserUrl())

    if (!lock.take()) return openInBrowser(server.browserUrl())
    CompanionLogger.log("dittoSPACE companion $COMPANION_VERSION build $COMPANION_BUILD starting")
    val local = LocalServerManager()
    local.syncWith(server)
    val up = local.lastError == null && runBlocking { waitUntilUp(server.browserUrl(), SERVER_WAIT_MILLIS) }
    if (!up) {
        val reason = local.lastError ?: "no answer"
        local.stop()
        fail("dittoSPACE could not start on port ${server.port}: $reason")
    }
    // After the start, because the server sets handlers of its own, which would leave the program running.
    for (s in listOf(SIGINT, SIGTERM)) signal(s, staticCFunction<Int, Unit> { stopAsked = true })
    if (isFirst) {
        config = config.copy(servers = listOf(server), activeServerId = server.id)
        CompanionConfigStore.save(config)
    }
    openInBrowser(server.browserUrl())
    println("It runs until you press Ctrl+C or run: dittospace-companion --quit")
    while (!stopAsked) usleep(500_000u)
    local.stop()
}

private fun update() {
    val outcome = runBlocking { checkAndInstallUpdate { installLinuxUpdate(currentExecutablePath(), it) } }
    CompanionLogger.log("update: ${outcome.logLine}")
    when (outcome) {
        is UpdateOutcome.Failed -> fail("Update failed: ${outcome.reason}")
        is UpdateOutcome.UpToDate -> println("Update: ${outcome.logLine}")
        is UpdateOutcome.Installed -> {
            println("Update: ${outcome.logLine}")
            println("Quit dittoSPACE and start it again to use the new build.")
        }
    }
}

fun main(args: Array<String>) {
    when {
        serveLocal(args) -> {}
        args.isEmpty() -> runUntilStopped(SingleInstance())
        args.contentEquals(arrayOf("--version")) -> println("$COMPANION_VERSION build $COMPANION_BUILD")
        args.contentEquals(arrayOf("--update")) -> update()
        args.contentEquals(arrayOf("--quit")) -> {
            val lock = SingleInstance()
            if (!lock.take() && !stopRunning(lock)) fail("dittoSPACE did not stop")
        }
        else -> println(HELP)
    }
}
