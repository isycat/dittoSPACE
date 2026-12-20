package space.ditto.server.core.images

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.toByteArray
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.receiveBoundedBytes
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.gcp.TokenProvider

private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024 // 10 MB

@Serializable
data class ImageMeta(
    val id: String,
    val url: String,
    @SerialName("content_type") val contentType: String,
    val bytes: Int,
)

interface ImageStore {
    suspend fun put(objectPath: String, contentType: String, data: ByteArray)
    suspend fun get(objectPath: String): Pair<String, ByteArray>?
}

class InMemoryImageStore : ImageStore {
    private val map = mutableMapOf<String, Pair<String, ByteArray>>()
    override suspend fun put(objectPath: String, contentType: String, data: ByteArray) {
        map[objectPath] = contentType to data
    }
    override suspend fun get(objectPath: String): Pair<String, ByteArray>? = map[objectPath]
}

/**
 * Private Google Cloud Storage JSON API image store (zero JVM deps).
 */
class GcsImageStore(
    private val http: HttpClient,
    private val bucket: String,
    private val tokenProvider: TokenProvider,
) : ImageStore {
    override suspend fun put(objectPath: String, contentType: String, data: ByteArray) {
        val tok = tokenProvider.accessToken()
        val resp = http.post("https://storage.googleapis.com/upload/storage/v1/b/$bucket/o") {
            header(HttpHeaders.Authorization, "Bearer $tok")
            parameter("uploadType", "media")
            parameter("name", objectPath)
            contentType(ContentType.parse(contentType))
            setBody(data)
        }
        if (resp.status != HttpStatusCode.OK && resp.status != HttpStatusCode.Created) {
            error("GCS put($objectPath) failed: HTTP ${resp.status.value}")
        }
    }

    override suspend fun get(objectPath: String): Pair<String, ByteArray>? {
        val tok = tokenProvider.accessToken()
        val encoded = objectPath.encodeURLPathPart()
        val resp = http.get("https://storage.googleapis.com/storage/v1/b/$bucket/o/$encoded?alt=media") {
            header(HttpHeaders.Authorization, "Bearer $tok")
        }
        if (resp.status == HttpStatusCode.NotFound) return null
        if (resp.status != HttpStatusCode.OK) error("GCS get($objectPath) failed: HTTP ${resp.status.value}")
        val ct = resp.headers[HttpHeaders.ContentType] ?: "application/octet-stream"
        return ct to resp.readRawBytes()
    }
}

/**
 * Private image upload & serving (`POST /api/images`, `GET /img/{id}`, `GET /img/{year}/{name}`,
 * `POST /api/chat/channels/{c}/images`, `GET /api/chat/images/{id}`).
 * Sniffs PNG, JPEG, WebP, and GIF magic bytes and enforces 10 MB limit.
 */
