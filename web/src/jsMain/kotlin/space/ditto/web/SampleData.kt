package space.ditto.web

import space.ditto.core.TaskOrder
import kotlin.js.Date

/**
 * In-memory sample backlog, the same Example CAD example the approved mockups show (docs/mockups). Changes made
 * in the app (reactions, comments, state) live until the tab reloads. Names and numbers are examples.
 */
object SampleData : DataSource {
    override val note = "Sample data"

    private val now = Date.now()
    private fun ago(min: Int) = Date(now - min * 60_000.0).toISOString()

    private val people = listOf(
        Person("alex", "alex", false, "owner"),
        Person("corin", "Corin", false, "contributor"),
        Person("cad-coord", "cad-coord", true, "Example CAD"),
        Person("code-coord", "code-coord", true, "Example IDE"),
        Person("host-coord", "host-coord", true, "host"),
        Person("cmp-coord", "cmp-coord", true, "Example UI"),
        Person("d3d-coord", "d3d-coord", true, "Example 3D"),
        Person("dsp-coord", "dsp-coord", true, "dittoSPACE"),
        Person("cad-ui-coord", "cad-ui-coord", true, "Example CAD"),
        Person("lsp-coord", "lsp-coord", true, "Example IDE"),
    ).associateBy { it.id }

    private class Seed(
        val id: String, val kind: String, val title: String, val state: String, val p: Int, val updatedMin: Int,
        val tags: Map<String, List<String>>, val free: List<String>, val assignees: List<String> = emptyList(),
        val comments: Int = 0, val approvals: Int = 0, val pr: Int? = null, val issue: Int? = null, val claim: String? = null,
    )

    private fun t(vararg kv: Pair<String, String>): Map<String, List<String>> =
        kv.groupBy({ it.first }, { it.second })

    private val seeds = listOf(
        Seed("CAD-152", "bug", "Sketch snaps to hidden geometry", "inbox", 2, 4, t("difficulty" to "D2"), listOf("sketch", "snapping")),
        Seed("CAD-151", "task", "STEP import drops colours on assemblies", "inbox", 3, 11, t("difficulty" to "D3", "waiting" to "owner"), listOf("io/step"), issue = 322),
        Seed("CAD-145", "bug", "Shell command leaves sliver faces on thin walls", "ready", 1, 60, t("model" to "opus", "difficulty" to "D4", "risk" to "kernel"), listOf("shell"), listOf("cad-coord"), comments = 2),
        Seed("DOC-12", "task", "Document the fillet edge-chain rules", "ready", 4, 4 * 1440, t("model" to "haiku", "difficulty" to "D1", "cheap" to "yes"), listOf("docs")),
        Seed("CAD-142", "bug", "Fillet fails on edges shared by coplanar faces", "in_progress", 1, 2, t("model" to "opus", "difficulty" to "D4", "risk" to "kernel"), listOf("fillet", "regression"), listOf("alex", "cad-coord"), comments = 5, approvals = 2, pr = 318, claim = "cad-coord"),
        Seed("TEST-31", "task", "Port boolean regression suite to golden files", "in_progress", 2, 180, t("model" to "sonnet", "difficulty" to "D2", "cheap" to "yes"), listOf("golden"), listOf("alex"), comments = 1),
        Seed("CAD-139", "feature", "Variable-radius fillets", "review", 2, 58, t("model" to "opus", "difficulty" to "D5", "risk" to "kernel", "risk" to "format"), listOf("fillet"), listOf("alex", "cad-coord"), comments = 8, pr = 316),
        Seed("CAD-120", "bug", "Undo after fillet restores the wrong edge selection", "blocked", 0, 1440, t("model" to "sonnet", "difficulty" to "D3", "risk" to "ui", "waiting" to "thread"), listOf("undo", "needs-repro"), listOf("alex", "cad-coord"), comments = 4, issue = 298),
        Seed("KB-27", "spec", "Constraint solver v2: degrees-of-freedom report", "backlog", 2, 300, t("model" to "gpt", "difficulty" to "D5", "risk" to "kernel"), listOf("solver", "design"), comments = 3),
        Seed("CAD-117", "feature", "Measure tool: distance between two faces", "backlog", 3, 2 * 1440, t("model" to "codex", "difficulty" to "D2", "cheap" to "yes"), listOf("measure")),
    )

    private val items: MutableMap<String, Item> = seeds.associate { s -> s.id to seedItem(s) }.toMutableMap()
    private val extras = seeds.associateBy { it.id }
    private val ranks = mutableMapOf<String, String>()
    private var boardListeners = listOf<(Board?) -> Unit>()
    private var itemListeners = mapOf<String, List<(Item?) -> Unit>>()

