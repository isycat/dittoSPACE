package space.ditto.companion

import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.Es256Verifier
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.updates.COMPANION_UPDATE_PATH
import space.ditto.server.core.updates.CompanionRelease
import kotlin.io.encoding.Base64

/**
 * Public half (x and y, hex) of the P-256 key that signs releases. The private half stays in the Windows key
 * store of the PC that publishes them; see `companion/scripts/release.ps1`. Blank turns updates off.
 */
const val RELEASE_PUBLIC_KEY = ""

const val UPDATE_PLATFORM = "windows-amd64"

class UpdateException(message: String) : Exception(message)

/**
 * Finds and verifies a newer companion build. It runs only when the user clicks Restart; there is no timer.
 */
class Updater(
    private val currentBuild: Long,
    private val publicKeyHex: String,
    /** GETs a path on the dittoSPACE server and fails when the body is larger than `maxBytes`. */
    private val fetch: suspend (path: String, maxBytes: Long) -> ByteArray,
) {
    class Update(val version: String, val build: Long, val exe: ByteArray)

    /** Returns the verified newer build, or null when this one is the latest. */
    suspend fun findUpdate(): Update? {
        val key = publicKey() ?: return null
        val manifest = fetch("$COMPANION_UPDATE_PATH/latest.json", 65_536)
        val signature = fetch("$COMPANION_UPDATE_PATH/latest.json.sig", 1_024)
        if (!Es256Verifier.verify(manifest, decodeSignature(signature), key)) {
            throw UpdateException("the release signature does not match")
        }
        val release = CoreJson.decodeFromString<CompanionRelease>(manifest.decodeToString())
        if (release.build <= currentBuild) return null
        val file = release.files[UPDATE_PLATFORM] ?: return null
        if (file.size !in 1..MAX_EXE_BYTES) throw UpdateException("the release has a bad file size")
        val exe = fetch("$COMPANION_UPDATE_PATH/files/${release.build}/$UPDATE_PLATFORM", file.size)
        if (exe.size.toLong() != file.size || !Rs256Verifier.sha256(exe).toHexString().equals(file.sha256, ignoreCase = true)) {
            throw UpdateException("the downloaded file does not match the signed release")
        }
        return Update(release.version, release.build, exe)
    }

    private fun publicKey(): Es256Verifier.P256PublicKey? {
        // A build without a commit time cannot tell what is newer.
        if (publicKeyHex.isBlank() || currentBuild <= 0L) return null
        val bytes = publicKeyHex.hexToByteArray()
        if (bytes.size != 64) throw UpdateException("the built-in release key is not valid")
        return Es256Verifier.P256PublicKey(bytes.copyOfRange(0, 32), bytes.copyOfRange(32, 64))
    }

    private fun decodeSignature(text: ByteArray): ByteArray = try {
        Base64.decode(text.decodeToString().trim())
    } catch (_: IllegalArgumentException) {
        throw UpdateException("the release signature cannot be read")
    }

    private companion object {
        const val MAX_EXE_BYTES = 64L * 1024 * 1024
    }
}
