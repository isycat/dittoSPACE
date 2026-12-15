package space.ditto.web

import kotlinx.coroutines.await
import space.ditto.web.fb.doc
import space.ditto.web.fb.getDoc
import space.ditto.web.fb.onSnapshot

/**
 * Where the screens get their data. [FirestoreData] reads what the backend writes (spec §2.5; clients never
 * write Firestore). [SampleData] is an in-memory dittoCAD backlog for the parts the backend does not serve yet:
 * the app falls back to it when the project has no board doc, and `demo: true` in config.js uses it with no
 * sign-in at all (local previews only; the backend's config.js never sets it).
 *
 * Writes (reactions, comments, state) go through the web API, which is not built yet. Until then
 * [FirestoreData] refuses them with [WritesNotReady] and [SampleData] applies them in memory only.
 */
interface DataSource {
    /** Short note shown on screens that show this data, or null for real data. */
    val note: String?

    /** Live board. [onNext] gets null when the project has no board doc yet. Returns the unsubscribe call. */
    fun watchBoard(project: String, onNext: (Board?) -> Unit, onError: (code: String, message: String) -> Unit): () -> Unit

    suspend fun people(): Map<String, Person>

    /** One item; null when it does not exist. Firestore: one read when opened (the board listener carries live changes). */
    fun watchItem(id: String, onNext: (Item?) -> Unit, onError: (String) -> Unit): () -> Unit

    suspend fun react(itemId: String, target: String, code: String, me: String)
    suspend fun comment(itemId: String, me: String, markdown: String)
    suspend fun setState(itemId: String, state: String, me: String)
}

class WritesNotReady : Exception("Saving changes from the web app is not built yet. Agents and the MCP tools can already write.")

object FirestoreData : DataSource {
    override val note: String? = null

    override fun watchBoard(project: String, onNext: (Board?) -> Unit, onError: (String, String) -> Unit): () -> Unit =
        onSnapshot(
            doc(Session.db, "boards", project),
            { snap -> onNext(if (snap.exists()) parseBoard(project, snap.data()) else null) },
            { err -> onError(err.code, err.message) },
        )

    override suspend fun people(): Map<String, Person> {
        val snap = getDoc(doc(Session.db, "sys", "people")).await()
        return if (snap.exists()) parsePeople(snap.data()) else emptyMap()
    }

    override fun watchItem(id: String, onNext: (Item?) -> Unit, onError: (String) -> Unit): () -> Unit {
        var live = true
        getDoc(doc(Session.db, "items", id)).then(
            { snap -> if (live) onNext(if (snap.exists()) parseItem(snap.data()) else null) },
            { e -> if (live) onError(e.message ?: "Could not load $id") },
        )
        return { live = false }
    }

    override suspend fun react(itemId: String, target: String, code: String, me: String) = throw WritesNotReady()
    override suspend fun comment(itemId: String, me: String, markdown: String) = throw WritesNotReady()
    override suspend fun setState(itemId: String, state: String, me: String) = throw WritesNotReady()
}
