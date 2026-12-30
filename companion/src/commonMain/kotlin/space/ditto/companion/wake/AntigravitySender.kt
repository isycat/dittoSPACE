package space.ditto.companion.wake

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import space.ditto.server.core.CoreJson
import space.ditto.server.core.listFilesRecursive
import space.ditto.server.core.readFileBytes

/** The address of a running Antigravity, from `~/.gemini/antigravity/daemon/hub_<port>.json`. */
@Serializable
data class AntigravityHub(val csrfToken: String = "", val httpPort: Int = 0, val pid: Int = 0)

/**
 * Wakes a robot in its own Antigravity conversation with Antigravity's `agentapi send-message`.
 * The address and token change each time Antigravity starts, so they are read again for every wake.
 */
class AntigravitySender(
    private val processes: ProcessPlatform,
    private val home: String,
    private val launcher: () -> String?,
    private val hubs: () -> List<AntigravityHub> = { readHubs(home) },
    private val read: (String) -> String? = { readFileBytes(it)?.decodeToString() },
) : WakeSender {
    private val sending = Mutex()

    override suspend fun send(delivery: Delivery) = sending.withLock { hand(delivery) }

    private suspend fun hand(delivery: Delivery) {
        if (!CONVERSATION_ID.matches(delivery.session)) {
            throw WakeFailed("${delivery.coordinator} has no Antigravity conversation registered")
        }
        val hub = hubs().lastOrNull { it.csrfToken.isNotEmpty() && it.httpPort in 1..65535 && it.pid > 0 && processes.isRunning(it.pid, "language_server.exe") }
            ?: throw WakeFailed("Antigravity is not running on this PC")
        val path = launcher() ?: "$home\\.gemini\\antigravity\\bin\\agentapi.bat"
        val (exe, first) = program(path)
        val process = try {
            processes.start(
                exe,
                first + listOf("send-message", "--", delivery.session, delivery.digest),
                mapOf("ANTIGRAVITY_LS_ADDRESS" to "127.0.0.1:${hub.httpPort}", "ANTIGRAVITY_CSRF_TOKEN" to hub.csrfToken),
            )
        } catch (e: Exception) {
            throw WakeFailed("Antigravity's agentapi did not start: ${e.message}")
        }
        try {
            val output = StringBuilder()
            val code = withTimeoutOrNull(SEND_MS) {
                for (line in process.lines) if (output.length < 300) output.append(line).append(' ')
                process.exitCode()
            } ?: throw WakeFailed("Antigravity did not answer in time")
            if (code != 0) throw WakeFailed("Antigravity refused the wake: ${output.toString().take(300).trim()}")
        } finally {
            process.kill()
        }
    }

    /**
     * The program a .bat launcher runs, and the arguments it puts first. The wake text holds other people's words, so
     * it must never pass through cmd.exe, which would interpret characters such as & and |.
     */
    private fun program(path: String): Pair<String, List<String>> {
        if (!path.endsWith(".bat", ignoreCase = true) && !path.endsWith(".cmd", ignoreCase = true)) return path to emptyList()
        val match = read(path)?.lines()?.firstNotNullOfOrNull { LAUNCHER_LINE.find(it) }
            ?: throw WakeFailed("Antigravity's agentapi launcher could not be read")
        val exe = match.groupValues[1].replace("%~dp0", path.substringBeforeLast('\\') + "\\")
        return exe to match.groupValues[2].split(' ').filter { it.isNotBlank() }
    }

    companion object {
        private const val SEND_MS = 60_000L
        private val CONVERSATION_ID = Regex("^[A-Za-z0-9][A-Za-z0-9-]{0,63}$")
        private val LAUNCHER_LINE = Regex("""^\s*"?([^"]+?\.exe)"?\s+(.*?)\s*%\*\s*$""", RegexOption.IGNORE_CASE)

        fun readHubs(home: String): List<AntigravityHub> {
            val dir = "$home\\.gemini\\antigravity\\daemon"
            return listFilesRecursive(dir)
                .map { it.replace('/', '\\').substringAfterLast('\\') }
                .filter { it.startsWith("hub_") && it.endsWith(".json") }
                .mapNotNull { name ->
                    readFileBytes("$dir\\$name")?.let { bytes ->
                        runCatching { CoreJson.decodeFromString<AntigravityHub>(bytes.decodeToString()) }.getOrNull()
                    }
                }
        }
    }
}
