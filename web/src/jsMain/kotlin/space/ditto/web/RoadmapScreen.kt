package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import space.ditto.web.ui.Icon
import space.ditto.web.ui.StateIcon
import kotlin.js.json

/**
 * Roadmap (DS-1): per project, entries grouped in sections, each linked to backlog items (their `roadmap:` field
 * holds the entry slug). Entries live in the data repo as roadmap/<project>/<slug>.md; progress is counted by the
 * backend from the items. One GET /api/roadmap/{project} per visit and after each write (no Firestore reads).
 */
/** Roadmap scope of the ditto project as a whole (backend backlog.GlobalRoadmap). */
const val GLOBAL_ROADMAP = "ditto"

class RoadmapLink(val type: String, val url: String, val label: String, val item: String = "")
class RoadmapItem(val id: String, val project: String, val title: String, val state: String, val kind: String, val links: List<RoadmapLink> = emptyList())
class RoadmapChild(val project: String, val slug: String, val title: String, val state: String)
class RoadmapProgress(val done: Int, val open: Int, val total: Int, val byState: Map<String, Int>)
class RoadmapEntry(
    val slug: String, val title: String, val section: String, val state: String, val target: String, val doneAt: String,
    val sha: String, val progress: RoadmapProgress, val items: List<RoadmapItem>, val invalid: String?,
    val parent: String, val children: List<RoadmapChild>, val doneLinks: List<RoadmapLink> = emptyList(),
    val subPrefix: String = "",
)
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
        RoadmapItem(str(it.id), str(it.project), str(it.title), str(it.state), str(it.kind), ls)
    }.orEmpty()
    val ch = (d.children as? Array<dynamic>)?.map { RoadmapChild(str(it.project), str(it.slug), str(it.title), str(it.state)) }.orEmpty()
    val dls = (d.done_links as? Array<dynamic>)?.map(::parseLink).orEmpty()
    return RoadmapEntry(str(d.slug), str(d.title), str(d.section), str(d.state), str(d.target), str(d.done_at), str(d.sha),
        RoadmapProgress((p?.done as? Int) ?: 0, (p?.open as? Int) ?: 0, (p?.total as? Int) ?: 0, bs), items, d.invalid as? String,
        str(d.parent), ch, dls, str(d.sub_prefix).trim().uppercase())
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
    /** Open entries of the whole-ditto roadmap (parent picker on project entries). */
    var global: RoadmapData? by mutableStateOf(null)
        private set

    fun loadGlobal() {
        scope.launch { try { global = parseRoadmap(api("GET", "/api/roadmap/$GLOBAL_ROADMAP")) } catch (_: Throwable) { } }
    }

    fun load(p: String) {
        if (project != p) { open = null; done = null; error = null; project = p }
        scope.launch { refresh(p) }
    }

    suspend fun refresh(p: String = project ?: Config.project) {
        try {
            val o = parseRoadmap(api("GET", "/api/roadmap/$p"))
            val d = parseRoadmap(api("GET", "/api/roadmap/$p?state=done"))
            if (project == p) { open = o; done = d; error = null }
            if (p == GLOBAL_ROADMAP) global = o
        } catch (e: Throwable) {
            if (project == p) error = e.message ?: "Could not load the roadmap"
        }
    }

    /** All entries a new link may point at (open ones first), for the item picker. */
    fun choices(): List<RoadmapEntry> = open?.entries.orEmpty() + done?.entries.orEmpty()

    fun titleOf(slug: String): String? = choices().firstOrNull { it.slug == slug }?.title

    suspend fun create(title: String, section: String, target: String, body: String, parent: String, subPrefix: String = "") {
        val p = project ?: Config.project
        val payload = json("title" to title, "section" to section, "target" to target, "body_md" to body, "parent" to parent)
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

    fun run(what: String, f: suspend () -> Unit) {
        scope.launch {
            try { f() } catch (e: Throwable) { Ui.toast("$what failed: ${e.message ?: "server refused"}") }
        }
    }
}

