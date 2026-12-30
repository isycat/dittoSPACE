package space.ditto.server.core.auth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.parseIsoTimestampMillis
import kotlin.concurrent.Volatile

/** Somebody who was removed: they cannot sign in, and all of theirs is kept so that they can be restored. */
data class RemovedMember(
    val member: Member,
    val removedAt: String,
    val removedBy: String,
    /** The roles they had, as [AccessControl.rolesOf] gives them. */
    val roles: Map<String, List<String>> = emptyMap(),
)

/** How long somebody who was removed can be restored. The website and the privacy notice name this number too. */
const val REMOVED_KEPT_DAYS = 30

/** The accounts of the people who may sign in, and what an owner changes about them. */
class MemberAdmin(
    private val store: MemberStore,
    /** The people in the server's config. They can only be changed there. */
    private val configMembers: suspend () -> List<Member>,
    private val accessControl: AccessControl,
    /** Ends what the browsers of this person can still read live. When it fails, nothing is changed. */
    private val forget: suspend (Member) -> Unit = {},
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    @Volatile
    private var configIds: Set<String> = emptySet()

    private var cache: CachedMembersProvider? = null

    /** Nobody is restored while they are being deleted. */
    private val bringingBack = Mutex()

    /** Everybody, read anew. */
    suspend fun load(): List<Member> {
        val base = configMembers()
        configIds = base.mapTo(HashSet()) { it.id.lowercase() }
        return mergeMembers(base, runCatching { store.listMembers() }.getOrDefault(emptyList()))
    }

    /** Changes show at once in what [cache] answers. */
    fun keepCurrent(cache: CachedMembersProvider) {
        this.cache = cache
    }

    /** Whether [id] was in the config when it was last read. */
    fun isInConfig(id: String): Boolean = id.lowercase() in configIds

    /**
     * Everybody who may sign in, or an exception when that isn't known now: unlike [load] it never leaves out people who
     * couldn't be read, so that nobody is taken for a stranger by mistake.
     */
    suspend fun loadAll(): List<Member> {
        val base = configMembers()
        check(base.isNotEmpty()) { "the people in the config could not be read" }
        return mergeMembers(base, store.listMembers())
    }

    suspend fun removed(): List<RemovedMember> = store.listRemoved()

    suspend fun isHandleRetired(id: String): Boolean = store.isHandleRetired(id)

    suspend fun add(member: Member): Member {
        store.saveMember(member)
        showNow(member)
        accessControl.allowLiveAccess(member.id)
        return member
    }

    /** False when this account is not one that can be changed here. */
    suspend fun update(member: Member): Boolean {
        val before = stored(member.id) ?: return false
        if (before.google != member.google || before.githubId != member.githubId) forget(before)
        store.saveMember(member)
        showNow(member)
        return true
    }

    /** Ends the access of [id]. False when this account is not one that can be removed here. */
    suspend fun remove(id: String, authorId: String): Boolean {
        val member = stored(id) ?: return false
        val roles = accessControl.rolesOf(member.id)
        forget(member)
        if (!store.removeMember(RemovedMember(member, formatEpochMillisIso(nowMillis()), authorId, roles))) return false
        hideNow(member.id)
        accessControl.endLiveAccess(member.id)
        return true
    }

    /** Lets a removed person back in with the roles they had. Null when nobody removed is called [id]. */
    suspend fun restore(id: String, authorId: String): Member? = bringingBack.withLock {
        val removed = removed().firstOrNull { it.member.id.equals(id, ignoreCase = true) } ?: return@withLock null
        // Before they can sign in: without these the role in their account counts, which can allow more.
        accessControl.restoreRoles(removed.member.id, removed.roles, authorId)
        val member = store.restoreMember(removed.member.id) ?: return@withLock null
        showNow(member)
        accessControl.allowLiveAccess(member.id)
        member
    }

    /**
     * Erases everybody who was removed more than [REMOVED_KEPT_DAYS] days ago. [eraseRest] erases what isn't in their account
     * and runs first: when it fails, the account stays, so that the next try finds them again.
     */
    suspend fun eraseExpired(eraseRest: suspend (id: String) -> Unit, onErased: suspend (id: String) -> Unit) {
        for (listed in removed().filter(::isExpired)) bringingBack.withLock {
            val id = listed.member.id
            // Another server may have restored them since the list was read.
            if (store.removedNow(id)?.let(::isExpired) != true) return@withLock
            eraseRest(id)
            if (store.deleteMember(id)) onErased(id)
        }
    }

    private fun isExpired(removed: RemovedMember): Boolean {
        val at = parseIsoTimestampMillis(removed.removedAt) ?: return false
        return nowMillis() - at > REMOVED_KEPT_DAYS * 86_400_000L
    }

    /** Erases the account of [id], removed or not. False when this account is not one that can be erased here. */
    suspend fun erase(id: String): Boolean {
        val here = store.deleteStored(id, configMembers(), before = forget)
        if (here == null) return removed().any { it.member.id.equals(id, ignoreCase = true) } && store.deleteMember(id)
        hideNow(here.id)
        accessControl.endLiveAccess(here.id)
        return true
    }

    private suspend fun stored(id: String): Member? {
        if (configMembers().any { it.id.equals(id, ignoreCase = true) }) return null
        return store.listMembers().firstOrNull { it.id.equals(id, ignoreCase = true) }
    }

    private suspend fun showNow(member: Member) {
        val cache = cache ?: return
        val others = cache.getMembers().filterNot { it.id.equals(member.id, ignoreCase = true) }
        cache.updateCache(others + member)
    }

    private suspend fun hideNow(id: String) {
        val cache = cache ?: return
        cache.updateCache(cache.getMembers().filterNot { it.id.equals(id, ignoreCase = true) })
    }
}
