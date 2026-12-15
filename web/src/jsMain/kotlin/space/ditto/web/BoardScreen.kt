package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.localStorage
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.B
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Footer
import org.jetbrains.compose.web.dom.Header
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Section
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import space.ditto.web.ui.Avatars
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.Prio
import space.ditto.web.ui.StatePill
import space.ditto.web.ui.Tags

/** Sort order inside each state group or lane. Kept per browser with the filter (spec §2.12 "filters kept per user"). */
enum class Sort(val key: String, val label: String) { Priority("priority", "Priority"), Changed("changed", "Last changed") }

/** Backlog view state, remembered per project in this browser. */
object BacklogPrefs {
    private val k get() = "ds-backlog-${Config.project}"
    var filter: String by mutableStateOf(localStorage.getItem("$k-filter") ?: "")
        private set
    var sort: Sort by mutableStateOf(Sort.entries.firstOrNull { it.key == localStorage.getItem("$k-sort") } ?: Sort.Priority)
        private set
    fun setFilter(v: String) { filter = v; localStorage.setItem("$k-filter", v) }
    fun setSort(v: Sort) { sort = v; localStorage.setItem("$k-sort", v.key) }
}

/** Backlog list (state groups as cards) and board (lanes), both from the one board doc. */
@Composable
fun BoardScreen(board: BoardState, route: Route, s: SessionState.Member) {
    val listView = route == Route.Backlog
    val data = LocalData.current
    val filter = Filter(BacklogPrefs.filter)
    val me = me(s)
    val rows = (board as? BoardState.Ready)?.board?.rows.orEmpty()
    val shown = rows.filter { it.invalid != null && filter.isEmpty || it.invalid == null && filter.matches(it, me) }

    Div({ classes("pagehead"); style { property("gap", "10px") } }) {
        Div({ classes("seg") }) {
            A(Route.Backlog.hash, { if (listView) attr("aria-current", "page") }) { Icon("list"); Text("List") }
            A(Route.Board.hash, { if (!listView) attr("aria-current", "page") }) { Icon("view_kanban"); Text("Board") }
        }
        FilterInput()
        Span({ classes("grow", "hide-c") })
        data.note?.let { Span({ classes("pill", "ter"); attr("title", "The backend does not serve this project's board yet") }) { Icon("bolt"); Text(it) } }
        SortMenu()
    }
    if (board is BoardState.Ready) FilterChips(board.board, rows, filter)
    when (board) {
        BoardState.Loading -> Div({ classes("card", "empty") }) { Span({ classes("mut") }) { Text("Loading board…") } }
        is BoardState.Error -> Div({ classes("banner", "err"); attr("role", "alert") }) {
            Icon("error", fill = true)
            Span({ classes("grow") }) { Text(if (board.code == "permission-denied") "This account can't read the board." else "Board unavailable: ${board.message}") }
        }
        is BoardState.Ready -> if (listView) ListView(shown, filter) else LanesView(shown, board.board.doneCount)
    }
}

@Composable
private fun FilterInput() {
    Div({ classes("inp", "finp") }) {
        Icon("search")
        Input(InputType.Search) {
            id("backlog-filter"); placeholder("Filter: priority:P0..P1 model:opus tag:fillet")
            attr("autocomplete", "off"); attr("spellcheck", "false"); attr("aria-label", "Filter the backlog")
            value(BacklogPrefs.filter)
            onInput { BacklogPrefs.setFilter(it.value) }
            onKeyDown { if (it.key == "Escape" && BacklogPrefs.filter.isNotEmpty()) { it.stopPropagation(); BacklogPrefs.setFilter("") } }
        }
        if (BacklogPrefs.filter.isNotEmpty()) {
            Button({ classes("ib", "s"); attr("title", "Clear filter"); attr("aria-label", "Clear filter"); onClick { BacklogPrefs.setFilter("") } }) { Icon("close") }
        }
    }
}

@Composable
private fun SortMenu() {
    var open by remember { mutableStateOf(false) }
    Div({ classes("anchor") }) {
        Button({ classes("chip"); attr("aria-haspopup", "menu"); attr("title", "Sort"); onClick { open = !open } }) {
            Icon("filter_list"); Span({ classes("hide-c") }) { Text(BacklogPrefs.sort.label) }; Icon("expand_more")
        }
        if (open) {
            Div({ classes("scrim-clear"); onClick { open = false } })
            Div({ classes("pop", "sheet"); attr("role", "menu"); style { property("right", "0"); property("top", "40px"); property("width", "220px") } }) {
                Div({ classes("mh") }) { Text("Sort") }
                Sort.entries.forEach { o ->
                    Div({
                        classes("mi"); if (o == BacklogPrefs.sort) classes("on"); attr("role", "menuitemradio")
                        onClick { BacklogPrefs.setSort(o); open = false }
                    }) {
                        Span({ classes("grow") }) { Text(o.label) }
                        if (o == BacklogPrefs.sort) Icon("check")
                    }
                }
            }
        }
    }
}

