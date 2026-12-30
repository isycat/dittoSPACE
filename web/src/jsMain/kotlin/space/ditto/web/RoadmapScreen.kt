package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.H1
import org.jetbrains.compose.web.dom.Header
import org.jetbrains.compose.web.dom.I
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Section
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import space.ditto.web.ui.Drop
import space.ditto.web.ui.Icon
import space.ditto.web.ui.Md
import space.ditto.web.ui.StateIcon
import space.ditto.web.ui.rowMenu
import space.ditto.web.ui.sortByDragging
import kotlin.js.json

/**
 * Roadmap: per project, entries grouped in sections, each linked to backlog items (their `roadmap:` field
 * holds the entry slug). Entries live in the data repo as roadmap/<project>/<slug>.md; progress is counted by the
 * backend from the items. One GET /api/roadmap/{project} per visit and after each write (no Firestore reads).
 */
class RoadmapLink(val type: String, val url: String, val label: String, val item: String = "")
class RoadmapItem(val id: String, val project: String, val title: String, val state: String, val kind: String, val links: List<RoadmapLink> = emptyList(), val approved: Boolean = true)
class RoadmapProgress(val done: Int, val open: Int, val total: Int, val byState: Map<String, Int>)
class RoadmapEntry(
    val slug: String, val title: String, val section: String, val state: String, val target: String, val doneAt: String,
    val sha: String, val progress: RoadmapProgress, val items: List<RoadmapItem>, val invalid: String?,
    val doneLinks: List<RoadmapLink> = emptyList(),
    val subPrefix: String = "",
    /** Null when the server did not send it. */
    val body: String? = null,
) {
    fun inSection(name: String) = RoadmapEntry(slug, title, name, state, target, doneAt, sha, progress, items, invalid, doneLinks, subPrefix, body)

    /** Where the log starts that older entries carry at the end of their text. It is kept, but isn't part of the description. */
    private val logAt = body?.let { OLD_LOG_RE.find(it)?.range?.first ?: it.length } ?: 0
    val description: String get() = body.orEmpty().take(logAt).trim()

    fun bodyWith(description: String): String =
        listOf(description.trim(), body.orEmpty().drop(logAt).trim()).filter { it.isNotEmpty() }.joinToString("\n\n")
}

private val OLD_LOG_RE = Regex("(^|\\n)## Log\\s*\\n(?=- c\\d+ · )")
class RoadmapData(val project: String, val sections: List<String>, val entries: List<RoadmapEntry>, val unlinked: Map<String, Int>, val noEntry: Int)

private fun str(v: dynamic): String = (v as? String) ?: ""

private fun parseLink(l: dynamic) = RoadmapLink(str(l.type), str(l.url), str(l.label), str(l.item))

private fun shortLinkLabel(l: RoadmapLink): String {
    if (l.label.isNotEmpty()) return l.label
    val tail = l.url.trimEnd('/').substringAfterLast('/')
    return when (l.type) {
        "commit" -> tail.take(7).ifEmpty { "commit" }
        "pr" -> "#$tail"
        else -> tail.ifEmpty { l.type }
    }
}

private fun parseEntry(d: dynamic): RoadmapEntry {
    val p = d.progress
    val bs = mutableMapOf<String, Int>()
    val raw = p?.by_state
    if (raw != null) for (k in js("Object").keys(raw).unsafeCast<Array<String>>()) bs[k] = (raw[k] as? Int) ?: 0
    val items = (d.items as? Array<dynamic>)?.map {
        val ls = (it.links as? Array<dynamic>)?.map(::parseLink).orEmpty()
        RoadmapItem(str(it.id), str(it.project), str(it.title), str(it.state), str(it.kind), ls, it.approved != false)
    }.orEmpty()
    val dls = (d.done_links as? Array<dynamic>)?.map(::parseLink).orEmpty()
    return RoadmapEntry(str(d.slug), str(d.title), str(d.section), str(d.state), str(d.target), str(d.done_at), str(d.sha),
        RoadmapProgress((p?.done as? Int) ?: 0, (p?.open as? Int) ?: 0, (p?.total as? Int) ?: 0, bs), items, d.invalid as? String,
        dls, str(d.sub_prefix).trim().uppercase(), d.body_md as? String)
}

internal fun parseRoadmapData(d: dynamic): RoadmapData = parseRoadmap(d)