private val Roadmaps.isGlobal get() = project == GLOBAL_ROADMAP

@Composable
fun RoadmapScreen(project: String) {
    LaunchedEffect(project) { Roadmaps.load(project); if (project != GLOBAL_ROADMAP) Roadmaps.loadGlobal() }
    val global = project == GLOBAL_ROADMAP
    Div({ style { property("max-width", "1080px") } }) {
        Div({ classes("pagehead"); style { property("gap", "10px"); property("margin-left", "0"); property("margin-right", "0") } }) {
            if (global) H1({ style { property("margin-right", "4px") } }) {
                Text("ditto"); org.jetbrains.compose.web.dom.B({ style { property("color", "var(--pri)") } }) { Text(".") }; Text(" roadmap")
            } else ProjectViews(Route.Roadmap)
            // This project's roadmap, or the one for the ditto. project as a whole.
            Div({ classes("seg"); attr("role", "group"); attr("aria-label", "Which roadmap") }) {
                A(Route.Roadmap.path, { if (!global) attr("aria-current", "page") }) { ProjectMark(size = "xs"); Text(Config.projectName) }
                A(Route.DittoRoadmap.path, { if (global) attr("aria-current", "page") }) {
                    Icon("hub")
                    Span {
                        Text("ditto")
                        org.jetbrains.compose.web.dom.B({ style { property("color", if (global) "currentColor" else "var(--pri)") } }) { Text(".") }
                    }
                }
            }
            Div({ classes("seg"); attr("role", "group"); attr("aria-label", "Show open or done entries") }) {
                Button({ attr("aria-pressed", (!Roadmaps.showDone).toString()); onClick { Roadmaps.showDone = false } }) {
                    Text("Open"); Roadmaps.open?.let { org.jetbrains.compose.web.dom.Small { Text(it.entries.size.toString()) } }
                }
                Button({ attr("aria-pressed", Roadmaps.showDone.toString()); onClick { Roadmaps.showDone = true } }) {
                    Text("Done"); Roadmaps.done?.let { org.jetbrains.compose.web.dom.Small { Text(it.entries.size.toString()) } }
                }
            }
            Span({ classes("grow") })
            Button({ classes("btn", "tonal"); onClick { newEntry() } }) { Icon("add"); Text("New entry") }
        }
    }
    val data = if (Roadmaps.project != project) null else if (Roadmaps.showDone) Roadmaps.done else Roadmaps.open
    val err = Roadmaps.error
    when {
        err != null && data == null -> Div({ classes("banner", "err"); attr("role", "alert") }) {
            Icon("error", fill = true); Span({ classes("grow") }) { Text("Could not load the roadmap: $err") }
            Button({ classes("btn", "txt"); onClick { Roadmaps.load(project) } }) { Icon("refresh"); Text("Try again") }
        }
        data == null -> Div({ classes("card", "empty") }) { Span({ classes("mut") }) { Text("Loading roadmap…") } }
        else -> RoadmapBody(data, Roadmaps.showDone, global)
    }
}

/** List / Board / Roadmap: the project's three views. */
@Composable
fun ProjectViews(current: Route) {
    Div({ classes("seg") }) {
        A(Route.Backlog.path, { if (current == Route.Backlog) attr("aria-current", "page") }) { Icon("list"); Span({ classes("hide-c") }) { Text("List") } }
        A(Route.Board.path, { if (current == Route.Board) attr("aria-current", "page") }) { Icon("view_kanban"); Span({ classes("hide-c") }) { Text("Board") } }
        A(Route.Roadmap.path, { if (current == Route.Roadmap) attr("aria-current", "page") }) { Icon("flag"); Span({ classes("hide-c") }) { Text("Roadmap") } }
    }
}

