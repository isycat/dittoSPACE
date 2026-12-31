package space.ditto.companion.wake

import space.ditto.server.core.fileExists
import space.ditto.server.core.getEnv

/** Finds Google's Antigravity CLI. winget's directory comes on its own too, because PATH changes only for new programs. */
object AgyLocator {
    fun find(): String? =
        (getEnv("PATH").orEmpty().split(';') + listOfNotNull(getEnv("LOCALAPPDATA")?.let { "$it\\Microsoft\\WinGet\\Links" }))
            .map { it.trim().trim('"').trimEnd('\\') }
            .filter { it.isNotEmpty() }
            .map { "$it\\agy.exe" }
            .firstOrNull(::fileExists)
}
