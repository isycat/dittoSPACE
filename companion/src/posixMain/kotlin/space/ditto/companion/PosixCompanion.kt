// Compiled into both the Linux and the macOS target (see build.gradle.kts).
package space.ditto.companion

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.F_TLOCK
import platform.posix.O_CREAT
import platform.posix.O_RDWR
import platform.posix.close
import platform.posix.lockf
import platform.posix.getpid
import platform.posix.open
import platform.posix.rename
import platform.posix.usleep
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.deleteFile
import space.ditto.server.core.ensureDir
import space.ditto.server.core.getEnv
import space.ditto.server.core.local.createLocalVaultRuntime
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes

const val SERVER_WAIT_MILLIS = 20_000L
const val RESTART_WAIT_MILLIS = 15_000L

/** Used when there are no servers yet: a vault in the home directory, which needs no questions. */
fun firstVault() = ServerProfile(
    id = "local-vault",
    name = "Local Vault",
    kind = ServerKind.LOCAL,
    vaultDir = CompanionPaths.defaultVaultDir(),
    port = DEFAULT_LOCAL_PORT,
)

/** `--serve-local <vaultDir> [--port 18470] [--no-mcp] [--ai] [--activitywatch]`: only the server, until the program is stopped. */
fun serveLocal(args: Array<String>): Boolean {
    val at = args.indexOf("--serve-local")
    if (at < 0) return false
    val profile = ServerProfile(
        id = "cli",
        name = "",
        kind = ServerKind.LOCAL,
        vaultDir = args.getOrNull(at + 1)?.takeIf { it.isNotBlank() && !it.startsWith("--") } ?: CompanionPaths.defaultVaultDir(),
        port = (args.getOrNull(args.indexOf("--port") + 1)?.toIntOrNull() ?: DEFAULT_LOCAL_PORT).coerceIn(1024, 65535),
        mcpEnabled = "--no-mcp" !in args,
        aiEnabled = "--ai" in args,
        activityWatchEnabled = "--activitywatch" in args,
    )
    val runtime = createLocalVaultRuntime(
        vaultDir = profile.vaultDir,
        port = profile.port,
        version = COMPANION_VERSION,
        webDir = getEnv("DS_WEB_DIR")?.takeIf { it.isNotBlank() },
        embeddedWebReader = EmbeddedWebAssets::read,
    )
    val activity = space.ditto.server.core.local.LocalActivityStore(CompanionPaths.activityDir())
    embeddedServer(CIO, host = "127.0.0.1", port = profile.port) {
        configureCoreServer(runtime.config, localServerPlugins(profile, runtime, activity), runtime)
    }.start(wait = true)
    return true
}

/** Lets one companion run at a time. The system frees it when the program ends, however it ends. */
@OptIn(ExperimentalForeignApi::class)
class SingleInstance(private val path: String = "${CompanionPaths.rootDir()}/companion.lock") {
    private val pidPath = "$path.pid"
    private var fd = -1

    fun take(waitMillis: Long = 0): Boolean {
        ensureDir(path.substringBeforeLast('/'))
        if (fd < 0) fd = open(path, O_RDWR or O_CREAT, 0x180) // 0600
        if (fd < 0) return false
        var left = waitMillis
        while (lockf(fd, F_TLOCK, 0) != 0) {
            if (left <= 0) return false
            usleep(100_000u)
            left -= 100
        }
        writeFileBytes(pidPath, getpid().toString().encodeToByteArray())
        return true
    }

    /** The process id of the companion that runs, or null. Call it only after [take] returned false. */
    fun owner(): Int? = readFileBytes(pidPath)?.decodeToString()?.trim()?.toIntOrNull()?.takeIf { it > 1 }

    fun release() {
        if (fd >= 0) close(fd)
        fd = -1
    }
}

/**
 * Puts a downloaded build in place of [installed], the program on Linux and the app's directory on macOS. The archive
 * holds one entry, [entry]. The old build stays when anything fails.
 */
fun replaceInstalled(installed: String, entry: String, archive: ByteArray, unpack: (archive: String, dir: String) -> Int) {
    val dir = "${installed.substringBeforeLast('/')}/.dittospace-update"
    runProgram(listOf("rm", "-rf", dir))
    try {
        val file = "$dir/download"
        if (!writeFileBytes(file, archive)) throw UpdateException("cannot write to ${installed.substringBeforeLast('/')}")
        if (unpack(file, dir) != 0) throw UpdateException("cannot unpack the download")
        deleteFile(file)
        if (rename(installed, "$dir/old") != 0) throw UpdateException("cannot move the old build aside")
        if (rename("$dir/$entry", installed) != 0) {
            rename("$dir/old", installed)
            throw UpdateException("cannot put the new build in place")
        }
    } finally {
        runProgram(listOf("rm", "-rf", dir))
    }
}
