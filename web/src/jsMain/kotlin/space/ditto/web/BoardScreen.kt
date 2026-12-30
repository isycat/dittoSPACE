package space.ditto.web

import space.ditto.web.ui.AssignButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.localStorage
import kotlinx.browser.window
import kotlin.math.abs
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.js.json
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
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.asList
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.events.MouseEvent
import space.ditto.core.TaskOrder
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.Avatars
import space.ditto.web.ui.EnumTag
import space.ditto.web.ui.FreeTag
import space.ditto.web.ui.Icon
import space.ditto.web.ui.iconPath
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.Landing
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.RowKind
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.Prio
import space.ditto.web.ui.ScrollHints
import space.ditto.web.ui.StateIcon
import space.ditto.web.ui.StatePill
import space.ditto.web.ui.StateSubhead
import space.ditto.web.ui.Tags
import space.ditto.web.ui.carryRows
import space.ditto.web.ui.focusMenuRowOnHover
import space.ditto.web.ui.handleMenuKeyDown
import space.ditto.web.ui.middleScroll
import space.ditto.web.ui.openMenu
import space.ditto.web.ui.rowMenu
import space.ditto.web.ui.sortByDragging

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
    /** Visible board columns — a user-level preference across all projects (Backlog is hidden by default). */
    private const val BOARD_COLS_KEY = "ds-board-columns"
    val ALL_BOARD_COLUMNS = listOf("inbox", "backlog", "ready", "in_progress", "review", "blocked", "done")
    val DEFAULT_BOARD_COLUMNS = setOf("inbox", "ready", "in_progress", "review", "blocked", "done")
    var boardColumns: Set<String> by mutableStateOf(loadBoardColumns())
        private set

    private fun loadBoardColumns(): Set<String> {
        val raw = localStorage.getItem(BOARD_COLS_KEY) ?: return DEFAULT_BOARD_COLUMNS
        val parsed = raw.split(',').map { it.trim() }.filter { it in ALL_BOARD_COLUMNS }.toSet()
        return parsed.ifEmpty { DEFAULT_BOARD_COLUMNS }
    }

    fun toggleBoardColumn(st: String) {
        if (st !in ALL_BOARD_COLUMNS) return
        val next = if (st in boardColumns) {
            if (boardColumns.size <= 1) return
            boardColumns - st
        } else {
            boardColumns + st
        }
        boardColumns = next
        localStorage.setItem(BOARD_COLS_KEY, ALL_BOARD_COLUMNS.filter { it in next }.joinToString(","))
    }

    fun resetBoardColumns() {
        boardColumns = DEFAULT_BOARD_COLUMNS
        localStorage.removeItem(BOARD_COLS_KEY)
    }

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

    /** Applies a deep-link `?state=` or `?filter=` query (e.g. from Overview's In progress / Blocked columns). */
    fun applyUrlFilter(stateParam: String?, filterParam: String?) {
        loadedFor = Config.project
        val st = stateParam?.trim()?.lowercase().orEmpty()
        if (st == "done") {
            done = true
            setFilter(filterParam.orEmpty())
            return
        }
        done = false
        val next = when {
            !filterParam.isNullOrBlank() -> filterParam.trim()
            st.isNotEmpty() -> "state:$st"
            else -> ""
        }
        setFilter(next)
        if (st.isNotEmpty() && st in collapsed) {
            collapsed = collapsed - st
            localStorage.setItem("$k-collapsed", collapsed.joinToString(","))
        }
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

private class BoardScrollCtrl {
    var canLeft by mutableStateOf(false)
    var canRight by mutableStateOf(false)
    var scroll: (Int) -> Unit = {}
}

/** Backlog list (M3 expressive segmented list by state) and board (lanes), both from the one board doc. */
@Composable
fun BoardScreen(board: BoardState, route: Route, s: SessionState.Member) {
    BacklogPrefs.sync()
    val listView = route == Route.Backlog
    val boardScroll = remember { BoardScrollCtrl() }
    val data = LocalData.current
    val filter = Filter(BacklogPrefs.filter)
    val me = me(s)
    val isOwner = Permissions.can("ADMIN")
    val rows = Moves.shown((board as? BoardState.Ready)?.board?.rows.orEmpty())
    // Any board change may be an item moving to done: refresh the done list (a backend call, no Firestore read).
    androidx.compose.runtime.LaunchedEffect(Config.project, rows.map { it.id + it.state }.hashCode(), board is BoardState.Ready) {
        if (board is BoardState.Ready) { kotlinx.coroutines.delay(400); DoneItems.load(Config.project) }
    }
    val doneMode = listView && BacklogPrefs.done && board is BoardState.Ready
    val doneRows = if (DoneItems.project == Config.project) DoneItems.rows else emptyList()
    val shown = if (doneMode) doneRows.filter { filter.isEmpty || filter.matches(it, me, isOwner) } else rows.filter { it.invalid != null && filter.isEmpty || it.invalid == null && filter.matches(it, me, isOwner) }

    Div({ classes("pagehead", "boardhead"); style { property("gap", "10px") } }) {
        ProjectViews(route)
        FilterInput()
        data.note?.let { Span({ classes("pill", "ter"); attr("title", "The backend does not serve this project's board yet") }) { Icon("bolt"); Text(it) } }
        ProjectFollowers(Config.project)
        SortMenu()
    }
    FilterChips((board as? BoardState.Ready)?.board, rows, filter, listView, me, isOwner, boardScroll)
    when (board) {
        BoardState.Loading -> Div({ classes("card", "empty") }) { Span({ classes("mut") }) { Text("Loading board…") } }
        is BoardState.Error -> Div({ classes("banner", "err"); attr("role", "alert") }) {
            Icon("error")
            Span({ classes("grow") }) { Text(if (board.code == "permission-denied") "This account can't read the board." else "Board unavailable: ${board.message}") }
        }
        is BoardState.Ready -> when {
            doneMode && DoneItems.error != null && DoneItems.project != Config.project -> Div({ classes("banner", "err"); attr("role", "alert") }) {
                Icon("error"); Span({ classes("grow") }) { Text("Could not load done items: ${DoneItems.error}") }
            }
            doneMode && DoneItems.project != Config.project -> Div({ classes("card", "empty") }) { Span({ classes("mut") }) { Text("Loading done items…") } }
            doneMode && shown.isEmpty() -> Div({ classes("card", "empty") }) { P({ classes("mut") }) { Text(if (filter.isEmpty) "Nothing is done yet." else "No done item matches this filter.") } }
            // Done items have no lane: both views list them.
            doneMode -> {
                val t = DoneItems.total ?: 0
                if (t > DoneItems.rows.size) P({ classes("small", "mut"); style { property("margin", "0 8px 8px") } }) { Text("Showing the ${DoneItems.rows.size} most recently changed of $t done items.") }
                ListView(shown, filter, me, done = true)
            }
            listView -> ListView(shown, filter, me)
            else -> {
                val recentDone = doneRows
                    .filter { filter.isEmpty || filter.matches(it, me, isOwner) }
                    .sortedByDescending { parseTimestampMillis(it.completedAt.ifBlank { it.updated }).let { t -> if (t.isNaN()) 0.0 else t } }
                    .take(5)
                LanesView(shown, recentDone, DoneItems.total.takeIf { DoneItems.project == Config.project }, me, boardScroll)
            }
        }
    }
}

@Composable
private fun FilterInput() {
    Div({ classes("inp", "finp") }) {
        Icon("search")
        Input(InputType.Search) {
            id("backlog-filter"); placeholder(if (Ui.compact()) "Filter" else if (Features.ai) "Filter: priority:P0..P1 model:opus tag:login" else "Filter: priority:P0..P1 tag:login")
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
    Button({
        classes("chip", "sortbtn"); attr("aria-haspopup", "menu")
        attr("title", "Sort: ${BacklogPrefs.sort.label}"); attr("aria-label", "Sort: ${BacklogPrefs.sort.label}")
        onClick { e ->
            openMenu(e.nativeEvent, Sort.entries.map { o -> MenuItem("", o.label, checked = o == BacklogPrefs.sort) { BacklogPrefs.setSort(o) } })
        }
    }) {
        Icon("filter_list"); Span({ classes("hide-c") }) { Text(BacklogPrefs.sort.label) }; Icon("expand_more")
    }
}

/** Open/Done, Priority, Type, enum tags (waiting merged into attention), Tags, and Attention/Assignee filter. */
@Composable
private fun FilterChips(board: Board?, rows: List<BoardRow>, filter: Filter, listView: Boolean, me: String?, isOwner: Boolean, boardScroll: BoardScrollCtrl) {
    val ok = rows.filter { it.invalid == null }
    Div({ classes("row", "wrap", "chips-x"); style { property("margin", "0 0 16px") } }) {
        // On List view: a real Open/Done toggle. On Board view: read-only counts with matching width (Done is a column there).
        val doneN = DoneItems.total.takeIf { DoneItems.project == Config.project }
        if (listView) {
            Div({ classes("seg", "sm", "openseg"); attr("role", "group"); attr("aria-label", "Show open or done items") }) {
                Button({ attr("aria-pressed", (!BacklogPrefs.done).toString()); attr("title", "Show open items"); onClick { BacklogPrefs.done = false } }) {
                    Text("Open "); B({ classes("num") }) { Text(ok.size.toString()) }
                }
                Button({ attr("aria-pressed", BacklogPrefs.done.toString()); attr("title", if (DoneItems.error != null) "Done count unavailable: ${DoneItems.error}" else "Show done items"); onClick { BacklogPrefs.done = true } }) {
                    Text("Done "); B({ classes("num") }) { Text(doneN?.toString() ?: "…") }
                }
            }
        } else {
            Div({ classes("seg", "sm", "openseg", "readonly"); attr("aria-label", "${ok.size} open, ${doneN?.toString() ?: "unknown"} done") }) {
                Span({ attr("title", "${ok.size} open items") }) {
                    Text("Open "); B({ classes("num") }) { Text(ok.size.toString()) }
                }
                Span({ attr("title", if (DoneItems.error != null) "Done count unavailable: ${DoneItems.error}" else "${doneN?.toString() ?: "…"} done items") }) {
                    Text("Done "); B({ classes("num") }) { Text(doneN?.toString() ?: "…") }
                }
            }
        }
        UnapprovedChip(ok.filter { it.waits }, filter, listView)
        PriorityFilterChip(ok, filter)
        KeyFilterChip("type", "Type", ok.map { it.kind })
        (CORE_ENUM_TAGS + space.ditto.web.core.LocalWebPlugins.current.itemEnumTags)
            .filterNot { it.key in setOf("waiting", "difficulty", "risk", "model") }
            .forEach { spec ->
                KeyFilterChip(spec.key, spec.label, ok.flatMap { it.enumTags[spec.key].orEmpty() }, enumKey = spec.key)
            }
        KeyFilterChip("tag", "Tags", ok.flatMap { it.effectiveTags() })
        AssigneeFilterChip(ok, filter, me, isOwner)
        if (!listView) {
            Div({ classes("row", "boardtools") }) {
                BoardColumnsMenu()
                if (!Ui.compact() && (boardScroll.canLeft || boardScroll.canRight)) {
                    Div({ classes("row", "boardnav"); attr("role", "group"); attr("aria-label", "Scroll board columns") }) {
                        Button({
                            classes("ib")
                            attr("type", "button")
                            attr("title", if (boardScroll.canLeft) "Scroll board left" else "Already at the leftmost column")
                            attr("aria-label", "Scroll board left")
                            if (!boardScroll.canLeft) attr("disabled", "")
                            onClick { if (boardScroll.canLeft) boardScroll.scroll(-1) }
                        }) { Icon("chevron_left") }
                        Button({
                            classes("ib")
                            attr("type", "button")
                            attr("title", if (boardScroll.canRight) "Scroll board right" else "Already at the rightmost column")
                            attr("aria-label", "Scroll board right")
                            if (!boardScroll.canRight) attr("disabled", "")
                            onClick { if (boardScroll.canRight) boardScroll.scroll(1) }
                        }) { Icon("chevron_right") }
                    }
                }
            }
        }
    }
}

/** Finds everything unapproved. It is there only while there is something to find. */
@Composable
private fun UnapprovedChip(unapproved: List<BoardRow>, filter: Filter, listView: Boolean) {
    val term = "is:unapproved"
    val on = filter.has(term)
    if (unapproved.isEmpty() && !on) return
    Button({
        classes("chip"); attr("type", "button"); attr("aria-pressed", on.toString()); attr("title", "Items that nobody has approved yet")
        onClick {
            BacklogPrefs.setFilter(filter.toggle(term))
            if (on) return@onClick
            BacklogPrefs.done = false
            // The board would leave out those in a hidden column.
            if (!listView && unapproved.any { it.state !in BacklogPrefs.boardColumns }) Ui.navigate(Route.Backlog.path)
        }
    }) {
        Icon(if (on) "check" else "schedule")
        Span { Text("Unapproved") }
        B({ classes("num") }) { Text(unapproved.size.toString()) }
    }
}

@Composable
private fun BoardColumnsMenu() {
    var open by remember { mutableStateOf(false) }
    val cols = BacklogPrefs.boardColumns
    val isCustom = cols != BacklogPrefs.DEFAULT_BOARD_COLUMNS
    Div({ classes("anchor") }) {
        Button({
            classes("ib", "boardcols")
            if (open || isCustom) classes("on")
            attr("type", "button")
            attr("title", "Visible columns")
            attr("aria-label", "Visible columns")
            attr("aria-haspopup", "menu")
            attr("aria-expanded", open.toString())
            onClick { e ->
                e.stopPropagation()
                open = !open
            }
        }) { Icon("tune") }
        if (open) {
            space.ditto.web.ui.MenuScrim { open = false }
            Div({
                classes("pop", "sheet", "keymenu", "align-end")
                attr("role", "menu"); attr("tabindex", "-1")
                onKeyDown { e ->
                    val menu = e.currentTarget as? HTMLElement ?: return@onKeyDown
                    handleMenuKeyDown(e.nativeEvent as KeyboardEvent, menu, onClose = { open = false })
                }
                onMouseMove { e ->
                    val menu = e.currentTarget as? HTMLElement ?: return@onMouseMove
                    focusMenuRowOnHover(e.nativeEvent as MouseEvent, menu)
                }
                ref { el ->
                    val before = document.activeElement as? HTMLElement
                    el.focus()
                    onDispose { if (document.activeElement == null || document.activeElement === document.body) before?.focus() }
                }
            }) {
                BacklogPrefs.ALL_BOARD_COLUMNS.forEach { st ->
                    val on = st in cols
                    val locked = on && cols.size <= 1
                    Div({
                        classes("mi")
                        if (on) classes("on")
                        if (locked) classes("dis")
                        attr("role", "menuitemcheckbox")
                        attr("aria-checked", on.toString())
                        attr("tabindex", "-1")
                        if (locked) {
                            attr("aria-disabled", "true")
                            attr("title", "At least one column must stay visible")
                        }
                        onClick { if (!locked) BacklogPrefs.toggleBoardColumn(st) }
                    }) {
                        StateIcon(st)
                        Span({ classes("grow") }) { Text(stateInfo(st).label) }
                        if (on) Span({ classes("mchk") }) { Icon("check") }
                    }
                }
                if (isCustom) {
                    Div({ classes("mdiv"); attr("role", "separator") })
                    Div({
                        classes("mi", "mclear")
                        attr("role", "menuitem")
                        attr("tabindex", "-1")
                        onClick { BacklogPrefs.resetBoardColumns() }
                    }) {
                        Icon("refresh")
                        Span({ classes("grow") }) { Text("Reset to default") }
                    }
                }
            }
        }
    }
}

/** A chip that opens the values of one key, with counts; picking one toggles `key:value` in the filter. */
@Composable
private fun KeyMenu(key: String, label: String, values: List<String>, enumKey: String? = null) {
    if (values.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    var alignRight by remember { mutableStateOf(false) }
    var clampLeft by remember { mutableStateOf<Int?>(null) }
    val counts = values.groupingBy { it }.eachCount().entries.sortedWith(compareBy({ -it.value }, { it.key }))
    val f = Filter(BacklogPrefs.filter)
    val active = counts.count { f.has("$key:${it.key.lowercase()}") }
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
            if (active > 0) Icon("check")
            Span { Text(label) }
            if (active > 0) B({ classes("num") }) { Text(active.toString()) }
            Icon("expand_more")
        }
        if (open) {
            space.ditto.web.ui.MenuScrim { open = false }
            Div({
                classes("pop", "sheet", "keymenu", "has-hints"); if (alignRight) classes("align-end")
                attr("role", "menu")
                clampLeft?.let { dx -> style { property("left", "${dx}px") } }
            }) {
                ScrollHints("keymenu-scroll", nav = false) {
                    counts.forEach { (v, n) ->
                        val term = "$key:${v.lowercase()}"
                        val on = f.has(term)
                        Div({
                            classes("mi"); if (on) classes("on"); attr("role", "menuitemcheckbox"); attr("aria-checked", on.toString())
                            onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle(term)) }
                        }) {
                            when {
                                key == "type" -> {
                                    KindBadge(v)
                                    Span({ classes("ell") }) { Text(v.replaceFirstChar { it.uppercase() }) }
                                }
                                key == "tag" -> FreeTag(v)
                                enumKey != null -> EnumTag(enumKey, v)
                                else -> Span({ classes("ell") }) { Text(v) }
                            }
                            Span({ classes("mi-cnt", "num") }) { Text(n.toString()) }
                            if (on) Span({ classes("mchk") }) { Icon("check") }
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
}

/** Attention filter (assignee OR waiting): always shown as a person icon, with "Me" on the first line (even with count 0). */
@Composable
private fun AssigneeMenu(ok: List<BoardRow>, filter: Filter, me: String?, isOwner: Boolean) {
    var open by remember { mutableStateOf(false) }
    var alignRight by remember { mutableStateOf(false) }
    var clampLeft by remember { mutableStateOf<Int?>(null) }
    val names = LocalPeople.current
    val meCount = ok.count { r -> Filter.matchesAttention(r, "me", me, isOwner) }
    val assignedIds = ok.flatMap { it.assignees }.map { it.lowercase() }.toSet()
    val candidateKeys = ok.flatMap { r ->
        r.assignees + r.enumTags["waiting"].orEmpty().filterNot { it.equals("none", ignoreCase = true) }
    }.filter { v ->
        me.isNullOrBlank() || !v.equals(me, ignoreCase = true)
    }.distinctBy { it.lowercase() }
    val others = candidateKeys
        .map { v -> v to ok.count { r -> Filter.matchesAttention(r, v, me, isOwner) } }
        .filter { it.second > 0 }
        .sortedWith(compareBy({ -it.second }, { it.first.lowercase() }))
    val meOn = filter.has("attention:me")
    val active = (if (meOn) 1 else 0) + others.count { filter.has("attention:${it.first.lowercase()}") }
    Div({ classes("anchor") }) {
        Button({
            classes("chip"); attr("title", "Attention (assignee or waiting)"); attr("aria-label", "Attention (assignee or waiting)"); attr("aria-pressed", (active > 0).toString()); attr("aria-haspopup", "menu"); attr("aria-expanded", open.toString())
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
            Icon("person"); if (active > 0) B({ classes("num") }) { Text("$active") }; Icon("expand_more")
        }
        if (open) {
            space.ditto.web.ui.MenuScrim { open = false }
            Div({
                classes("pop", "sheet", "keymenu", "has-hints"); if (alignRight) classes("align-end")
                attr("role", "menu")
                clampLeft?.let { dx -> style { property("left", "${dx}px") } }
            }) {
                ScrollHints("keymenu-scroll", nav = false) {
                    Div({
                        classes("mi"); if (meOn) classes("on"); attr("role", "menuitemcheckbox"); attr("aria-checked", meOn.toString())
                        onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle("attention:me")) }
                    }) {
                        Icon("person", "s")
                        Span { Text("Me") }
                        Span({ classes("mi-cnt", "num") }) { Text(meCount.toString()) }
                        if (meOn) Span({ classes("mchk") }) { Icon("check") }
                    }
                    if (others.isNotEmpty()) {
                        Div({ classes("mdiv"); attr("role", "separator") })
                        others.forEach { (v, n) ->
                            val term = "attention:${v.lowercase()}"
                            val on = filter.has(term)
                            val isPerson = v in names || v.lowercase() in assignedIds
                            val displayName = names[v]?.name ?: v
                            Div({
                                classes("mi"); if (on) classes("on"); attr("role", "menuitemcheckbox"); attr("aria-checked", on.toString())
                                onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle(term)) }
                            }) {
                                if (isPerson) {
                                    Avatar(v, "xs")
                                    Span({ classes("ell") }) { Text(displayName) }
                                } else {
                                    Span({ classes("etag", "e-waiting") }) { Text(v) }
                                }
                                Span({ classes("mi-cnt", "num") }) { Text(n.toString()) }
                                if (on) Span({ classes("mchk") }) { Icon("check") }
                            }
                        }
                    }
                    if (active > 0) {
                        Div({ classes("mdiv"); attr("role", "separator") })
                        Div({
                            classes("mi", "mclear"); attr("role", "menuitem")
                            onClick {
                                var t = BacklogPrefs.filter
                                if (meOn) t = Filter(t).toggle("attention:me")
                                others.filter { filter.has("attention:${it.first.lowercase()}") }.forEach { t = Filter(t).toggle("attention:${it.first.lowercase()}") }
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
}

private fun sortRows(rows: List<BoardRow>): List<BoardRow> = when (BacklogPrefs.sort) {
    Sort.Priority -> rows.sortedWith(compareBy<BoardRow>({ it.priority }, { TaskOrder.key(it.id, it.rank) }, { it.id }))
    Sort.Changed -> rows.sortedByDescending { parseTimestampMillis(it.updated).let { t -> if (t.isNaN()) 0.0 else t } }
}

/** Moves by hand, shown at once and kept on the screen until the board has them. */
private object Moves {
    private class Move(val state: String, val priority: Int, val rank: String?) {
        /** What the row said when the server took the move: the board has the move once the row says something else. */
        var before: String? = null
        var saved by mutableStateOf(false)
    }

    private val scope = kotlinx.coroutines.MainScope()
    private val oneByOne = Mutex()
    private var moves by mutableStateOf(emptyMap<String, Move>())
    private var prioFlashes by mutableStateOf(emptyMap<String, Pair<Int, Int>>())
    private var flashSeq = 0
    private var latest = emptyList<BoardRow>()

    fun prioFlash(id: String): Pair<Int, Int>? = prioFlashes[id]

    fun shown(rows: List<BoardRow>): List<BoardRow> {
        latest = rows
        return rows.map { r ->
            val m = moves[r.id]?.takeIf { !it.saved || it.before == r.updated } ?: return@map r
            r.copy(state = m.state, priority = m.priority, rank = m.rank)
        }
    }

    /** Moves [row] to [index] among [others], the rows that [state] shows without it. */
    fun put(row: BoardRow, state: String, others: List<BoardRow>, index: Int, data: DataSource, me: String?) {
        val priority = landingPrio(row.priority, others, index)
        val above = others.getOrNull(index - 1)?.takeIf { it.priority == priority }
        val below = others.getOrNull(index)?.takeIf { it.priority == priority }
        val byHand = BacklogPrefs.sort == Sort.Priority
        val body: dynamic = js("({})")
        if (state != row.state) body.state = state
        if (priority != row.priority) body.priority = "P$priority"
        if (byHand && below != null) body.rank_before = below.id else if (byHand && above != null) body.rank_after = above.id
        val aboveKey = above?.let { TaskOrder.key(it.id, it.rank) }
        val belowKey = below?.let { TaskOrder.key(it.id, it.rank) }
        val rank = when {
            !byHand || above == null && below == null -> row.rank
            aboveKey != null && aboveKey == belowKey -> aboveKey
            else -> TaskOrder.between(aboveKey, belowKey)
        }
        val move = Move(state, priority, rank)
        moves = moves + (row.id to move)
        if (priority != row.priority) {
            val seq = ++flashSeq
            prioFlashes = prioFlashes + (row.id to (priority to seq))
            scope.launch {
                kotlinx.coroutines.delay(950)
                if (prioFlashes[row.id]?.second == seq) prioFlashes = prioFlashes - row.id
            }
        }
        val label = stateInfo(state).label
        scope.launch {
            try {
                val savedRank = oneByOne.withLock {
                    move.before = latest.firstOrNull { it.id == row.id }?.updated
                    if (data === SampleData && state != row.state) data.setState(row.id, state, me.orEmpty())
                    data.patch(row.id, body).also { move.saved = true }
                }
                // A server from before items had a place ignores it, for example while a new version is going live.
                val misplaced = rank != row.rank && savedRank == row.rank
                when {
                    misplaced && state != row.state -> Ui.toast("${row.id} moved to $label, but its place there was not saved")
                    misplaced -> Ui.toast("The place of ${row.id} was not saved. Reload the page and try again")
                }
            } catch (t: Throwable) {
                if (moves[row.id] === move) moves = moves - row.id
                Ui.toast("Could not move ${row.id}: ${t.message ?: "the server refused"}")
            }
        }
    }
}

@Composable
private fun BoardPrio(id: String, p: Int, label: Boolean = false) {
    val flash = Moves.prioFlash(id)
    Span({ classes("prio-host") }) {
        Prio(p, label = label)
        if (flash != null) {
            key(flash.second) {
                Span({ classes("prio-pulse", "prio", "p${flash.first}"); attr("aria-hidden", "true") }) {
                    Icon(PRIO_ICON[flash.first])
                }
            }
        }
    }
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
private fun ListView(rows: List<BoardRow>, filter: Filter, me: String?, done: Boolean = false) {
    // Done items: newest first, one open group.
    val ordered = if (done) rows.filter { it.state == "done" }.sortedByDescending { parseTimestampMillis(it.updated).let { t -> if (t.isNaN()) 0.0 else t } } else order(rows, LIST_ORDER)
    val canMove = Permissions.can("ITEMS_WRITE", Config.project)
    FocusRows(ordered.map { it.id })
    if (ordered.isEmpty()) {
        Div({ classes("card", "empty") }) {
            P({ classes("mut") }) { Text(if (filter.isEmpty) "No open items." else "Nothing matches this filter.") }
        }
        return
    }
    val data = LocalData.current
    val current by rememberUpdatedState(ordered)
    Div({
        classes("igroups")
        if (!done) ref { el ->
            val end = sortByDragging(el, ordered = { BacklogPrefs.sort == Sort.Priority }) { d ->
                val row = current.firstOrNull { it.id == d.moved } ?: return@sortByDragging
                val others = current.filter { it.state == d.group && it.invalid == null && it.id != d.moved }
                val beside = others.indexOfFirst { it.id == d.beside }
                if (beside >= 0) Moves.put(row, d.group, others, if (d.before) beside else beside + 1, data, me)
            }
            onDispose { end() }
        }
    }) {
        (LIST_ORDER + listOf("done", "dropped")).forEach { st ->
            val group = ordered.filter { it.state == st }
            if (group.isEmpty()) return@forEach
            val shut = !done && st in BacklogPrefs.collapsed
            Section({ classes("igroup"); if (shut) classes("shut") }) {
                Button({
                    classes("ghead")
                    attr("type", "button")
                    attr("aria-expanded", (!shut).toString())
                    attr("title", if (shut) "Show" else "Hide")
                    onClick { BacklogPrefs.toggleGroup(st) }
                }) {
                    StateSubhead(st, group.size)
                    Span({ classes("chev") }) { Icon("expand_more") }
                }
                Div({ classes("fold") }) {
                    Div({ classes("ilist") }) {
                        group.forEach { r -> key(r.id) { ItemRow(r, !shut && ordered.indexOf(r) == Ui.focus, movable = !done && canMove) } }
                    }
                }
            }
        }
    }
}

/** What a right click or a long press on an item's row or card offers: the same as "More actions" on the item itself. */
private fun itemMenu(r: BoardRow, data: DataSource): List<MenuItem> = listOfNotNull(
    if (Permissions.can("ITEMS_WRITE", Config.project)) MenuItem("edit", "Edit") { Ui.editItem = r.id; Ui.openItem(r.id) } else null,
    MenuItem("link", "Copy link") { Hotkeys.copyLink(r.id) },
    publicSiteMenuItem(Config.project, r.id, r.isPublic, r.approved, r.state, data, kotlinx.coroutines.MainScope()),
    if (Permissions.can("ITEMS_DELETE", Config.project)) MenuItem("delete", "Delete item", danger = true, dividerBefore = true) {
        confirmDeleteItem(r.id, r.displayTitle(), data)
    } else null,
)

/** Two-line row, same height for every row: title line, then id · priority · updated · tags; one right-hand meta cluster. */
@Composable
private fun ItemRow(r: BoardRow, focused: Boolean, movable: Boolean) {
    val data = LocalData.current
    val people = LocalPeople.current
    if (r.invalid != null) {
        Div({ classes("it", "bad"); attr("data-row", r.id); if (focused) classes("kf") }) {
            Span({ classes("kind", "bug") }) { Icon("error") }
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
    val isProject = r.isProjectItem()
    val resolvedTitle = r.displayTitle()
    val projDesc = if (isProject) r.displayDescription() else ""
    val effTags = r.effectiveTags()
    // A div, not a link: middle-click on a row starts the browser's own autoscroll. The title stays a
    // real link, so middle-click or Ctrl-click on it still opens the item in a new tab.
    Div({
        classes("it", "rowlink")
        if (isProject) classes("it-project")
        attr("data-row", r.id); if (focused) classes("kf")
        if (movable) { attr("data-drag", r.id); attr("data-group", r.state) }
        rowMenu { itemMenu(r, data) }
        onClick { e -> if (!e.ctrlKey && !e.metaKey && !e.shiftKey && !e.altKey && e.button.toInt() == 0 && (e.target as? org.w3c.dom.Element)?.closest("a, button") == null) Ui.openItem(r.id) }
    }) {
        if (isProject) {
            Span({ classes("it-proj-mark") }) { ProjectMark(resolvedTitle, "xs", r.linkedProject) }
        } else {
            RowKind(r.kind)
        }
        Div({ classes("ttl") }) {
            A(Route.Item(r.id).path, { classes("t")
                onClick { e -> if (!e.ctrlKey && !e.metaKey && !e.shiftKey && !e.altKey && e.button.toInt() == 0) { e.preventDefault(); Ui.openItem(r.id) } }
            }) { Text(resolvedTitle) }
        }
        Div({ classes("meta") }) {
            if (isProject && projDesc.isNotBlank()) {
                Span({ classes("it-proj-desc", "ell"); attr("title", projDesc) }) { Text(projDesc) }
            }
            Span({ classes("key") }) { Text(r.id) }
            if (r.waits) UnapprovedPill()
            BoardPrio(r.id, r.priority, label = true)
            if (r.deadline.isNotBlank()) {
                val (dLabel, dTone) = deadlineDisplay(r.deadline)
                Span({
                    classes("pill", "due-chip")
                    if (dTone.isNotEmpty()) classes(dTone)
                    attr("title", "Deadline: ${r.deadline}")
                }) { Icon("schedule", "s"); Text(dLabel) }
            }
            val upd = ago(r.updated)
            if (upd.isNotEmpty()) Span({ classes("upd") }) { Text("updated $upd") }
        }
        Div({ classes("side") }) {
            if (r.enumTags.isNotEmpty() || effTags.isNotEmpty()) Span({ classes("tags") }) { Tags(r.enumTags, effTags) }
            r.claim?.let { val cn = people[it]?.name ?: it; Span({ classes("claim"); attr("title", claimText(cn, r.claimUntil)) }) { Icon("lock"); Text(cn) } }
            r.pr?.let { Span({ classes("cnt"); attr("title", "Pull request #$it") }) { Icon("merge", "s"); Text(it.toString()) } }
            r.issue?.let { Span({ classes("cnt"); attr("title", "GitHub issue #$it") }) { Icon("adjust", "s"); Text(it.toString()) } }
            if (r.approvals > 0) Span({ classes("cnt"); attr("title", "Approvals") }) { Text("👍${r.approvals}") }
            if (r.comments > 0) Span({ classes("cnt"); attr("title", "Comments") }) { Icon("forum", "s"); Text(r.comments.toString()) }
            if (isProject) {
                Span({ classes("tc-proj-badge") }) { Text("project") }
            } else {
                AssignButton(r.id, r.assignees)
            }
        }
    }
}

/**
 * The priority (0..4) of a row with priority [own] that lands at [index] among [others]. It changes only as far as its new
 * neighbours need, and only when the rows are sorted by priority.
 */
private fun landingPrio(own: Int, others: List<BoardRow>, index: Int): Int {
    if (BacklogPrefs.sort != Sort.Priority) return own
    val above = others.getOrNull(index - 1)?.priority ?: 0
    val below = others.getOrNull(index)?.priority ?: 4
    return own.coerceIn(minOf(above, below), maxOf(above, below))
}

private const val SLIDE_MS = 120
private const val SLIDE_EASE = "cubic-bezier(.2, 0, 0, 1)"
private const val SVG_NS = "http://www.w3.org/2000/svg"

private fun prefersReducedMotion(): Boolean =
    window.matchMedia("(prefers-reduced-motion: reduce)").matches

/** Top and height of [el] at its resting place, with any in-flight CSS translateY removed. */
private fun restingTopAndHeight(el: Element): Pair<Double, Double> {
    val box = el.getBoundingClientRect()
    val tr = window.getComputedStyle(el).transform
    var ty = 0.0
    if (tr.isNotEmpty() && tr != "none") {
        val m = js("new DOMMatrixReadOnly(tr)")
        ty = (m.m42 as? Number)?.toDouble() ?: 0.0
    }
    return (box.top - ty) to box.height
}

/** Where a card held at height [y] goes among the other cards of [lane], measured at their resting places. */
private fun landingIndex(lane: org.w3c.dom.HTMLElement, y: Double, now: Int?): Int {
    val gap = lane.querySelector(".tc-drop")?.getBoundingClientRect()
    if (now != null && gap == null) return now
    if (now != null && gap != null && y >= gap.top && y <= gap.bottom) return now
    val cards = lane.querySelectorAll(".tc:not(.carried)").asList()
    return cards.indexOfFirst {
        val (top, h) = restingTopAndHeight(it as Element)
        y < top + h / 2
    }.takeIf { it >= 0 } ?: cards.size
}

private fun boardSlideTargets(board: org.w3c.dom.HTMLElement): List<org.w3c.dom.HTMLElement> =
    board.querySelectorAll(".tc:not(.carried), .done-lane-foot").asList().mapNotNull { it as? org.w3c.dom.HTMLElement }

private fun cardContentY(el: org.w3c.dom.HTMLElement): Double? {
    val sc = (el.closest(".hintlist") ?: el.closest("[data-lane]")) as? org.w3c.dom.HTMLElement ?: return null
    return el.getBoundingClientRect().top - sc.getBoundingClientRect().top + sc.scrollTop
}

private fun captureSlidePositions(board: org.w3c.dom.HTMLElement?): Map<org.w3c.dom.HTMLElement, Double> {
    if (board == null || prefersReducedMotion()) return emptyMap()
    val out = HashMap<org.w3c.dom.HTMLElement, Double>()
    boardSlideTargets(board).forEach { el ->
        cardContentY(el)?.let { out[el] = it }
    }
    return out
}

private fun animateBoardSlide(board: org.w3c.dom.HTMLElement?, before: Map<org.w3c.dom.HTMLElement, Double>?) {
    if (board == null || before.isNullOrEmpty() || prefersReducedMotion()) return
    val candidates = before.entries.filter { (el, _) -> el.isConnected && !el.classList.contains("carried") }
    if (candidates.isEmpty()) return
    candidates.forEach { (el, _) ->
        val oldTimer = el.asDynamic().__slideTimer
        if (oldTimer != null) {
            window.clearTimeout(oldTimer as Int)
            el.asDynamic().__slideTimer = null
        }
        el.style.transition = "none"
        el.style.transform = ""
    }
    val moving = mutableListOf<Pair<org.w3c.dom.HTMLElement, Double>>()
    val still = mutableListOf<org.w3c.dom.HTMLElement>()
    candidates.forEach { (el, prevY) ->
        val newY = cardContentY(el)
        val dy = if (newY != null) prevY - newY else 0.0
        if (abs(dy) >= 0.5) moving += el to dy else still += el
    }
    still.forEach { el ->
        el.style.transition = ""
        el.classList.remove("tc-sliding")
    }
    if (moving.isEmpty()) return
    moving.forEach { (el, dy) ->
        el.style.transform = "translateY(${dy}px)"
        el.classList.add("tc-sliding")
    }
    @Suppress("UNUSED_EXPRESSION")
    board.offsetHeight
    moving.forEach { (el, _) ->
        el.style.transition = "transform ${SLIDE_MS}ms $SLIDE_EASE"
        el.style.transform = ""
        val timer = window.setTimeout({
            el.style.transition = ""
            el.classList.remove("tc-sliding")
            el.asDynamic().__slideTimer = null
        }, SLIDE_MS + 30)
        el.asDynamic().__slideTimer = timer
    }
}

private fun updateGhostPrio(ghost: org.w3c.dom.HTMLElement?, priority: Int, pulse: Boolean) {
    if (ghost == null) return
    ghost.setAttribute("data-preview-prio", "P$priority")
    val host = ghost.querySelector(".prio-host") as? org.w3c.dom.HTMLElement ?: return
    val prio = host.querySelector(".prio:not(.prio-pulse)") as? org.w3c.dom.HTMLElement ?: return
    for (p in 0..4) prio.classList.remove("p$p")
    prio.classList.add("p$priority")
    prio.setAttribute("title", "P$priority ${PRIO_NAME[priority]}")
    val pathD = iconPath(PRIO_ICON[priority])
    prio.querySelector("path")?.setAttribute("d", pathD)
    if (pulse && !prefersReducedMotion()) {
        host.querySelectorAll(".prio-pulse").asList().forEach { (it as? Element)?.remove() }
        val burst = document.createElement("span") as org.w3c.dom.HTMLElement
        burst.className = "prio-pulse prio p$priority"
        burst.setAttribute("aria-hidden", "true")
        val ico = document.createElement("span") as org.w3c.dom.HTMLElement
        ico.className = "ico"
        ico.setAttribute("aria-hidden", "true")
        val svg = document.createElementNS(SVG_NS, "svg")
        svg.setAttribute("class", "i")
        svg.setAttribute("viewBox", "0 -960 960 960")
        val path = document.createElementNS(SVG_NS, "path")
        path.setAttribute("d", pathD)
        svg.appendChild(path)
        ico.appendChild(svg)
        burst.appendChild(ico)
        host.appendChild(burst)
        window.setTimeout({ burst.remove() }, 950)
    }
}

/** Empty tinted gap of the carried card's own height where it would land. */
@Composable
private fun DropGap(height: Double) {
    Div({
        classes("tc-drop")
        attr("aria-hidden", "true")
        style { property("height", "${height}px") }
    })
}

/** Half the space between two lanes, so that a card in between is always over one. */
private const val LANE_REACH = 8.0

@Composable
private fun LanesView(rows: List<BoardRow>, recentDone: List<BoardRow>, doneCount: Int?, me: String?, boardScroll: BoardScrollCtrl) {
    val people = LocalPeople.current
    val data = LocalData.current
    val visibleCols = BacklogPrefs.boardColumns
    val visibleLanes = BacklogPrefs.ALL_BOARD_COLUMNS.filter { it != "done" && it in visibleCols }
    val showDone = "done" in visibleCols
    val ordered = order(rows.filter { it.invalid == null }, visibleLanes)
    FocusRows(ordered.map { it.id })

    var boardEl by remember { mutableStateOf<org.w3c.dom.HTMLElement?>(null) }
    var canLeft by remember { mutableStateOf(false) }
    var canRight by remember { mutableStateOf(false) }

    /** The card in the air, its height, and where it would land. */
    var carried by remember { mutableStateOf<BoardRow?>(null) }
    val canMove = Permissions.can("ITEMS_WRITE", Config.project)
    var panning by remember { mutableStateOf(false) }
    var middleScrolling by remember { mutableStateOf(false) }
    var height by remember { mutableStateOf(0.0) }
    var overLane by remember { mutableStateOf<String?>(null) }
    var overIndex by remember { mutableStateOf<Int?>(null) }
    val current by rememberUpdatedState(ordered)
    val slideRef = remember { object { var before: Map<org.w3c.dom.HTMLElement, Double>? = null } }
    val ghostRef = remember { object { var el: org.w3c.dom.HTMLElement? = null; var prio: Int? = null } }

    DisposableEffect(carried?.id, overLane, overIndex) {
        val snap = slideRef.before
        slideRef.before = null
        animateBoardSlide(boardEl, snap)
        onDispose { }
    }

    val landing = remember {
        object : Landing {
            /** Where the card came from. */
            private fun home() = current.filter { it.state == carried?.state }.indexOfFirst { it.id == carried?.id }
            private fun others(state: String) = current.filter { it.state == state && it.id != carried?.id }

            override fun ghost(el: org.w3c.dom.HTMLElement?) {
                ghostRef.el = el
                if (el == null) ghostRef.prio = null
            }

            override fun lift(row: org.w3c.dom.HTMLElement) {
                val card = current.firstOrNull { it.id == row.getAttribute("data-drag") }
                slideRef.before = captureSlidePositions(boardEl)
                carried = card
                height = row.getBoundingClientRect().height
                overLane = card?.state
                overIndex = card?.let { c -> current.filter { it.state == c.state }.indexOfFirst { it.id == c.id }.takeIf { it >= 0 } }
                ghostRef.prio = card?.priority
                card?.let { updateGhostPrio(ghostRef.el, it.priority, pulse = false) }
            }

            override fun aim(x: Double, y: Double): Boolean {
                val card = carried ?: return false
                val lane = boardEl?.querySelectorAll("[data-lane]")?.asList()?.map { it as org.w3c.dom.HTMLElement }?.firstOrNull {
                    val box = it.getBoundingClientRect()
                    x >= box.left - LANE_REACH && x < box.right + LANE_REACH && y >= box.top - LANE_REACH && y < box.bottom + LANE_REACH
                }
                val state = lane?.getAttribute("data-lane")
                val nextIndex = when {
                    lane == null || state == null -> null
                    BacklogPrefs.sort != Sort.Priority && state == card.state -> home()
                    BacklogPrefs.sort != Sort.Priority || state == "done" -> 0
                    else -> landingIndex(lane, y, overIndex.takeIf { overLane == state }).coerceAtMost(others(state).size)
                }
                if (state != overLane || nextIndex != overIndex) {
                    slideRef.before = captureSlidePositions(boardEl)
                    overLane = state
                    overIndex = nextIndex
                }
                val nextPrio = if (state != null && state != "done" && nextIndex != null) {
                    landingPrio(card.priority, others(state), nextIndex)
                } else {
                    card.priority
                }
                if (ghostRef.prio != nextPrio) {
                    val shouldPulse = ghostRef.prio != null
                    ghostRef.prio = nextPrio
                    updateGhostPrio(ghostRef.el, nextPrio, pulse = shouldPulse)
                }
                return lane != null
            }

            override fun lands() = overIndex != null && (overLane != carried?.state || overIndex != home())
            override fun mark() = boardEl?.querySelector(".tc-drop")

            override fun drop() {
                val card = carried ?: return
                val state = overLane ?: return
                Moves.put(card, state, others(state), overIndex ?: return, data, me)
            }

            override fun end() {
                slideRef.before = captureSlidePositions(boardEl)
                carried = null; overLane = null; overIndex = null
            }
        }
    }

    val updateArrows = {
        val b = boardEl
        if (b == null) {
            canLeft = false
            canRight = false
        } else {
            canLeft = b.scrollLeft > 4.0
            canRight = b.scrollLeft + b.clientWidth < b.scrollWidth - 4.0
        }
        boardScroll.canLeft = canLeft
        boardScroll.canRight = canRight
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

    // Paused while a card is carried or the user is drag-panning the board background or scrolling with the middle button.
    DisposableEffect(boardEl, carried != null, panning, middleScrolling) {
        val stop = boardEl?.takeIf { carried == null && !panning && !middleScrolling }?.let(::settleOnLanes)
        onDispose { stop?.invoke() }
    }

    DisposableEffect(boardEl) {
        val stop = boardEl?.let { b ->
            middleScroll(b, column = { it.closest(".lane")?.querySelector(".hintlist") as? org.w3c.dom.HTMLElement }) { middleScrolling = it }
        }
        onDispose { stop?.invoke() }
    }

    /** Diminishing rubber-band offset when pulling [over] px past a horizontal scroll edge. */
    fun rubberBand(over: Double, maxPull: Double = 96.0): Double {
    if (over == 0.0) return 0.0
    val a = abs(over)
    val pulled = (a * maxPull) / (a + maxPull * 1.8)
    return if (over > 0.0) pulled else -pulled
}

/** Left-click drag on empty board/column background pans horizontally (with diminishing edge overscroll + bounce-back) and vertically inside a scrollable lane. */
    DisposableEffect(boardEl) {
        val b = boardEl
        if (b == null) {
            onDispose { }
        } else {
            var armed = false
            var moved = false
            var pointerId = -1
            var startX = 0.0
            var startY = 0.0
            var startLeft = 0.0
            var laneList: org.w3c.dom.HTMLElement? = null
            var startTop = 0.0
            var overX = 0.0
            var wheelOver = 0.0
            var bounceTimer: Int? = null
            var wheelTimer: Int? = null

            fun cancelBounce() {
                bounceTimer?.let { window.clearTimeout(it); bounceTimer = null }
                wheelTimer?.let { window.clearTimeout(it); wheelTimer = null }
                b.classList.remove("overscroll-bounce")
            }

            fun setOverscroll(px: Double) {
                overX = px
                if (abs(px) > 0.25 && !prefersReducedMotion()) {
                    b.classList.add("overscrolling")
                    b.style.setProperty("--overscroll-x", "${px}px")
                } else {
                    b.classList.remove("overscrolling")
                    b.style.removeProperty("--overscroll-x")
                }
            }

            fun releaseOverscroll() {
                wheelOver = 0.0
                if (abs(overX) <= 0.5 || prefersReducedMotion()) {
                    cancelBounce()
                    setOverscroll(0.0)
                    return
                }
                overX = 0.0
                b.classList.remove("overscrolling")
                b.classList.add("overscroll-bounce")
                b.style.setProperty("--overscroll-x", "0px")
                bounceTimer?.let { window.clearTimeout(it) }
                bounceTimer = window.setTimeout({
                    bounceTimer = null
                    b.classList.remove("overscroll-bounce")
                    b.style.removeProperty("--overscroll-x")
                }, 360)
            }

            val stopPan: () -> Unit = {
                if (armed || moved) {
                    val wasMoved = moved
                    val pid = pointerId
                    armed = false
                    moved = false
                    pointerId = -1
                    laneList = null
                    if (wasMoved) {
                        panning = false
                        b.classList.remove("panning")
                        kotlinx.browser.document.body?.style?.removeProperty("user-select")
                        try { b.asDynamic().releasePointerCapture(pid) } catch (_: Throwable) {}
                        releaseOverscroll()
                        updateArrows()
                    }
                }
            }

            val onDown: (org.w3c.dom.events.Event) -> Unit = { ev ->
                val pe = ev.asDynamic()
                val ptype = pe.pointerType as? String
                val btn = (pe.button as? Number)?.toInt() ?: -1
                val target = ev.target as? Element
                if (ptype == "mouse" && btn == 0 && target != null &&
                    target.closest(".tc, [data-drag], button, a, input, textarea, select, [role='button'], [role='link'], .hint") == null
                ) {
                    cancelBounce()
                    if (abs(overX) > 0.25) setOverscroll(0.0)
                    armed = true
                    moved = false
                    pointerId = (pe.pointerId as? Number)?.toInt() ?: -1
                    startX = (pe.clientX as? Number)?.toDouble() ?: 0.0
                    startY = (pe.clientY as? Number)?.toDouble() ?: 0.0
                    startLeft = b.scrollLeft
                    val listEl = target.closest(".lane")?.querySelector(".hintlist") as? org.w3c.dom.HTMLElement
                    laneList = listEl
                    startTop = listEl?.scrollTop ?: 0.0
                }
            }

            val onMove: (org.w3c.dom.events.Event) -> Unit = { ev ->
                if (armed) {
                    val pe = ev.asDynamic()
                    if (((pe.pointerId as? Number)?.toInt() ?: -2) == pointerId) {
                        val dx = ((pe.clientX as? Number)?.toDouble() ?: startX) - startX
                        val dy = ((pe.clientY as? Number)?.toDouble() ?: startY) - startY
                        if (!moved && (abs(dx) > 4.0 || abs(dy) > 4.0)) {
                            moved = true
                            panning = true
                            b.classList.add("panning")
                            kotlinx.browser.document.body?.style?.setProperty("user-select", "none")
                            try { b.asDynamic().setPointerCapture(pointerId) } catch (_: Throwable) {}
                        }
                        if (moved) {
                            ev.preventDefault()
                            val maxLeft = maxOf(0.0, (b.scrollWidth - b.clientWidth).toDouble())
                            val desired = startLeft - dx
                            when {
                                desired < 0.0 -> {
                                    b.scrollLeft = 0.0
                                    setOverscroll(rubberBand(-desired))
                                }
                                desired > maxLeft -> {
                                    b.scrollLeft = maxLeft
                                    setOverscroll(-rubberBand(desired - maxLeft))
                                }
                                else -> {
                                    b.scrollLeft = desired
                                    if (overX != 0.0) setOverscroll(0.0)
                                }
                            }
                            laneList?.let { listEl ->
                                if (listEl.scrollHeight > listEl.clientHeight + 1) {
                                    listEl.scrollTop = startTop - dy
                                }
                            }
                        }
                    }
                }
            }

            val onUp: (org.w3c.dom.events.Event) -> Unit = { ev ->
                if (armed) {
                    val pe = ev.asDynamic()
                    if (((pe.pointerId as? Number)?.toInt() ?: -2) == pointerId) stopPan()
                }
            }

            // Horizontal trackpad / Shift+wheel overscroll at left/right edges with smooth spring bounce-back.
            val onWheel: (org.w3c.dom.events.Event) -> Unit = { ev ->
                if (!moved && !prefersReducedMotion()) {
                    val we = ev.asDynamic()
                    val dx = (we.deltaX as? Number)?.toDouble() ?: 0.0
                    val dy = (we.deltaY as? Number)?.toDouble() ?: 0.0
                    if (abs(dx) > 0.5 && abs(dx) >= abs(dy)) {
                        val maxLeft = maxOf(0.0, (b.scrollWidth - b.clientWidth).toDouble())
                        val atLeft = b.scrollLeft <= 0.5 && dx < 0.0
                        val atRight = b.scrollLeft >= maxLeft - 0.5 && dx > 0.0
                        if (atLeft || atRight || wheelOver != 0.0) {
                            cancelBounce()
                            wheelOver = (wheelOver - dx).coerceIn(-600.0, 600.0)
                            if ((b.scrollLeft <= 0.5 && wheelOver < 0.0) || (b.scrollLeft >= maxLeft - 0.5 && wheelOver > 0.0)) {
                                wheelOver = 0.0
                            }
                            setOverscroll(rubberBand(wheelOver))
                            wheelTimer = window.setTimeout({
                                wheelTimer = null
                                releaseOverscroll()
                            }, 110)
                        }
                    }
                }
            }

            // Touch horizontal swipe overscroll when dragging past the left or right edge.
            var touchActive = false
            var touchStartX = 0.0
            var touchStartY = 0.0
            var touchStartLeft = 0.0
            var touchHorizontal: Boolean? = null

            val onTouchStart: (org.w3c.dom.events.Event) -> Unit = { ev ->
                val te = ev.asDynamic()
                val touches = te.touches
                if (touches != null && (touches.length as Int) == 1 && carried == null) {
                    val t = touches[0]
                    touchActive = true
                    touchStartX = (t.clientX as Number).toDouble()
                    touchStartY = (t.clientY as Number).toDouble()
                    touchStartLeft = b.scrollLeft
                    touchHorizontal = null
                    cancelBounce()
                } else {
                    touchActive = false
                }
            }

            val onTouchMove: (org.w3c.dom.events.Event) -> Unit = { ev ->
                if (touchActive && carried == null) {
                    val te = ev.asDynamic()
                    val touches = te.touches
                    if (touches != null && (touches.length as Int) == 1) {
                        val t = touches[0]
                        val dx = (t.clientX as Number).toDouble() - touchStartX
                        val dy = (t.clientY as Number).toDouble() - touchStartY
                        if (touchHorizontal == null && (abs(dx) > 6.0 || abs(dy) > 6.0)) {
                            touchHorizontal = abs(dx) > abs(dy)
                        }
                        if (touchHorizontal == true) {
                            val maxLeft = maxOf(0.0, (b.scrollWidth - b.clientWidth).toDouble())
                            val desired = touchStartLeft - dx
                            when {
                                desired < 0.0 -> {
                                    b.scrollLeft = 0.0
                                    setOverscroll(rubberBand(-desired))
                                }
                                desired > maxLeft -> {
                                    b.scrollLeft = maxLeft
                                    setOverscroll(-rubberBand(desired - maxLeft))
                                }
                                overX != 0.0 -> setOverscroll(0.0)
                            }
                        }
                    }
                }
            }

            val onTouchEnd: (org.w3c.dom.events.Event) -> Unit = {
                if (touchActive) {
                    touchActive = false
                    touchHorizontal = null
                    if (abs(overX) > 0.25) releaseOverscroll()
                }
            }

            val passiveOpt = js("({passive:true})")
            b.addEventListener("pointerdown", onDown)
            window.addEventListener("pointermove", onMove)
            window.addEventListener("pointerup", onUp)
            window.addEventListener("pointercancel", onUp)
            b.asDynamic().addEventListener("wheel", onWheel, passiveOpt)
            b.asDynamic().addEventListener("touchstart", onTouchStart, passiveOpt)
            b.asDynamic().addEventListener("touchmove", onTouchMove, passiveOpt)
            b.asDynamic().addEventListener("touchend", onTouchEnd, passiveOpt)
            b.asDynamic().addEventListener("touchcancel", onTouchEnd, passiveOpt)
            onDispose {
                cancelBounce()
                setOverscroll(0.0)
                stopPan()
                b.removeEventListener("pointerdown", onDown)
                window.removeEventListener("pointermove", onMove)
                window.removeEventListener("pointerup", onUp)
                window.removeEventListener("pointercancel", onUp)
                b.removeEventListener("wheel", onWheel)
                b.removeEventListener("touchstart", onTouchStart)
                b.removeEventListener("touchmove", onTouchMove)
                b.removeEventListener("touchend", onTouchEnd)
                b.removeEventListener("touchcancel", onTouchEnd)
            }
        }
    }

    DisposableEffect(boardEl, visibleLanes, showDone, ordered.size, doneCount) {
        val raf = window.requestAnimationFrame { updateArrows() }
        onDispose { window.cancelAnimationFrame(raf) }
    }

    val scrollBoard: (Int) -> Unit = { dir ->
        boardEl?.let { b ->
            val targets = laneStops(b)
            val cur = b.scrollLeft
            val next = if (dir > 0) {
                targets.firstOrNull { it > cur + 8.0 } ?: targets.last()
            } else {
                targets.lastOrNull { it < cur - 8.0 } ?: 0.0
            }
            glideTo(b, next)
        }
    }
    boardScroll.scroll = scrollBoard
    DisposableEffect(Unit) {
        onDispose {
            boardScroll.canLeft = false
            boardScroll.canRight = false
            boardScroll.scroll = {}
        }
    }

    Div({ classes("boardwrap") }) {
        Div({
            classes("board")
            ref { el ->
                boardEl = el
                val end = carryRows(el, landing, card = true)
                onDispose { end(); boardEl = null }
            }
        }) {
            visibleLanes.forEach { st ->
                val lane = ordered.filter { it.state == st }
                val others = lane.filter { it.id != carried?.id }
                val gapAt = overIndex.takeIf { overLane == st }
                val gap = @Composable { carried?.let { key("gap") { DropGap(height) } } }
                Section({
                    classes("lane")
                    if (overLane == st) classes("over")
                    attr("aria-label", stateInfo(st).label)
                    attr("data-lane", st)
                }) {
                    Header {
                        StatePill(st)
                        Span({ classes("small", "mut", "num", "cnt") }) { Text(others.size.toString()) }
                    }
                    ScrollHints("lanecards", nav = false) {
                        lane.forEach { r ->
                            if (gapAt != null && others.getOrNull(gapAt)?.id == r.id) gap()
                            key(r.id) {
                                // A div, not a link: on a link the middle button opens a new tab, so middleScroll would not start on a card.
                                val isProject = r.isProjectItem()
                                val effTags = r.effectiveTags()
                                val hasFooter = isProject || r.deadline.isNotBlank() || r.enumTags.isNotEmpty() || effTags.isNotEmpty() || r.pr != null || r.comments > 0 || r.assignees.isNotEmpty()
                                Div({
                                    classes("tc")
                                    if (isProject) classes("tc-project")
                                    attr("data-row", r.id)
                                    attr("role", "link")
                                    attr("tabindex", "0")
                                    attr("data-href", Route.Item(r.id).path)
                                    if (canMove) attr("data-drag", r.id)
                                    rowMenu { itemMenu(r, data) }
                                    if (!hasFooter) classes("no-foot")
                                    if (ordered.indexOf(r) == Ui.focus) classes("kf")
                                    onClick { e ->
                                        if (e.ctrlKey || e.metaKey || e.shiftKey) Sanitize.safeWindowOpen(Route.Item(r.id).path, allowRelative = true) else Ui.openItem(r.id)
                                    }
                                    onKeyDown { e -> if (e.key == "Enter") Ui.openItem(r.id) }
                                }) {
                                    if (isProject) {
                                        val targetName = r.displayTitle()
                                        val projDesc = r.displayDescription()
                                        Div({ classes("row", "tc-proj-head") }) {
                                            ProjectMark(targetName, "xs", r.linkedProject)
                                            Span({ classes("tc-proj-name", "ell") }) { Text(targetName) }
                                            if (r.waits) UnapprovedPill()
                                            Span({ classes("end") }) { BoardPrio(r.id, r.priority, label = false) }
                                        }
                                        if (projDesc.isNotBlank()) {
                                            Div({ classes("tc-proj-desc") }) { Text(projDesc) }
                                        }
                                        Footer({ classes("tc-proj-foot") }) {
                                            if (r.deadline.isNotBlank() || r.enumTags.isNotEmpty() || effTags.isNotEmpty()) {
                                                Div({ classes("tags") }) {
                                                    if (r.deadline.isNotBlank()) {
                                                        val (dLabel, dTone) = deadlineDisplay(r.deadline)
                                                        Span({
                                                            classes("pill", "due-chip")
                                                            if (dTone.isNotEmpty()) classes(dTone)
                                                            attr("title", "Deadline: ${r.deadline}")
                                                        }) { Icon("schedule", "s"); Text(dLabel) }
                                                    }
                                                    Tags(r.enumTags, effTags)
                                                }
                                            }
                                            r.pr?.let { Span({ classes("row"); style { property("gap", "3px") } }) { Icon("merge", "s"); Text(it.toString()) } }
                                            if (r.comments > 0) Span({ classes("row"); style { property("gap", "3px") } }) { Icon("forum", "s"); Text(r.comments.toString()) }
                                            Span({ classes("tc-proj-badge", "end") }) { Text("project") }
                                        }
                                    } else {
                                        Div({ classes("row") }) {
                                            if (r.kind != "task") KindBadge(r.kind)
                                            Span({ classes("key") }) { Text(r.id) }
                                            if (r.waits) UnapprovedPill()
                                            Span({ classes("end") }) { BoardPrio(r.id, r.priority, label = false) }
                                        }
                                        Div({ classes("ttl") }) { Text(r.title) }
                                        r.claim?.let { val cn = people[it]?.name ?: it; Span({ classes("claim"); attr("title", claimText(cn, r.claimUntil)) }) { Icon("lock"); Text(cn) } }
                                        if (hasFooter) {
                                            Footer {
                                                if (r.deadline.isNotBlank() || r.enumTags.isNotEmpty() || effTags.isNotEmpty()) {
                                                    Div({ classes("tags") }) {
                                                        if (r.deadline.isNotBlank()) {
                                                            val (dLabel, dTone) = deadlineDisplay(r.deadline)
                                                            Span({
                                                                classes("pill", "due-chip")
                                                                if (dTone.isNotEmpty()) classes(dTone)
                                                                attr("title", "Deadline: ${r.deadline}")
                                                            }) { Icon("schedule", "s"); Text(dLabel) }
                                                        }
                                                        Tags(r.enumTags, effTags)
                                                    }
                                                }
                                                r.pr?.let { Span({ classes("row"); style { property("gap", "3px") } }) { Icon("merge", "s"); Text(it.toString()) } }
                                                if (r.comments > 0) Span({ classes("row"); style { property("gap", "3px") } }) { Icon("forum", "s"); Text(r.comments.toString()) }
                                                Span({ classes("end") }) { AssignButton(r.id, r.assignees) }
                                            }
                                        } else {
                                            Span({ classes("tc-asg-float") }) { AssignButton(r.id, r.assignees) }
                                        }
                                    }
                                }
                            }
                        }
                        if (gapAt == others.size) gap()
                    }
                }
            }
            if (showDone) Section({
                classes("lane", "done-lane")
                if (overLane == "done") classes("over")
                style { property("min-height", "0") }
                attr("aria-label", "Done")
                attr("data-lane", "done")
            }) {
                Header {
                    StatePill("done")
                    Span({ classes("small", "mut", "num", "cnt") }) { Text(doneCount?.toString() ?: "…") }
                }
                Div({ classes("done-lane-body") }) {
                    if (overLane == "done") carried?.let { key("done-gap") { DropGap(height) } }
                    if (recentDone.isNotEmpty()) {
                        Div({ classes("done-lane-cards", "fade") }) {
                            recentDone.forEach { r ->
                                key("done-${r.id}") {
                                    val isProject = r.isProjectItem()
                                    val resolvedTitle = r.displayTitle()
                                    Div({
                                        classes("tc", "done-tc")
                                        if (isProject) classes("tc-project")
                                        attr("data-row", r.id)
                                        attr("role", "link")
                                        attr("tabindex", "0")
                                        attr("data-href", Route.Item(r.id).path)
                                        rowMenu { itemMenu(r, data) }
                                        onClick { e ->
                                            if (e.ctrlKey || e.metaKey || e.shiftKey) Sanitize.safeWindowOpen(Route.Item(r.id).path, allowRelative = true) else Ui.openItem(r.id)
                                        }
                                        onKeyDown { e -> if (e.key == "Enter") Ui.openItem(r.id) }
                                    }) {
                                        Div({ classes("row"); if (isProject) classes("tc-proj-head") }) {
                                            if (isProject) {
                                                ProjectMark(resolvedTitle, "xs", r.linkedProject)
                                                Span({ classes("tc-proj-name", "ell") }) { Text(resolvedTitle) }
                                            } else {
                                                if (r.kind != "task") KindBadge(r.kind)
                                                Span({ classes("key") }) { Text(r.id) }
                                            }
                                            if (r.waits) UnapprovedPill()
                                            val whenDone = ago(r.completedAt.ifBlank { r.updated })
                                            if (whenDone.isNotEmpty()) Span({ classes("end", "small", "mut") }) { Text(whenDone) }
                                        }
                                        if (!isProject) {
                                            Div({ classes("ttl") }) { Text(r.title) }
                                        } else {
                                            val d = r.displayDescription()
                                            if (d.isNotBlank()) Div({ classes("tc-proj-desc", "done") }) { Text(d) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (recentDone.isNotEmpty() || (doneCount ?: 0) > 0) {
                        Div({ classes("done-lane-foot") }) {
                            Button({
                                classes("btn", "tonal", "done-view-list")
                                attr("type", "button")
                                onClick {
                                    BacklogPrefs.done = true
                                    Ui.navigate(Route.Backlog.path)
                                }
                            }) {
                                Text("View list")
                            }
                        }
                    }
                }
            }
        }
        Button({
            classes("boardfade", "left")
            if (canLeft) classes("on")
            attr("type", "button")
            attr("aria-label", "Scroll board left")
            attr("title", "Scroll left")
            attr("aria-hidden", (!canLeft).toString())
            if (!canLeft) attr("tabindex", "-1")
            onClick { scrollBoard(-1) }
        }) {
            Span({ classes("boardarrow") }) { Icon("chevron_left") }
        }
        Button({
            classes("boardfade", "right")
            if (canRight) classes("on")
            attr("type", "button")
            attr("aria-label", "Scroll board right")
            attr("title", "Scroll right")
            attr("aria-hidden", (!canRight).toString())
            if (!canRight) attr("tabindex", "-1")
            onClick { scrollBoard(1) }
        }) {
            Span({ classes("boardarrow") }) { Icon("chevron_right") }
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

/** Resting scroll positions of the board, ascending: each lane start less 32 px, so the lane before it stays in view. */
private fun laneStops(b: org.w3c.dom.HTMLElement): List<Double> {
    val lanes = b.querySelectorAll(".lane")
    val max = (b.scrollWidth - b.clientWidth).toDouble().coerceAtLeast(0.0)
    return buildList {
        add(0.0)
        for (i in 1 until lanes.length) {
            val el = lanes.item(i) as org.w3c.dom.HTMLElement
            add((el.offsetLeft.toDouble() - b.offsetLeft - b.clientLeft - 32.0).coerceIn(0.0, max))
        }
    }.distinct()
}

private fun glideTo(b: org.w3c.dom.HTMLElement, x: Double) {
    val o: dynamic = js("({})")
    o.left = x
    o.behavior = if (window.matchMedia("(prefers-reduced-motion: reduce)").matches) "auto" else "smooth"
    b.asDynamic().scrollTo(o)
}

/**
 * Once a sideways scroll has come to rest, glides on to one of [laneStops], the same positions the side buttons use.
 * It goes on in the direction of the scroll, and back only when the scroll covered less than a quarter of a lane.
 * CSS scroll-snap is not used: mandatory snap stops a fling at the next lane.
 * Returns the cleanup.
 */
private fun settleOnLanes(b: org.w3c.dom.HTMLElement): () -> Unit {
    val hasScrollEnd = js("'onscrollend' in window") as Boolean
    var timer = 0
    var touching = false
    var lastX = b.scrollLeft
    var dir = 0
    var width = b.clientWidth

    fun settle() {
        if (touching) return
        val x = b.scrollLeft
        val stops = laneStops(b)
        if (x >= stops.last() || stops.any { kotlin.math.abs(it - x) < 2.0 }) return
        val prev = stops.lastOrNull { it < x } ?: return
        val next = stops.firstOrNull { it > x } ?: return
        val part = (x - prev) / (next - prev)
        val forward = when {
            dir > 0 -> part >= 0.25
            dir < 0 -> part > 0.75
            else -> part >= 0.5
        }
        glideTo(b, if (forward) next else prev)
    }
    fun schedule() {
        window.clearTimeout(timer)
        timer = window.setTimeout({ settle() }, if (hasScrollEnd) 60 else 140)
    }

    val onScroll: (org.w3c.dom.events.Event) -> Unit = {
        val x = b.scrollLeft
        if (x != lastX) dir = if (x > lastX) 1 else -1
        lastX = x
        if (hasScrollEnd) window.clearTimeout(timer) else schedule()
    }
    val onScrollEnd: (org.w3c.dom.events.Event) -> Unit = { schedule() }
    val onTouchStart: (org.w3c.dom.events.Event) -> Unit = { touching = true }
    val onTouchEnd: (org.w3c.dom.events.Event) -> Unit = { e ->
        touching = (e.asDynamic().touches.length as Int) > 0
        if (!touching) schedule()
    }
    // A new width moves the lanes (phone rotated, sidebar toggled): go to the nearest one.
    val stopResize = observeResize(b) {
        if (b.clientWidth != width) { width = b.clientWidth; dir = 0; schedule() }
    }
    b.addEventListener("scroll", onScroll)
    b.addEventListener("scrollend", onScrollEnd)
    b.addEventListener("touchstart", onTouchStart, js("({passive: true})"))
    b.addEventListener("touchend", onTouchEnd)
    b.addEventListener("touchcancel", onTouchEnd)
    schedule()
    return {
        window.clearTimeout(timer)
        stopResize()
        b.removeEventListener("scroll", onScroll)
        b.removeEventListener("scrollend", onScrollEnd)
        b.removeEventListener("touchstart", onTouchStart)
        b.removeEventListener("touchend", onTouchEnd)
        b.removeEventListener("touchcancel", onTouchEnd)
    }
}

/** Priority filter as a compact dropdown: "Priority: all" or "Priority: P0, P1"; multi-select rows with icon, colour and count. */
@Composable
private fun PriorityMenu(ok: List<BoardRow>, filter: Filter) {
    var open by remember { mutableStateOf(false) }
    var alignRight by remember { mutableStateOf(false) }
    var clampLeft by remember { mutableStateOf<Int?>(null) }
    val on = (0..4).filter { filter.has("priority:P$it") }
    Div({ classes("anchor") }) {
        Button({
            classes("chip"); attr("title", "Priority"); attr("aria-label", "Priority"); attr("aria-pressed", on.isNotEmpty().toString()); attr("aria-haspopup", "menu"); attr("aria-expanded", open.toString())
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
            if (on.isEmpty()) {
                Icon("keyboard_double_arrow_up")
            } else {
                on.forEachIndexed { idx, p ->
                    if (idx > 0) Span({ classes("mut") }) { Text(",") }
                    Prio(p)
                }
            }
            Icon("expand_more")
        }
        if (open) {
            space.ditto.web.ui.MenuScrim { open = false }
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
                        Prio(p)
                        Span({ classes("small", "mut") }) { Text(PRIO_NAME[p]) }
                        Span({ classes("mi-cnt", "num") }) { Text(ok.count { it.priority == p }.toString()) }
                        if (selected) Span({ classes("mchk") }) { Icon("check") }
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