private fun parseRoadmap(d: dynamic): RoadmapData {
    val un = mutableMapOf<String, Int>()
    val raw = d.unlinked
    if (raw != null) for (k in js("Object").keys(raw).unsafeCast<Array<String>>()) un[k] = (raw[k] as? Int) ?: 0
    return RoadmapData(str(d.project), (d.sections as? Array<String>)?.toList().orEmpty(),
        (d.entries as? Array<dynamic>)?.map { parseEntry(it) }.orEmpty(), un, (d.no_entry as? Int) ?: 0)
}

object Roadmaps {
    private val scope = MainScope()
    /** Open entries (planned + active) of [project]. */
    var open: RoadmapData? by mutableStateOf(null)
        private set
    /** Done list of [project], newest first. */
    var done: RoadmapData? by mutableStateOf(null)
        private set
    var project: String? by mutableStateOf(null)
        private set
    var error: String? by mutableStateOf(null)
        private set
    var showDone: Boolean by mutableStateOf(false)
    /** Expanded entries (show their items). */
    var expanded: Set<String> by mutableStateOf(emptySet())
    fun load(p: String) {
        if (project != p) { open = null; done = null; error = null; project = p }
        scope.launch { refresh(p) }
    }

    suspend fun refresh(p: String = project ?: Config.project) {
        try {
            val o = parseRoadmap(api("GET", "/api/roadmap/$p"))
            val d = parseRoadmap(api("GET", "/api/roadmap/$p?state=done"))
            if (project == p) { open = o; done = d; error = null }
        } catch (e: Throwable) {
            if (project == p) error = e.message ?: "Could not load the roadmap"
        }
    }

    /** All entries a new link may point at (open ones first), for the item picker. */
    fun choices(): List<RoadmapEntry> = open?.entries.orEmpty() + done?.entries.orEmpty()

    /** Unfolds [e] in the list it is in. */
    fun show(e: RoadmapEntry) {
        showDone = done?.entries.orEmpty().any { it.slug == e.slug }
        expanded = expanded + e.slug
    }

    suspend fun create(title: String, section: String, target: String, body: String, subPrefix: String = "") {
        val p = project ?: Config.project
        val payload = json("title" to title, "section" to section, "target" to target, "body_md" to body)
        val cleanSub = subPrefix.trim().uppercase()
        if (cleanSub.isNotEmpty()) payload["sub_prefix"] = cleanSub
        api("POST", "/api/roadmap/$p", payload)
        refresh(p)
    }

    suspend fun patch(e: RoadmapEntry, body: kotlin.js.Json) {
        val p = project ?: Config.project
        body["base_sha"] = e.sha
        api("PATCH", "/api/roadmap/$p/${e.slug}", body)
        refresh(p)
    }

    /** Shows a dropped entry in its new place at once, before the server has answered. */
    fun place(entry: RoadmapEntry, drop: Drop) {
        val d = open ?: return
        val rest = d.entries.filter { it.slug != entry.slug }.toMutableList()
        val at = rest.indexOfFirst { it.slug == drop.beside }
        if (at < 0) return
        rest.add(if (drop.before) at else at + 1, entry.inSection(drop.group))
        open = RoadmapData(d.project, d.sections, rest, d.unlinked, d.noEntry)
    }

    fun run(what: String, f: suspend () -> Unit) {
        scope.launch {
            try { f() } catch (e: Throwable) { Ui.toast("$what failed: ${e.message ?: "server refused"}") }
        }
    }
}

