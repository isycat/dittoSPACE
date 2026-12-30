package space.ditto.server.core.auth

import kotlinx.serialization.Serializable
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedMap
import space.ditto.server.core.SingleFlight
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.git.FIRST_LOAD_WAIT
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.git.REFRESH_WAIT
import kotlin.concurrent.Volatile

/**
 * Runtime store for added members (backed by Firestore in cloud deployments; never committed to the git data repo).
 */
interface MemberStore {
    suspend fun listMembers(): List<Member>
    suspend fun saveMember(member: Member)
    suspend fun deleteMember(id: String): Boolean = false
    /** Takes [removed] out of [listMembers], keeping all of it for [restoreMember]. */
    suspend fun removeMember(removed: RemovedMember): Boolean = false
    suspend fun listRemoved(): List<RemovedMember> = emptyList()
    /** The removed person called [id] as they are stored right now, not from a list that was kept. */
    suspend fun removedNow(id: String): RemovedMember? = listRemoved().firstOrNull { it.member.id.equals(id, ignoreCase = true) }
    suspend fun restoreMember(id: String): Member? = null
    /** True when [id] belonged to a removed or erased member and must never be re-issued to anyone else. */
    suspend fun isHandleRetired(id: String): Boolean = false
}

class InMemoryMemberStore : MemberStore {
    private val stored = SharedMap<String, Member>()
    private val retired = SharedMap<String, Boolean>()
    private val removed = SharedMap<String, RemovedMember>()

    override suspend fun listMembers(): List<Member> = stored.values

    override suspend fun saveMember(member: Member) {
        val clean = member.id.trim().lowercase()
        check(retired[clean] != true) { "Handle @$clean was previously used and cannot be reused." }
        stored[clean] = member
    }

    override suspend fun deleteMember(id: String): Boolean {
        val clean = id.trim().lowercase()
        val existed = (stored.remove(clean) != null) or (removed.remove(clean) != null)
        if (existed) retired[clean] = true
        return existed
    }

    override suspend fun removeMember(removed: RemovedMember): Boolean {
        val clean = removed.member.id.trim().lowercase()
        if (stored.remove(clean) == null) return false
        this.removed[clean] = removed
        retired[clean] = true
        return true
    }

    override suspend fun listRemoved(): List<RemovedMember> = removed.values

    override suspend fun restoreMember(id: String): Member? {
        val clean = id.trim().lowercase()
        val member = removed.remove(clean)?.member ?: return null
        retired.remove(clean)
        stored[clean] = member
        return member
    }

    override suspend fun isHandleRetired(id: String): Boolean =
        retired[id.trim().lowercase()] == true
}

/**
 * Merges base members (e.g. deployment owner config) with runtime-stored members (Firestore),
 * keeping base entries authoritative on id collision so owner config cannot be shadowed.
 */
fun mergeMembers(base: List<Member>, extra: List<Member>): List<Member> {
    if (extra.isEmpty()) return base
    val seen = HashSet<String>(base.size + extra.size)
    val out = ArrayList<Member>(base.size + extra.size)
    for (m in base) {
        if (seen.add(m.id.lowercase())) out += m
    }
    for (m in extra) {
        if (seen.add(m.id.lowercase())) out += m
    }
    return out
}

/**
 * Deletes the stored account of [id] and returns it, or null when there is none that can be deleted here:
 * somebody in [base] would only come back with the next read of the config. [before] runs first, and when it fails nothing is deleted.
 */
suspend fun MemberStore.deleteStored(id: String, base: List<Member>, before: suspend (Member) -> Unit = {}): Member? {
    if (base.any { it.id.equals(id, ignoreCase = true) }) return null
    val stored = listMembers().firstOrNull { it.id.equals(id, ignoreCase = true) } ?: return null
    before(stored)
    return stored.takeIf { deleteMember(it.id) }
}