/** Priority strip with counts (doubles as a filter), then quick chips and per-key menus (spec §2.12). */
@Composable
private fun FilterChips(board: Board, rows: List<BoardRow>, filter: Filter) {
    val ok = rows.filter { it.invalid == null }
    Div({ classes("row", "wrap", "chips-x"); style { property("margin", "0 4px 14px"); property("gap", "6px") } }) {
        Div({ classes("seg", "sm", "pstrip"); attr("role", "group"); attr("aria-label", "Priority") }) {
            (0..4).forEach { p ->
                val n = ok.count { it.priority == p }
                if (n == 0 && p == 4) return@forEach
                val term = "priority:P$p"
                Button({
                    attr("aria-pressed", filter.has(term).toString()); attr("title", "P$p ${PRIO_NAME[p]}")
                    onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle(term)) }
                }) { Prio(p); Span({ classes("num", "mut") }) { Text(n.toString()) } }
            }
        }
        Span({ classes("chip", "static"); attr("title", "Open items on the board · done items") }) {
            Text("Open "); B({ classes("num") }) { Text(ok.size.toString()) }
            Span({ classes("mut") }) { Text(" · done ") }; B({ classes("num", "mut") }) { Text(board.doneCount.toString()) }
        }
        ToggleChip("assignee:me", "Assigned to me", "person")
        ToggleChip("agent:yes", "🤖 Coordinators", null)
        ToggleChip("cheap:yes", "Cheap", null)
        KeyMenu("kind", "Kind", ok.map { it.kind })
        KeyMenu("model", "Model", ok.flatMap { it.enumTags["model"].orEmpty() })
        KeyMenu("difficulty", "Difficulty", ok.flatMap { it.enumTags["difficulty"].orEmpty() })
        KeyMenu("risk", "Risk", ok.flatMap { it.enumTags["risk"].orEmpty() })
        KeyMenu("waiting", "Waiting", ok.flatMap { it.enumTags["waiting"].orEmpty() })
        KeyMenu("tag", "Tags", ok.flatMap { it.tags })
        KeyMenu("assignee", "Assignee", ok.flatMap { it.assignees }, people = true)
    }
}

@Composable
private fun ToggleChip(term: String, label: String, icon: String?) {
    val on = Filter(BacklogPrefs.filter).has(term)
    Button({ classes("chip"); attr("aria-pressed", on.toString()); onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle(term)) } }) {
        icon?.let { Icon(it) }; Text(label)
    }
}

/** A chip that opens the values of one key, with counts; picking one toggles `key:value` in the filter. */
@Composable
private fun KeyMenu(key: String, label: String, values: List<String>, people: Boolean = false) {
    if (values.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    val counts = values.groupingBy { it }.eachCount().entries.sortedWith(compareBy({ -it.value }, { it.key }))
    val f = Filter(BacklogPrefs.filter)
    val active = counts.count { f.has("$key:${it.key.lowercase()}") }
    val names = LocalPeople.current
    Div({ classes("anchor") }) {
        Button({ classes("chip"); attr("aria-pressed", (active > 0).toString()); attr("aria-haspopup", "menu"); onClick { open = !open } }) {
            Text(label); if (active > 0) B({ classes("num") }) { Text(" $active") }; Icon("expand_more")
        }
        if (open) {
            Div({ classes("scrim-clear"); onClick { open = false } })
            Div({ classes("pop", "sheet", "keymenu"); attr("role", "menu"); style { property("left", "0"); property("top", "40px"); property("width", "240px") } }) {
                counts.forEach { (v, n) ->
                    val term = "$key:${v.lowercase()}"
                    Div({
                        classes("mi"); if (f.has(term)) classes("on"); attr("role", "menuitemcheckbox")
                        onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle(term)) }
                    }) {
                        Span({ classes("grow") }) { Text(if (people) names[v]?.name ?: v else v) }
                        Span({ classes("small", "mut", "num") }) { Text(n.toString()) }
                        if (f.has(term)) Icon("check")
                    }
                }
            }
        }
    }
}

private fun sortRows(rows: List<BoardRow>): List<BoardRow> = when (BacklogPrefs.sort) {
    Sort.Priority -> rows.sortedWith(compareBy<BoardRow>({ it.priority }, { it.rank ?: "￿" }, { it.id }))
    Sort.Changed -> rows.sortedByDescending { it.updated }
}

private fun order(rows: List<BoardRow>, states: List<String>): List<BoardRow> =
    states.flatMap { st -> sortRows(rows.filter { it.state == st }) }

@Composable
private fun FocusRows(ids: List<String>) {
    DisposableEffect(ids) {
        Hotkeys.rows = ids
        if (Ui.focus > ids.lastIndex) Ui.focus = -1
        onDispose { Hotkeys.rows = emptyList() }
    }
}