@Composable
fun RoadmapScreen(project: String, board: BoardState, s: SessionState.Member) {
    BacklogPrefs.sync()
    if (!Projects.roadmapEnabled(project)) {
        Div({ classes("pagehead"); style { property("gap", "12px") } }) {
            ProjectViews(Route.Roadmap)
        }
        Div({ classes("card", "empty") }) {
            Span({ classes("kind", "spec", "big-kind") }) { Icon("flag", "l") }
            P({ classes("mut") }) { Text("Roadmap is disabled for this project.") }
            Button({ classes("btn", "tonal"); onClick { Ui.go(Route.Board) } }) { Icon("view_kanban"); Text("Open board") }
        }
        return
    }
    LaunchedEffect(project, Ui.itemsCreated) { Roadmaps.load(project) }
    val canWrite = Permissions.can("ROADMAP_WRITE", project)
    val filter = Filter(BacklogPrefs.filter)
    val me = me(s)
    val isOwner = Permissions.can("ADMIN")
    val boardRows = (board as? BoardState.Ready)?.board?.rows.orEmpty().filter { it.invalid == null }
    val rowById = boardRows.associateBy { it.id }

    Div({ classes("pagehead", "boardhead"); style { property("gap", "10px") } }) {
        ProjectViews(Route.Roadmap)
        Span({ classes("grow") })
        if (canWrite) Button({ classes("btn"); onClick { newEntry() } }) { Icon("add"); Text("New entry") }
    }
    Div({ classes("row", "wrap", "chips-x"); style { property("margin", "0 0 16px") } }) {
        Div({ classes("seg", "sm", "openseg"); attr("role", "group"); attr("aria-label", "Show open or done entries") }) {
            Button({ attr("aria-pressed", (!Roadmaps.showDone).toString()); onClick { Roadmaps.showDone = false } }) {
                Text("Open")
                Roadmaps.open?.let { org.jetbrains.compose.web.dom.B({ classes("num") }) { Text(" ${it.entries.size}") } }
            }
            Button({ attr("aria-pressed", Roadmaps.showDone.toString()); onClick { Roadmaps.showDone = true } }) {
                Text("Done")
                Roadmaps.done?.let { org.jetbrains.compose.web.dom.B({ classes("num") }) { Text(" ${it.entries.size}") } }
            }
        }
        PriorityFilterChip(boardRows, filter)
        KeyFilterChip("type", "Type", boardRows.map { it.kind })
        (CORE_ENUM_TAGS + space.ditto.web.core.LocalWebPlugins.current.itemEnumTags)
            .filterNot { it.key in setOf("waiting", "difficulty", "risk", "model") }
            .forEach { spec ->
                KeyFilterChip(spec.key, spec.label, boardRows.flatMap { it.enumTags[spec.key].orEmpty() }, enumKey = spec.key)
            }
        KeyFilterChip("tag", "Tags", boardRows.flatMap { it.effectiveTags() })
        AssigneeFilterChip(boardRows, filter, me, isOwner)
    }
    val rawData = if (Roadmaps.project != project) null else if (Roadmaps.showDone) Roadmaps.done else Roadmaps.open
    val data = if (rawData == null || filter.isEmpty) {
        rawData
    } else {
        val matchedEntries = rawData.entries.mapNotNull { entry ->
            val matchedItems = entry.items.filter { ri ->
                val row = rowById[ri.id]
                if (row != null) {
                    filter.matches(row, me, isOwner)
                } else {
                    val synthetic = BoardRow(
                        id = ri.id,
                        kind = ri.kind,
                        title = ri.title,
                        state = ri.state,
                        priority = 2,
                        assignees = emptyList(),
                        area = "",
                        updated = "",
                        claim = null,
                        invalid = null,
                    )
                    filter.matches(synthetic, me, isOwner)
                }
            }
            if (matchedItems.isEmpty()) null else RoadmapEntry(
                slug = entry.slug,
                title = entry.title,
                section = entry.section,
                state = entry.state,
                target = entry.target,
                doneAt = entry.doneAt,
                sha = entry.sha,
                progress = entry.progress,
                items = matchedItems,
                invalid = entry.invalid,
                doneLinks = entry.doneLinks,
                subPrefix = entry.subPrefix,
                body = entry.body,
            )
        }
        RoadmapData(rawData.project, rawData.sections, matchedEntries, rawData.unlinked, rawData.noEntry)
    }
    val err = Roadmaps.error
    when {
        err != null && data == null -> Div({ classes("banner", "err"); attr("role", "alert") }) {
            Icon("error"); Span({ classes("grow") }) { Text("Could not load the roadmap: $err") }
            Button({ classes("btn", "txt"); onClick { Roadmaps.load(project) } }) { Icon("refresh"); Text("Try again") }
        }
        data == null -> Div({ classes("card", "empty") }) { Span({ classes("mut") }) { Text("Loading roadmap…") } }
        else -> RoadmapBody(data, Roadmaps.showDone, canWrite, filtered = !filter.isEmpty)
    }
}

