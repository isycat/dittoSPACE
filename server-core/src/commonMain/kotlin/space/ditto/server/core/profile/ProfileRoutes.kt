package space.ditto.server.core.profile

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedMap
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberAdmin
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Roles
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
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

@Serializable
private data class DeleteMeRequest(@SerialName("confirm_handle") val confirmHandle: String = "")

private val MEMBER_HANDLE_RE = Regex("^[a-z0-9][a-z0-9-]{0,31}$")

private val MONTH_RE = Regex("^[0-9]{4}-[0-9]{2}$")

private const val MAX_PICTURE_BYTES = 256 * 1024

/** How many items a data export reads at a time. */
private const val EXPORT_READS = 8

interface ProfileStore {
    suspend fun getProfile(memberId: String): MemberProfile
    suspend fun saveProfile(memberId: String, profile: MemberProfile)
    suspend fun deleteProfile(memberId: String): Boolean = false
}

class InMemoryProfileStore : ProfileStore {
    private val profiles = SharedMap<String, MemberProfile>()
    override suspend fun getProfile(memberId: String): MemberProfile = profiles[memberId] ?: MemberProfile()
    override suspend fun saveProfile(memberId: String, profile: MemberProfile) {
        profiles[memberId] = profile
    }

    override suspend fun deleteProfile(memberId: String): Boolean = profiles.remove(memberId) != null
}

