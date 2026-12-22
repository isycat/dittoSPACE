package space.ditto.server.core.updates

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import space.ditto.server.core.CoreJson
import space.ditto.server.core.ServerPlugin
import space.ditto.server.core.currentEpochMillis

/**
 * Serves the companion release that `companion/scripts/release.ps1` put in the bucket:
 * - `GET /companion/update/latest.json` and `latest.json.sig`
 * - `GET /companion/update/files/{build}/{platform}`
 *
 * No sign-in: the files hold no secrets, and the companion trusts only the signature. Downloads are capped
 * per hour, because every one costs outgoing traffic.
 */
class CompanionUpdateRoutes(
    /** Reads an object below the release prefix, or returns null when it does not exist. */
    private val read: suspend (name: String) -> ByteArray?,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) : ServerPlugin {
    override val name: String = "companion-update"

    private class Latest(val manifest: ByteArray, val signature: ByteArray, val release: CompanionRelease)

    private val mutex = Mutex()
    private var latest: Latest? = null
    private var latestReadAt: Long? = null
    private val downloads = ArrayDeque<Long>()

    /** Reads the bucket at most once a minute. */
    private suspend fun latest(): Latest? = mutex.withLock {
        val readAt = latestReadAt
        if (readAt != null && nowMillis() - readAt < 60_000L) return@withLock latest
        val manifest = read("latest.json")
        val signature = read("latest.json.sig")
        latest = if (manifest == null || signature == null) {
            null
        } else {
            Latest(manifest, signature, CoreJson.decodeFromString(manifest.decodeToString()))
        }
        latestReadAt = nowMillis()
        latest
    }

    private suspend fun takeDownload(): Boolean = mutex.withLock {
        val now = nowMillis()
        while (downloads.isNotEmpty() && now - downloads.first() >= 3_600_000L) downloads.removeFirst()
        if (downloads.size >= MAX_DOWNLOADS_PER_HOUR) return@withLock false
        downloads.addLast(now)
        true
    }

    private suspend fun ApplicationCall.notFound() =
        respondText("not found\n", ContentType.Text.Plain, HttpStatusCode.NotFound)

    override fun install(routing: Routing) {
        routing.get("$COMPANION_UPDATE_PATH/latest.json") {
            val found = latest() ?: return@get call.notFound()
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondBytes(found.manifest, ContentType.Application.Json)
        }
        routing.get("$COMPANION_UPDATE_PATH/latest.json.sig") {
            val found = latest() ?: return@get call.notFound()
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondBytes(found.signature, ContentType.Text.Plain)
        }
        routing.get("$COMPANION_UPDATE_PATH/files/{build}/{platform}") {
            val release = latest()?.release ?: return@get call.notFound()
            val file = release.files[call.parameters["platform"]]
            if (file == null || call.parameters["build"] != release.build.toString()) return@get call.notFound()
            if (!takeDownload()) {
                call.response.header(HttpHeaders.RetryAfter, "3600")
                call.respondText("too many downloads\n", ContentType.Text.Plain, HttpStatusCode.TooManyRequests)
                return@get
            }
            val bytes = read(file.name) ?: return@get call.notFound()
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondBytes(bytes, ContentType.Application.OctetStream)
        }
    }

    companion object {
        const val MAX_DOWNLOADS_PER_HOUR = 10
    }
}
