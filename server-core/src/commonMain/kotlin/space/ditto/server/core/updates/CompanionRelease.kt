package space.ditto.server.core.updates

import kotlinx.serialization.Serializable

const val COMPANION_UPDATE_PATH = "/companion/update"

/** One platform's binary, named relative to the release prefix in the bucket. */
@Serializable
data class CompanionReleaseFile(val name: String, val sha256: String, val size: Long)

/**
 * `latest.json`, written and signed by `companion/scripts/release.ps1`. The server passes the exact bytes
 * and the signature on; only the companion checks them.
 */
@Serializable
data class CompanionRelease(
    val version: String,
    /** Commit time in unix seconds. A companion only installs a higher number than its own. */
    val build: Long,
    /** By platform, such as `windows-amd64`. */
    val files: Map<String, CompanionReleaseFile>,
)
