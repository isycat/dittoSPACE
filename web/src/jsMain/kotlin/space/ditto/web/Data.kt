package space.ditto.web

import kotlinx.coroutines.await
import space.ditto.web.fb.doc
import space.ditto.web.fb.getDoc
import space.ditto.web.fb.onSnapshot
import kotlinx.coroutines.launch
import kotlin.js.json

/**
 * Where the screens get their data. [FirestoreData] reads what the backend writes (spec §2.5; clients never
 * write Firestore). [SampleData] is an in-memory Example CAD backlog for the parts the backend does not serve yet:
 * the app falls back to it when the project has no board doc, and `demo: true` in config.js uses it with no
 * sign-in at all (local previews only; the backend's config.js never sets it).
 *
 * Reads of the board come from Firestore; item detail and every write go through the backlog API
 * (/api/items, session cookie). [SampleData] applies writes in memory only.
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
    /** Adds and removes assignees (members or coordinators) in one write. */
    suspend fun assign(itemId: String, add: List<String>, remove: List<String>)
    /** Creates an item and returns its id. */
    suspend fun create(
        kind: String,
        title: String,
        priority: Int,
        me: String,
        bodyMd: String = "",
        project: String = Config.project,
        roadmap: String = "",
        deadline: String = "",
        linkedProject: String = "",
        tags: List<String> = emptyList(),
        state: String = NEW_ITEM_STATES.first(),
    ): String
    /** Migrates an item ID to its epic sub-prefix and returns the new canonical ID. */
    suspend fun migrateItem(id: String, roadmap: String): String
    /** Updates an item's title and markdown description. */
    suspend fun edit(itemId: String, title: String, bodyMd: String)
    /** Changes the newest version of an item's description, so nobody else's edit is undone. */
    suspend fun editBody(itemId: String, change: (String) -> String)
    /** Patches arbitrary item fields (priority, kind, enum_tags, tags_add, tags_remove). Returns the rank that it has now. */
    suspend fun patch(itemId: String, body: dynamic): String?
    /** Permanently deletes an item from the backlog (remains in data repo git history). */
    suspend fun delete(itemId: String)
    /** Approves a waiting report (it moves to Backlog) or dismisses it (it moves to Dropped). */
    suspend fun review(project: String, itemId: String, approve: Boolean, version: String = "")
    /** Shows the item on the public site, or takes it off. */
    suspend fun setPublic(project: String, itemId: String, public: Boolean)
    /** Everything a robot would get for a waiting report, and the version that approving it covers. */
    suspend fun loadReview(project: String, itemId: String): ReviewCopy
}

/** Core item enum-tag definitions (AI-specific tags like "model" are supplied by :web-ai). */
val CORE_ENUM_TAGS = listOf(
    space.ditto.web.core.EnumTagSpec("difficulty", "Difficulty", listOf("D1", "D2", "D3", "D4", "D5")),
    space.ditto.web.core.EnumTagSpec("risk", "Risk", listOf("none", "low", "med", "high")),
    space.ditto.web.core.EnumTagSpec("waiting", "Waiting", listOf("none", "review", "human", "external")),
    space.ditto.web.core.EnumTagSpec("delivery", "Delivery", listOf("local", "pushed", "deployed")),
)


private suspend fun changeBody(path: String, change: (String) -> String) {
    suspend fun attempt() {
        val latest = api("GET", path)
        val body = parseApiItem(latest).bodyMd
        val next = change(body)
        if (next != body) api("PATCH", path, json("base_sha" to (latest.sha ?: latest.front?.sha), "body_md" to next))
    }
    try { attempt() } catch (e: ApiError) { if (e.status == 409) attempt() else throw e }
}

object FirestoreData : DataSource {
    override val note: String? = null
    private val scope = kotlinx.coroutines.MainScope()
    private var itemListeners = mapOf<String, List<(Item?) -> Unit>>()

    /**
     * The board document holds approved items only, since everyone who may read the backlog reads it. The server
     * adds the unapproved ones that this person may read: none for most people.
     */
    override fun watchBoard(project: String, onNext: (Board?) -> Unit, onError: (String, String) -> Unit): () -> Unit {
        var board: Board? = null
        var waiting = emptyList<BoardRow>()
        var askedFor: String? = null
        var stopped = false
        fun show() {
            val b = board
            val ids = b?.rows.orEmpty().map { it.id }.toSet()
            onNext(b?.copy(rows = b.rows + waiting.filter { it.id !in ids }))
        }
        val stop = onSnapshot(
            doc(Session.db, "boards", project),
            { snap ->
                val next = if (snap.exists()) parseBoard(project, snap.data()) else null
                board = next
                show()
                if (next != null && next.waitingRev != askedFor) {
                    val rev = next.waitingRev
                    askedFor = rev
                    scope.launch {
                        try {
                            val d = api("GET", "/api/items?project=$project&approval=waiting")
                            // A newer change has its own request.
                            if (!stopped && askedFor == rev) {
                                waiting = (d.rows as Array<dynamic>).map { parseBoardRow(it) }
                                show()
                            }
                        } catch (e: Throwable) {
                            console.warn("Could not load the items that wait for approval: ${e.message}")
                            if (askedFor == rev) askedFor = null // the next board change asks again
                        }
                    }
                }
            },
            { err -> onError(err.code, err.message) },
        )
        return { stopped = true; stop() }
    }

