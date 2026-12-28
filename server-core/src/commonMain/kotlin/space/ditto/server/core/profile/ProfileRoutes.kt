package space.ditto.server.core.profile

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedMap
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Roles
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.images.ImageStore
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.receiveBoundedText
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Serializable
data class MemberProfile(
    val name: String = "",
    val status: String = "",
    val avatar: String = "initial",
    val photo: String = "",
    val photoFrom: String = "",
    val avatarHash: String = "",
)

@Serializable
private data class PatchMeRequest(
    val name: String? = null,
    val handle: String? = null,
    val status: String? = null,
    val avatar: String? = null,
    val photoFrom: String? = null,
    val provider: String? = null,
)

@Serializable
private data class AddMemberRequest(
    val id: String = "",
    val name: String = "",
    val google: String = "",
    @SerialName("github_id") val githubId: String = "",
    val role: String = Roles.CONTRIBUTOR,
)

@Serializable
private data class PictureRequest(@SerialName("data_url") val dataUrl: String = "")

private val MEMBER_HANDLE_RE = Regex("^[a-z0-9][a-z0-9-]{0,31}$")

private const val MAX_PICTURE_BYTES = 256 * 1024

interface ProfileStore {
    suspend fun getProfile(memberId: String): MemberProfile
    suspend fun saveProfile(memberId: String, profile: MemberProfile)
}

class InMemoryProfileStore : ProfileStore {
    private val profiles = SharedMap<String, MemberProfile>()
    override suspend fun getProfile(memberId: String): MemberProfile = profiles[memberId] ?: MemberProfile()
    override suspend fun saveProfile(memberId: String, profile: MemberProfile) {
        profiles[memberId] = profile
    }
}

/**
 * Core member profile endpoints (`GET /api/me`, `PATCH /api/me`, `GET /api/members`, `POST /api/me/avatar`)
 * with exact JSON schema parity to Go `internal/profile`.
 */
