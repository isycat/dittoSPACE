package space.ditto.web

import space.ditto.web.ui.tipAttrs
import space.ditto.web.ui.tip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.dom.B
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import space.ditto.web.ui.E
import space.ditto.web.ui.T
import space.ditto.web.ui.Icon
import space.ditto.web.ui.Kbd
import space.ditto.web.ui.StateIcon
import space.ditto.web.ui.dialogBehavior
import org.jetbrains.compose.web.dom.TagElement
import org.w3c.dom.HTMLElement

private data class Cmd(val group: String, val icon: String?, val label: String, val sub: String = "", val keys: List<String> = emptyList(), val itemState: String? = null, val itemId: String? = null, val run: () -> Unit)

/**
 * Ctrl+Space (or /) palette: actions and search in one ranked list (spec §11). Items are searched client-side
 * from the board doc already loaded, so it costs no reads. Chat and body search (/api/search) come with the backend.
 * Prefixes: `>` actions only, `#` items only.
 */
@Composable
fun Palette(board: BoardState) {
    if (!Ui.palette) return
    var q by remember { mutableStateOf("") }
    var sel by remember { mutableStateOf(0) }

    val proj = Config.project
    val canCreateItem = Permissions.can("ITEMS_CREATE", proj)
    val canAnnounce = Permissions.can("ANNOUNCEMENTS_SEND")
    val canOverview = Permissions.can("OVERVIEW_READ")
    val canBacklog = Permissions.can("BACKLOG_READ", proj)
    val canChat = Permissions.can("CHANNELS_READ_PUBLIC")
    val canWiki = Permissions.canAny("WIKI_READ_PUBLIC", "WIKI_READ_PRIVATE", project = proj)
    val canRobots = Permissions.can("ROBOTS_READ")
    val canDeliveries = Permissions.can("DELIVERIES_READ")
    val actions = buildList {
        Hotkeys.item?.let { it ->
            add(Cmd("Actions", "link", "Copy link to ${it.id}", keys = listOf("Y")) { Hotkeys.copyLink(it.id) })
        }
        if (proj.isNotEmpty() && canCreateItem) add(Cmd("Actions", "add", "New item", keys = listOf("C")) { Ui.newItem = true })
        if (proj.isEmpty() && Projects.loaded && Permissions.can("PROJECTS_WRITE")) {
            add(Cmd("Actions", "add", "Create your first project") { newProjectDialog("Create your first project") })
        }
        if (canAnnounce) add(Cmd("Actions", "campaign", "New announcement", keys = listOf("G", "N")) { Ui.navigate("/chat/announcements") })
        add(Cmd("Actions", "keyboard", "Keyboard shortcuts", keys = listOf("?")) { Ui.keys = true })
        add(Cmd("Actions", "logout", "Sign out") { Session.signOutNow() })
        if (canOverview) add(Cmd("Go to", "home", "Overview") { Ui.go(Route.Later("overview")) })
        if (proj.isNotEmpty() && canBacklog) {
            add(Cmd("Go to", "list", "Backlog", keys = listOf("G", "B")) { Ui.go(Route.Backlog) })
            add(Cmd("Go to", "view_kanban", "Board", keys = listOf("G", "K")) { Ui.go(Route.Board) })
            if (Projects.roadmapEnabled(proj)) add(Cmd("Go to", "flag", "Roadmap", keys = listOf("G", "R")) { Ui.go(Route.Roadmap) })
        }
        if (canChat) add(Cmd("Go to", "forum", "Chat") { Ui.go(Route.Later("chat")) })
        if (proj.isNotEmpty() && canWiki) add(Cmd("Go to", "menu_book", "Wiki", keys = listOf("G", "W")) { Ui.go(Route.Wiki()) })
        if (Features.ai) {
            if (canRobots) {
                add(Cmd("Go to", "smart_toy", "Robots") { Ui.go(Route.Later("coordinators")) })
                add(Cmd("Go to", "gavel", "Lawbook") { Ui.go(Route.Later("lawbook")) })
            }
            if (canDeliveries) add(Cmd("Go to", "send", "Deliveries") { Ui.go(Route.Later("deliveries")) })
        }
        add(Cmd("Go to", "tune", "Settings") { Ui.go(Route.Later("settings")) })
    }
    val rows = (board as? BoardState.Ready)?.board?.rows.orEmpty()
    val items = rows.map { r -> Cmd("Items", null, r.displayTitle(), sub = Config.projectName, itemState = r.state, itemId = r.id) { Ui.openItem(r.id) } }

    val query = q.trim()
    val (scope, needle) = when {
        query.startsWith(">") -> "actions" to query.drop(1).trim()
        query.startsWith("#") -> "items" to query.drop(1).trim()
        else -> "all" to query
    }
    fun hit(c: Cmd): Boolean {
        if (needle.isEmpty()) return true
        val hay = "${c.itemId ?: ""} ${c.label} ${c.group}".lowercase()
        return needle.lowercase().split(' ').filter { it.isNotEmpty() }.all { it in hay }
    }
    // Wiki pages: searched on the server (in-memory index, no Firestore reads) once the query has 2+ letters.
    var wikiHits by remember { mutableStateOf<List<Cmd>>(emptyList()) }
    LaunchedEffect(needle, scope, canWiki) {
        wikiHits = emptyList()
        if (!canWiki || scope != "all" || needle.length < 2 || (Config.demo && !Config.demoApi)) return@LaunchedEffect
        kotlinx.coroutines.delay(200)
        wikiHits = try {
            (api("GET", "/api/wiki/search?q=" + js("encodeURIComponent")(needle)).hits as Array<dynamic>).take(6).map { h ->
                val sp = h.space as String
                Cmd("Wiki", "menu_book", h.title as String, sub = WikiUi.spaces.firstOrNull { it.id == sp }?.name ?: sp) { Ui.navigate(wikiUrl(sp, h.path as String)) }
            }
        } catch (_: Throwable) { emptyList() }
    }
    val roadmapOn = proj.isNotEmpty() && canBacklog && Projects.roadmapEnabled(proj)
    LaunchedEffect(proj, roadmapOn, needle.length >= 2) {
        if (roadmapOn && needle.length >= 2 && Roadmaps.project != proj) Roadmaps.load(proj)
    }
    val entries = if (!roadmapOn || Roadmaps.project != proj || needle.isEmpty()) emptyList() else Roadmaps.choices().map { e ->
        Cmd("Roadmap", "flag", e.title, sub = e.section) { Roadmaps.show(e); Ui.go(Route.Roadmap) }
    }
    val shown = buildList {
        if (scope != "items") addAll(actions.filter(::hit))
        if (scope != "actions") addAll(items.filter(::hit).let { if (needle.isEmpty() && scope == "all") it.take(6) else it.take(30) })
        if (scope == "all") addAll(entries.filter(::hit).take(6))
        if (scope == "all") addAll(wikiHits)
    }
    if (sel > shown.lastIndex) sel = shown.lastIndex.coerceAtLeast(0)

    fun run(c: Cmd) { Ui.palette = false; c.run() }

    val behavior = dialogBehavior(dragHandleSelector = ".cmdk-in", onEscape = { Ui.palette = false })
    Div({ classes("cmdk"); attr("role", "dialog"); attr("aria-modal", "true"); attr("aria-label", "Search and commands"); onClick { if (it.target == it.currentTarget) Ui.palette = false } }) {
        Div({
            classes("cmdk-box")
            ref(behavior)
        }) {
            Div({ classes("cmdk-in") }) {
                Icon("search")
                Input(InputType.Text) {
                    id("cmdk-q"); placeholder("Search or run a command"); attr("autocomplete", "off"); attr("spellcheck", "false")
                    attr("aria-controls", "cmdk-list")
                    value(q)
                    onInput { q = it.value; sel = 0 }
                    onKeyDown { e ->
                        when (e.key) {
                            "ArrowDown" -> { e.preventDefault(); if (shown.isNotEmpty()) sel = (sel + 1) % shown.size }
                            "ArrowUp" -> { e.preventDefault(); if (shown.isNotEmpty()) sel = (sel - 1 + shown.size) % shown.size }
                            "Enter" -> { e.preventDefault(); shown.getOrNull(sel)?.let { run(it) } }
                        }
                    }
                    ref { el -> el.focus(); onDispose { } }
                }
                Button({ classes("ib", "only-c"); tip("Close", "Esc"); attr("aria-label", "Close"); onClick { Ui.palette = false } }) { Icon("close") }
            }
            Div({ classes("cmdk-list"); id("cmdk-list"); attr("role", "listbox") }) {
                shown.forEachIndexed { i, c ->
                    Div({
                        classes("pr"); if (i == sel) classes("on"); attr("role", "option"); attr("aria-selected", (i == sel).toString())
                        onClick { run(c) }
                        onMouseMove { if (sel != i) sel = i }
                    }) {
                        Span({ classes("pi") }) { if (c.itemState != null) StateIcon(c.itemState) else Icon(c.icon ?: "bolt") }
                        if (c.itemId != null) Span({ classes("key") }) { Text(c.itemId) }
                        Span({ classes("pl") }) { Marked(c.label, needle) }
                        val sub = c.sub.ifEmpty { if (c.group == "Go to") c.group else "" }
                        if (sub.isNotEmpty()) Span({ classes("ps") }) { Text(sub) }
                        Span({ classes("ph") }) {
                            if (c.keys.isNotEmpty()) Kbd(*c.keys.toTypedArray())
                            KIND_OF_GROUP[c.group]?.let { Span({ classes("pk") }) { Text(it) } }
                        }
                    }
                }
                if (shown.isEmpty()) Div({ classes("cmdk-none") }) { Icon("search", "l"); Span { Text("Nothing found") } }
            }
            Div({ classes("cmdk-foot", "hide-c") }) {
                Span { Span({ classes("kbds") }) { Kbd("↑", "↓") }; Text("choose") }
                Span { Kbd("Enter"); Text("open") }
                Span { Kbd("Esc"); Text("close") }
                Span { Kbd(">"); Text("Actions") }
                Span { Kbd("#"); Text("Items") }
            }
        }
    }
}