/** List / Board / Roadmap: the project's three views. */
@Composable
fun ProjectViews(current: Route) {
    val roadmapOn = Projects.roadmapEnabled(Config.project)
    Div({ classes("seg", "viewseg") }) {
        A(Route.Backlog.path, { if (current == Route.Backlog) attr("aria-current", "page") }) { Icon("list"); Span({ classes("hide-c") }) { Text("List") } }
        A(Route.Board.path, { if (current == Route.Board) attr("aria-current", "page") }) { Icon("view_kanban"); Span({ classes("hide-c") }) { Text("Board") } }
        if (roadmapOn) A(Route.Roadmap.path, { if (current == Route.Roadmap) attr("aria-current", "page") }) { Icon("flag"); Span({ classes("hide-c") }) { Text("Roadmap") } }
    }
}

@Composable
private fun RoadmapBody(d: RoadmapData, doneView: Boolean, canWrite: Boolean, filtered: Boolean = false) {
    if (!doneView && (d.unlinked.isNotEmpty())) {
        val n = d.unlinked.values.sum()
        Div({ classes("notice", "rmnote") }) {
            Icon("link")
            Span({ classes("grow") }) {
                Text(if (n == 1) "1 open item names a roadmap line that is not an entry here: " else "$n open items name roadmap lines that are not entries here: ")
                Text(d.unlinked.entries.sortedByDescending { it.value }.take(6).joinToString { "“${it.key}” (${it.value})" })
                if (d.unlinked.size > 6) Text(" …")
                Text(". Create entries for them and relink the items.")
            }
        }
    }
    if (d.entries.isEmpty()) {
        Div({ classes("card", "empty") }) {
            Span({ classes("kind", "spec", "big-kind") }) { Icon("flag", "l") }
            P({ classes("mut") }) {
                Text(when {
                    filtered -> "No roadmap entry matches this filter."
                    doneView -> "Nothing on this roadmap is finished yet."
                    else -> "${Config.projectName} has no roadmap entries yet."
                })
            }
            if (!doneView && !filtered && canWrite) Button({ classes("btn"); onClick { newEntry() } }) { Icon("add"); Text("New entry") }
        }
        return
    }
    if (doneView) {
        Div({ classes("rmlist") }) { d.entries.forEach { EntryCard(it, true, d, canWrite) } }
        return
    }
    androidx.compose.runtime.key(canWrite) {
        Div({
            classes("rmlist")
            if (canWrite) ref { el -> val end = sortByDragging(el, cards = true, onDrop = ::dropEntry); onDispose { end() } }
        }) {
            d.sections.forEach { sec ->
                val es = d.entries.filter { it.section == sec }
                if (es.isEmpty()) return@forEach
                Section({ classes("rmsec") }) {
                    Header({ classes("subhead") }) {
                        Span { Text(sec.ifEmpty { "No section" }) }
                        Span({ classes("count") }) { Text(es.size.toString()) }
                    }
                    es.forEach { EntryCard(it, false, d, canWrite) }
                }
            }
        }
    }
}