class ImagesRoutes(
    private val verifier: SessionVerifier,
    private val store: ImageStore,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl = AccessControl(),
    private val chat: ChatService? = null,
) {
    fun install(routing: Routing) {
        routing.post("/api/images") {
            val cookie = call.request.cookies["__session"]
            val principal = cookie?.takeIf { it.isNotBlank() }?.let { verifier.verify(it) }
            if (principal == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@post
            }
            val canUpload = accessControl.can(principal.member.id, principal.member.role, Permission.ITEMS_WRITE) ||
                accessControl.can(principal.member.id, principal.member.role, Permission.ITEMS_CREATE) ||
                accessControl.can(principal.member.id, principal.member.role, Permission.WIKI_WRITE) ||
                accessControl.can(principal.member.id, principal.member.role, Permission.CHANNELS_POST_PUBLIC)
            if (!canUpload) {
                call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"upload permission required"}""")
                return@post
            }
            handleUpload(call, prefix = "/img/")
        }

        routing.get("/img/{id}") {
            val cookie = call.request.cookies["__session"]
            if (cookie.isNullOrBlank() || verifier.verify(cookie) == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@get
            }
            handleServe(call, call.parameters["id"].orEmpty())
        }

        routing.get("/img/{year}/{name}") {
            val cookie = call.request.cookies["__session"]
            if (cookie.isNullOrBlank() || verifier.verify(cookie) == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@get
            }
            handleServeTwoSegment(
                call,
                call.parameters["year"].orEmpty(),
                call.parameters["name"].orEmpty(),
            )
        }

        routing.post("/api/chat/channels/{c}/images") {
            val cookie = call.request.cookies["__session"]
            val principal = cookie?.takeIf { it.isNotBlank() }?.let { verifier.verify(it) }
            if (principal == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@post
            }
            val channel = call.parameters["c"].orEmpty()
            if (SecurityValidators.safePathSegment(channel) == null) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid channel id"}""")
                return@post
            }
            val chatSvc = chat
            if (chatSvc != null) {
                val ch = chatSvc.getChannel(channel)
                if (ch == null) {
                    call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found","message":"channel not found"}""")
                    return@post
                }
                if (!chatSvc.canAccessChannel(ch, principal.member.id, principal.member.role)) {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"cannot access channel"}""")
                    return@post
                }
                if (ch.public && !accessControl.can(principal.member.id, principal.member.role, Permission.CHANNELS_POST_PUBLIC)) {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"CHANNELS_POST_PUBLIC required"}""")
                    return@post
                }
            } else if (!accessControl.can(principal.member.id, principal.member.role, Permission.CHANNELS_POST_PUBLIC)) {
                call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"CHANNELS_POST_PUBLIC required"}""")
                return@post
            }
            handleUpload(call, prefix = "/api/chat/images/")
        }

        routing.get("/api/chat/images/{id}") {
            val cookie = call.request.cookies["__session"]
            if (cookie.isNullOrBlank() || verifier.verify(cookie) == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@get
            }
            handleServe(call, call.parameters["id"].orEmpty())
        }

        routing.get("/api/chat/images/{year}/{name}") {
            val cookie = call.request.cookies["__session"]
            if (cookie.isNullOrBlank() || verifier.verify(cookie) == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@get
            }
            handleServeTwoSegment(
                call,
                call.parameters["year"].orEmpty(),
                call.parameters["name"].orEmpty(),
            )
        }
    }

    private suspend fun handleUpload(call: io.ktor.server.application.ApplicationCall, prefix: String) {
        val declaredCt = call.request.headers[HttpHeaders.ContentType]
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            .orEmpty()
        if (declaredCt.isNotEmpty() &&
            declaredCt != "application/octet-stream" &&
            !SecurityValidators.isAllowedImageMime(declaredCt)
        ) {
            call.respondJson(
                HttpStatusCode.UnsupportedMediaType,
                """{"error":"unsupported_media_type","message":"only png, jpeg, webp, and gif images are allowed"}""",
            )
            return
        }
        val bytes = call.receiveBoundedBytes(MAX_IMAGE_BYTES)
        if (bytes == null) {
            call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large","message":"max 10 MB"}""")
            return
        }
        if (bytes.isEmpty()) {
            call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"empty image"}""")
            return
        }
        val sniffed = sniffImage(bytes)
        if (sniffed == null || !SecurityValidators.isAllowedImageMime(sniffed.second)) {
            call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"unsupported image format"}""")
            return
        }
        val (ext, mime) = sniffed
        val hashHex = Rs256Verifier.sha256(bytes).take(16).joinToString("") { b ->
            val v = b.toInt() and 0xff
            "${"0123456789abcdef"[v ushr 4]}${"0123456789abcdef"[v and 0x0f]}"
        }
        val year = formatEpochMillisIso(nowMillis()).substring(0, 4)
        val id = "$year-$hashHex.$ext"
        store.put("img/$id", mime, bytes)
        val meta = ImageMeta(id = id, url = "$prefix$id", contentType = mime, bytes = bytes.size)
        call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(meta))
    }

    private suspend fun handleServe(call: io.ktor.server.application.ApplicationCall, id: String) {
        val safeId = SecurityValidators.safePathSegment(id)
        if (safeId == null || !SAFE_IMAGE_FILENAME_RE.matches(safeId)) {
            call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
            return
        }
        val candidates = buildList {
            add("img/$safeId")
            add("images/$safeId")
            val match = YEAR_PREFIX_RE.matchEntire(safeId)
            if (match != null) {
                add("img/${match.groupValues[1]}/${match.groupValues[2]}")
            }
        }
        serveFromCandidates(call, candidates)
    }

    private suspend fun handleServeTwoSegment(
        call: io.ktor.server.application.ApplicationCall,
        year: String,
        name: String,
    ) {
        val safeYear = SecurityValidators.safePathSegment(year)
        val safeName = SecurityValidators.safePathSegment(name)
        if (safeYear == null || safeName == null ||
            !YEAR_SEGMENT_RE.matches(safeYear) ||
            !SAFE_IMAGE_FILENAME_RE.matches(safeName)
        ) {
            call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
            return
        }
        val candidates = listOf(
            "img/$safeYear/$safeName",
            "img/$safeYear-$safeName",
            "images/$safeYear/$safeName",
            "images/$safeYear-$safeName",
        )
        serveFromCandidates(call, candidates)
    }

    private suspend fun serveFromCandidates(
        call: io.ktor.server.application.ApplicationCall,
        candidates: List<String>,
    ) {
        val found = candidates.firstNotNullOfOrNull { path -> store.get(path) }
        if (found == null) {
            call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
            return
        }
        val (rawMime, data) = found
        val safeMime = if (SecurityValidators.isAllowedImageMime(rawMime)) {
            rawMime.substringBefore(';').trim().lowercase()
        } else {
            sniffImage(data)?.second
        }
        if (safeMime == null || !SecurityValidators.isAllowedImageMime(safeMime)) {
            call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
            return
        }
        call.response.header(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Content-Security-Policy", "sandbox; default-src 'none'")
        call.response.header("X-Frame-Options", "DENY")
        call.response.header("Referrer-Policy", "no-referrer")
        call.respondBytes(data, ContentType.parse(safeMime), HttpStatusCode.OK)
    }

    companion object {
        private val YEAR_SEGMENT_RE = Regex("""^\d{4}$""")
        private val YEAR_PREFIX_RE = Regex("""^(\d{4})-(.+)$""")
        private val SAFE_IMAGE_FILENAME_RE = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]*\.(png|jpg|jpeg|webp|gif)$""", RegexOption.IGNORE_CASE)
        fun sniffImage(data: ByteArray): Pair<String, String>? {
            if (data.size >= 8 &&
                data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
                data[2] == 0x4E.toByte() && data[3] == 0x47.toByte() &&
                data[4] == 0x0D.toByte() && data[5] == 0x0A.toByte() &&
                data[6] == 0x1A.toByte() && data[7] == 0x0A.toByte()
            ) return "png" to "image/png"
            if (data.size >= 3 &&
                data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() && data[2] == 0xFF.toByte()
            ) return "jpg" to "image/jpeg"
            if (data.size >= 6 &&
                data[0] == 'G'.code.toByte() && data[1] == 'I'.code.toByte() && data[2] == 'F'.code.toByte() &&
                data[3] == '8'.code.toByte() && (data[4] == '7'.code.toByte() || data[4] == '9'.code.toByte()) &&
                data[5] == 'a'.code.toByte()
            ) return "gif" to "image/gif"
            if (data.size >= 12 &&
                data[0] == 'R'.code.toByte() && data[1] == 'I'.code.toByte() && data[2] == 'F'.code.toByte() && data[3] == 'F'.code.toByte() &&
                data[8] == 'W'.code.toByte() && data[9] == 'E'.code.toByte() && data[10] == 'B'.code.toByte() && data[11] == 'P'.code.toByte()
            ) return "webp" to "image/webp"
            return null
        }
    }
}