/** What a hit is, at the end of its row. */
private val KIND_OF_GROUP = mapOf("Actions" to "Command", "Go to" to "Command", "Items" to "Item", "Roadmap" to "Roadmap", "Wiki" to "Wiki")

/** [text] with the typed words in it marked. */
@Composable
private fun Marked(text: String, query: String) {
    val words = query.lowercase().split(' ').filter { it.isNotEmpty() }
    val low = text.lowercase()
    val on = BooleanArray(text.length)
    // A few letters change length in lower case. Such a text is shown without marks.
    if (low.length == text.length) words.forEach { w ->
        var i = low.indexOf(w)
        while (i >= 0) { for (k in i until i + w.length) on[k] = true; i = low.indexOf(w, i + w.length) }
    }
    var from = 0
    while (from < text.length) {
        var to = from
        while (to < text.length && on[to] == on[from]) to++
        val part = text.substring(from, to)
        if (on[from]) TagElement<HTMLElement>("mark", null) { Text(part) } else Text(part)
        from = to
    }
}

@Composable
fun KeysSheet() {
    if (!Ui.keys) return
    val behavior = dialogBehavior(onEscape = { Ui.keys = false })
    E("div", "itemscrim", onClick = { Ui.keys = false })
    Div({
        classes("itemmodal", "dsdlg", "keys")
        attr("role", "dialog")
        attr("aria-modal", "true")
        attr("aria-label", "Keyboard shortcuts")
        ref(behavior)
    }) {
        E("div", "imbar") {
            E("h3") { T("Keyboard shortcuts") }
            E("button", "ib end", attrs = mapOf("aria-label" to "Close") + tipAttrs("Close", "Esc"), onClick = { Ui.keys = false }) { Icon("close") }
        }
        E("div", "imbody col dlgkeys") {
            Hotkeys.cheat().forEach { (group, entries) ->
                E("h4") { T(group) }
                entries.forEach { e -> E("div") { E("span") { T(e.label) }; E("span", "kbds") { Kbd(*e.keys.toTypedArray()) } } }
            }
        }
    }
}