@Composable
private fun RoadmapBody(d: RoadmapData, doneView: Boolean, global: Boolean) {
    if (!doneView && (d.unlinked.isNotEmpty())) {
        val n = d.unlinked.values.sum()
        Div({ classes("banner", "quiet", "rmnote") }) {
            Icon("link")
            Span({ classes("grow", "small") }) {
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
                    doneView -> "Nothing on this roadmap is finished yet."
                    global -> "The ditto roadmap has no entries yet. Add the big goals here; project entries can then join one."
                    else -> "${Config.projectName} has no roadmap entries yet."
                })
            }
            if (!doneView) Button({ classes("btn", "tonal"); style { property("margin-top", "14px") }; onClick { newEntry() } }) { Icon("add"); Text("New entry") }
        }
        return
    }
    if (doneView) {
        Div({ classes("rmlist") }) { d.entries.forEach { EntryCard(it, true, d) } }
        return
    }
    Div({ classes("rmlist") }) {
        d.sections.forEach { sec ->
            val es = d.entries.filter { it.section == sec }
            if (es.isEmpty()) return@forEach
            Section({ classes("rmsec") }) {
                Header({ classes("subhead") }) {
                    Span { Text(sec.ifEmpty { "No section" }) }
                    Span({ classes("count") }) { Text(es.size.toString()) }
                }
                es.forEach { EntryCard(it, false, d) }
            }
        }
    }
}

