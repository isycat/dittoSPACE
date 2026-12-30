package space.ditto.companion

import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.Es256Verifier
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.updates.CompanionRelease
import space.ditto.server.core.updates.CompanionReleaseFile
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import space.ditto.server.core.createHttpClient
import kotlin.experimental.ExperimentalNativeApi
import kotlin.io.encoding.Base64
import kotlin.native.CpuArchitecture
import kotlin.native.OsFamily
import kotlin.native.Platform

/** The name of this system in `latest.json`. */
@OptIn(ExperimentalNativeApi::class)
val UPDATE_PLATFORM: String = when (Platform.osFamily) {
    OsFamily.WINDOWS -> "windows-amd64"
    OsFamily.MACOSX -> "macos-arm64"
    else -> if (Platform.cpuArchitecture == CpuArchitecture.ARM64) "linux-arm64" else "linux-amd64"
}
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
    private val platform: String = UPDATE_PLATFORM,
    /** GETs a release asset path (e.g. `/latest.json`) and fails when the body is larger than `maxBytes`. */
    private val fetch: suspend (path: String, maxBytes: Long) -> ByteArray,
) {
    /** [file] is the exe on Windows, and the packed download on macOS and Linux. */
    class Update(val version: String, val build: Long, val file: ByteArray)

    /** Returns the newer build, or null when this one is the latest. */
    suspend fun findUpdate(): Update? {
        // A build without a commit time cannot tell what is newer.
        if (publicKeyHex.isBlank() || currentBuild <= 0L) return null
        val manifest = fetch("/latest.json", 65_536)
        val release = CoreJson.decodeFromString<CompanionRelease>(manifest.decodeToString())
        if (release.build <= currentBuild) return null
        val file = release.files[platform] ?: return null
        if (file.size !in 1..MAX_FILE_BYTES) throw UpdateException("the release has a bad file size")
        checkSignature(release, file)
        val assetName = file.name.substringAfterLast('/')
        if (assetName.isBlank() || '\\' in assetName || ".." in assetName) {
            throw UpdateException("the release has a bad file name")
        }
        val bytes = fetch("/$assetName", file.size)
        if (bytes.size.toLong() != file.size || !Rs256Verifier.sha256(bytes).toHexString().equals(file.sha256, ignoreCase = true)) {
            throw UpdateException("the downloaded file does not match the release")
        }
        return Update(release.version, release.build, bytes)
    }

    private fun checkSignature(release: CompanionRelease, file: CompanionReleaseFile) {
        if (file.signature.isBlank()) throw UpdateException("the release is not signed")
        val key = runCatching { publicKeyHex.hexToByteArray() }.getOrNull()?.takeIf { it.size == 64 }
            ?: throw UpdateException("the built-in release key is not valid")
        val signature = runCatching { Base64.decode(file.signature) }.getOrNull()
            ?: throw UpdateException("the release signature cannot be read")
        val signed = release.signedText(platform, file).encodeToByteArray()
        val publicKey = Es256Verifier.P256PublicKey(key.copyOfRange(0, 32), key.copyOfRange(32, 64))
        if (!Es256Verifier.verify(signed, signature, publicKey)) {
            throw UpdateException("the release is not signed with this companion's key")
        }
    }

    private companion object {
        const val MAX_FILE_BYTES = 64L * 1024 * 1024
    }
}

/** Result of checking GitHub Releases for a newer companion build. */
sealed interface UpdateOutcome {
    val logLine: String

    data class Installed(val version: String, val build: Long) : UpdateOutcome {
        override val logLine: String get() = "installed $version (build $build)"
    }

    data class UpToDate(val currentBuild: Long) : UpdateOutcome {
        override val logLine: String get() = "none newer than build $currentBuild"
    }

    /** The update could not be checked or installed; callers show [reason] instead of silently skipping. */
    data class Failed(val reason: String) : UpdateOutcome {
        override val logLine: String get() = "skipped, $reason"
    }
}

/**
 * Checks GitHub Releases for a build newer than [build], verifies its signature, and hands it to [install].
 * Never throws; returns [UpdateOutcome.Failed] with a human-readable reason when an update cannot run or fails.
 */
suspend fun checkAndInstallUpdate(
    baseUrl: String = GITHUB_RELEASES_DOWNLOAD_URL,
    build: Long = COMPANION_BUILD,
    publicKey: String = RELEASE_PUBLIC_KEY,
    platform: String = UPDATE_PLATFORM,
    install: (ByteArray) -> Unit,
): UpdateOutcome {
    if (publicKey.isBlank()) return UpdateOutcome.Failed("this build has no release key, so it cannot self-update.")
    if (build <= 0L) return UpdateOutcome.Failed("this build has no build number, so it cannot check for a newer release.")
    val http = createHttpClient()
    val root = baseUrl.trimEnd('/')
    return try {
        val updater = Updater(build, publicKey, platform) { path, maxBytes ->
            http.prepareGet(root + path) {
                timeout { requestTimeoutMillis = DOWNLOAD_TIMEOUT_MILLIS }
            }.execute { response ->
                if (response.status != HttpStatusCode.OK) throw UpdateException("$path: HTTP ${response.status.value}")
                val body = response.bodyAsChannel().readRemaining(maxBytes + 1).readByteArray()
                if (body.size > maxBytes) throw UpdateException("$path: too large")
                body
            }
        }
        val update = updater.findUpdate() ?: return UpdateOutcome.UpToDate(build)
        install(update.file)
        UpdateOutcome.Installed(update.version, update.build)
    } catch (e: Exception) {
        val reason = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: "could not reach GitHub Releases."
        UpdateOutcome.Failed(reason)
    } finally {
        http.close()
    }
}

/** Downloads the newest build if it is newer than [build], and hands it to [install]. Returns a line for the log. */
suspend fun installNewerBuild(
    baseUrl: String = GITHUB_RELEASES_DOWNLOAD_URL,
    build: Long = COMPANION_BUILD,
    publicKey: String = RELEASE_PUBLIC_KEY,
    platform: String = UPDATE_PLATFORM,
    install: (ByteArray) -> Unit,
): String {
    val outcome = checkAndInstallUpdate(baseUrl, build, publicKey, platform, install)
    return outcome.logLine
}

private const val DOWNLOAD_TIMEOUT_MILLIS = 120_000L