@Composable
private fun ListView(rows: List<BoardRow>, filter: Filter) {
    val ordered = order(rows, LIST_ORDER)
    FocusRows(ordered.map { it.id })
    if (ordered.isEmpty()) {
        Div({ classes("card", "empty") }) {
            P({ classes("mut") }) { Text(if (filter.isEmpty) "No open items." else "Nothing matches this filter.") }
        }
        return
    }
    Div({ classes("igroups") }) {
        LIST_ORDER.forEach { st ->
            val group = ordered.filter { it.state == st }
            if (group.isEmpty()) return@forEach
            Section({ classes("igroup") }) {
                Header {
                    StatePill(st)
                    Span({ classes("small", "mut", "num") }) { Text(group.size.toString()) }
                }
                Div({ classes("ilist") }) {
                    group.forEach { r -> ItemRow(r, ordered.indexOf(r) == Ui.focus) }
                }
            }
        }
    }
}

/** Two-line row, same height for every row: title line, then id · priority · updated · tags; one right-hand meta cluster. */
@Composable
private fun ItemRow(r: BoardRow, focused: Boolean) {
    if (r.invalid != null) {
        Div({ classes("it", "bad"); attr("data-row", r.id); if (focused) classes("kf") }) {
            Span({ classes("kind", "bug") }) { Icon("error", fill = true) }
            Div({ classes("ttl") }) { Span({ classes("mono") }) { Text(r.path ?: r.id) }; Span({ classes("pill", "err") }) { Text("Can't read") } }
            Div({ classes("meta"); style { property("color", "var(--err)") } }) { Text(r.invalid) }
            Div({ classes("side") }) {
                r.path?.let { p -> Config.dataRepoUrl?.let { repo -> A("$repo/blob/main/$p", { attr("target", "_blank"); attr("rel", "noopener") }) { Text("Open file") } } }
            }
        }
        return
    }
    A(Route.Item(r.id).hash, { classes("it"); attr("data-row", r.id); if (focused) classes("kf") }) {
        KindBadge(r.kind)
        Div({ classes("ttl") }) { Span({ classes("t") }) { Text(r.title) } }
        Div({ classes("meta") }) {
            Span({ classes("key") }) { Text(r.id) }
            Prio(r.priority)
            Span({ classes("upd") }) { Text("updated ${ago(r.updated)}") }
            Span({ classes("tags") }) { Tags(r.enumTags, r.tags) }
        }
        Div({ classes("side") }) {
            r.claim?.let { Span({ classes("claim"); attr("title", "Claimed by $it") }) { Icon("lock", fill = true); Text(it) } }
            r.pr?.let { Span({ classes("cnt"); attr("title", "Pull request #$it") }) { Icon("merge", "s"); Text(it.toString()) } }
            r.issue?.let { Span({ classes("cnt"); attr("title", "GitHub issue #$it") }) { Icon("adjust", "s"); Text(it.toString()) } }
            if (r.approvals > 0) Span({ classes("cnt"); attr("title", "Approvals") }) { Text("👍${r.approvals}") }
            if (r.comments > 0) Span({ classes("cnt"); attr("title", "Comments") }) { Icon("forum", "s"); Text(r.comments.toString()) }
            Span({ classes("asg") }) { Avatars(r.assignees) }
        }
    }
}

@Composable
private fun LanesView(rows: List<BoardRow>, doneCount: Int) {
    val ordered = order(rows.filter { it.invalid == null }, LANE_ORDER)
    FocusRows(ordered.map { it.id })
    Div({ classes("board") }) {
        LANE_ORDER.forEach { st ->
            val lane = ordered.filter { it.state == st }
            Section({ classes("lane"); attr("aria-label", stateInfo(st).label) }) {
                Header {
                    StatePill(st)
                    Span({ classes("small", "mut", "num", "cnt") }) { Text(lane.size.toString()) }
                }
                lane.forEach { r ->
                    A(Route.Item(r.id).hash, { classes("tc"); attr("data-row", r.id); if (ordered.indexOf(r) == Ui.focus) classes("kf") }) {
                        Div({ classes("row") }) {
                            KindBadge(r.kind)
                            Span({ classes("key") }) { Text(r.id) }
                            Span({ classes("end") }) { Prio(r.priority, label = false) }
                        }
                        Div({ classes("ttl") }) { Text(r.title) }
                        r.claim?.let { Span({ classes("claim") }) { Icon("lock", fill = true); Text(it) } }
                        if (r.enumTags.isNotEmpty() || r.tags.isNotEmpty()) Div({ classes("tags") }) { Tags(r.enumTags, r.tags) }
                        Footer {
                            r.pr?.let { Span({ classes("row"); style { property("gap", "3px") } }) { Icon("merge", "s"); Text("#$it") } }
                            if (r.comments > 0) Span({ classes("row"); style { property("gap", "3px") } }) { Icon("forum", "s"); Text(r.comments.toString()) }
                            Span({ classes("end") }) { Avatars(r.assignees) }
                        }
                    }
                }
            }
        }
        Section({ classes("lane"); style { property("min-height", "0") }; attr("aria-label", "Done") }) {
            Header {
                StatePill("done")
                Span({ classes("small", "mut", "num", "cnt") }) { Text(doneCount.toString()) }
            }
        }
    }
}

