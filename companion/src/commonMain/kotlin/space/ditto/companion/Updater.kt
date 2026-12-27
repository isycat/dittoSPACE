package space.ditto.companion

import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.Es256Verifier
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.updates.CompanionRelease
import space.ditto.server.core.updates.CompanionReleaseFile
import kotlin.io.encoding.Base64

const val UPDATE_PLATFORM = "windows-amd64"
const val GITHUB_RELEASES_DOWNLOAD_URL = "https://github.com/isycat/dittoSPACE/releases/latest/download"

class UpdateException(message: String) : Exception(message)

/**
 * Finds a newer companion build from GitHub Releases and checks that it is signed with the key this one was built
 * with, so that nobody who takes over the host or release can ship a build. It runs only when the user clicks Restart;
 * there is no timer.
 */
class Updater(
    private val currentBuild: Long,
    /** Public half (x and y, hex) of the P-256 key that signs releases. Blank turns updates off. */
    private val publicKeyHex: String,
    /** GETs a release asset path (e.g. `/latest.json`) and fails when the body is larger than `maxBytes`. */
    private val fetch: suspend (path: String, maxBytes: Long) -> ByteArray,
) {
    class Update(val version: String, val build: Long, val exe: ByteArray)

    /** Returns the newer build, or null when this one is the latest. */
    suspend fun findUpdate(): Update? {
        // A build without a commit time cannot tell what is newer.
        if (publicKeyHex.isBlank() || currentBuild <= 0L) return null
        val manifest = fetch("/latest.json", 65_536)
        val release = CoreJson.decodeFromString<CompanionRelease>(manifest.decodeToString())
        if (release.build <= currentBuild) return null
        val file = release.files[UPDATE_PLATFORM] ?: return null
        if (file.size !in 1..MAX_EXE_BYTES) throw UpdateException("the release has a bad file size")
        checkSignature(release, file)
        val assetName = file.name.substringAfterLast('/')
        if (assetName.isBlank() || '\\' in assetName || ".." in assetName) {
            throw UpdateException("the release has a bad file name")
        }
        val exe = fetch("/$assetName", file.size)
        if (exe.size.toLong() != file.size || !Rs256Verifier.sha256(exe).toHexString().equals(file.sha256, ignoreCase = true)) {
            throw UpdateException("the downloaded file does not match the release")
        }
        return Update(release.version, release.build, exe)
    }

    private fun checkSignature(release: CompanionRelease, file: CompanionReleaseFile) {
        if (file.signature.isBlank()) throw UpdateException("the release is not signed")
        val key = runCatching { publicKeyHex.hexToByteArray() }.getOrNull()?.takeIf { it.size == 64 }
            ?: throw UpdateException("the built-in release key is not valid")
        val signature = runCatching { Base64.decode(file.signature) }.getOrNull()
            ?: throw UpdateException("the release signature cannot be read")
        val signed = release.signedText(UPDATE_PLATFORM, file).encodeToByteArray()
        val publicKey = Es256Verifier.P256PublicKey(key.copyOfRange(0, 32), key.copyOfRange(32, 64))
        if (!Es256Verifier.verify(signed, signature, publicKey)) {
            throw UpdateException("the release is not signed with this companion's key")
        }
    }

    private companion object {
        const val MAX_EXE_BYTES = 64L * 1024 * 1024
    }
}
