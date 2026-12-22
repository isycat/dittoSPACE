package space.ditto.companion

import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.updates.COMPANION_UPDATE_PATH
import space.ditto.server.core.updates.CompanionRelease

const val UPDATE_PLATFORM = "windows-amd64"

class UpdateException(message: String) : Exception(message)

/**
 * Finds a newer companion build. It runs only when the user clicks Restart; there is no timer.
 */
class Updater(
    private val currentBuild: Long,
    /** GETs a path on the dittoSPACE server and fails when the body is larger than `maxBytes`. */
    private val fetch: suspend (path: String, maxBytes: Long) -> ByteArray,
) {
    class Update(val version: String, val build: Long, val exe: ByteArray)

    /** Returns the newer build, or null when this one is the latest. */
    suspend fun findUpdate(): Update? {
        // A build without a commit time cannot tell what is newer.
        if (currentBuild <= 0L) return null
        val manifest = fetch("$COMPANION_UPDATE_PATH/latest.json", 65_536)
        val release = CoreJson.decodeFromString<CompanionRelease>(manifest.decodeToString())
        if (release.build <= currentBuild) return null
        val file = release.files[UPDATE_PLATFORM] ?: return null
        if (file.size !in 1..MAX_EXE_BYTES) throw UpdateException("the release has a bad file size")
        val exe = fetch("$COMPANION_UPDATE_PATH/files/${release.build}/$UPDATE_PLATFORM", file.size)
        if (exe.size.toLong() != file.size || !Rs256Verifier.sha256(exe).toHexString().equals(file.sha256, ignoreCase = true)) {
            throw UpdateException("the downloaded file does not match the release")
        }
        return Update(release.version, release.build, exe)
    }

    private companion object {
        const val MAX_EXE_BYTES = 64L * 1024 * 1024
    }
}