    override suspend fun people(): Map<String, Person> {
        val snap = getDoc(doc(Session.db, "sys", "people")).await()
        return if (snap.exists()) parsePeople(snap.data()) else emptyMap()
    }

    private fun path(id: String) = "/api/items/${ItemHome.of(id)}/$id"

    /** Item detail from the backlog API (one read when opened; refreshed after each write from this tab). */
    override fun watchItem(id: String, onNext: (Item?) -> Unit, onError: (String) -> Unit): () -> Unit {
        itemListeners = itemListeners + (id to (itemListeners[id].orEmpty() + onNext))
        scope.launch {
            try { onNext(parseApiItem(api("GET", path(id)))) }
            catch (e: ApiError) { if (e.status == 404) onNext(null) else onError(e.message ?: "Could not load $id") }
            catch (e: Throwable) { onError(e.message ?: "Could not load $id") }
        }
        return { itemListeners = itemListeners + (id to (itemListeners[id].orEmpty() - onNext)) }
    }

    /** Re-reads an item after a write made outside this source (e.g. the roadmap picker). */
    suspend fun reload(id: String) = refresh(id)

    private suspend fun refresh(id: String) {
        val i = parseApiItem(api("GET", path(id)))
        itemListeners[id].orEmpty().forEach { it(i) }
        if (i.id.isNotBlank() && i.id != id) {
            itemListeners[i.id].orEmpty().forEach { it(i) }
        }
    }

    override suspend fun react(itemId: String, target: String, code: String, me: String) {
        val item = parseApiItem(api("GET", path(itemId)))
        val on = me !in item.reactions[target]?.get(code).orEmpty()
        api("POST", "${path(itemId)}/reactions", json("part" to target, "emoji" to code, "on" to on))
        refresh(itemId)
    }

    override suspend fun comment(itemId: String, me: String, markdown: String) {
        api("POST", "${path(itemId)}/comments", json("text_md" to markdown))
        refresh(itemId)
    }

    override suspend fun setState(itemId: String, state: String, me: String) {
        api("PATCH", path(itemId), json("state" to state))
        refresh(itemId)
    }

    override suspend fun assign(itemId: String, add: List<String>, remove: List<String>) {
        api("PATCH", path(itemId), json("assign_add" to add.toTypedArray(), "assign_remove" to remove.toTypedArray()))
        refresh(itemId)
    }

    override suspend fun create(
        kind: String,
        title: String,
        priority: Int,
        me: String,
        bodyMd: String,
        project: String,
        roadmap: String,
        deadline: String,
        linkedProject: String,
        tags: List<String>,
        state: String,
    ): String {
        val targetProject = project.trim().lowercase().ifBlank { Config.project }
        val payload = json("project" to targetProject, "kind" to kind, "title" to title, "priority" to "P$priority", "state" to state)
        if (bodyMd.isNotBlank()) payload["body_md"] = bodyMd
        if (roadmap.isNotBlank()) payload["roadmap"] = roadmap.trim()
        if (deadline.isNotBlank()) payload["deadline"] = deadline.trim()
        if (linkedProject.isNotBlank()) payload["linked_project"] = linkedProject.trim().lowercase()
        if (tags.isNotEmpty()) payload["tags"] = tags.toTypedArray()
        val d = api("POST", "/api/items", payload)
        return (d.front?.id ?: d.id) as String
    }

    override suspend fun migrateItem(id: String, roadmap: String): String {
        val d = api("POST", "${path(id)}/migrate", json("roadmap" to roadmap.trim()))
        val newId = (d.id as? String)?.ifBlank { null } ?: id
        val parsed = d.item?.let(::parseApiItem)
        if (parsed != null) {
            itemListeners[id].orEmpty().forEach { it(parsed) }
            if (newId != id) itemListeners[newId].orEmpty().forEach { it(parsed) }
        } else {
            refresh(newId)
        }
        return newId
    }

    override suspend fun edit(itemId: String, title: String, bodyMd: String) {
        api("PATCH", path(itemId), json("title" to title, "body_md" to bodyMd))
        refresh(itemId)
    }

    override suspend fun editBody(itemId: String, change: (String) -> String) {
        changeBody(path(itemId), change)
        refresh(itemId)
    }

