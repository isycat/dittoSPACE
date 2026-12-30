package space.ditto.server.core.profile

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Routing
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberAdmin
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.RemovedMember
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.receiveBoundedText

@Serializable
private data class EditMemberRequest(
    val name: String? = null,
    val google: String? = null,
    @SerialName("github_id") val githubId: String? = null,
)

/** Why a request about a person is refused. */
internal class MemberRefusal(val status: HttpStatusCode, val code: String, override val message: String) : RuntimeException(message)

internal suspend fun ApplicationCall.respondRefusal(e: MemberRefusal) {
    val error = buildJsonObject {
        put("error", buildJsonObject {
            put("code", e.code)
            put("message", e.message)
        })
    }
    respondJson(e.status, error.toString())
}

/** How a person signs in, checked. Nobody in [people] or [removed] may have the same, except [ofMember] themselves. */
internal class SignIn(val google: String, val githubId: Long) {
    fun requireFree(people: List<Member>, removed: List<RemovedMember>, ofMember: String = "") {
        fun Member.has(): String? = when {
            id.equals(ofMember, ignoreCase = true) -> null
            this@SignIn.google.isNotEmpty() && matchesEmail(this@SignIn.google) -> "google"
            this@SignIn.githubId > 0L && githubId == this@SignIn.githubId -> "github_id"
            else -> null
        }
        fun refuse(who: Member, what: String, note: String) {
            val account = if (what == "google") "That Google account" else "That GitHub user id"
            throw MemberRefusal(HttpStatusCode.Conflict, "duplicate_$what", "$account is already used by @${who.id}$note")
        }
        for (m in people) m.has()?.let { refuse(m, it, ".") }
        for (r in removed) r.member.has()?.let { refuse(r.member, it, ", who was removed. Restore them instead.") }
    }

    companion object {
        fun of(rawGoogle: String, rawGithubId: String): SignIn {
            val google = SecurityValidators.safeHeaderValue(rawGoogle).trim()
            if (google.isNotEmpty() && '@' !in google) {
                throw MemberRefusal(HttpStatusCode.BadRequest, "bad_google", "Enter a valid Google email address.")
            }
            val id = rawGithubId.trim()
            val githubId = if (id.isEmpty()) 0L else id.toLongOrNull()?.takeIf { it > 0L }
                ?: throw MemberRefusal(HttpStatusCode.BadRequest, "bad_github_id", "GitHub user id must be a positive number.")
            if (google.isEmpty() && githubId == 0L) {
                throw MemberRefusal(HttpStatusCode.BadRequest, "missing_identity", "Give a Google email or a GitHub user id they sign in with.")
            }
            return SignIn(google, githubId)
        }
    }
}

/**
 * Changing, removing and restoring people: `GET` and `PATCH /api/members/{id}`, `POST /api/members/{id}/remove`,
 * `POST /api/members/{id}/restore` and `GET /api/removed-members`.
 */