/**
 * Core member profile endpoints (`GET /api/me`, `PATCH /api/me`, `DELETE /api/me`, `GET /api/me/export`,
 * `GET /api/members`, `POST /api/members`, `DELETE /api/members/{id}`, `POST /api/me/avatar`, `GET /api/privacy`,
 * `GET /api/personal-data-log`).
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
    /** Removes a member from runtime storage (Firestore) and refreshes the live cache (DS-98). */
    private val deleteMemberHandler: (suspend (memberId: String, authorId: String) -> Boolean)? = null,
    /** Checks whether a handle belonged to a removed member and is permanently retired (DS-108). */
    private val isHandleRetired: (suspend (String) -> Boolean)? = null,
    /** Null where the people are set by whoever runs the server. */
    private val memberAdmin: MemberAdmin? = null,
    /** Optional chat service used for GDPR data export and cursor erasure (DS-98). */
    private val chat: ChatService? = null,
    /** Optional backlog service used for GDPR data export (DS-98). */
    private val backlog: BacklogService? = null,
    /** Null where only one person uses the server. */
    private val dataLog: PersonalDataLog? = null,
    private val privacy: PrivacyFacts = PrivacyFacts(),
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    fun install(routing: Routing) {
        routing.get("/api/privacy") {
            call.response.header(HttpHeaders.CacheControl, "public, max-age=300")
            call.respondJson(HttpStatusCode.OK, privacyNotice(privacy).toString())
        }

        routing.get("/api/me") {
            call.requireMember(verifier) { principal ->
                val profile = store.getProfile(principal.member.id)
                val canDelete = canSelfDelete(principal.member)
                val body = buildMeView(principal, profile, canDelete)
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(body))
            }
        }

        routing.get("/api/me/export") {
            call.requireMember(verifier) { principal ->
                val m = principal.member
                val profile = store.getProfile(m.id)
                val chatMsgs = chat?.exportMessagesByAuthor(m.id, m.role).orEmpty()
                val authoredItems = mutableListOf<JsonObject>()
                val authoredComments = mutableListOf<JsonObject>()
                val bl = backlog
                if (bl != null) {
                    for (proj in bl.listProjects()) {
                        val visible = accessControl == null ||
                            accessControl.canViewProject(m.id, m.role, proj.id, proj.private)
                        if (!visible) continue
                        val canReadUnapproved = accessControl == null ||
                            accessControl.can(m.id, m.role, Permission.ITEMS_READ_UNAPPROVED, project = proj.id)
                        // Only trusted people can comment, so of others just their own items are read.
                        val comments = accessControl == null || accessControl.isTrusted(m.id, m.role, proj.id)
                        val rows = bl.listItemsWithTotal(
                            project = proj.id,
                            limit = Int.MAX_VALUE,
                            visible = { it.createdBy.equals(m.id, ignoreCase = true) || (comments && (it.approved || canReadUnapproved)) },
                        ).first
                        // A row of the board has no text and no comments.
                        val items = rows.chunked(EXPORT_READS).flatMap { some ->
                            coroutineScope { some.map { async { fullItem(bl, it) } }.awaitAll() }
                        }.filterNotNull()
                        for (item in items) {
                            if (item.createdBy.equals(m.id, ignoreCase = true)) {
                                authoredItems += buildJsonObject {
                                    put("project", item.project)
                                    put("id", item.id)
                                    put("title", item.title)
                                    put("kind", item.kind)
                                    put("state", item.state)
                                    put("created_at", item.createdAt)
                                    put("updated_at", item.updatedAt)
                                    put("body_md", item.bodyMd)
                                }
                            }
                            for (c in item.comments) {
                                if (c.author.equals(m.id, ignoreCase = true)) {
                                    authoredComments += buildJsonObject {
                                        put("project", item.project)
                                        put("item_id", item.id)
                                        put("id", c.id)
                                        put("at", c.at)
                                        put("text_md", c.textMd)
                                    }
                                }
                            }
                        }
                    }
                }
                val payload = buildJsonObject {
                    put("schema_version", 1)
                    put("exported_at", formatEpochMillisIso(nowMillis()))
                    put("account", buildJsonObject {
                        put("id", m.id)
                        put("name", m.name)
                        put("role", m.role)
                        put("google", m.google)
                        put("github_id", m.githubId)
                        put("github", m.github)
                        put("emails", buildJsonArray { m.emails.forEach { add(JsonPrimitive(it)) } })
                        put("firebase_uid", m.firebaseUid)
                    })
                    put("profile", buildJsonObject {
                        put("name", profile.name)
                        put("status", profile.status)
                        put("avatar", profile.avatar)
                        put("photo", safeProviderPhoto(profile.photo))
                        put("photo_from", profile.photoFrom)
                        put("has_uploaded_avatar", profile.avatarHash.isNotBlank())
                    })
                    put("chat_messages", buildJsonArray {
                        for ((chId, msg) in chatMsgs) {
                            add(buildJsonObject {
                                put("channel", chId)
                                put("seq", msg.seq)
                                put("at", msg.at)
                                put("text", msg.text)
                                if (msg.editedAt != null) put("edited_at", msg.editedAt)
                                put("deleted", msg.deleted)
                            })
                        }
                    })
                    put("backlog_items", buildJsonArray { authoredItems.forEach(::add) })
                    put("backlog_comments", buildJsonArray { authoredComments.forEach(::add) })
                }
                dataLog?.addDone(m.id, DataAction.DOWNLOADED, m.id)
                val safeId = SecurityValidators.safePathSegment(m.id) ?: "member"
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    """attachment; filename="dittospace-data-$safeId.json"""",
                )
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(payload))
            }
        }

        routing.delete("/api/me") {
            call.requireMember(verifier) { principal ->
                val handler = deleteMemberHandler
                if (handler == null) {
                    call.respondJson(
                        HttpStatusCode.NotImplemented,
                        """{"error":{"code":"unavailable","message":"Account deletion is not available on this server."}}""",
                    )
                    return@requireMember
                }
                val raw = call.receiveBoundedText(4 * 1024)
                val req = raw?.let { runCatching { CoreJson.decodeFromString<DeleteMeRequest>(it) }.getOrNull() }
                val confirmed = req?.confirmHandle?.trim()?.removePrefix("@")?.lowercase().orEmpty()
                if (confirmed != principal.member.id.lowercase()) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        """{"error":{"code":"confirm_required","message":"Confirm your handle in confirm_handle to delete your account."}}""",
                    )
                    return@requireMember
                }
                // One at a time: two owners who leave together must not leave the workspace without one.
                val removed = erasing.withLock {
                    if (isLastOwner(principal.member.id)) null
                    else eraseMemberData(principal.member.id, authorId = principal.member.id, handler = handler)
                }
                if (removed == null) {
                    call.respondJson(
                        HttpStatusCode.Conflict,
                        """{"error":{"code":"last_owner","message":"Assign another owner before deleting your account."}}""",
                    )
                    return@requireMember
                }
                if (!removed) {
                    call.respondJson(
                        HttpStatusCode.Conflict,
                        """{"error":{"code":"static_account","message":"This account is managed by server deployment config and cannot be deleted here."}}""",
                    )
                    return@requireMember
                }
                call.response.cookies.append(
                    Cookie(
                        name = "__session",
                        value = "",
                        path = "/",
                        httpOnly = true,
                        secure = true,
                        maxAge = 0,
                        extensions = mapOf("SameSite" to "Lax"),
                    ),
                )
                val out = buildJsonObject {
                    put("deleted", true)
                    put("id", principal.member.id)
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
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
                val body = buildMeView(principal.copy(member = member), updated, canSelfDelete(member))
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(body))
            }
        }

        if (images != null) installPictures(routing, images)
        dataLog?.let { installDataLog(routing, it) }

        val people = if (memberAdmin != null && accessControl != null) {
            MemberAdminRoutes(verifier, membersProvider, store, memberAdmin, accessControl, dataLog).also { it.install(routing) }
        } else {
            null
        }

        routing.get("/api/members") {
            call.requireMember(verifier) { p ->
                val list = membersProvider()
                val seesAll = accessControl == null || accessControl.isTrusted(p.member.id, p.member.role)
                val arr = buildJsonArray {
                    for (m in list) {
                        val outside = accessControl != null && !accessControl.isTrusted(m.id, m.role)
                        val trustedIn = if (outside) accessControl.projectsTrusting(m.id, m.role) else emptyList()
                        // People from outside don't get to know each other: anybody may be one of them.
                        if (!seesAll && outside && trustedIn.isEmpty() && m.id != p.member.id) continue
                        val view = buildMemberView(m, store.getProfile(m.id))
                        // Items show who wrote them, so everybody gets the names and pictures of the team.
                        val seen = if (seesAll || m.id == p.member.id) view else JsonObject(view - "role" - "status")
                        val allowed = buildJsonObject {
                            if (people?.mayEdit(p.member, m) == true) put("can_edit", true)
                            if (people?.mayRemove(p.member, m) == true) put("can_remove", true)
                            if (seesAll && outside) {
                                put("outside", true)
                                put("trusted_in", buildJsonArray { trustedIn.forEach { add(JsonPrimitive(it)) } })
                            }
                        }
                        add(JsonObject(seen + allowed))
                    }
                }
                val out = buildJsonObject { put("members", arr) }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }

        routing.post("/api/members") {
            call.requireMember(verifier) { principal ->
                val allowed = if (accessControl != null) {
                    accessControl.can(principal.member.id, principal.member.role, Permission.MEMBERS_WRITE)
                } else {
                    principal.member.role.equals("owner", ignoreCase = true)
                }
                if (!allowed) {
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        """{"error":{"code":"forbidden","message":"You don't have permission to add people."}}""",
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
                val signIn = try {
                    SignIn.of(req.google, req.githubId)
                } catch (e: MemberRefusal) {
                    call.respondRefusal(e)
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
                    if (!accessControl.mayManage(principal.member, cleanId, cleanRole)) {
                        call.respondRefusal(
                            MemberRefusal(HttpStatusCode.Forbidden, "privilege_escalation", "The role $cleanRole has permissions that you don't have, so you can't give it."),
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
                val removedPeople = memberAdmin?.removed().orEmpty()
                if (removedPeople.any { it.member.id.equals(cleanId, ignoreCase = true) }) {
                    call.respondRefusal(MemberRefusal(HttpStatusCode.Conflict, "removed_handle", "@$cleanId was removed. Restore them instead."))
                    return@requireMember
                }
                if (isHandleRetired?.invoke(cleanId) == true) {
                    call.respondJson(
                        HttpStatusCode.Conflict,
                        """{"error":{"code":"retired_handle","message":"Handle @$cleanId was previously used and cannot be reused."}}""",
                    )
                    return@requireMember
                }
                if (accessControl?.isKnownRobotId(cleanId) == true) {
                    call.respondJson(
                        HttpStatusCode.Conflict,
                        """{"error":{"code":"reserved_handle","message":"Handle @$cleanId is already used by a robot."}}""",
                    )
                    return@requireMember
                }
                try {
                    signIn.requireFree(existing, removedPeople)
                } catch (e: MemberRefusal) {
                    call.respondRefusal(e)
                    return@requireMember
                }
                val created = try {
                    handler(
                        Member(
                            id = cleanId,
                            name = cleanName,
                            role = cleanRole,
                            google = signIn.google,
                            githubId = signIn.githubId,
                        ),
                        principal.member.id,
                    )
                } catch (e: Throwable) {
                    val msg = (e.message ?: "Could not save member.").replace("\"", "'")
                    call.respondJson(HttpStatusCode.InternalServerError, """{"error":{"code":"save_failed","message":"$msg"}}""")
                    return@requireMember
                }
                dataLog?.addDone(principal.member.id, DataAction.ADDED, created.id)
                val out = buildJsonObject {
                    put("member", buildMemberView(created, store.getProfile(created.id)))
                }
                call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(out))
            }
        }

        routing.delete("/api/members/{id}") {
            call.requireMember(verifier) { principal ->
                val allowed = if (accessControl != null) {
                    accessControl.can(principal.member.id, principal.member.role, Permission.MEMBERS_REMOVE)
                } else {
                    principal.member.role.equals("owner", ignoreCase = true)
                }
                if (!allowed) {
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        """{"error":{"code":"forbidden","message":"You don't have permission to remove people."}}""",
                    )
                    return@requireMember
                }
                val handler = deleteMemberHandler
                if (handler == null) {
                    call.respondJson(
                        HttpStatusCode.NotImplemented,
                        """{"error":{"code":"unavailable","message":"Removing members is not configured on this server."}}""",
                    )
                    return@requireMember
                }
                val targetId = SecurityValidators.safePathSegment(call.parameters["id"].orEmpty())?.lowercase()
                if (targetId == null) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        """{"error":{"code":"bad_handle","message":"Invalid member handle."}}""",
                    )
                    return@requireMember
                }
                if (targetId == principal.member.id.lowercase()) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        """{"error":{"code":"self_delete","message":"Use DELETE /api/me to delete your own account."}}""",
                    )
                    return@requireMember
                }
                val removed = memberAdmin?.removed()?.firstOrNull { it.member.id.equals(targetId, ignoreCase = true) }
                val target = removed?.member ?: membersProvider().firstOrNull { it.id.equals(targetId, ignoreCase = true) }
                if (target == null) {
                    call.respondJson(
                        HttpStatusCode.NotFound,
                        """{"error":{"code":"not_found","message":"Member @$targetId not found."}}""",
                    )
                    return@requireMember
                }
                if (removed == null && isOwner(target)) {
                    call.respondJson(
                        HttpStatusCode.Conflict,
                        """{"error":{"code":"owner_protected","message":"Workspace owners cannot be removed here."}}""",
                    )
                    return@requireMember
                }
                val mayErase = if (removed != null) people?.mayRestore(principal.member, removed) == true
                else accessControl?.mayManage(principal.member, target.id, target.role) != false
                if (!mayErase) {
                    call.respondRefusal(
                        MemberRefusal(HttpStatusCode.Forbidden, "privilege_escalation", "@${target.id} has permissions that you don't have, so you can't do this."),
                    )
                    return@requireMember
                }
                val erased = eraseMemberData(target.id, authorId = principal.member.id, handler = handler)
                if (!erased) {
                    call.respondJson(
                        HttpStatusCode.Conflict,
                        """{"error":{"code":"static_account","message":"Member @${target.id} is defined in static deployment config and cannot be removed here."}}""",
                    )
                    return@requireMember
                }
                val out = buildJsonObject {
                    put("deleted", true)
                    put("id", target.id)
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }
    }

    private fun installDataLog(routing: Routing, log: PersonalDataLog) {
        routing.get("/api/personal-data-log") {
            call.requireMember(verifier) { principal ->
                if (!isOwner(principal.member)) {
                    call.respondRefusal(MemberRefusal(HttpStatusCode.Forbidden, "forbidden", "Only owners can read this log."))
                    return@requireMember
                }
                val before = call.request.queryParameters["before"]
                if (before != null && !MONTH_RE.matches(before)) {
                    call.respondRefusal(MemberRefusal(HttpStatusCode.BadRequest, "bad_month", "Give a month such as 2026-01."))
                    return@requireMember
                }
                val month = log.newest(before)
                val out = buildJsonObject {
                    put("month", month?.month.orEmpty())
                    put("entries", buildJsonArray {
                        for (e in month?.entries.orEmpty()) {
                            add(buildJsonObject {
                                put("at", e.at)
                                put("by", e.by)
                                put("action", e.action)
                                put("person", e.person)
                                if (e.fields.isNotEmpty()) put("fields", buildJsonArray { e.fields.forEach { add(JsonPrimitive(it)) } })
                            })
                        }
                    })
                }
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondJson(HttpStatusCode.OK, out.toString())
            }
        }
    }

    /** Null when it was deleted meanwhile. */
    private suspend fun fullItem(items: BacklogService, row: ItemRecord): ItemRecord? = try {
        items.getItem(row.project, row.id)
    } catch (e: BacklogException) {
        if (e.code != "not_found") throw e
        null
    }

    private suspend fun isLastOwner(memberId: String): Boolean {
        val owners = membersProvider().filter { isOwner(it) }
        return owners.size <= 1 && owners.any { it.id.equals(memberId, ignoreCase = true) }
    }

    /** By what they may do: Settings can make somebody an owner whose account has another role, and the other way round. */
    private suspend fun isOwner(member: Member): Boolean =
        accessControl?.can(member.id, member.role, Permission.ADMIN) ?: member.role.equals("owner", ignoreCase = true)

    private val erasing = Mutex()

    private suspend fun canSelfDelete(member: Member): Boolean =
        deleteMemberHandler != null && !isLastOwner(member.id)

    /** Deletes what has been kept for as long as the privacy notice says. What fails is tried again the next time. */
    suspend fun deleteOldData() {
        erase("people removed long ago") {
            memberAdmin?.eraseExpired(
                eraseRest = { id ->
                    deletePicture(id, store.getProfile(id).avatarHash)
                    store.deleteProfile(id)
                    chat?.deleteActorCursors(id)
                    accessControl?.removeActor(id, authorId = "the server")
                },
                onErased = { dataLog?.addDone(by = "", DataAction.EXPIRED, it) },
            )
        }
        erase("old personal data log") { dataLog?.deleteOld() }
    }

    private suspend fun eraseMemberData(
        memberId: String,
        authorId: String,
        handler: suspend (memberId: String, authorId: String) -> Boolean,
    ): Boolean {
        val removed = handler(memberId, authorId)
        if (!removed) return false
        dataLog?.addDone(authorId, DataAction.ERASED, memberId)
        val profile = runCatching { store.getProfile(memberId) }.getOrNull()
        erase("picture") { deletePicture(memberId, profile?.avatarHash.orEmpty()) }
        erase("profile") { store.deleteProfile(memberId) }
        erase("read marks") { chat?.deleteActorCursors(memberId) }
        erase("roles") { accessControl?.removeActor(memberId, authorId) }
        return true
    }

    /** The account is gone already, so the rest is still erased when one part fails. The log says which. */
    private suspend fun erase(part: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            println("account removal: $part not erased, ${e::class.simpleName}")
        }
    }

    /** Deletes an uploaded picture that nobody but [memberId] uses. */
    private suspend fun deletePicture(memberId: String, hash: String) {
        val pictures = images ?: return
        if (hash.isBlank()) return
        val others = membersProvider().filterNot { it.id.equals(memberId, ignoreCase = true) }
        if (others.none { store.getProfile(it.id).avatarHash == hash }) pictures.delete(picturePath(hash))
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
                val before = store.getProfile(principal.member.id)
                val updated = before.copy(avatar = "upload", avatarHash = hash)
                store.saveProfile(principal.member.id, updated)
                // Uploads have no limit, so only the last picture is kept.
                if (before.avatarHash != hash) runCatching { deletePicture(principal.member.id, before.avatarHash) }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(buildMeView(principal, updated, canSelfDelete(principal.member))))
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
        if (isHandleRetired?.invoke(handle) == true) {
            throw HandleException("Handle @$handle was previously used and cannot be reused.")
        }
        if (accessControl?.isKnownRobotId(handle) == true) {
            throw HandleException("Handle @$handle is already taken.")
        }
        val isOwner = accessControl?.can(member.id, member.role, Permission.ADMIN)
            ?: member.role.equals("owner", ignoreCase = true)
        if (!isOwner && membersProvider().any { it.id.equals(handle, ignoreCase = true) }) {
            throw HandleException("Handle @$handle is already taken.")
        }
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

    private fun buildMeView(principal: MemberPrincipal, p: MemberProfile, canDeleteAccount: Boolean = false): JsonObject {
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
            put("can_export_data", true)
            put("can_delete_account", canDeleteAccount)
            put("editable", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("name"))
                add(kotlinx.serialization.json.JsonPrimitive("status"))
                add(kotlinx.serialization.json.JsonPrimitive("avatar"))
                if (handles != null) add(kotlinx.serialization.json.JsonPrimitive("handle"))
            })
        }
    }
}
