package space.ditto.server.core.profile

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson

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
    val status: String? = null,
    val avatar: String? = null,
    val photoFrom: String? = null,
    val provider: String? = null,
)

interface ProfileStore {
    suspend fun getProfile(memberId: String): MemberProfile
    suspend fun saveProfile(memberId: String, profile: MemberProfile)
}

class InMemoryProfileStore : ProfileStore {
    private val profiles = mutableMapOf<String, MemberProfile>()
    override suspend fun getProfile(memberId: String): MemberProfile = profiles[memberId] ?: MemberProfile()
    override suspend fun saveProfile(memberId: String, profile: MemberProfile) {
        profiles[memberId] = profile
    }
}

/**
 * Core member profile endpoints (`GET /api/me`, `PATCH /api/me`, `GET /api/members`)
 * with exact JSON schema parity to Go `internal/profile`.
 */
class ProfileRoutes(
    private val verifier: SessionVerifier,
    private val membersProvider: suspend () -> List<Member>,
    private val store: ProfileStore,
    private val uploadsEnabled: Boolean = false,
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
                val raw = runCatching { call.receiveText() }.getOrNull().orEmpty()
                val patch = runCatching { CoreJson.decodeFromString<PatchMeRequest>(raw) }.getOrNull()
                if (patch == null) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        """{"error":{"code":"bad_json","message":"invalid json"}}""",
                    )
                    return@requireMember
                }
                val cur = store.getProfile(principal.member.id)
                val nextName = patch.name?.trim()?.take(80) ?: cur.name
                val nextStatus = patch.status?.trim()?.take(140) ?: cur.status
                val nextAvatar = when (val a = patch.avatar?.trim()) {
                    null -> cur.avatar
                    "initial", "provider", "upload" -> a
                    else -> {
                        call.respondJson(
                            HttpStatusCode.BadRequest,
                            """{"error":{"code":"bad_avatar","message":"avatar must be initial, provider, or upload"}}""",
                        )
                        return@requireMember
                    }
                }
                val nextPhotoFrom = patch.photoFrom ?: patch.provider ?: cur.photoFrom
                val nextPhoto = when {
                    nextPhotoFrom == "github.com" && githubPhoto(principal.member).isNotBlank() -> githubPhoto(principal.member)
                    nextPhotoFrom == "google.com" && principal.signIn.picture.isNotBlank() -> principal.signIn.picture
                    else -> cur.photo
                }
                val updated = cur.copy(
                    name = nextName,
                    status = nextStatus,
                    avatar = nextAvatar,
                    photoFrom = nextPhotoFrom,
                    photo = nextPhoto,
                )
                store.saveProfile(principal.member.id, updated)
                val body = buildMeView(principal, updated)
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(body))
            }
        }

        routing.get("/api/members") {
            call.requireMember(verifier) {
                val list = membersProvider()
                val arr = buildJsonArray {
                    for (m in list) {
                        add(buildMemberView(m, store.getProfile(m.id)))
                    }
                }
                val out = buildJsonObject { put("members", arr) }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }
    }

    private fun githubPhoto(m: Member): String =
        if (m.githubId != 0L) "https://avatars.githubusercontent.com/u/${m.githubId}?v=4" else ""

    private fun buildMemberView(m: Member, p: MemberProfile): JsonObject {
        val displayName = p.name.ifBlank { m.name.ifBlank { m.id } }
        var kind = p.avatar
        val url = when {
            kind == "upload" && p.avatarHash.length >= 12 -> "/api/avatars/${m.id}?v=${p.avatarHash.take(12)}"
            kind == "provider" && p.photoFrom == "github.com" && githubPhoto(m).isNotBlank() -> githubPhoto(m)
            kind == "provider" && p.photo.isNotBlank() -> p.photo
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
            put("provider_photo", p.photo)
            put("provider_photos", buildJsonObject {
                if (si.picture.startsWith("https://") && si.picture.length <= 1000) {
                    put("google.com", si.picture)
                }
                val gh = githubPhoto(m)
                if (gh.isNotBlank()) put("github.com", gh)
            })
            put("has_upload", p.avatarHash.isNotBlank())
            put("uploads", uploadsEnabled)
            put("editable", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("name"))
                add(kotlinx.serialization.json.JsonPrimitive("status"))
                add(kotlinx.serialization.json.JsonPrimitive("avatar"))
            })
        }
    }
}