@Composable
private fun EntryCard(e: RoadmapEntry, doneView: Boolean, d: RoadmapData) {
    val open = e.slug in Roadmaps.expanded
    val p = e.progress
    Div({ classes("card", "r20", "rmentry"); if (open) classes("open"); attr("data-slug", e.slug) }) {
        Div({ classes("rmtop") }) {
            Button({
                classes("rmhead"); attr("aria-expanded", open.toString()); attr("title", if (open) "Hide items" else "Show items")
                onClick { Roadmaps.expanded = if (open) Roadmaps.expanded - e.slug else Roadmaps.expanded + e.slug }
            }) {
                Span({ classes("chev") }) { Icon("expand_more") }
                Span({ classes("rmtitle") }) { Text(e.title) }
                if (e.subPrefix.isNotEmpty() && !Roadmaps.isGlobal) {
                    val projKey = Projects.keyOf(d.project.ifBlank { Config.project })
                    Span({ classes("pill", "line", "mono"); attr("title", "Epic ID prefix") }) { Text("$projKey-${e.subPrefix}") }
                }
                if (e.state == "active") Span({ classes("pill", "pri") }) { Icon("pending", fill = true); Text("Active") }
                if (e.state == "dropped") Span({ classes("pill", "line") }) { Icon("cancel"); Text("Dropped") }
                if (e.target.isNotEmpty()) Span({ classes("pill", "line"); attr("title", "Target") }) { Icon("flag"); Text(e.target) }
                if (doneView && e.doneAt.isNotEmpty()) {
                val doneLabel = shortDate(e.doneAt).ifEmpty { e.doneAt.take(10) }
                Span({ classes("pill", "ok") }) { Icon("check_circle", fill = true); Text("Done $doneLabel") }
            }
                if (e.invalid != null) Span({ classes("pill", "err"); attr("title", e.invalid) }) { Text("Can't read") }
                if (e.parent.isNotEmpty()) A(Route.DittoRoadmap.path, { classes("pill", "ter"); attr("title", "Part of the ditto roadmap") }) {
                    Icon("hub"); Text(Roadmaps.global?.entries?.firstOrNull { it.slug == e.parent }?.title ?: e.parent)
                }
            }
            Button({ classes("ib"); attr("title", "Entry actions"); attr("aria-haspopup", "menu"); onClick { ev -> entryMenu(ev.nativeEvent, e, d) } }) { Icon("more_vert") }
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
        if (open && e.children.isNotEmpty()) Div({ classes("rmkids") }) {
            e.children.forEach { c ->
                A(withBasePath("/p/${c.project}/roadmap"), { classes("chip"); attr("title", "Project roadmap entry") }) {
                    ProjectMark(Projects.byId(c.project)?.name ?: c.project, "xs", c.project); Text(c.title)
                    if (c.state == "done") Icon("check_circle", fill = true)
                }
            }
        }
        if (open) Div({ classes("ilist", "rmitems") }) {
            if (e.items.isEmpty()) P({ classes("small", "mut"); style { property("margin", "6px 12px") } }) {
                Text(if (Roadmaps.isGlobal) "Project entries join this from their Edit dialog; items count here through them, or directly with roadmap=ditto/${e.slug}."
                    else "Link items from an item's Roadmap field, or with task_set_fields roadmap=${e.slug}.")
            }
            e.items.forEach { it ->
                // Items of this project open as the modal; items of other projects (ditto roadmap) open on their own page.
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
                    Div({ classes("side", "small", "mut", "mono", "row"); style { property("gap", "6px") } }) {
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
    if (Roadmaps.isGlobal) null else Dlg.Field(
        key = "sub_prefix",
        label = "Sub-ID (optional)",
        value = e?.subPrefix.orEmpty(),
        placeholder = "e.g. PERF, UX",
        hint = "Short uppercase token (2–8 letters/digits, no hyphens) for epic item IDs like ${Projects.keyOf(d?.project?.ifBlank { Config.project } ?: Config.project)}-PERF-1.",
        required = false,
        mono = true,
    ),
    Dlg.Field("target", "Target", e?.target.orEmpty(), "Version or date, e.g. 0.9", required = false),
    // Project entries can join a goal of the ditto roadmap as a whole.
    if (Roadmaps.isGlobal) null else Dlg.Field("parent", "Part of ditto goal", e?.parent.orEmpty(),
        options = listOf("" to "None") + Roadmaps.global?.entries.orEmpty().map { it.slug to it.title }, required = false,
        hint = if (Roadmaps.global?.entries.isNullOrEmpty()) "The ditto roadmap has no entries yet." else null),
    Dlg.Field("body", "What it delivers", "", "What this delivers, in plain words. Done when …", multiline = true, required = false),
)

private fun newEntry() {
    Dlg.form("New roadmap entry", entryFields(null, Roadmaps.open), "Create", okIcon = "add") { v ->
        Roadmaps.create(
            v["title"].orEmpty(),
            v["section"].orEmpty(),
            v["target"].orEmpty(),
            v["body"].orEmpty(),
            v["parent"].orEmpty(),
            v["sub_prefix"].orEmpty(),
        )
        Ui.toast("Added to the roadmap")
    }
}

private fun editEntry(e: RoadmapEntry, d: RoadmapData) {
    // The body isn't in the list; editing it here would wipe it, so only the short fields are edited from the list.
    Dlg.form("Edit roadmap entry", entryFields(e, d).dropLast(1), "Save") { v ->
        val body = json("title" to v["title"], "section" to v["section"], "target" to v["target"])
        if (!Roadmaps.isGlobal) {
            body["parent"] = v["parent"].orEmpty()
            body["sub_prefix"] = v["sub_prefix"].orEmpty().trim().uppercase()
        }
        Roadmaps.patch(e, body)
    }
}

private fun entryMenu(ev: org.w3c.dom.events.Event, e: RoadmapEntry, d: RoadmapData) {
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
    // Same-section neighbours for moving up and down.
    val sib = d.entries.filter { it.section == e.section }
    val i = sib.indexOfFirst { it.slug == e.slug }
    if (i > 0) items += space.ditto.web.ui.MenuItem("keyboard_arrow_up", "Move up") {
        Roadmaps.run("Move") { Roadmaps.patch(e, json("rank_before" to sib[i - 1].slug)) }
    }
    if (i >= 0 && i < sib.size - 1) items += space.ditto.web.ui.MenuItem("keyboard_arrow_down", "Move down") {
        Roadmaps.run("Move") { Roadmaps.patch(e, json("rank_after" to sib[i + 1].slug)) }
    }
    if (e.state != "dropped") items += space.ditto.web.ui.MenuItem("cancel", "Drop", danger = true) {
        Dlg.confirm("Drop “${e.title}”?", "It leaves the roadmap. Its items stay as they are.", "Drop") {
            Roadmaps.patch(e, json("state" to "dropped"))
        }
    }
    space.ditto.web.ui.openMenu(ev, items)
}

/** Item detail: the Roadmap field as a picker of this project's entries. */
@Composable
fun ItemRoadmapField(item: Item, inModal: Boolean = false) {
    val data = LocalData.current
    LaunchedEffect(Config.project) { if (Roadmaps.project != Config.project && Ui.route != Route.DittoRoadmap) Roadmaps.load(Config.project) }
    val cur = item.roadmap?.trim().orEmpty()
    LaunchedEffect(Unit) { if (Roadmaps.global == null) Roadmaps.loadGlobal() }
    val known = Roadmaps.titleOf(cur) ?: cur.removePrefix("$GLOBAL_ROADMAP/").takeIf { cur.startsWith("$GLOBAL_ROADMAP/") }
        ?.let { g -> Roadmaps.global?.entries?.firstOrNull { it.slug == g }?.title?.let { "ditto: $it" } }
    Div({ classes("row"); style { property("gap", "8px") } }) {
        Div({ classes("grow"); style { property("font-weight", "500") } }) {
            when {
                cur.isEmpty() -> Span({ classes("mut") }) { Text("None") }
                known != null -> A(if (cur.startsWith("$GLOBAL_ROADMAP/")) Route.DittoRoadmap.path else Route.Roadmap.path) { Text(known) }
                else -> { Text(cur); Span({ classes("small", "mut") }) { Text(" (not an entry)") } }
            }
        }
        Button({ classes("btn", "sm", "txt"); attr("title", "Link to a roadmap entry"); onClick { pickRoadmap(item, data, inModal) } }) { Icon("edit"); Text("Change") }
    }
}

private fun pickRoadmap(item: Item, data: DataSource, inModal: Boolean) {
    val es = (if (Roadmaps.project == Config.project) Roadmaps.choices() else emptyList()).filter { it.state != "dropped" }
    val gs = Roadmaps.global?.entries.orEmpty()
    if (es.isEmpty() && gs.isEmpty()) {
        Dlg.confirm("No roadmap entries", "${Config.projectName} has no roadmap entries yet. Open the Roadmap to add one.", "Open Roadmap", danger = false) {
            Ui.go(Route.Roadmap)
        }
        return
    }
    val projKey = Projects.keyOf(Config.project)
    val opts = listOf("" to "None") + es.map {
        val tagPart = if (it.subPrefix.isNotEmpty()) " ($projKey-${it.subPrefix})" else ""
        val donePart = if (it.state == "done") " (done)" else ""
        it.slug to "${it.title}$tagPart$donePart"
    } + gs.map { "$GLOBAL_ROADMAP/${it.slug}" to "ditto: ${it.title}" }
    val cur = item.roadmap?.trim().orEmpty().takeIf { s -> opts.any { it.first == s } } ?: ""
    Dlg.form("Roadmap entry for ${item.id}", listOf(Dlg.Field("slug", "Entry", cur, options = opts, required = false,
        hint = "Pick this project's entry when there is one; it counts toward its ditto goal too.")), "Save") { v ->
        val chosenSlug = v["slug"].orEmpty().trim()
        api("PATCH", "/api/items/${Config.project}/${item.id}", json("roadmap" to chosenSlug))
        FirestoreData.reload(item.id)
        if (Roadmaps.project == Config.project) Roadmaps.refresh()
        val chosenEntry = es.firstOrNull { it.slug == chosenSlug }
        val sub = chosenEntry?.subPrefix?.trim()?.uppercase().orEmpty()
        if (sub.isNotEmpty()) {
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
