package space.ditto.server.core.auth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import space.ditto.server.core.OutsideLimits
import space.ditto.server.core.SecurityValidators
import kotlin.random.Random

/**
 * Gives an account to somebody who signs in without having been added, while the owners allow that
 * ([AccessConfig.openSignIn]). They become a visitor, whom [AccessConfig.effectiveForPerson] keeps apart from robots and chat.
 */
class SelfSignUp(
    private val accessControl: AccessControl,
    private val admin: () -> MemberAdmin,
    private val membersProvider: suspend () -> List<Member>,
    private val limits: OutsideLimits,
    private val onJoined: suspend (Member) -> Unit = {},
) {
    /** One at a time, so that two tabs of one person don't make two accounts. */
    private val lock = Mutex()

    /** The new account of whoever signed in with [account], or null when they may not have one. */
    internal suspend fun join(account: IdentityAccount, address: String): Member? {
        if (!accessControl.strangersMayJoin()) return null
        val google = account.providers.firstOrNull { it.providerId == "google.com" && it.email.isNotBlank() }?.takeIf { account.emailVerified }
        val github = account.providers.firstOrNull { it.providerId == "github.com" && (it.rawId.toLongOrNull() ?: 0L) > 0L }
        if (google == null && github == null) return null
        return lock.withLock {
            matchMember(membersProvider(), account)?.let { return it }
            limits.join(address, membersProvider().count { !accessControl.isTrusted(it.id, it.role) })
            // Somebody who is on the list but could not be read a moment ago is no stranger.
            val everybody = admin().loadAll()
            matchMember(everybody, account)?.let { return it }
            val removed = admin().removed().map { it.member }
            if (matchMember(removed, account) != null) return null
            val taken = (everybody + removed).mapTo(HashSet()) { it.id.lowercase() }
            val joined = Member(
                id = freeHandle(taken),
                name = nameOf(account, google, github),
                role = Roles.VISITOR,
                google = google?.email.orEmpty(),
                githubId = github?.rawId?.toLong() ?: 0L,
            )
            admin().add(joined)
            onJoined(joined)
            joined
        }
    }

    private fun nameOf(account: IdentityAccount, google: IdentityProviderInfo?, github: IdentityProviderInfo?): String =
        listOfNotNull(account.displayName, google?.displayName, github?.displayName, github?.screenName)
            .map { SecurityValidators.safeHeaderValue(it).trim().take(MAX_NAME) }
            .firstOrNull { it.isNotEmpty() && '@' !in it }
            ?: "Visitor"

    /** Says nothing about the person: a handle stays in the history of what they wrote. */
    private suspend fun freeHandle(taken: Set<String>): String {
        while (true) {
            val handle = "visitor-" + (1..6).map { HANDLE_CHARS[Random.nextInt(HANDLE_CHARS.length)] }.joinToString("")
            if (handle !in taken && !admin().isHandleRetired(handle)) return handle
        }
    }

    private companion object {
        const val MAX_NAME = 60
        const val HANDLE_CHARS = "abcdefghjkmnpqrstuvwxyz23456789"
    }
}
