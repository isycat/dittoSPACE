package space.ditto.server.core.updates

import kotlinx.serialization.Serializable

const val COMPANION_UPDATE_PATH = "/companion/update"

/** One platform's binary, named relative to the release prefix in the bucket. */
@Serializable
data class CompanionReleaseFile(
    val name: String,
    val sha256: String,
    val size: Long,
    /** Base64 of the raw 64-byte ES256 signature over [CompanionRelease.signedText]. */
    val signature: String = "",
)

/**
 * `latest.json`, written by `tools/release-sign`. The server only passes it on. The companion checks the signature
 * with the public key it was built with, and the file it downloads against the size and hash.
 */
@Serializable
data class CompanionRelease(
    val version: String,
    /** Commit time in unix seconds. A companion only installs a higher number than its own. */
    val build: Long,
    /** By platform, such as `windows-amd64`. */
    val files: Map<String, CompanionReleaseFile>,
) {
    /** What the signature covers. `tools/release-sign` builds the same text. */
    fun signedText(platform: String, file: CompanionReleaseFile): String =
        listOf("companion-release", version, build, platform, file.sha256, file.size).joinToString("\n")
}