@Composable
private fun EntryCard(e: RoadmapEntry, doneView: Boolean, d: RoadmapData, canWrite: Boolean) {
    val open = e.slug in Roadmaps.expanded
    val p = e.progress
    Div({ classes("card", "r20", "rmentry"); if (open) classes("open"); attr("data-slug", e.slug)
        if (!doneView && canWrite) { attr("data-drag", e.slug); attr("data-group", e.section) }
        if (canWrite) rowMenu { entryMenu(e) }
    }) {
        Div({ classes("rmtop") }) {
            Button({
                classes("rmhead"); attr("type", "button"); attr("aria-expanded", open.toString()); attr("title", if (open) "Hide items" else "Show items")
                onClick { Roadmaps.expanded = if (open) Roadmaps.expanded - e.slug else Roadmaps.expanded + e.slug }
            }) {
                Span({ classes("chev") }) { Icon("expand_more") }
                Span({ classes("rmtitle") }) { Text(e.title) }
                if (e.subPrefix.isNotEmpty()) {
                    val projKey = Projects.keyOf(d.project.ifBlank { Config.project })
                    Span({ classes("pill"); attr("title", "Epic ID prefix") }) { Text("$projKey-${e.subPrefix}") }
                }
                if (e.state == "active") Span({ classes("pill", "pri") }) { Icon("pending"); Text("Active") }
                if (e.state == "dropped") Span({ classes("pill") }) { Icon("cancel"); Text("Dropped") }
                if (e.target.isNotEmpty()) Span({ classes("pill"); attr("title", "Target") }) { Icon("flag"); Text(e.target) }
                if (doneView && e.doneAt.isNotEmpty()) {
                val doneLabel = shortDate(e.doneAt).ifEmpty { e.doneAt.take(10) }
                Span({ classes("pill", "ok") }) { Icon("check_circle"); Text("Done $doneLabel") }
            }
                if (e.invalid != null) Span({ classes("pill", "err"); attr("title", e.invalid) }) { Text("Can't read") }
            }
        }
        ProgressBar(p)
        Div({ classes("small", "mut", "rmcount") }) {
            Text(if (p.total == 0) "No items linked yet" else "${p.done} of ${p.total} done")
            val wip = (p.byState["in_progress"] ?: 0) + (p.byState["review"] ?: 0)
            if (wip > 0) Text(" · $wip in progress")
            val blocked = p.byState["blocked"] ?: 0
            if (blocked > 0) Text(" · $blocked blocked")
            if (e.state == "done" && p.open > 0) Span({ classes("warnt") }) { Text(" · finished with ${p.open} open") }
        }
        if (doneView && e.doneLinks.isNotEmpty()) Div({ classes("row", "wrap"); style { property("gap", "6px"); property("margin-top", "8px") } }) {
            e.doneLinks.take(8).forEach { l ->
                val safeHref = Sanitize.safeUrl(l.url, allowRelative = false, allowFragment = false) ?: return@forEach
                A(safeHref, { classes("chip"); attr("target", "_blank"); attr("rel", "noopener noreferrer"); attr("title", safeHref) }) {
                    Icon(if (l.type == "pr") "merge" else "commit", "s")
                    Span({ classes("mono") }) { Text(shortLinkLabel(l)) }
                }
            }
        }
        if (open && e.description.isNotEmpty()) {
            Div({ classes("rmbody") }) { Md(remember(e.description) { Markdown.toHtml(e.description) }) }
        }
        if (open) Div({ classes("ilist", "rmitems") }) {
            if (e.items.isEmpty()) P({ classes("small", "mut"); style { property("margin", "6px 12px") } }) {
                Text("Link items from an item's Roadmap field, or with task_set_fields roadmap=${e.slug}.")
            }
            e.items.forEach { it ->
                // Items of this project open as the modal; items of other projects open on their own page.
                val here = it.project.isEmpty() || it.project == Config.project
                val href = if (here) Route.Item(it.id).path else withBasePath("/p/${it.project}/items/${it.id}")
                Div({
                    classes("it", "rowlink"); attr("data-row", it.id)
                    onClick { ev -> if (ev.button.toInt() == 0 && (ev.target as? org.w3c.dom.Element)?.closest("a") == null) { if (here) Ui.openItem(it.id) else Ui.navigate(href) } }
                }) {
                    StateIcon(it.state)
                    Div({ classes("ttl") }) {
                        A(href, { classes("t"); onClick { ev -> if (here && !ev.ctrlKey && !ev.metaKey && ev.button.toInt() == 0) { ev.preventDefault(); Ui.openItem(it.id) } } }) { Text(it.title) }
                    }
                    Div({ classes("side", "key") }) {
                        if (!it.approved) UnapprovedPill()
                        it.links.take(3).forEach { l ->
                            val safeHref = Sanitize.safeUrl(l.url, allowRelative = false, allowFragment = false) ?: return@forEach
                            A(safeHref, { classes("chip"); attr("target", "_blank"); attr("rel", "noopener noreferrer"); attr("title", safeHref) }) {
                                Icon(if (l.type == "pr") "merge" else "commit", "s")
                                Text(shortLinkLabel(l))
                            }
                        }
                        Text(it.id)
                    }
                }
            }
        }
    }
}

/** Segmented bar: done, in progress (incl. review), blocked, the rest. */
@Composable
private fun ProgressBar(p: RoadmapProgress) {
    val wip = (p.byState["in_progress"] ?: 0) + (p.byState["review"] ?: 0)
    val blocked = p.byState["blocked"] ?: 0
    Div({ classes("rmbar"); attr("role", "progressbar"); attr("aria-valuemin", "0"); attr("aria-valuemax", p.total.toString()); attr("aria-valuenow", p.done.toString()) }) {
        if (p.total == 0) { I({ classes("rest") }); return@Div }
        listOf("done" to p.done, "wip" to wip, "blocked" to blocked, "rest" to (p.total - p.done - wip - blocked)).forEach { (cls, n) ->
            if (n > 0) I({ classes(cls); style { property("flex-grow", n.toString()) } })
        }
    }
}