    override suspend fun patch(itemId: String, body: dynamic): String? {
        val saved = api("PATCH", path(itemId), body)
        refresh(itemId)
        return (saved.rank as? String)?.ifBlank { null }
    }

    override suspend fun loadReview(project: String, itemId: String): ReviewCopy = fetchReview(project, itemId)

    override suspend fun review(project: String, itemId: String, approve: Boolean, version: String) {
        api("POST", "/api/items/$project/$itemId/${if (approve) "approve" else "dismiss"}", json("version" to version))
        if (itemListeners[itemId].orEmpty().isNotEmpty()) refresh(itemId)
    }

    override suspend fun setPublic(project: String, itemId: String, public: Boolean) {
        api("POST", "/api/items/$project/$itemId/public", json("public" to public))
        refresh(itemId)
    }

    override suspend fun delete(itemId: String) {
        api("DELETE", path(itemId))
        itemListeners[itemId].orEmpty().forEach { it(null) }
    }
}

/**
 * REST-only [DataSource] for localhost-only companion vault mode (`Config.local == true`), and for people from outside
 * ([SessionState.Member.guest]), whose reads must not cost database reads. Uses `/api/items` and `/api/members` directly
 * with zero Firebase or Firestore calls. Nothing is live here: [readAgain] reads what is open again.
 */
object RestData : DataSource {
    override val note: String? = null
    private val scope = kotlinx.coroutines.MainScope()
    private var itemListeners = mapOf<String, List<(Item?) -> Unit>>()
    private var boardListeners = mapOf<String, List<(Board?) -> Unit>>()

    private fun path(id: String) = "/api/items/${ItemHome.of(id)}/$id"

    private suspend fun fetchBoard(project: String): Board {
        val d = api("GET", "/api/items?project=$project&limit=2000")
        val rawRows = (d?.items ?: d?.rows) as Array<dynamic>?
        val all = rawRows?.map { parseBoardRow(it) }.orEmpty()
        val open = all.filter { it.state !in setOf("done", "dropped", "wontfix") }
        val doneCount = all.count { it.state == "done" }
        return Board(project, open, doneCount)
    }

    /** Whether the board was read, or nobody shows it. */
    suspend fun refreshBoards(project: String = Config.project): Boolean {
        if (boardListeners[project].isNullOrEmpty()) return true
        val b = runCatching { fetchBoard(project) }.getOrNull() ?: return false
        boardListeners[project].orEmpty().forEach { it(b) }
        return true
    }

    /** When everything open was last read, in milliseconds. A failed read doesn't count, so the next return tries again. */
    private var readAt = 0.0
    private var reading = false

    /** Reads the board of [project] and the open items again, unless that was done less than [minAge] milliseconds ago. */
    suspend fun readAgain(project: String, minAge: Int) {
        val started = kotlin.js.Date.now()
        if (reading || started - readAt < minAge) return
        reading = true
        try {
            val board = project.isEmpty() || refreshBoards(project)
            val items = itemListeners.filterValues { it.isNotEmpty() }.keys.map { id ->
                try { refresh(id); true }
                catch (e: ApiError) { if (e.status == 404) itemListeners[id].orEmpty().forEach { it(null) }; e.status == 404 }
                catch (_: Throwable) { false }
            }
            if (board && items.all { it }) readAt = started
        } finally { reading = false }
    }

    override fun watchBoard(project: String, onNext: (Board?) -> Unit, onError: (String, String) -> Unit): () -> Unit {
        boardListeners = boardListeners + (project to (boardListeners[project].orEmpty() + onNext))
        scope.launch {
            try {
                val started = kotlin.js.Date.now()
                onNext(fetchBoard(project))
                readAt = started
            } catch (e: ApiError) {
                readAt = 0.0; onError("http_${e.status}", e.message ?: "Could not load board")
            } catch (e: Throwable) {
                readAt = 0.0; onError("local_error", e.message ?: "Could not load board")
            }
        }
        return {
            boardListeners = boardListeners + (project to (boardListeners[project].orEmpty() - onNext))
        }
    }

    override suspend fun people(): Map<String, Person> =
        runCatching { loadMembers() }.getOrDefault(emptyMap())

    override fun watchItem(id: String, onNext: (Item?) -> Unit, onError: (String) -> Unit): () -> Unit {
        itemListeners = itemListeners + (id to (itemListeners[id].orEmpty() + onNext))
        scope.launch {
            try { onNext(parseApiItem(api("GET", path(id)))) }
            catch (e: ApiError) { if (e.status == 404) onNext(null) else { readAt = 0.0; onError(e.message ?: "Could not load $id") } }
            catch (e: Throwable) { readAt = 0.0; onError(e.message ?: "Could not load $id") }
        }
        return { itemListeners = itemListeners + (id to (itemListeners[id].orEmpty() - onNext)) }
    }

