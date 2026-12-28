package space.ditto.companion

import kotlinx.cinterop.ExperimentalForeignApi
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MoveFileExW
import space.ditto.server.core.writeFileBytes

/** Downloads a newer build and puts it in place of the running exe. */
@OptIn(ExperimentalForeignApi::class)
object SelfUpdate {
    /** Checks GitHub Releases and swaps the running exe if a newer signed build is available. */
    suspend fun checkAndInstall(
        baseUrl: String = GITHUB_RELEASES_DOWNLOAD_URL,
        exe: String = WindowsPlatform.currentExecutablePath(),
        build: Long = COMPANION_BUILD,
        publicKey: String = RELEASE_PUBLIC_KEY,
    ): UpdateOutcome = checkAndInstallUpdate(baseUrl, build, publicKey) { swap(exe, it) }

    /** Returns a line for the log. */
    suspend fun installNewer(
        baseUrl: String = GITHUB_RELEASES_DOWNLOAD_URL,
        exe: String = WindowsPlatform.currentExecutablePath(),
        build: Long = COMPANION_BUILD,
        publicKey: String = RELEASE_PUBLIC_KEY,
    ): String = checkAndInstall(baseUrl, exe, build, publicKey).logLine

    /** Windows allows renaming a running exe but not writing to it. The old one stays as `.prev`. */
    private fun swap(exe: String, bytes: ByteArray) {
        val fresh = "$exe.new"
        if (!writeFileBytes(fresh, bytes)) throw UpdateException("cannot write $fresh")
        if (!move(exe, "$exe.prev")) throw UpdateException("cannot move the old exe aside")
        if (!move(fresh, exe)) {
            move("$exe.prev", exe)
            throw UpdateException("cannot put the new exe in place")
        }
    }

    private fun move(from: String, to: String): Boolean = MoveFileExW(from, to, MOVEFILE_REPLACE_EXISTING.toUInt()) != 0
}