@Serializable
data class Member(
    val id: String,
    val name: String = "",
    val role: String = Roles.CONTRIBUTOR,
    val google: String = "",
    val githubId: Long = 0L,
    val github: String = "",
    val emails: List<String> = emptyList(),
    val firebaseUid: String = "",
) {
    fun matchesEmail(candidate: String): Boolean {
        if (candidate.isBlank()) return false
        if (google.isNotBlank() && google.equals(candidate, ignoreCase = true)) return true
        return emails.any { it.isNotBlank() && it.equals(candidate, ignoreCase = true) }
    }
}

data class SignInInfo(
    val providers: List<String> = emptyList(),
    val email: String = "",
    val picture: String = "",
)

data class MemberPrincipal(
    val member: Member,
    val signIn: SignInInfo = SignInInfo(),
)

/**
 * 60-second TTL cache around a lazy `config/members.yaml` loader (e.g. GitHub data repo
 * or local file). Never caches an empty list when the remote loader fails transiently,
 * and supports `DS_OWNER_GOOGLE` / `DS_OWNER_GITHUB_ID` env overrides.
 */
class CachedMembersProvider(
    private val loader: suspend () -> List<Member>?,
    private val ownerGoogle: String = "",
    private val ownerGithubId: Long = 0L,
    private val cacheTtlMillis: Long = 60_000L,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    git: GitWorker = GitWorker.shared,
) {
    private class Loaded(val members: List<Member>, val atMillis: Long)

    private val refresh = SingleFlight(git.scope)

    @Volatile
    private var loaded: Loaded? = null

    suspend fun getMembers(): List<Member> {
        val cur = loaded
        if (if (cur != null) refresh.coolingDown || (nowMillis() - cur.atMillis) < cacheTtlMillis else refresh.stalledRecently) return cur?.members.orEmpty()
        refresh.run(if (cur != null) REFRESH_WAIT else FIRST_LOAD_WAIT) {
            val now = nowMillis()
            val fresh = loader()
            if (!fresh.isNullOrEmpty()) loaded = Loaded(applyOwnerOverrides(fresh), now)
        }
        return loaded?.members.orEmpty()
    }

    /** Immediately updates the in-memory member cache (e.g. right after POST /api/members) so no restart is needed. */
    fun updateCache(members: List<Member>) {
        loaded = Loaded(applyOwnerOverrides(members), nowMillis())
    }

    private fun applyOwnerOverrides(list: List<Member>): List<Member> {
        if (ownerGoogle.isBlank() && ownerGithubId <= 0L) return list
        return list.map { m ->
            if (m.role == "owner") {
                m.copy(
                    google = if (m.google.isBlank() && ownerGoogle.isNotBlank()) ownerGoogle else m.google,
                    githubId = if (m.githubId == 0L && ownerGithubId > 0L) ownerGithubId else m.githubId,
                )
            } else {
                m
            }
        }
    }
}

/**
 * The owner that the deployment names (`DS_OWNER_ID`, `DS_OWNER_NAME`, `DS_OWNER_GOOGLE`), so that they can sign in
 * and connect the data repo before it holds a `config/members.yaml`. Null when the settings name nobody.
 */
fun firstOwner(id: String, name: String, google: String): Member? {
    val handle = SecurityValidators.safePathSegment(id.trim().lowercase()) ?: return null
    if (google.isBlank()) return null
    return Member(id = handle, name = name.trim().ifBlank { handle }, role = "owner", google = google.trim())
}

/**
 * Parses `config/members.yaml` into a list of [Member] records without pulling in
 * a heavy JVM YAML library. Supports standard YAML sequence-of-mappings format,
 * including `google`, `email`, `emails` (inline or block list), `firebase_uid`,
 * `github_id`, and `github`.
 */