class MemberAdminRoutes(
    private val verifier: SessionVerifier,
    private val membersProvider: suspend () -> List<Member>,
    private val profiles: ProfileStore,
    private val admin: MemberAdmin,
    private val accessControl: AccessControl,
    private val dataLog: PersonalDataLog? = null,
) {
    suspend fun mayEdit(caller: Member, target: Member): Boolean = mayChange(caller, target, Permission.MEMBERS_WRITE)

    /** Owners get another role first, so there is always one left. */
    suspend fun mayRemove(caller: Member, target: Member): Boolean =
        mayChange(caller, target, Permission.MEMBERS_REMOVE) && !isOwner(target)

    private suspend fun mayChange(caller: Member, target: Member, permission: Permission): Boolean =
        !admin.isInConfig(target.id) && !target.id.equals(caller.id, ignoreCase = true) &&
            accessControl.can(caller.id, caller.role, permission) && accessControl.mayManage(caller, target.id, target.role)

    private suspend fun isOwner(member: Member) = accessControl.can(member.id, member.role, Permission.ADMIN)

    fun install(routing: Routing) {
        routing.get("/api/members/{id}") {
            answering { caller ->
                val target = target(caller, call, Permission.MEMBERS_WRITE)
                try {
                    dataLog?.add(caller.id, DataAction.OPENED, target.id)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    println("personal data log: opened not written, ${e::class.simpleName}")
                    throw MemberRefusal(HttpStatusCode.ServiceUnavailable, "not_logged", "This can't be opened now, because the log of who opens it can't be written. Try again in a moment.")
                }
                call.respondJson(HttpStatusCode.OK, details(target).toString())
            }
        }

        routing.patch("/api/members/{id}") {
            answering { caller ->
                val target = target(caller, call, Permission.MEMBERS_WRITE)
                val raw = call.receiveBoundedText(16 * 1024)
                    ?: throw MemberRefusal(HttpStatusCode.PayloadTooLarge, "too_large", "Request body too large.")
                val req = runCatching { CoreJson.decodeFromString<EditMemberRequest>(raw) }.getOrNull()
                    ?: throw MemberRefusal(HttpStatusCode.BadRequest, "bad_json", "Invalid JSON.")
                val signIn = SignIn.of(
                    req.google ?: target.google,
                    req.githubId ?: target.githubId.takeIf { it > 0L }?.toString().orEmpty(),
                )
                var next = target
                if (signIn.google != target.google || signIn.githubId != target.githubId) {
                    signIn.requireFree(membersProvider(), admin.removed(), ofMember = target.id)
                    // All of how they sign in is what the form shows, so nothing else that let them in may stay.
                    next = next.copy(
                        google = signIn.google,
                        githubId = signIn.githubId,
                        github = target.github.takeIf { signIn.githubId == target.githubId }.orEmpty(),
                        emails = emptyList(),
                        firebaseUid = "",
                    )
                }
                val shown = displayName(target)
                val name = req.name?.let { SecurityValidators.safeHeaderValue(it).trim().take(80) } ?: shown
                if (name.isEmpty()) throw MemberRefusal(HttpStatusCode.BadRequest, "bad_name", "Give a name.")
                if (name != shown) next = next.copy(name = name)
                if (next != target || name != shown) {
                    if (!admin.update(next)) throw inConfig(target)
                    // The name they gave themselves would hide the new one.
                    val profile = profiles.getProfile(target.id)
                    if (name != shown && profile.name.isNotEmpty()) profiles.saveProfile(target.id, profile.copy(name = ""))
                    val changed = buildList {
                        if (name != shown) add("name")
                        if (next.google != target.google) add("google")
                        if (next.githubId != target.githubId) add("github")
                    }
                    dataLog?.addDone(caller.id, DataAction.CHANGED, target.id, changed)
                }
                call.respondJson(HttpStatusCode.OK, details(next).toString())
            }
        }

        routing.post("/api/members/{id}/remove") {
            answering { caller ->
                val target = target(caller, call, Permission.MEMBERS_REMOVE)
                if (isOwner(target)) {
                    throw MemberRefusal(HttpStatusCode.Conflict, "owner_protected", "Owners can't be removed. Give them another role first.")
                }
                if (!admin.remove(target.id, caller.id)) throw inConfig(target)
                dataLog?.addDone(caller.id, DataAction.REMOVED, target.id)
                try {
                    accessControl.removeActor(target.id, caller.id)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    // They cannot sign in any more, so what is left of their roles allows nobody anything.
                    println("removing a person: roles not cleared, ${e::class.simpleName}")
                }
                call.respondJson(HttpStatusCode.OK, """{"removed":true}""")
            }
        }

        routing.get("/api/removed-members") {
            answering { caller ->
                requirePermission(caller, Permission.MEMBERS_REMOVE)
                val list = buildJsonArray {
                    for (r in admin.removed().sortedByDescending { it.removedAt }) {
                        if (!mayRestore(caller, r)) continue
                        add(buildJsonObject {
                            put("id", r.member.id)
                            put("name", displayName(r.member))
                            put("removed_at", r.removedAt)
                            put("removed_by", r.removedBy)
                        })
                    }
                }
                call.respondJson(HttpStatusCode.OK, buildJsonObject { put("members", list) }.toString())
            }
        }

        routing.post("/api/members/{id}/restore") {
            answering { caller ->
                requirePermission(caller, Permission.MEMBERS_REMOVE)
                val id = call.parameters["id"].orEmpty()
                val removed = admin.removed().firstOrNull { it.member.id.equals(id, ignoreCase = true) }
                    ?: throw MemberRefusal(HttpStatusCode.NotFound, "not_found", "Nobody removed is called @$id.")
                if (!mayRestore(caller, removed)) throw outranked(removed.member)
                admin.restore(removed.member.id, caller.id)
                    ?: throw MemberRefusal(HttpStatusCode.NotFound, "not_found", "Nobody removed is called @$id.")
                dataLog?.addDone(caller.id, DataAction.RESTORED, removed.member.id)
                call.respondJson(HttpStatusCode.OK, """{"restored":true}""")
            }
        }
    }

    /** Whether [caller] has every permission that [removed] gets back. */
    suspend fun mayRestore(caller: Member, removed: RemovedMember): Boolean =
        (removed.roles.values.flatten() + removed.member.role).all { accessControl.mayManage(caller, "", it) }

    private suspend fun RoutingContext.answering(block: suspend (Member) -> Unit) {
        call.requireMember(verifier) { p ->
            try {
                block(p.member)
            } catch (e: MemberRefusal) {
                call.respondRefusal(e)
            }
        }
    }

    private suspend fun requirePermission(caller: Member, permission: Permission) {
        if (!accessControl.can(caller.id, caller.role, permission)) {
            throw MemberRefusal(HttpStatusCode.Forbidden, "forbidden", "You don't have permission to do that.")
        }
    }

    private suspend fun target(caller: Member, call: ApplicationCall, permission: Permission): Member {
        requirePermission(caller, permission)
        val id = call.parameters["id"].orEmpty()
        val target = membersProvider().firstOrNull { it.id.equals(id, ignoreCase = true) }
            ?: throw MemberRefusal(HttpStatusCode.NotFound, "not_found", "Nobody here is called @$id.")
        if (target.id.equals(caller.id, ignoreCase = true)) {
            throw MemberRefusal(
                HttpStatusCode.BadRequest, "yourself",
                "Change your name in your profile. How you sign in can only be changed by somebody else, so that you can't lock yourself out.",
            )
        }
        if (!accessControl.mayManage(caller, target.id, target.role)) throw outranked(target)
        if (admin.isInConfig(target.id)) throw inConfig(target)
        return target
    }

    private fun outranked(m: Member) =
        MemberRefusal(HttpStatusCode.Forbidden, "privilege_escalation", "@${m.id} has permissions that you don't have, so you can't do this.")

    private fun inConfig(m: Member) =
        MemberRefusal(HttpStatusCode.Conflict, "static_account", "@${m.id} is set in the server's config and can only be changed there.")

    private suspend fun displayName(m: Member): String = profiles.getProfile(m.id).name.ifBlank { m.name.ifBlank { m.id } }

    private suspend fun details(m: Member) = buildJsonObject {
        put("id", m.id)
        put("name", displayName(m))
        put("google", m.google.ifBlank { m.emails.firstOrNull().orEmpty() })
        put("github_id", m.githubId.takeIf { it > 0L }?.toString().orEmpty())
    }
}
