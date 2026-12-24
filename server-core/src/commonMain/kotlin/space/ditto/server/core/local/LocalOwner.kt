package space.ditto.server.core.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.parseMembersYaml
import space.ditto.server.core.profile.HandleChanger
import space.ditto.server.core.profile.HandleException
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes
import kotlin.concurrent.Volatile

@Serializable
private data class OwnerFile(val handle: String = "")

/**
 * The person a local vault belongs to. As on a shared server, they are someone in `config/members.yaml`, which is
 * created if it is missing: the one they last picked in their profile, or else the only owner in it, or else `local`.
 *
 * The pick is kept in `<vaultDir>/.dittospace-local/owner.json`, outside the files a team may share.
 */
class LocalOwner(
    rawVaultDir: String,
    /** Whether a robot or an event source goes by this name. */
    private val isTaken: suspend (handle: String) -> Boolean = { false },
    /** Moves what the vault holds under one handle to another. Running it again after a failure must be safe. */
    private val move: suspend (from: String, to: String) -> Unit,
) : HandleChanger {
    private val vaultDir = rawVaultDir.trimEnd('/', '\\')
    private val pickFile = "$vaultDir/.dittospace-local/owner.json"
    private val membersFile = "$vaultDir/config/members.yaml"
    private val copy = HandleMoveCopy(vaultDir)
    private val mutex = Mutex()

    @Volatile
    private var id: String? = null

    suspend fun member(): Member {
        val id = currentId()
        return member(id, listed())
    }

    /** Everyone in `config/members.yaml`, and the owner. */
    suspend fun members(): List<Member> {
        val id = currentId()
        val listed = listed()
        return if (listed.any { it.id == id }) listed.map { if (it.id == id) member(id, listed) else it } else listOf(member(id, listed)) + listed
    }

    override suspend fun change(member: Member, handle: String): Member {
        currentId()
        return mutex.withLock {
            copy.unfinished()?.let { finish(it) }
            val from = checkNotNull(id)
            if (!HANDLE.matches(handle)) {
                throw HandleException("A handle has up to 40 lowercase letters, digits and dashes, and starts with a letter or digit")
            }
            if (handle in RESERVED || isTaken(handle)) throw HandleException("@$handle is already used for something else. Pick another one")
            // Picking someone in the list says "that is me". Any other handle is a new name for the same person.
            if (from == DEFAULT_ID || listed().none { it.id == handle }) moveAll(HandleMove(from, handle)) else pick(handle)
            member(handle, listed())
        }
    }

    private suspend fun moveAll(change: HandleMove) {
        copy.begin(change)
        finish(change)
    }

    /** Every step gives the same result when it runs again, so an interrupted change is finished by starting over. */
    private suspend fun finish(change: HandleMove) {
        val (from, to) = change
        move(from, to)
        val yaml = readMembers()
        val listed = listed()
        val next = when {
            listed.any { it.id == to } -> if (from == DEFAULT_ID) MembersFile.remove(yaml, from) else yaml
            listed.any { it.id == from } -> MembersFile.rename(yaml, from, to)
            else -> MembersFile.add(yaml, Member(id = to, role = "owner"))
        }
        if (next != yaml) write(membersFile, next)
        pick(to)
        copy.end()
    }

    private suspend fun currentId(): String = id ?: mutex.withLock { id ?: open() }

    private suspend fun open(): String {
        val picked = readFileBytes(pickFile)?.decodeToString()
            ?.let { runCatching { CoreJson.decodeFromString<OwnerFile>(it).handle }.getOrNull() }
            ?.takeIf(HANDLE::matches)
            ?: DEFAULT_ID
        val unfinished = copy.unfinished()
        if (unfinished != null) {
            tryAtStart { finish(unfinished) }?.let { return unfinished.to }
            id = picked
            return picked
        }
        val listed = listed()
        if (listed.isEmpty()) {
            write(membersFile, MembersFile.add(readMembers(), Member(id = picked, role = "owner")))
        } else if (listed.none { it.id == picked }) {
            // Earlier versions called everyone `local`, whatever the list said.
            val owner = listed.singleOrNull { it.role == "owner" }?.id
            if (owner != null) tryAtStart { moveAll(HandleMove(picked, owner)) }?.let { return owner }
        }
        id = picked
        return picked
    }

    /** The vault has to open even when a change fails. The next start tries again. */
    private suspend fun tryAtStart(change: suspend () -> Unit): Unit? = try {
        change()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        println("local vault: the handle was not changed: ${e.message}")
        null
    }

    private fun pick(handle: String) {
        write(pickFile, CoreJson.encodeToString(OwnerFile(handle)))
        id = handle
    }

    private fun write(file: String, text: String) {
        check(writeFileBytes(file, text.encodeToByteArray())) { "could not write $file" }
    }

    private fun readMembers(): String = readFileBytes(membersFile)?.decodeToString().orEmpty()

    private fun listed(): List<Member> = parseMembersYaml(readMembers())

    private fun member(id: String, listed: List<Member>): Member =
        (listed.firstOrNull { it.id == id } ?: Member(id = id)).let {
            it.copy(name = it.name.ifBlank { if (id == DEFAULT_ID) "Local" else "" }, role = "owner")
        }

    private companion object {
        const val DEFAULT_ID = "local"
        val HANDLE = Regex("[a-z0-9][a-z0-9-]{0,39}")

        /** Words that mean a group in a mention, and authors that are not people. */
        val RESERVED = setOf(
            "all", "all-agents", "all-coordinators", "all-people", "all-runtimes", "everyone", "owners",
            "anonymous", "app", "system",
        )
    }
}