fun parseMembersYaml(yaml: String): List<Member> {
    val members = mutableListOf<Member>()
    var current: MutableMap<String, String>? = null
    var blockEmails = mutableListOf<String>()
    var inEmailsList = false
    var emailsKeyIndent = 0

    fun flush() {
        val m = current ?: return
        val id = m["id"].orEmpty().trim()
        if (id.isNotEmpty()) {
            val inlineEmails = m["emails"]?.let(::parseInlineList).orEmpty()
            val singleEmail = m["email"].orEmpty().trim()
            val google = m["google"].orEmpty().trim().ifBlank { singleEmail }
            val allEmails = buildList {
                if (singleEmail.isNotEmpty()) add(singleEmail)
                addAll(inlineEmails)
                addAll(blockEmails)
            }.distinct()
            members += Member(
                id = id,
                name = m["name"].orEmpty().trim(),
                role = Roles.canonical(m["role"].orEmpty().trim().ifEmpty { Roles.CONTRIBUTOR }),
                google = google,
                githubId = m["github_id"]?.trim()?.toLongOrNull() ?: 0L,
                github = m["github"].orEmpty().trim(),
                emails = allEmails,
                firebaseUid = m["firebase_uid"].orEmpty().trim(),
            )
        }
        current = null
        blockEmails = mutableListOf()
        inEmailsList = false
        emailsKeyIndent = 0
    }

    for (rawLine in yaml.lineSequence()) {
        val noComment = stripYamlComment(rawLine)
        val trimmed = noComment.trim()
        if (trimmed.isEmpty() || trimmed == "members:" || trimmed == "members: []") continue

        val indent = rawLine.takeWhile { it == ' ' }.length
        if (inEmailsList && (indent > emailsKeyIndent || (indent == emailsKeyIndent && trimmed.startsWith("- ")))) {
            if (trimmed.startsWith("- ")) {
                val item = unquote(trimmed.removePrefix("- ").trim())
                if (item.isNotEmpty()) blockEmails += item
                continue
            }
        } else if (inEmailsList) {
            inEmailsList = false
        }

        if (trimmed.startsWith("- ") && indent <= 2) {
            flush()
            current = mutableMapOf()
            val rest = trimmed.removePrefix("- ").trim()
            parseKeyValue(rest)?.let { (k, v) ->
                current!![k] = v
                if (k == "emails" && v.isEmpty()) {
                    inEmailsList = true
                    emailsKeyIndent = indent + 2
                }
            }
        } else if (trimmed == "-" && indent <= 2) {
            flush()
            current = mutableMapOf()
        } else {
            val map = current ?: continue
            parseKeyValue(trimmed)?.let { (k, v) ->
                map[k] = v
                if (k == "emails" && v.isEmpty()) {
                    inEmailsList = true
                    emailsKeyIndent = indent
                }
            }
        }
    }
    flush()
    return members
}

private fun stripYamlComment(line: String): String {
    var inSingle = false
    var inDouble = false
    for (i in line.indices) {
        val c = line[i]
        when {
            c == '\'' && !inDouble -> inSingle = !inSingle
            c == '"' && !inSingle -> inDouble = !inDouble
            c == '#' && !inSingle && !inDouble && (i == 0 || line[i - 1].isWhitespace()) -> return line.substring(0, i)
        }
    }
    return line
}

private fun unquote(rawVal: String): String = when {
    rawVal.length >= 2 && rawVal.startsWith('"') && rawVal.endsWith('"') ->
        rawVal.substring(1, rawVal.length - 1)
    rawVal.length >= 2 && rawVal.startsWith('\'') && rawVal.endsWith('\'') ->
        rawVal.substring(1, rawVal.length - 1)
    else -> rawVal
}

private fun parseKeyValue(line: String): Pair<String, String>? {
    val colon = line.indexOf(':')
    if (colon <= 0) return null
    val key = line.substring(0, colon).trim()
    val rawVal = line.substring(colon + 1).trim()
    return key to unquote(rawVal)
}

private fun parseInlineList(raw: String): List<String> {
    val t = raw.trim()
    if (!t.startsWith('[') || !t.endsWith(']')) return emptyList()
    return t.substring(1, t.length - 1)
        .split(',')
        .map { unquote(it.trim()) }
        .filter { it.isNotEmpty() }
}
