package space.ditto.server.core.images

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import space.ditto.server.core.ActorRateLimiter
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.resolveMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.receiveBoundedBytes
import space.ditto.server.core.wiki.WikiService

private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024 // 10 MB

@Serializable
data class ImageMeta(
    val id: String,
    val url: String,
    @SerialName("content_type") val contentType: String,
    val bytes: Int,
    val project: String? = null,
    val channel: String? = null,
    @SerialName("wiki_space") val wikiSpace: String? = null,
)

/**
 * Private image upload & serving (`POST /api/images`, `GET /img/{id}`, `GET /img/{year}/{name}`,
 * `POST /api/chat/channels/{c}/images`, `GET /api/chat/images/{id}`).
 * Sniffs PNG, JPEG, WebP, and GIF magic bytes, enforces 10 MB limit, records ownership metadata
 * (`project`, `channel`, or `wiki_space`), and enforces project/channel access on every read (DS-85).
 */
class ImagesRoutes(
    private val verifier: SessionVerifier,
    private val store: ImageStore,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl = AccessControl(),
    private val chat: ChatService? = null,
    private val backlog: BacklogService? = null,
    private val wiki: WikiService? = null,
    private val untrustedHourlyUploadLimiter: ActorRateLimiter = ActorRateLimiter(
        windowMillis = 3_600_000L,
        maxCount = 10,
        maxBytes = 20L * 1024 * 1024,
        nowMillis = nowMillis,
    ),
    private val untrustedDailyUploadLimiter: ActorRateLimiter = ActorRateLimiter(
        windowMillis = 86_400_000L,
        maxCount = 20,
        maxBytes = 20L * 1024 * 1024,
        nowMillis = nowMillis,
    ),
) {
    fun install(routing: Routing) {
        routing.post("/api/images") {
            val principal = call.resolveMember(verifier)
            if (principal == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@post
            }
            val rawProject = call.request.queryParameters["project"]?.trim()?.takeIf { it.isNotEmpty() }
            val rawChannel = call.request.queryParameters["channel"]?.trim()?.removePrefix("#")?.takeIf { it.isNotEmpty() }
            val rawSpace = (call.request.queryParameters["space"] ?: call.request.queryParameters["wiki_space"])
                ?.trim()?.takeIf { it.isNotEmpty() }
            val rawWikiPath = (call.request.queryParameters["wiki_path"] ?: call.request.queryParameters["path"])
                ?.trim()?.takeIf { it.isNotEmpty() }
            val rawItemId = (call.request.queryParameters["item"] ?: call.request.queryParameters["item_id"])
                ?.trim()?.takeIf { it.isNotEmpty() }

            val providedCount = listOfNotNull(rawProject, rawChannel, rawSpace).size
            if (providedCount > 1) {
                call.respondJson(
                    HttpStatusCode.BadRequest,
                    """{"error":"invalid","message":"specify at most one of project, channel, or space"}""",
                )
                return@post
            }
            val itemId = if (rawItemId != null) {
                SecurityValidators.safePathSegment(rawItemId) ?: run {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid item id"}""")
                    return@post
                }
            } else {
                null
            }

            val scope: FileScope? = when {
                rawChannel != null -> {
                    val safeChannel = SecurityValidators.safePathSegment(rawChannel)
                    if (safeChannel == null) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid channel id"}""")
                        return@post
                    }
                    if (!authorizeChannelUpload(call, principal, safeChannel)) return@post
                    FileScope(channel = safeChannel)
                }

                rawProject != null -> {
                    val safeProj = SecurityValidators.safePathSegment(rawProject)?.lowercase()
                    if (safeProj == null) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid project id"}""")
                        return@post
                    }
                    if (!FileAccessPolicy.canViewProject(principal.member.id, principal.member.role, safeProj, accessControl, backlog)) {
                        call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"cannot access project"}""")
                        return@post
                    }
                    val canUploadProj = accessControl.can(principal.member.id, principal.member.role, Permission.ITEMS_WRITE, project = safeProj) ||
                        accessControl.can(principal.member.id, principal.member.role, Permission.ITEMS_CREATE, project = safeProj) ||
                        accessControl.can(principal.member.id, principal.member.role, Permission.WIKI_WRITE, project = safeProj)
                    if (!canUploadProj) {
                        call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"upload permission required"}""")
                        return@post
                    }
                    // Without a place nobody but the uploader can open it until an approved item shows it.
                    FileScope(project = safeProj).takeIf {
                        accessControl.isTrusted(principal.member.id, principal.member.role, project = safeProj)
                    }
                }

                rawSpace != null -> {
                    val safeSpace = SecurityValidators.safePathSegment(rawSpace)?.lowercase()
                    if (safeSpace == null) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid space"}""")
                        return@post
                    }
                    val safePath = if (rawWikiPath != null) {
                        SecurityValidators.safeWikiPath(rawWikiPath) ?: run {
                            call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid wiki path"}""")
                            return@post
                        }
                    } else {
                        null
                    }
                    if (safeSpace != "_shared" &&
                        !FileAccessPolicy.canViewProject(principal.member.id, principal.member.role, safeSpace, accessControl, backlog)
                    ) {
                        call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"cannot access space"}""")
                        return@post
                    }
                    val projScope = safeSpace.takeUnless { it == "_shared" }
                    if (!accessControl.can(principal.member.id, principal.member.role, Permission.WIKI_WRITE, project = projScope)) {
                        call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"WIKI_WRITE required"}""")
                        return@post
                    }
                    FileScope(wikiSpace = safeSpace, wikiPath = safePath)
                }

                else -> {
                    val canUpload = accessControl.can(principal.member.id, principal.member.role, Permission.ITEMS_WRITE) ||
                        accessControl.can(principal.member.id, principal.member.role, Permission.ITEMS_CREATE) ||
                        accessControl.can(principal.member.id, principal.member.role, Permission.WIKI_WRITE) ||
                        accessControl.can(principal.member.id, principal.member.role, Permission.CHANNELS_POST_PUBLIC)
                    if (!canUpload) {
                        call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"upload permission required"}""")
                        return@post
                    }
                    null
                }
            }
            handleUpload(call, principal, prefix = "/img/", scope = scope, itemId = itemId)
        }

        routing.get("/img/{id}") {
            val principal = call.resolveMember(verifier)
            if (principal == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@get
            }
            handleServe(call, principal, call.parameters["id"].orEmpty())
        }

        routing.get("/img/{year}/{name}") {
            val principal = call.resolveMember(verifier)
            if (principal == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@get
            }
            handleServeTwoSegment(
                call,
                principal,
                call.parameters["year"].orEmpty(),
                call.parameters["name"].orEmpty(),
            )
        }

        routing.post("/api/chat/channels/{c}/images") {
            val principal = call.resolveMember(verifier)
            if (principal == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@post
            }
            val channel = call.parameters["c"].orEmpty()
            if (SecurityValidators.safePathSegment(channel) == null) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid channel id"}""")
                return@post
            }
            if (!authorizeChannelUpload(call, principal, channel)) return@post
            handleUpload(call, principal, prefix = "/api/chat/images/", scope = FileScope(channel = channel))
        }

        routing.get("/api/chat/images/{id}") {
            val principal = call.resolveMember(verifier)
            if (principal == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@get
            }
            handleServe(call, principal, call.parameters["id"].orEmpty())
        }

        routing.get("/api/chat/images/{year}/{name}") {
            val principal = call.resolveMember(verifier)
            if (principal == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@get
            }
            handleServeTwoSegment(
                call,
                principal,
                call.parameters["year"].orEmpty(),
                call.parameters["name"].orEmpty(),
            )
        }
    }

    private suspend fun authorizeChannelUpload(
        call: ApplicationCall,
        principal: MemberPrincipal,
        channel: String,
    ): Boolean {
        val chatSvc = chat
        if (chatSvc != null) {
            val ch = chatSvc.getChannel(channel)
            if (ch == null) {
                call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found","message":"channel not found"}""")
                return false
            }
            val isAdmin = accessControl.can(principal.member.id, principal.member.role, Permission.ADMIN, project = null)
            if (!isAdmin) {
                if (!chatSvc.canAccessChannel(ch, principal.member.id, principal.member.role)) {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"cannot access channel"}""")
                    return false
                }
                val proj = ch.project.trim().takeIf { it.isNotEmpty() }
                if (ch.public && proj != null &&
                    !FileAccessPolicy.canViewProject(principal.member.id, principal.member.role, proj, accessControl, backlog)
                ) {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"cannot access channel"}""")
                    return false
                }
                if (ch.public &&
                    !accessControl.can(principal.member.id, principal.member.role, Permission.CHANNELS_POST_PUBLIC, project = proj)
                ) {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"CHANNELS_POST_PUBLIC required"}""")
                    return false
                }
                if (!ch.public && !chatSvc.canWriteIn(ch, principal.member.id, principal.member.role)) {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"CHANNELS_POST_PRIVATE required"}""")
                    return false
                }
            }
        } else if (!accessControl.can(principal.member.id, principal.member.role, Permission.CHANNELS_POST_PUBLIC)) {
            call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"CHANNELS_POST_PUBLIC required"}""")
            return false
        }
        return true
    }

    private suspend fun handleUpload(
        call: ApplicationCall,
        principal: MemberPrincipal,
        prefix: String,
        scope: FileScope? = null,
        itemId: String? = null,
    ) {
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
        val normScope = scope?.normalized()?.takeIf { it.hasPlace() }
        val trustedUploader = accessControl.isTrusted(principal.member.id, principal.member.role, project = normScope?.project)
        if (!trustedUploader) {
            val byteCount = bytes.size.toLong()
            val waitMs = untrustedHourlyUploadLimiter.tryAcquire(principal.member.id, byteCount).takeIf { it > 0L }
                ?: untrustedDailyUploadLimiter.tryAcquire(principal.member.id, byteCount)
            if (waitMs > 0L) {
                val retryAfterSecs = ((waitMs + 999L) / 1000L).coerceAtLeast(1L)
                call.response.header(HttpHeaders.RetryAfter, retryAfterSecs.toString())
                call.respondJson(
                    HttpStatusCode.TooManyRequests,
                    """{"error":"rate_limited","message":"Upload limit reached. Please try again later."}""",
                )
                return
            }
        }
        val salt = normScope?.hashSalt()?.takeIf { it.isNotEmpty() }
            ?: if (!trustedUploader) "uploader:${principal.member.id}\u0000" else ""
        val hashInput = salt.encodeToByteArray() + bytes
        val hashHex = Rs256Verifier.sha256(hashInput).take(16).joinToString("") { b ->
            val v = b.toInt() and 0xff
            "${"0123456789abcdef"[v ushr 4]}${"0123456789abcdef"[v and 0x0f]}"
        }
        val nowIso = formatEpochMillisIso(nowMillis())
        val year = nowIso.substring(0, 4)
        val id = "$year-$hashHex.$ext"
        val objectPath = "img/$id"
        store.put(objectPath, mime, bytes)
        store.recordMetadata(
            objectPath = objectPath,
            scope = normScope,
            itemId = itemId,
            uploadedBy = principal.member.id,
            uploadedAt = nowIso,
        )
        val meta = ImageMeta(
            id = id,
            url = "$prefix$id",
            contentType = mime,
            bytes = bytes.size,
            project = normScope?.project,
            channel = normScope?.channel,
            wikiSpace = normScope?.wikiSpace,
        )
        call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(meta))
    }

    private suspend fun handleServe(call: ApplicationCall, principal: MemberPrincipal, id: String) {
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
        serveFromCandidates(call, principal, cleanId = safeId, candidates = candidates)
    }

    private suspend fun handleServeTwoSegment(
        call: ApplicationCall,
        principal: MemberPrincipal,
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
        serveFromCandidates(call, principal, cleanId = "$safeYear/$safeName", candidates = candidates)
    }

    private suspend fun serveFromCandidates(
        call: ApplicationCall,
        principal: MemberPrincipal,
        cleanId: String,
        candidates: List<String>,
    ) {
        val found = candidates.firstNotNullOfOrNull { path -> store.getChunk(path, 0L)?.let { path to it } }
        if (found == null) {
            call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
            return
        }
        val (path, first) = found
        val decision = FileAccessPolicy.authorizeRead(
            actorId = principal.member.id,
            actorRole = principal.member.role,
            objectPath = path,
            referenceTokens = FileAccessPolicy.imageReferenceTokens(cleanId),
            store = store,
            accessControl = accessControl,
            backlog = backlog,
            chat = chat,
            wiki = wiki,
            imageIdForUnapprovedCheck = cleanId,
        )
        when (decision) {
            FileAccessResult.NOT_FOUND -> {
                call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                return
            }
            FileAccessResult.FORBIDDEN -> {
                call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"access denied"}""")
                return
            }
            FileAccessResult.ALLOWED -> {}
        }
        val rawMime = first.contentType
        val safeMime = if (SecurityValidators.isAllowedImageMime(rawMime)) {
            rawMime.substringBefore(';').trim().lowercase()
        } else {
            sniffImage(first.bytes)?.second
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
        call.respondStored(store, path, first, ContentType.parse(safeMime))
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