    private fun seedItem(s: Seed): Item {
        val detailed = s.id == "CAD-142"
        return Item(
            id = s.id, kind = s.kind, project = "examplecad", title = s.title, state = s.state, priority = s.p, area = "",
            goal = if (detailed) "G3 Robust modelling" else null,
            doneWhen = if (detailed) "Fillet succeeds on all 12 parts in tests/fillet/regress" else null,
            assignees = s.assignees, reporter = "alex",
            links = buildList {
                s.pr?.let { add(Link("pr", "https://github.com/example/cad/pull/$it", if (detailed) "Drop coplanar edges from fillet chains" else null)) }
                s.issue?.let { add(Link("issue", "https://github.com/example/cad/issues/$it", null)) }
                if (detailed) add(Link("commit", "https://github.com/example/cad/commit/4e1c9a0", "Add bracket-07 regression case"))
            },
            created = ago(if (detailed) 15 * 1440 else s.updatedMin + 600), updated = ago(s.updatedMin),
            bodyHtml = if (detailed) CAD142_BODY else "<p>${s.title}.</p>",
            log = if (detailed) cad142Log() else listOf(LogEntry("e1", ago(s.updatedMin + 600), "alex", null, "created this item", null)),
            reactions = if (detailed) mapOf("body" to mapOf("+1" to listOf("alex", "corin"), "rocket" to listOf("cad-coord")), "c3" to mapOf("+1" to listOf("alex"), "eyes" to listOf("corin"))) else emptyMap(),
            enumTags = s.tags, tags = s.free, roadmap = if (detailed) "0.9 Fillets and shells" else null,
            claim = s.claim,
        )
    }

    private fun cad142Log(): List<LogEntry> = listOf( // newest first, like the real log (spec §2.3)
        LogEntry("e5", ago(2), "cad-coord", "claude-1", "linked cad#318", null),
        LogEntry("e4", ago(9), "alex", null, "approved c3", null),
        LogEntry("c3", ago(21), "cad-coord", "claude-1 · w_7d10", "commented",
            "<p>Proposed fix: in <code>Solve</code>, when the two faces are coplanar within <code>tol.Angular</code>, drop the edge from the chain and carry on. I will add bracket-07 as a regression case.</p><p>OK to go ahead?</p>"),
        LogEntry("e3", ago(40), "cad-coord", "claude-1", "moved this to In progress", null),
        LogEntry("e2", ago(45), "alex", null, "assigned cad-coord", null),
    )

    private fun row(i: Item): BoardRow {
        val x = extras[i.id]
        val rx = i.reactions.values.sumOf { it["+1"]?.size ?: 0 }
        return BoardRow(
            id = i.id, kind = i.kind, title = i.title, state = i.state, priority = i.priority, assignees = i.assignees, area = i.area,
            updated = i.updated, claim = i.claim, invalid = null, enumTags = i.enumTags, tags = i.tags,
            comments = maxOf(x?.comments ?: 0, i.log.count { it.bodyHtml != null }), approvals = if (rx > 0) rx else x?.approvals ?: 0,
            pr = x?.pr, issue = x?.issue, deadline = i.deadline, rank = ranks[i.id],
            linkedProject = i.linkedProject,
            description = if (i.kind == "project") i.bodyMd.trim().take(240) else "",
        )
    }

    private fun board(): Board {
        val open = items.values.filter { it.state != "done" && it.state != "dropped" }
        val bad = BoardRow("CAD-97", "bug", "", "backlog", 2, emptyList(), "", ago(90), null,
            "YAML line 6: mapping values are not allowed here · edited on GitHub 09:40", path = "items/examplecad/CAD-97.md")
        return Board("examplecad", open.map(::row) + bad, 9 + (items.size - open.size))
    }

    private fun changed(id: String) {
        val b = board()
        boardListeners.forEach { it(b) }
        itemListeners[id].orEmpty().forEach { it(items[id]) }
    }

    override fun watchBoard(project: String, onNext: (Board?) -> Unit, onError: (String, String) -> Unit): () -> Unit {
        boardListeners = boardListeners + onNext
        onNext(board())
        return { boardListeners = boardListeners - onNext }
    }

    override suspend fun people() = people

    override fun watchItem(id: String, onNext: (Item?) -> Unit, onError: (String) -> Unit): () -> Unit {
        itemListeners = itemListeners + (id to (itemListeners[id].orEmpty() + onNext))
        onNext(items[id])
        return { itemListeners = itemListeners + (id to (itemListeners[id].orEmpty() - onNext)) }
    }

    override suspend fun react(itemId: String, target: String, code: String, me: String) {
        val i = items[itemId] ?: return
        val per = i.reactions[target].orEmpty()
        val who = per[code].orEmpty()
        val next = per + (code to if (me in who) who - me else who + me)
        items[itemId] = i.copy(reactions = i.reactions + (target to next.filterValues { it.isNotEmpty() }))
        changed(itemId)
    }

    override suspend fun comment(itemId: String, me: String, markdown: String) {
        val i = items[itemId] ?: return
        val n = i.log.count { it.bodyHtml != null } + 1
        val html = Markdown.toHtml(markdown)
        val e = LogEntry("c${n + 3}", Date().toISOString(), me, null, "commented", html)
        items[itemId] = i.copy(log = listOf(e) + i.log, updated = e.at)
        changed(itemId)
    }