    suspend fun reload(id: String) {
        refresh(id)
        refreshBoards(Config.project)
    }

    private suspend fun refresh(id: String) {
        val i = parseApiItem(api("GET", path(id)))
        itemListeners[id].orEmpty().forEach { it(i) }
        if (i.id.isNotBlank() && i.id != id) {
            itemListeners[i.id].orEmpty().forEach { it(i) }
        }
    }

    override suspend fun react(itemId: String, target: String, code: String, me: String) {
        val item = parseApiItem(api("GET", path(itemId)))
        val on = me !in item.reactions[target]?.get(code).orEmpty()
        api("POST", "${path(itemId)}/reactions", json("part" to target, "emoji" to code, "on" to on))
        refresh(itemId)
    }

    override suspend fun comment(itemId: String, me: String, markdown: String) {
        api("POST", "${path(itemId)}/comments", json("text_md" to markdown))
        refresh(itemId)
        refreshBoards(Config.project)
    }

    override suspend fun setState(itemId: String, state: String, me: String) {
        api("PATCH", path(itemId), json("state" to state))
        refresh(itemId)
        refreshBoards(Config.project)
    }

    override suspend fun assign(itemId: String, add: List<String>, remove: List<String>) {
        api("PATCH", path(itemId), json("assign_add" to add.toTypedArray(), "assign_remove" to remove.toTypedArray()))
        refresh(itemId)
        refreshBoards(Config.project)
    }

    override suspend fun create(
        kind: String,
        title: String,
        priority: Int,
        me: String,
        bodyMd: String,
        project: String,
        roadmap: String,
        deadline: String,
        linkedProject: String,
        tags: List<String>,
        state: String,
    ): String {
        val targetProject = project.trim().lowercase().ifBlank { Config.project }
        val payload = json("project" to targetProject, "kind" to kind, "title" to title, "priority" to "P$priority", "state" to state)
        if (bodyMd.isNotBlank()) payload["body_md"] = bodyMd
        if (roadmap.isNotBlank()) payload["roadmap"] = roadmap.trim()
        if (deadline.isNotBlank()) payload["deadline"] = deadline.trim()
        if (linkedProject.isNotBlank()) payload["linked_project"] = linkedProject.trim().lowercase()
        if (tags.isNotEmpty()) payload["tags"] = tags.toTypedArray()
        val d = api("POST", "/api/items", payload)
        refreshBoards(targetProject)
        return (d.front?.id ?: d.id) as String
    }

    override suspend fun migrateItem(id: String, roadmap: String): String {
        val d = api("POST", "${path(id)}/migrate", json("roadmap" to roadmap.trim()))
        val newId = (d.id as? String)?.ifBlank { null } ?: id
        val parsed = d.item?.let(::parseApiItem)
        if (parsed != null) {
            itemListeners[id].orEmpty().forEach { it(parsed) }
            if (newId != id) itemListeners[newId].orEmpty().forEach { it(parsed) }
        } else {
            refresh(newId)
        }
        refreshBoards(Config.project)
        return newId
    }

    override suspend fun edit(itemId: String, title: String, bodyMd: String) {
        api("PATCH", path(itemId), json("title" to title, "body_md" to bodyMd))
        refresh(itemId)
        refreshBoards(Config.project)
    }

    override suspend fun editBody(itemId: String, change: (String) -> String) {
        changeBody(path(itemId), change)
        refresh(itemId)
        refreshBoards(Config.project)
    }

    override suspend fun patch(itemId: String, body: dynamic): String? {
        val saved = api("PATCH", path(itemId), body)
        refresh(itemId)
        refreshBoards(Config.project)
        return (saved.rank as? String)?.ifBlank { null }
    }

    override suspend fun loadReview(project: String, itemId: String): ReviewCopy = fetchReview(project, itemId)

    override suspend fun review(project: String, itemId: String, approve: Boolean, version: String) {
        api("POST", "/api/items/$project/$itemId/${if (approve) "approve" else "dismiss"}", json("version" to version))
        if (itemListeners[itemId].orEmpty().isNotEmpty()) refresh(itemId)
        refreshBoards(project)
    }

    override suspend fun setPublic(project: String, itemId: String, public: Boolean) {
        api("POST", "/api/items/$project/$itemId/public", json("public" to public))
        refresh(itemId)
        refreshBoards(project)
    }

    override suspend fun delete(itemId: String) {
        api("DELETE", path(itemId))
        itemListeners[itemId].orEmpty().forEach { it(null) }
        refreshBoards(Config.project)
    }
}

/** Reloads an item in whichever real data source is active (`RestData` in local mode and for guests, `FirestoreData` otherwise). */
suspend fun reloadItemData(id: String) {
    if (Config.local || (Session.state as? SessionState.Member)?.guest == true) RestData.reload(id) else FirestoreData.reload(id)
}
