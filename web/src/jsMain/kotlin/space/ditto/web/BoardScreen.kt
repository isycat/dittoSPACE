package space.ditto.web

import space.ditto.web.ui.AssignButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.localStorage
import kotlinx.browser.window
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
import space.ditto.web.ui.RowKind
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.Prio
import space.ditto.web.ui.StatePill
import space.ditto.web.ui.StateSubhead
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
    /** Collapsed state groups in the list, per project (Done and Dropped start collapsed). */
    var collapsed: Set<String> by mutableStateOf(localStorage.getItem("$k-collapsed")?.split(',')?.filter { it.isNotEmpty() }?.toSet() ?: setOf("done", "dropped"))
        private set
    fun toggleGroup(st: String) { collapsed = if (st in collapsed) collapsed - st else collapsed + st; localStorage.setItem("$k-collapsed", collapsed.joinToString(",")) }
    /** Show done items instead of open ones (the Open / Done toggle). */
    var done: Boolean by mutableStateOf(false)
    private var loadedFor = Config.project
    /** Reload the saved view when the open project changed. */
    fun sync() {
        if (loadedFor == Config.project) return
        loadedFor = Config.project
        done = false
        filter = localStorage.getItem("$k-filter") ?: ""
        sort = Sort.entries.firstOrNull { it.key == localStorage.getItem("$k-sort") } ?: Sort.Priority
        collapsed = localStorage.getItem("$k-collapsed")?.split(',')?.filter { it.isNotEmpty() }?.toSet() ?: setOf("done", "dropped")
    }
}

/**
 * Done items of the open project, from GET /api/items?state=done (the board doc holds open items only). Reloaded when
 * the board changes, since that is when an item can have moved to done. [total] is the true count, rows stop at 200.
 */
object DoneItems {
    var project: String? by mutableStateOf(null); private set
    var rows: List<BoardRow> by mutableStateOf(emptyList()); private set
    var total: Int? by mutableStateOf(null); private set
    var error: String? by mutableStateOf(null); private set

    suspend fun load(project: String) {
        if (Config.demo && !Config.demoApi) { this.project = project; rows = emptyList(); total = 0; return }
        try {
            val d = api("GET", "/api/items?project=$project&state=done&q=sort:updated&limit=200")
            rows = (d.rows as Array<dynamic>).map { parseBoardRow(it) }
            total = (d.total as Number?)?.toInt() ?: rows.size
            error = null
        } catch (e: Throwable) { error = e.message ?: "unknown error"; if (this.project != project) { rows = emptyList(); total = null } }
        this.project = project
    }
}

