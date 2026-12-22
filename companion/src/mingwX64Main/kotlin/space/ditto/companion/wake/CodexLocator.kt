package space.ditto.companion.wake

import kotlinx.coroutines.withTimeoutOrNull
import space.ditto.server.core.fileExists

/** Finds codex.exe. The Store app's path holds its version, so a saved path stops working after an update. */
class CodexLocator(private val processes: ProcessPlatform, private val configured: () -> String) {
    private var found: String? = null

    suspend fun find(): String? {
        configured().takeIf { it.isNotBlank() && fileExists(it) }?.let { return it }
        found?.takeIf(::fileExists)?.let { return it }
        found = installedPackages().map { "$it\\app\\resources\\codex.exe" }.firstOrNull(::fileExists)
        return found
    }

    private suspend fun installedPackages(): List<String> {
        val process = processes.start(
            "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
            listOf(
                "-NoProfile", "-NonInteractive", "-Command",
                "Get-AppxPackage -Name OpenAI.Codex | Sort-Object Version -Descending | ForEach-Object { \$_.InstallLocation }",
            ),
        )
        try {
            return withTimeoutOrNull(LOOKUP_MS) {
                buildList { for (line in process.lines) line.trim().takeIf { it.isNotEmpty() }?.let(::add) }
            }.orEmpty()
        } finally {
            process.kill()
        }
    }

    private companion object {
        const val LOOKUP_MS = 20_000L
    }
}