private fun entryFields(e: RoadmapEntry?, d: RoadmapData?): List<Dlg.Field> = listOfNotNull(
    Dlg.Field("title", "Title", e?.title.orEmpty(), "Fillets and shells"),
    Dlg.Field("section", "Section", e?.section.orEmpty(), d?.sections?.filter { it.isNotEmpty() }?.take(3)?.joinToString(", ")?.let { "e.g. $it" } ?: "e.g. G3 Robust modelling",
        hint = "Entries with the same section are grouped together.", required = false),
    Dlg.Field(
        key = "sub_prefix",
        label = "Sub-ID (optional)",
        value = e?.subPrefix.orEmpty(),
        placeholder = "e.g. PERF, UX",
        hint = "Short uppercase token (2–8 letters/digits, no hyphens) for epic item IDs like ${Projects.keyOf(d?.project?.ifBlank { Config.project } ?: Config.project)}-PERF-1.",
        required = false,
        mono = true,
    ),
    Dlg.Field("target", "Target", e?.target.orEmpty(), "Version or date, e.g. 0.9", required = false),
    Dlg.Field("body", "What it delivers", e?.description.orEmpty(), "What this delivers, in plain words. Done when …", multiline = true, markdown = true, wide = true, required = false),
)

private fun newEntry() {
    Dlg.form("New roadmap entry", entryFields(null, Roadmaps.open), "Create", okIcon = "add") { v ->
        Roadmaps.create(
            v["title"].orEmpty(),
            v["section"].orEmpty(),
            v["target"].orEmpty(),
            v["body"].orEmpty(),
            v["sub_prefix"].orEmpty(),
        )
        Ui.toast("Added to the roadmap")
    }
}

private fun editEntry(e: RoadmapEntry, d: RoadmapData) {
    // An unknown description must not be offered as an empty one: saving would wipe it.
    val fields = entryFields(e, d).filter { it.key != "body" || e.body != null }
    Dlg.form("Edit roadmap entry", fields, "Save") { v ->
        val body = json("title" to v["title"], "section" to v["section"], "target" to v["target"])
        body["sub_prefix"] = v["sub_prefix"].orEmpty().trim().uppercase()
        val description = v["body"]
        if (description != null && description != e.description) body["body_md"] = e.bodyWith(description)
        Roadmaps.patch(e, body)
    }
}

/** Saves a drag. A place in another section moves the entry to that section. */
private fun dropEntry(drop: Drop) {
    val entry = Roadmaps.open?.entries?.firstOrNull { it.slug == drop.moved } ?: return
    val body = json((if (drop.before) "rank_before" else "rank_after") to drop.beside)
    if (drop.group != entry.section) body["section"] = drop.group
    Roadmaps.place(entry, drop)
    Roadmaps.run("Move") {
        try { Roadmaps.patch(entry, body) } catch (e: Throwable) { Roadmaps.refresh(); throw e }
    }
}

private fun entryMenu(e: RoadmapEntry): List<space.ditto.web.ui.MenuItem> {
    val d = (if (e.state == "done" || e.state == "dropped") Roadmaps.done else Roadmaps.open) ?: return emptyList()
    val items = mutableListOf(space.ditto.web.ui.MenuItem("edit", "Edit") { editEntry(e, d) })
    fun state(icon: String, label: String, st: String) = space.ditto.web.ui.MenuItem(icon, label) {
        Roadmaps.run(label) { Roadmaps.patch(e, json("state" to st)); Ui.toast("${e.title}: $label") }
    }
    when (e.state) {
        "planned" -> items += state("pending", "Mark active", "active")
        "active" -> items += state("radio_button_unchecked", "Back to planned", "planned")
        else -> items += state("refresh", "Reopen", "planned")
    }
    if (e.state != "done") items += state("check_circle", "Mark done", "done")
    if (e.state != "dropped") items += space.ditto.web.ui.MenuItem("cancel", "Drop", danger = true) {
        Dlg.confirm("Drop “${e.title}”?", "It leaves the roadmap. Its items stay as they are.", "Drop") {
            Roadmaps.patch(e, json("state" to "dropped"))
        }
    }
    return items
}