@OptIn(ExperimentalEncodingApi::class)
class ProfileRoutes(
    private val verifier: SessionVerifier,
    private val membersProvider: suspend () -> List<Member>,
    private val store: ProfileStore,
    /** Keeps uploaded profile pictures. Without it there are no uploads. */
    private val images: ImageStore? = null,
    /** Null where handles are set by whoever runs the server. */
    private val handles: HandleChanger? = null,
    private val accessControl: AccessControl? = null,
    /** Persists a new member to runtime storage (Firestore) and refreshes the live cache (DS-75). */
    private val addMemberHandler: (suspend (Member, authorId: String) -> Member)? = null,
) {
    fun install(routing: Routing) {
        routing.get("/api/me") {
            call.requireMember(verifier) { principal ->
                val profile = store.getProfile(principal.member.id)
                val body = buildMeView(principal, profile)
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(body))
            }
        }

        routing.patch("/api/me") {
            call.requireMember(verifier) { principal ->
                val raw = call.receiveBoundedText(16 * 1024)
                if (raw == null) {
                    call.respondJson(
                        HttpStatusCode.PayloadTooLarge,
                        """{"error":{"code":"too_large","message":"request body too large"}}""",
                    )
                    return@requireMember
                }
                val patch = runCatching { CoreJson.decodeFromString<PatchMeRequest>(raw) }.getOrNull()
                if (patch == null) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        """{"error":{"code":"bad_json","message":"invalid json"}}""",
                    )
                    return@requireMember
                }
                val patchAvatar = when (val a = patch.avatar?.trim()) {
                    null, "initial", "provider", "upload" -> a
                    else -> {
                        call.respondJson(
                            HttpStatusCode.BadRequest,
                            """{"error":{"code":"bad_avatar","message":"avatar must be initial, provider, or upload"}}""",
                        )
                        return@requireMember
                    }
                }
                val rawPhotoFrom = patch.photoFrom ?: patch.provider
                val patchPhotoFrom = when (val pf = rawPhotoFrom?.trim()) {
                    null, "", "google.com", "github.com" -> pf
                    else -> {
                        call.respondJson(
                            HttpStatusCode.BadRequest,
                            """{"error":{"code":"bad_provider","message":"provider must be google.com or github.com"}}""",
                        )
                        return@requireMember
                    }
                }
                // Everything else in the request is valid by now, so a refused request changes nothing.
                val member = try {
                    changeHandle(principal.member, patch.handle)
                } catch (e: HandleException) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        buildJsonObject {
                            put("error", buildJsonObject {
                                put("code", "bad_handle")
                                put("message", e.message)
                            })
                        }.toString(),
                    )
                    return@requireMember
                }
                val cur = store.getProfile(member.id)
                val nextName = patch.name?.let { SecurityValidators.safeHeaderValue(it).trim().take(80) } ?: cur.name
                val nextStatus = patch.status?.let { SecurityValidators.safeHeaderValue(it).trim().take(140) } ?: cur.status
                val nextAvatar = patchAvatar ?: cur.avatar
                val nextPhotoFrom = patchPhotoFrom ?: cur.photoFrom
                val safeGooglePic = safeProviderPhoto(principal.signIn.picture)
                val nextPhoto = when {
                    nextPhotoFrom == "github.com" && githubPhoto(member).isNotBlank() -> githubPhoto(member)
                    nextPhotoFrom == "google.com" && safeGooglePic.isNotBlank() -> safeGooglePic
                    else -> safeProviderPhoto(cur.photo)
                }
                val updated = cur.copy(
                    name = nextName,
                    status = nextStatus,
                    avatar = nextAvatar,
                    photoFrom = nextPhotoFrom,
                    photo = nextPhoto,
                )
                store.saveProfile(member.id, updated)
                val body = buildMeView(principal.copy(member = member), updated)
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(body))
            }
        }

        if (images != null) installPictures(routing, images)

        routing.get("/api/members") {
            call.requireMember(verifier) { p ->
                val list = membersProvider()
                val seesAll = accessControl == null || accessControl.isTrusted(p.member.id, p.member.role)
                val arr = buildJsonArray {
                    for (m in list) {
                        val view = buildMemberView(m, store.getProfile(m.id))
                        // Items show who wrote them, so everybody gets names and pictures.
                        add(if (seesAll || m.id == p.member.id) view else JsonObject(view - "role" - "status"))
                    }
                }
                val out = buildJsonObject { put("members", arr) }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }

        routing.post("/api/members") {
            call.requireMember(verifier) { principal ->
                val allowed = if (accessControl != null) {
                    accessControl.can(principal.member.id, principal.member.role, Permission.ADMIN)
                } else {
                    principal.member.role.equals("owner", ignoreCase = true)
                }
                if (!allowed) {
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        """{"error":{"code":"forbidden","message":"Only owners can add members."}}""",
                    )
                    return@requireMember
                }
                val handler = addMemberHandler
                if (handler == null) {
                    call.respondJson(
                        HttpStatusCode.NotImplemented,
                        """{"error":{"code":"unavailable","message":"Adding members is not configured on this server."}}""",
                    )
                    return@requireMember
                }
                val raw = call.receiveBoundedText(16 * 1024)
                if (raw == null) {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":{"code":"too_large","message":"Request body too large."}}""")
                    return@requireMember
                }
                val req = runCatching { CoreJson.decodeFromString<AddMemberRequest>(raw) }.getOrNull()
                if (req == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":{"code":"bad_json","message":"Invalid JSON."}}""")
                    return@requireMember
                }
                val cleanId = req.id.trim().removePrefix("@").lowercase()
                if (!MEMBER_HANDLE_RE.matches(cleanId)) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        """{"error":{"code":"bad_handle","message":"Handle must be 1-32 lowercase letters, digits, or dashes starting with a letter or digit."}}""",
                    )
                    return@requireMember
                }
                val cleanName = SecurityValidators.safeHeaderValue(req.name).trim().ifEmpty { cleanId }
                val cleanGoogle = SecurityValidators.safeHeaderValue(req.google).trim()
                if (cleanGoogle.isNotEmpty() && !cleanGoogle.contains('@')) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        """{"error":{"code":"bad_google","message":"Enter a valid Google email address."}}""",
                    )
                    return@requireMember
                }
                val cleanGhRaw = req.githubId.trim()
                val cleanGhId = if (cleanGhRaw.isEmpty()) 0L else {
                    cleanGhRaw.toLongOrNull()?.takeIf { it > 0L } ?: run {
                        call.respondJson(
                            HttpStatusCode.BadRequest,
                            """{"error":{"code":"bad_github_id","message":"GitHub user id must be a positive number."}}""",
                        )
                        return@requireMember
                    }
                }
                if (cleanGoogle.isEmpty() && cleanGhId == 0L) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        """{"error":{"code":"missing_identity","message":"Give a Google email or a GitHub user id they sign in with."}}""",
                    )
                    return@requireMember
                }
                val cleanRole = Roles.canonical(SecurityValidators.safeHeaderValue(req.role).trim().ifEmpty { Roles.CONTRIBUTOR })
                if (accessControl != null) {
                    val knownRoles = accessControl.config().roles.keys
                    if (knownRoles.none { it.equals(cleanRole, ignoreCase = true) }) {
                        call.respondJson(
                            HttpStatusCode.BadRequest,
                            """{"error":{"code":"invalid_role","message":"Unknown role: $cleanRole"}}""",
                        )
                        return@requireMember
                    }
                }
                val existing = membersProvider()
                existing.firstOrNull { it.id.equals(cleanId, ignoreCase = true) }?.let {
                    call.respondJson(
                        HttpStatusCode.Conflict,
                        """{"error":{"code":"duplicate_handle","message":"Handle @$cleanId is already taken."}}""",
                    )
                    return@requireMember
                }
                if (cleanGoogle.isNotEmpty()) {
                    existing.firstOrNull { m ->
                        m.google.equals(cleanGoogle, ignoreCase = true) ||
                            m.emails.any { it.equals(cleanGoogle, ignoreCase = true) }
                    }?.let { dup ->
                        call.respondJson(
                            HttpStatusCode.Conflict,
                            """{"error":{"code":"duplicate_google","message":"That Google account is already used by @${dup.id}."}}""",
                        )
                        return@requireMember
                    }
                }
                if (cleanGhId > 0L) {
                    existing.firstOrNull { it.githubId == cleanGhId }?.let { dup ->
                        call.respondJson(
                            HttpStatusCode.Conflict,
                            """{"error":{"code":"duplicate_github_id","message":"That GitHub user id is already used by @${dup.id}."}}""",
                        )
                        return@requireMember
                    }
                }
                val created = try {
                    handler(
                        Member(
                            id = cleanId,
                            name = cleanName,
                            role = cleanRole,
                            google = cleanGoogle,
                            githubId = cleanGhId,
                        ),
                        principal.member.id,
                    )
                } catch (e: Throwable) {
                    val msg = (e.message ?: "Could not save member.").replace("\"", "'")
                    call.respondJson(HttpStatusCode.InternalServerError, """{"error":{"code":"save_failed","message":"$msg"}}""")
                    return@requireMember
                }
                val out = buildJsonObject {
                    put("member", buildMemberView(created, store.getProfile(created.id)))
                }
                call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(out))
            }
        }
    }

    private fun installPictures(routing: Routing, images: ImageStore) {
        routing.post("/api/me/avatar") {
            call.requireMember(verifier) { principal ->
                val raw = call.receiveBoundedText(MAX_PICTURE_BYTES / 3 * 4 + 1024)
                if (raw == null) {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":{"code":"too_large","message":"Pictures up to 256 KB"}}""")
                    return@requireMember
                }
                val data = runCatching { CoreJson.decodeFromString<PictureRequest>(raw).dataUrl }.getOrNull()
                    ?.substringAfter(";base64,", "")
                    ?.let { runCatching { Base64.decode(it) }.getOrNull() }
                val type = data?.let(ImagesRoutes::sniffImage)?.second
                if (data == null || type == null) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        """{"error":{"code":"bad_picture","message":"Pick a PNG, JPEG, WebP or GIF picture"}}""",
                    )
                    return@requireMember
                }
                val hash = Rs256Verifier.sha256(data).toHexString()
                images.put(picturePath(hash), type, data)
                val updated = store.getProfile(principal.member.id).copy(avatar = "upload", avatarHash = hash)
                store.saveProfile(principal.member.id, updated)
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(buildMeView(principal, updated)))
            }
        }

        routing.get("/api/avatars/{id}") {
            call.requireMember(verifier) {
                val hash = SecurityValidators.safePathSegment(call.parameters["id"].orEmpty())
                    ?.let { id -> store.getProfile(id).avatarHash }
                    ?.takeIf { it.isNotBlank() }
                val picture = hash?.let { images.get(picturePath(it)) }
                if (picture == null) {
                    call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                    return@requireMember
                }
                call.response.header(HttpHeaders.CacheControl, "private, no-cache")
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header("Content-Security-Policy", "sandbox; default-src 'none'")
                call.respondBytes(picture.second, ContentType.parse(picture.first), HttpStatusCode.OK)
            }
        }
    }

    private fun picturePath(hash: String): String = "avatars/$hash"

    private suspend fun changeHandle(member: Member, wanted: String?): Member {
        val handle = wanted?.trim()?.removePrefix("@")?.lowercase() ?: return member
        if (handle == member.id) return member
        val changer = handles ?: throw HandleException("Handles can't be changed on this server")
        return changer.change(member, handle)
    }

    private fun githubPhoto(m: Member): String =
        if (m.githubId > 0L) "https://avatars.githubusercontent.com/u/${m.githubId}?v=4" else ""

    private fun safeProviderPhoto(raw: String): String {
        if (raw.length > 1000) return ""
        val validated = SecurityValidators.safeImageUrl(raw) ?: return ""
        return if (validated.startsWith("https://", ignoreCase = true)) validated else ""
    }

    private fun buildMemberView(m: Member, p: MemberProfile): JsonObject {
        val displayName = p.name.ifBlank { m.name.ifBlank { m.id } }
        val safeMid = SecurityValidators.safePathSegment(m.id)
        val safeHash = p.avatarHash.take(12).takeIf { Regex("^[0-9a-fA-F]{12}$").matches(it) }
        val safePhoto = safeProviderPhoto(p.photo)
        var kind = p.avatar
        val url = when {
            kind == "upload" && safeMid != null && safeHash != null -> "/api/avatars/$safeMid?v=$safeHash"
            kind == "provider" && p.photoFrom == "github.com" && githubPhoto(m).isNotBlank() -> githubPhoto(m)
            kind == "provider" && safePhoto.isNotBlank() -> safePhoto
            kind == "provider" && githubPhoto(m).isNotBlank() -> githubPhoto(m)
            else -> {
                kind = "initial"
                ""
            }
        }
        return buildJsonObject {
            put("id", m.id)
            put("handle", m.id)
            put("kind", "member")
            put("name", displayName)
            put("role", m.role)
            put("status", p.status)
            put("avatar", buildJsonObject {
                put("kind", kind)
                put("url", url)
            })
        }
    }

    private fun buildMeView(principal: MemberPrincipal, p: MemberProfile): JsonObject {
        val m = principal.member
        val si = principal.signIn
        val base = buildMemberView(m, p)
        val safeStoredPhoto = safeProviderPhoto(p.photo)
        val safeGooglePhoto = safeProviderPhoto(si.picture)
        return buildJsonObject {
            for ((k, v) in base) put(k, v)
            put("providers", buildJsonArray {
                for (id in si.providers) {
                    add(buildJsonObject {
                        put("id", id)
                        if (id == "google.com" && m.google.isNotBlank()) put("email", m.google)
                        if (id == "github.com" && m.github.isNotBlank()) put("login", m.github)
                    })
                }
            })
            put("provider_photo", safeStoredPhoto)
            put("provider_photos", buildJsonObject {
                if (safeGooglePhoto.isNotBlank()) {
                    put("google.com", safeGooglePhoto)
                }
                val gh = githubPhoto(m)
                if (gh.isNotBlank()) put("github.com", gh)
            })
            put("has_upload", p.avatarHash.isNotBlank())
            put("uploads", images != null)
            put("editable", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("name"))
                add(kotlinx.serialization.json.JsonPrimitive("status"))
                add(kotlinx.serialization.json.JsonPrimitive("avatar"))
                if (handles != null) add(kotlinx.serialization.json.JsonPrimitive("handle"))
            })
        }
    }
}
