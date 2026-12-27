package space.ditto.companion

import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readRemaining
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.io.readByteArray
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MoveFileExW
import space.ditto.server.core.createHttpClient
import space.ditto.server.core.writeFileBytes

/** Downloads a newer build and puts it in place of the running exe. */
@OptIn(ExperimentalForeignApi::class)
object SelfUpdate {
    private const val TIMEOUT_MILLIS = 120_000L

    /** Returns a line for the log. */
    suspend fun installNewer(
        baseUrl: String = GITHUB_RELEASES_DOWNLOAD_URL,
        exe: String = WindowsPlatform.currentExecutablePath(),
        build: Long = COMPANION_BUILD,
        publicKey: String = RELEASE_PUBLIC_KEY,
    ): String {
        if (publicKey.isBlank()) return "off, this build has no release key"
        val http = createHttpClient()
        val root = baseUrl.trimEnd('/')
        try {
            val updater = Updater(build, publicKey) { path, maxBytes ->
                http.prepareGet(root + path) {
                    timeout { requestTimeoutMillis = TIMEOUT_MILLIS }
                }.execute { response ->
                    if (response.status != HttpStatusCode.OK) throw UpdateException("$path: HTTP ${response.status.value}")
                    val body = response.bodyAsChannel().readRemaining(maxBytes + 1).readByteArray()
                    if (body.size > maxBytes) throw UpdateException("$path: too large")
                    body
                }
            }
            val update = updater.findUpdate() ?: return "none newer than build $build"
            swap(exe, update.exe)
            return "installed ${update.version} (build ${update.build})"
        } finally {
            http.close()
        }
    }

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