/** Backlog list (M3 expressive segmented list by state) and board (lanes), both from the one board doc. */
@Composable
fun BoardScreen(board: BoardState, route: Route, s: SessionState.Member) {
    BacklogPrefs.sync()
    val listView = route == Route.Backlog
    val data = LocalData.current
    val filter = Filter(BacklogPrefs.filter)
    val me = me(s)
    val rows = (board as? BoardState.Ready)?.board?.rows.orEmpty()
    // Any board change may be an item moving to done: refresh the done list (a backend call, no Firestore read).
    androidx.compose.runtime.LaunchedEffect(Config.project, rows.map { it.id + it.state }.hashCode(), board is BoardState.Ready) {
        if (board is BoardState.Ready) { kotlinx.coroutines.delay(400); DoneItems.load(Config.project) }
    }
    val doneMode = BacklogPrefs.done && board is BoardState.Ready
    val doneRows = if (DoneItems.project == Config.project) DoneItems.rows else emptyList()
    val shown = if (doneMode) doneRows.filter { filter.isEmpty || filter.matches(it, me) } else rows.filter { it.invalid != null && filter.isEmpty || it.invalid == null && filter.matches(it, me) }

    Div({ classes("pagehead", "boardhead"); style { property("gap", "10px") } }) {
        ProjectViews(route)
        FilterInput()
        Span({ classes("grow", "hide-c") })
        data.note?.let { Span({ classes("pill", "ter"); attr("title", "The backend does not serve this project's board yet") }) { Icon("bolt"); Text(it) } }
        ProjectFollowers(Config.project)
        SortMenu()
    }
    if (board is BoardState.Ready) FilterChips(board.board, rows, filter)
    when (board) {
        BoardState.Loading -> Div({ classes("card", "empty") }) { Span({ classes("mut") }) { Text("Loading board…") } }
        is BoardState.Error -> Div({ classes("banner", "err"); attr("role", "alert") }) {
            Icon("error", fill = true)
            Span({ classes("grow") }) { Text(if (board.code == "permission-denied") "This account can't read the board." else "Board unavailable: ${board.message}") }
        }
        is BoardState.Ready -> when {
            doneMode && DoneItems.error != null && DoneItems.project != Config.project -> Div({ classes("banner", "err"); attr("role", "alert") }) {
                Icon("error", fill = true); Span({ classes("grow") }) { Text("Could not load done items: ${DoneItems.error}") }
            }
            doneMode && DoneItems.project != Config.project -> Div({ classes("card", "empty") }) { Span({ classes("mut") }) { Text("Loading done items…") } }
            doneMode && shown.isEmpty() -> Div({ classes("card", "empty") }) { P({ classes("mut") }) { Text(if (filter.isEmpty) "Nothing is done yet." else "No done item matches this filter.") } }
            // Done items have no lane: both views list them.
            doneMode -> {
                val t = DoneItems.total ?: 0
                if (t > DoneItems.rows.size) P({ classes("small", "mut"); style { property("margin", "0 8px 8px") } }) { Text("Showing the ${DoneItems.rows.size} most recently changed of $t done items.") }
                ListView(shown, filter, done = true)
            }
            listView -> ListView(shown, filter)
            else -> LanesView(shown, DoneItems.total.takeIf { DoneItems.project == Config.project })
        }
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
    var alignLeft by remember { mutableStateOf(false) }
    Div({ classes("anchor") }) {
        Button({
            classes("chip"); attr("aria-haspopup", "menu"); attr("aria-expanded", open.toString()); attr("title", "Sort")
            onClick { e ->
                if (!open) {
                    val rect = (e.nativeEvent.target as? org.w3c.dom.Element)?.closest("button")?.getBoundingClientRect()
                    alignLeft = rect != null && rect.right < 228.0 && rect.left + 228.0 <= window.innerWidth
                }
                open = !open
            }
        }) {
            Icon("filter_list"); Span({ classes("hide-c") }) { Text(BacklogPrefs.sort.label) }; Icon("expand_more")
        }
        if (open) {
            Div({ classes("scrim-clear"); onClick { open = false } })
            Div({
                classes("pop", "sheet", "sortmenu"); if (alignLeft) classes("align-start")
                attr("role", "menu")
            }) {
                Div({ classes("mh") }) { Text("Sort") }
                Sort.entries.forEach { o ->
                    Div({
                        classes("mi"); if (o == BacklogPrefs.sort) classes("on"); attr("role", "menuitemradio"); attr("aria-checked", (o == BacklogPrefs.sort).toString())
                        onClick { BacklogPrefs.setSort(o); open = false }
                    }) {
                        Span({ classes("grow") }) { Text(o.label) }
                        Span({ classes("mchk") }) { if (o == BacklogPrefs.sort) Icon("check") }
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
        PriorityMenu(ok, filter)
        // A real toggle (owner 21:04: the old pill only looked like a filter): which items the list shows.
        val doneN = DoneItems.total.takeIf { DoneItems.project == Config.project }
        Div({ classes("seg", "sm", "openseg"); attr("role", "group"); attr("aria-label", "Show open or done items") }) {
            Button({ attr("aria-pressed", (!BacklogPrefs.done).toString()); attr("title", "Show open items"); onClick { BacklogPrefs.done = false } }) {
                Text("Open "); B({ classes("num") }) { Text(ok.size.toString()) }
            }
            Button({ attr("aria-pressed", BacklogPrefs.done.toString()); attr("title", if (DoneItems.error != null) "Done count unavailable: ${DoneItems.error}" else "Show done items"); onClick { BacklogPrefs.done = true } }) {
                Text("Done "); B({ classes("num") }) { Text(doneN?.toString() ?: "…") }
            }
        }
        ToggleChip("assignee:me", "Assigned to me", "person")
        KeyMenu("kind", "Kind", ok.map { it.kind })
        (CORE_ENUM_TAGS + space.ditto.web.core.LocalWebPlugins.current.itemEnumTags).forEach { spec ->
            KeyMenu(spec.key, spec.label, ok.flatMap { it.enumTags[spec.key].orEmpty() })
        }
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
    var alignRight by remember { mutableStateOf(false) }
    var clampLeft by remember { mutableStateOf<Int?>(null) }
    val counts = values.groupingBy { it }.eachCount().entries.sortedWith(compareBy({ -it.value }, { it.key }))
    val f = Filter(BacklogPrefs.filter)
    val active = counts.count { f.has("$key:${it.key.lowercase()}") }
    val names = LocalPeople.current
    Div({ classes("anchor") }) {
        Button({
            classes("chip"); attr("aria-pressed", (active > 0).toString()); attr("aria-haspopup", "menu"); attr("aria-expanded", open.toString())
            onClick { e ->
                if (!open) {
                    val rect = (e.nativeEvent.target as? org.w3c.dom.Element)?.closest("button")?.getBoundingClientRect()
                    val vw = window.innerWidth.toDouble()
                    if (rect != null && rect.left + 248.0 > vw) {
                        if (rect.right >= 248.0) { alignRight = true; clampLeft = null }
                        else { alignRight = false; clampLeft = (8.0 - rect.left).toInt() }
                    } else {
                        alignRight = false; clampLeft = null
                    }
                }
                open = !open
            }
        }) {
            Text(label); if (active > 0) B({ classes("num") }) { Text(" $active") }; Icon("expand_more")
        }
        if (open) {
            Div({ classes("scrim-clear"); onClick { open = false } })
            Div({
                classes("pop", "sheet", "keymenu"); if (alignRight) classes("align-end")
                attr("role", "menu")
                clampLeft?.let { dx -> style { property("left", "${dx}px") } }
            }) {
                counts.forEach { (v, n) ->
                    val term = "$key:${v.lowercase()}"
                    Div({
                        classes("mi"); if (f.has(term)) classes("on"); attr("role", "menuitemcheckbox"); attr("aria-checked", f.has(term).toString())
                        onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle(term)) }
                    }) {
                        Span({ classes("grow") }) { Text(if (people) names[v]?.name ?: v else v) }
                        Span({ classes("small", "mut", "num") }) { Text(n.toString()) }
                        Span({ classes("mchk") }) { if (f.has(term)) Icon("check") }
                    }
                }
                if (active > 0) {
                    Div({ classes("mdiv"); attr("role", "separator") })
                    Div({
                        classes("mi", "mclear"); attr("role", "menuitem")
                        onClick {
                            var t = BacklogPrefs.filter
                            counts.filter { f.has("$key:${it.key.lowercase()}") }.forEach { t = Filter(t).toggle("$key:${it.key.lowercase()}") }
                            BacklogPrefs.setFilter(t)
                        }
                    }) {
                        Icon("close"); Span({ classes("grow") }) { Text("Clear") }
                    }
                }
            }
        }
    }
}

private fun sortRows(rows: List<BoardRow>): List<BoardRow> = when (BacklogPrefs.sort) {
    Sort.Priority -> rows.sortedWith(compareBy<BoardRow>({ it.priority }, { it.rank ?: "￿" }, { it.id }))
    Sort.Changed -> rows.sortedByDescending { parseTimestampMillis(it.updated).let { t -> if (t.isNaN()) 0.0 else t } }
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
private fun ListView(rows: List<BoardRow>, filter: Filter, done: Boolean = false) {
    // Done items: newest first, one open group.
    val ordered = if (done) rows.filter { it.state == "done" }.sortedByDescending { parseTimestampMillis(it.updated).let { t -> if (t.isNaN()) 0.0 else t } } else order(rows, LIST_ORDER)
    FocusRows(ordered.map { it.id })
    if (ordered.isEmpty()) {
        Div({ classes("card", "empty") }) {
            P({ classes("mut") }) { Text(if (filter.isEmpty) "No open items." else "Nothing matches this filter.") }
        }
        return
    }
    Div({ classes("igroups") }) {
        (LIST_ORDER + listOf("done", "dropped")).forEach { st ->
            val group = ordered.filter { it.state == st }
            if (group.isEmpty()) return@forEach
            val shut = !done && st in BacklogPrefs.collapsed
            Section({ classes("igroup"); if (shut) classes("shut") }) {
                Header({
                    classes("ghead")
                    attr("role", "button"); attr("tabindex", "0"); attr("aria-expanded", (!shut).toString())
                    attr("title", if (shut) "Show" else "Hide")
                    onClick { BacklogPrefs.toggleGroup(st) }
                    onKeyDown { e -> if (e.key == "Enter" || e.key == " ") { e.preventDefault(); BacklogPrefs.toggleGroup(st) } }
                }) {
                    StateSubhead(st, group.size)
                    Span({ classes("chev") }) { Icon("expand_more") }
                }
                Div({ classes("fold") }) {
                    Div({ classes("ilist") }) {
                        group.forEach { r -> ItemRow(r, !shut && ordered.indexOf(r) == Ui.focus) }
                    }
                }
            }
        }
    }
}

/** Two-line row, same height for every row: title line, then id · priority · updated · tags; one right-hand meta cluster. */
@Composable
private fun ItemRow(r: BoardRow, focused: Boolean) {
    val people = LocalPeople.current
    if (r.invalid != null) {
        Div({ classes("it", "bad"); attr("data-row", r.id); if (focused) classes("kf") }) {
            Span({ classes("kind", "bug") }) { Icon("error", fill = true) }
            Div({ classes("ttl") }) { Span({ classes("mono") }) { Text(r.path ?: r.id) }; Span({ classes("pill", "err") }) { Text("Can't read") } }
            Div({ classes("meta"); style { property("color", "var(--err)") } }) { Text(r.invalid) }
            Div({ classes("side") }) {
                r.path?.let { p ->
                    Config.dataRepoUrl?.let { repo ->
                        Sanitize.safeUrl("$repo/blob/main/$p", allowRelative = false, allowFragment = false)?.let { safeHref ->
                            A(safeHref, { attr("target", "_blank"); attr("rel", "noopener noreferrer") }) { Text("Open file") }
                        }
                    }
                }
            }
        }
        return
    }
    // A div, not a link: middle-click on a row starts the browser's own autoscroll (owner 16:37). The title stays a
    // real link, so middle-click or Ctrl-click on it still opens the item in a new tab.
    Div({
        classes("it", "rowlink"); attr("data-row", r.id); if (focused) classes("kf")
        onClick { e -> if (!e.ctrlKey && !e.metaKey && !e.shiftKey && !e.altKey && e.button.toInt() == 0 && (e.target as? org.w3c.dom.Element)?.closest("a, button") == null) Ui.openItem(r.id) }
    }) {
        RowKind(r.kind)
        Div({ classes("ttl") }) {
            A(Route.Item(r.id).path, { classes("t")
                onClick { e -> if (!e.ctrlKey && !e.metaKey && !e.shiftKey && !e.altKey && e.button.toInt() == 0) { e.preventDefault(); Ui.openItem(r.id) } }
            }) { Text(r.title) }
        }
        Div({ classes("meta") }) {
            Span({ classes("key") }) { Text(r.id) }
            Prio(r.priority)
            val upd = ago(r.updated)
            if (upd.isNotEmpty()) Span({ classes("upd") }) { Text("updated $upd") }
        }
        Div({ classes("side") }) {
            if (r.enumTags.isNotEmpty() || r.tags.isNotEmpty()) Span({ classes("tags") }) { Tags(r.enumTags, r.tags) }
            r.claim?.let { val cn = people[it]?.name ?: it; Span({ classes("claim"); attr("title", claimText(cn, r.claimUntil)) }) { Icon("lock", fill = true); Text(cn) } }
            r.pr?.let { Span({ classes("cnt"); attr("title", "Pull request #$it") }) { Icon("merge", "s"); Text(it.toString()) } }
            r.issue?.let { Span({ classes("cnt"); attr("title", "GitHub issue #$it") }) { Icon("adjust", "s"); Text(it.toString()) } }
            if (r.approvals > 0) Span({ classes("cnt"); attr("title", "Approvals") }) { Text("👍${r.approvals}") }
            if (r.comments > 0) Span({ classes("cnt"); attr("title", "Comments") }) { Icon("forum", "s"); Text(r.comments.toString()) }
            AssignButton(r.id, r.assignees)
        }
    }
}

@Composable
private fun LanesView(rows: List<BoardRow>, doneCount: Int?) {
    val people = LocalPeople.current
    DisposableEffect(Unit) { onDispose(settleSnap()) }
    val ordered = order(rows.filter { it.invalid == null }, LANE_ORDER)
    FocusRows(ordered.map { it.id })

    var boardEl by remember { mutableStateOf<org.w3c.dom.HTMLElement?>(null) }
    var canLeft by remember { mutableStateOf(false) }
    var canRight by remember { mutableStateOf(false) }

    val updateArrows = {
        val b = boardEl
        if (b == null) {
            canLeft = false
            canRight = false
        } else {
            canLeft = b.scrollLeft > 4.0
            canRight = b.scrollLeft + b.clientWidth < b.scrollWidth - 4.0
        }
    }

    DisposableEffect(boardEl) {
        val b = boardEl
        if (b == null) {
            canLeft = false
            canRight = false
            onDispose { }
        } else {
            val onEvent: (org.w3c.dom.events.Event) -> Unit = { updateArrows() }
            b.addEventListener("scroll", onEvent)
            b.addEventListener("scrollend", onEvent)
            window.addEventListener("resize", onEvent)
            val stopResize = observeResize(b, updateArrows)
            val raf = window.requestAnimationFrame { updateArrows() }
            onDispose {
                window.cancelAnimationFrame(raf)
                stopResize()
                b.removeEventListener("scroll", onEvent)
                b.removeEventListener("scrollend", onEvent)
                window.removeEventListener("resize", onEvent)
            }
        }
    }

    DisposableEffect(boardEl, LANE_ORDER.size, ordered.size, doneCount) {
        val raf = window.requestAnimationFrame { updateArrows() }
        onDispose { window.cancelAnimationFrame(raf) }
    }

    val scrollBoard: (Double) -> Unit = { dx ->
        boardEl?.let { b ->
            val o: dynamic = js("({})")
            o.left = dx
            o.behavior = "smooth"
            b.asDynamic().scrollBy(o)
        }
    }

    Div({ classes("boardwrap") }) {
        Div({
            classes("board")
            ref { el -> boardEl = el; onDispose { boardEl = null } }
        }) {
            LANE_ORDER.forEach { st ->
                val lane = ordered.filter { it.state == st }
                Section({ classes("lane"); attr("aria-label", stateInfo(st).label) }) {
                    Header {
                        StatePill(st)
                        Span({ classes("small", "mut", "num", "cnt") }) { Text(lane.size.toString()) }
                    }
                    lane.forEach { r ->
                        // A div, not a link: a link swallows the middle button, so autoscroll would not start on a card (owner 13:47).
                        Div({
                            classes("tc"); attr("data-row", r.id); attr("role", "link"); attr("tabindex", "0"); attr("data-href", Route.Item(r.id).path)
                            if (ordered.indexOf(r) == Ui.focus) classes("kf")
                            onClick { e -> if (e.ctrlKey || e.metaKey || e.shiftKey) Sanitize.safeWindowOpen(Route.Item(r.id).path, allowRelative = true) else Ui.openItem(r.id) }
                            onKeyDown { e -> if (e.key == "Enter") Ui.openItem(r.id) }
                        }) {
                            Div({ classes("row") }) {
                                if (r.kind != "task") KindBadge(r.kind)
                                Span({ classes("key") }) { Text(r.id) }
                                Span({ classes("end") }) { Prio(r.priority, label = false) }
                            }
                            Div({ classes("ttl") }) { Text(r.title) }
                            r.claim?.let { val cn = people[it]?.name ?: it; Span({ classes("claim"); attr("title", claimText(cn, r.claimUntil)) }) { Icon("lock", fill = true); Text(cn) } }
                            Footer({ style { property("align-items", "flex-end"); property("gap", "6px") } }) {
                                if (r.enumTags.isNotEmpty() || r.tags.isNotEmpty()) {
                                    Div({ classes("tags"); style { property("flex", "1 1 0%"); property("min-width", "0") } }) {
                                        Tags(r.enumTags, r.tags)
                                    }
                                }
                                Div({ classes("row", "end"); style { property("gap", "6px"); property("flex", "none"); property("align-items", "center") } }) {
                                    r.pr?.let { Span({ classes("row"); style { property("gap", "3px") } }) { Icon("merge", "s"); Text("#$it") } }
                                    if (r.comments > 0) Span({ classes("row"); style { property("gap", "3px") } }) { Icon("forum", "s"); Text(r.comments.toString()) }
                                    AssignButton(r.id, r.assignees)
                                }
                            }
                        }
                    }
                }
            }
            Section({ classes("lane"); style { property("min-height", "0"); property("cursor", "pointer") }; attr("aria-label", "Done"); attr("title", "Show done items")
                onClick { BacklogPrefs.done = true } }) {
                Header {
                    StatePill("done")
                    Span({ classes("small", "mut", "num", "cnt") }) { Text(doneCount?.toString() ?: "…") }
                }
            }
        }
        Div({
            classes("boardfade", "left")
            if (canLeft) classes("on")
            attr("aria-hidden", (!canLeft).toString())
        }) {
            Button({
                classes("boardarrow")
                attr("type", "button")
                attr("aria-label", "Scroll board left")
                attr("title", "Scroll left")
                if (!canLeft) attr("tabindex", "-1")
                onClick { scrollBoard(-320.0) }
            }) { Icon("chevron_left", "l") }
        }
        Div({
            classes("boardfade", "right")
            if (canRight) classes("on")
            attr("aria-hidden", (!canRight).toString())
        }) {
            Button({
                classes("boardarrow")
                attr("type", "button")
                attr("aria-label", "Scroll board right")
                attr("title", "Scroll right")
                if (!canRight) attr("tabindex", "-1")
                onClick { scrollBoard(320.0) }
            }) { Icon("chevron_right", "l") }
        }
    }
}

private fun observeResize(el: org.w3c.dom.HTMLElement, onResize: () -> Unit): () -> Unit {
    val ctor: dynamic = window.asDynamic().ResizeObserver ?: return {}
    val make: dynamic = js("(function(C, cb) { return new C(cb); })")
    val obs: dynamic = make(ctor, onResize)
    obs.observe(el)
    return { obs.disconnect() }
}


/**
 * Lane snapping that never cuts a scroll short (owner 13:47-13:48): no CSS scroll-snap (mandatory snap stops a
 * fling at the next column). The scroll runs freely; once it comes to rest, it eases to the nearest lane start.
 * Returns the cleanup.
 */
private fun settleSnap(): () -> Unit {
    var el: org.w3c.dom.HTMLElement? = null
    var timer = 0
    var settling = false
    val settle = {
        el?.let { b ->
            val lanes = b.querySelectorAll(".lane")
            val left = b.scrollLeft
            var best = left; var bestD = Double.MAX_VALUE
            for (i in 0 until lanes.length) {
                val x = (lanes.item(i) as org.w3c.dom.HTMLElement).offsetLeft.toDouble() - b.offsetLeft - b.clientLeft
                val d = kotlin.math.abs(x - left)
                if (d < bestD) { bestD = d; best = x }
            }
            val max = (b.scrollWidth - b.clientWidth).toDouble()
            val target = best.coerceIn(0.0, max)
            if (kotlin.math.abs(target - left) > 2 && left < max - 2) {
                settling = true
                val o: dynamic = js("({})"); o.left = target; o.behavior = "smooth"
                b.asDynamic().scrollTo(o)
            }
        }
    }
    val onScroll: (org.w3c.dom.events.Event) -> Unit = {
        if (!settling) { window.clearTimeout(timer); timer = window.setTimeout({ settle() }, 140) }
    }
    val onEnd: (org.w3c.dom.events.Event) -> Unit = { if (settling) settling = false else { window.clearTimeout(timer); settle() } }
    val attach = window.setTimeout({
        el = kotlinx.browser.document.querySelector(".board") as? org.w3c.dom.HTMLElement
        el?.addEventListener("scroll", onScroll)
        el?.addEventListener("scrollend", onEnd)
    }, 0)
    return {
        window.clearTimeout(attach); window.clearTimeout(timer)
        el?.removeEventListener("scroll", onScroll); el?.removeEventListener("scrollend", onEnd)
    }
}

/** Priority filter as a compact dropdown (owner 14:20): "Priority: all" or "Priority: P0, P1"; multi-select rows with icon, colour and count. */
@Composable
private fun PriorityMenu(ok: List<BoardRow>, filter: Filter) {
    var open by remember { mutableStateOf(false) }
    var alignRight by remember { mutableStateOf(false) }
    var clampLeft by remember { mutableStateOf<Int?>(null) }
    val on = (0..4).filter { filter.has("priority:P$it") }
    Div({ classes("anchor") }) {
        Button({
            classes("chip"); attr("aria-pressed", on.isNotEmpty().toString()); attr("aria-haspopup", "menu"); attr("aria-expanded", open.toString())
            onClick { e ->
                if (!open) {
                    val rect = (e.nativeEvent.target as? org.w3c.dom.Element)?.closest("button")?.getBoundingClientRect()
                    val vw = window.innerWidth.toDouble()
                    if (rect != null && rect.left + 248.0 > vw) {
                        if (rect.right >= 248.0) { alignRight = true; clampLeft = null }
                        else { alignRight = false; clampLeft = (8.0 - rect.left).toInt() }
                    } else {
                        alignRight = false; clampLeft = null
                    }
                }
                open = !open
            }
        }) {
            Text("Priority:")
            if (on.isEmpty()) {
                B { Text("all") }
            } else {
                on.forEachIndexed { idx, p ->
                    if (idx > 0) Span({ classes("mut") }) { Text(",") }
                    Prio(p)
                }
            }
            Icon("expand_more")
        }
        if (open) {
            Div({ classes("scrim-clear"); onClick { open = false } })
            Div({
                classes("pop", "sheet", "keymenu"); if (alignRight) classes("align-end")
                attr("role", "menu"); attr("aria-label", "Priority")
                clampLeft?.let { dx -> style { property("left", "${dx}px") } }
            }) {
                (0..4).forEach { p ->
                    val term = "priority:P$p"
                    val selected = filter.has(term)
                    Div({
                        classes("mi"); if (selected) classes("on"); attr("role", "menuitemcheckbox"); attr("aria-checked", selected.toString())
                        onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle(term)) }
                    }) {
                        Prio(p); Span({ classes("grow", "small", "mut") }) { Text(PRIO_NAME[p]) }
                        Span({ classes("small", "mut", "num") }) { Text(ok.count { it.priority == p }.toString()) }
                        Span({ classes("mchk") }) { if (selected) Icon("check") }
                    }
                }
                if (on.isNotEmpty()) {
                    Div({ classes("mdiv"); attr("role", "separator") })
                    Div({
                        classes("mi", "mclear"); attr("role", "menuitem")
                        onClick { var t = BacklogPrefs.filter; on.forEach { t = Filter(t).toggle("priority:P$it") }; BacklogPrefs.setFilter(t) }
                    }) {
                        Icon("close"); Span({ classes("grow") }) { Text("Clear") }
                    }
                }
            }
        }
    }
}