/** Item detail: the Roadmap field as a picker of this project's entries. */
@Composable
fun ItemRoadmapField(item: Item, inModal: Boolean = false) {
    val data = LocalData.current
    val canWrite = Permissions.can("ITEMS_WRITE", item.project.ifBlank { Config.project })
    val project = item.project.ifBlank { Config.project }
    // [Roadmaps] holds the open project's entries, which the page under the item may be showing.
    var others by remember(project) { mutableStateOf(emptyList<RoadmapEntry>()) }
    LaunchedEffect(project, Config.project) {
        if (project != Config.project) others = try {
            parseRoadmap(api("GET", "/api/roadmap/$project")).entries + parseRoadmap(api("GET", "/api/roadmap/$project?state=done")).entries
        } catch (_: Throwable) { emptyList() }
        else if (Roadmaps.project != project) Roadmaps.load(project)
    }
    val entries = if (project != Config.project) others else if (Roadmaps.project == project) Roadmaps.choices() else emptyList()
    val cur = item.roadmap?.trim().orEmpty()
    val known = entries.firstOrNull { it.slug == cur }?.title
    if (canWrite) {
        Button({ classes("inp", "pick"); attr("title", "Link to a roadmap entry"); attr("aria-haspopup", "dialog"); attr("data-opens-dialog", ""); onClick { pickRoadmap(item, project, entries, data, inModal) } }) {
            Icon("flag", "s")
            Span({ classes("grow", "ell"); if (cur.isEmpty()) classes("mut") }) { Text(if (cur.isEmpty()) "None" else known ?: "$cur (not an entry)") }
            Icon("expand_more", "s")
        }
    } else {
        Div({ classes("row"); style { property("gap", "6px"); property("align-items", "center") } }) {
            Icon("flag", "s")
            Span({ classes("ell"); if (cur.isEmpty()) classes("mut") }) { Text(if (cur.isEmpty()) "None" else known ?: "$cur (not an entry)") }
        }
    }
}

private fun pickRoadmap(item: Item, project: String, entries: List<RoadmapEntry>, data: DataSource, inModal: Boolean) {
    val es = entries.filter { it.state != "dropped" }
    if (es.isEmpty()) {
        Dlg.confirm("No roadmap entries", "${Projects.byId(project)?.name ?: project} has no roadmap entries yet. Open the roadmap to add one.", "Open roadmap", danger = false) {
            Ui.navigate("/p/$project/roadmap")
        }
        return
    }
    val projKey = Projects.keyOf(project)
    val opts = listOf("" to "None") + es.map {
        val tagPart = if (it.subPrefix.isNotEmpty()) " ($projKey-${it.subPrefix})" else ""
        val donePart = if (it.state == "done") " (done)" else ""
        it.slug to "${it.title}$tagPart$donePart"
    }
    val cur = item.roadmap?.trim().orEmpty().takeIf { s -> opts.any { it.first == s } } ?: ""
    Dlg.form("Roadmap entry for ${item.id}", listOf(Dlg.Field("slug", "Entry", cur, options = opts, required = false,)), "Save") { v ->
        val chosenSlug = v["slug"].orEmpty().trim()
        api("PATCH", "/api/items/${ItemHome.of(item.id)}/${item.id}", json("roadmap" to chosenSlug))
        reloadItemData(item.id)
        if (Roadmaps.project == Config.project) Roadmaps.refresh()
        val chosenEntry = es.firstOrNull { it.slug == chosenSlug }
        val sub = chosenEntry?.subPrefix?.trim()?.uppercase().orEmpty()
        if (sub.isNotEmpty() && Permissions.can("ITEMS_PREFIX_WRITE", item.project.ifBlank { Config.project })) {
            val targetPrefix = "$projKey-$sub"
            val alreadyMatches = Regex("^${Regex.escape(targetPrefix)}-\\d+$", RegexOption.IGNORE_CASE).matches(item.id)
            if (!alreadyMatches) {
                Dlg.confirm(
                    title = "Migrate ${item.id} to $projKey-$sub?",
                    body = "${item.id} will be reassigned to the next $projKey-$sub number. ${item.id} will stay as a permanent proxy ID and seamlessly redirect to the new one everywhere.",
                    ok = "Migrate ID",
                    danger = false,
                ) {
                    val newId = data.migrateItem(item.id, chosenSlug)
                    if (newId != item.id) {
                        Ui.replaceItemId(item.id, newId, inModal)
                        Ui.toast("Migrated ${item.id} → $newId")
                    }
                    if (Roadmaps.project == Config.project) Roadmaps.refresh()
                }
            }
        }
    }
}