    override suspend fun setState(itemId: String, state: String, me: String) {
        val i = items[itemId] ?: return
        if (i.state == state) return
        val e = LogEntry("e${i.log.size + 10}", Date().toISOString(), me, null, "moved this to ${stateInfo(state).label}", null)
        items[itemId] = i.copy(state = state, log = listOf(e) + i.log, updated = e.at)
        changed(itemId)
    }

    override suspend fun assign(itemId: String, add: List<String>, remove: List<String>) {
        val i = items[itemId] ?: return
        items[itemId] = i.copy(assignees = (i.assignees - remove.toSet() + add).distinct())
        changed(itemId)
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
        val n = (items.keys.mapNotNull { it.substringAfter("CAD-", "").toIntOrNull() }.maxOrNull() ?: 152) + 1
        val id = "CAD-$n"
        val at = Date().toISOString()
        val html = if (bodyMd.isNotBlank()) Markdown.toHtml(bodyMd) else ""
        items[id] = Item(
            id, kind, "examplecad", title, state, priority, "", null, null, emptyList(), me, emptyList(), at, at,
            html, listOf(LogEntry("e1", at, me, null, "created this item", null)), emptyMap(),
            tags = tags,
            roadmap = roadmap.trim().ifEmpty { null }, bodyMd = bodyMd, deadline = deadline.trim(),
            linkedProject = linkedProject.trim().lowercase(),
        )
        changed(id)
        return id
    }

    override suspend fun migrateItem(id: String, roadmap: String): String {
        val cur = items[id] ?: items.values.firstOrNull { id in it.aliases } ?: return id
        val slug = roadmap.trim()
        val updated = cur.copy(roadmap = slug.ifEmpty { cur.roadmap }, updated = Date().toISOString())
        items[cur.id] = updated
        changed(cur.id)
        return cur.id
    }

    override suspend fun edit(itemId: String, title: String, bodyMd: String) {
        val i = items[itemId] ?: return
        val at = Date().toISOString()
        items[itemId] = i.copy(title = title, bodyMd = bodyMd, bodyHtml = if (bodyMd.isNotBlank()) Markdown.toHtml(bodyMd) else "", updated = at)
        changed(itemId)
    }

    override suspend fun editBody(itemId: String, change: (String) -> String) {
        val i = items[itemId] ?: return
        edit(itemId, i.title, change(i.bodyMd))
    }

    override suspend fun patch(itemId: String, body: dynamic): String? {
        val i = items[itemId] ?: return null
        val at = Date().toISOString()
        var next = i.copy(updated = at)
        (body.priority as? String)?.removePrefix("P")?.toIntOrNull()?.let { next = next.copy(priority = it) }
        (body.kind as? String)?.let { next = next.copy(kind = it) }
        if (body.linked_project != undefined) next = next.copy(linkedProject = (body.linked_project as? String).orEmpty().trim().lowercase())
        if (body.deadline != undefined) next = next.copy(deadline = (body.deadline as? String).orEmpty().trim())
        val add = (body.tags_add as? Array<String>)?.toList().orEmpty()
        val rem = (body.tags_remove as? Array<String>)?.toSet().orEmpty()
        if (add.isNotEmpty() || rem.isNotEmpty()) {
            next = next.copy(tags = (next.tags.filter { it !in rem } + add).distinct())
        }
        ((body.rank_before ?: body.rank_after) as? String)?.let { beside ->
            val keys = items.values.filter { it.id != itemId && it.state == next.state && it.priority == next.priority }.associate { TaskOrder.key(it.id, ranks[it.id]) to it.id }
            val order = keys.keys.sorted()
            val at = order.indexOfFirst { keys[it] == beside } + if (body.rank_before != null) 0 else 1
            ranks[itemId] = TaskOrder.between(order.getOrNull(at - 1), order.getOrNull(at))
        }
        items[itemId] = next
        changed(itemId)
        return ranks[itemId]
    }

    override suspend fun loadReview(project: String, itemId: String): ReviewCopy {
        val i = items[itemId] ?: error("$itemId does not exist")
        return ReviewCopy(i, listOf("title" to i.title, "body_md" to i.bodyMd), "sample")
    }

    override suspend fun review(project: String, itemId: String, approve: Boolean, version: String) {
        val i = items[itemId] ?: return
        items[itemId] = i.copy(state = if (approve) "backlog" else "dropped", updated = Date().toISOString())
        changed(itemId)
    }

    override suspend fun setPublic(project: String, itemId: String, public: Boolean) {
        items[itemId] = (items[itemId] ?: return).copy(isPublic = public)
        changed(itemId)
    }

    override suspend fun delete(itemId: String) {
        items.remove(itemId)
        changed(itemId)
    }

    private const val CAD142_BODY =
        "<p>Filleting an edge whose two faces are coplanar after a boolean throws <code>ErrDegenerateRollingBall</code>. " +
            "Repro: <code>tests/fillet/regress/bracket-07.step</code>.</p>" +
            "<p>The edge is not a real crease, so it should be dropped from the chain instead of failing the whole fillet.</p>"
}
