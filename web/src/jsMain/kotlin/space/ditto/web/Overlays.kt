package space.ditto.web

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
import space.ditto.web.ui.Icon
import space.ditto.web.ui.Kbd
import space.ditto.web.ui.StateIcon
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

    val actions = buildList {
        Hotkeys.item?.let { it ->
            add(Cmd("Actions", "link", "Copy link to ${it.id}", keys = listOf("Y")) { Hotkeys.copyLink(it.id) })
        }
        add(Cmd("Actions", "add", "New item", keys = listOf("C")) { Ui.newItem = true })
        add(Cmd("Actions", "campaign", "New announcement", keys = listOf("G", "N")) { Ui.navigate("/chat/announcements") })
        add(Cmd("Actions", "keyboard", "Keyboard shortcuts", keys = listOf("?")) { Ui.keys = true })
        add(Cmd("Actions", "logout", "Sign out") { Session.signOutNow() })
        add(Cmd("Go to", "home", "Overview") { Ui.go(Route.Later("overview")) })
        add(Cmd("Go to", "list", "Backlog", keys = listOf("G", "B")) { Ui.go(Route.Backlog) })
        add(Cmd("Go to", "view_kanban", "Board", keys = listOf("G", "K")) { Ui.go(Route.Board) })
        add(Cmd("Go to", "flag", "Roadmap", keys = listOf("G", "R")) { Ui.go(Route.Roadmap) })
        add(Cmd("Go to", "forum", "Chat") { Ui.go(Route.Later("chat")) })
        add(Cmd("Go to", "menu_book", "Wiki", keys = listOf("G", "W")) { Ui.go(Route.Wiki()) })
        if (Features.ai) {
            add(Cmd("Go to", "smart_toy", "Robots") { Ui.go(Route.Later("coordinators")) })
            add(Cmd("Go to", "gavel", "Lawbook") { Ui.go(Route.Later("lawbook")) })
            add(Cmd("Go to", "send", "Deliveries") { Ui.go(Route.Later("deliveries")) })
        }
        add(Cmd("Go to", "tune", "Settings") { Ui.go(Route.Later("settings")) })
    }
    val rows = (board as? BoardState.Ready)?.board?.rows.orEmpty()
    val items = rows.map { r -> Cmd("Items", null, r.title, sub = Config.projectName, itemState = r.state, itemId = r.id) { Ui.openItem(r.id) } }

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
    LaunchedEffect(needle, scope) {
        wikiHits = emptyList()
        if (scope != "all" || needle.length < 2 || (Config.demo && !Config.demoApi)) return@LaunchedEffect
        kotlinx.coroutines.delay(200)
        wikiHits = try {
            (api("GET", "/api/wiki/search?q=" + js("encodeURIComponent")(needle)).hits as Array<dynamic>).take(6).map { h ->
                val sp = h.space as String
                Cmd("Wiki", "menu_book", h.title as String, sub = WikiUi.spaces.firstOrNull { it.id == sp }?.name ?: sp) { Ui.navigate(wikiUrl(sp, h.path as String)) }
            }
        } catch (_: Throwable) { emptyList() }
    }
    val shown = buildList {
        if (scope != "items") addAll(actions.filter(::hit))
        if (scope != "actions") addAll(items.filter(::hit).let { if (needle.isEmpty() && scope == "all") it.take(6) else it.take(30) })
        if (scope == "all") addAll(wikiHits)
    }
    if (sel > shown.lastIndex) sel = shown.lastIndex.coerceAtLeast(0)

    fun run(c: Cmd) { Ui.palette = false; c.run() }

    Div({ classes("cmdk"); attr("role", "dialog"); attr("aria-modal", "true"); attr("aria-label", "Search and commands"); onClick { if (it.target == it.currentTarget) Ui.palette = false } }) {
        Div({ classes("cmdk-box") }) {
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
                Span({ classes("hide-c") }) { Kbd("Esc") }
                Button({ classes("ib", "only-c"); attr("aria-label", "Close"); onClick { Ui.palette = false } }) { Icon("close") }
            }
            Div({ classes("cmdk-list"); id("cmdk-list"); attr("role", "listbox") }) {
                var last = ""
                shown.forEachIndexed { i, c ->
                    if (c.group != last) { last = c.group; Div({ classes("pgh") }) { Text(c.group) } }
                    Div({
                        classes("pr"); if (i == sel) classes("on"); attr("role", "option"); attr("aria-selected", (i == sel).toString())
                        onClick { run(c) }
                        onMouseMove { if (sel != i) sel = i }
                    }) {
                        Span({ classes("pi") }) { if (c.itemState != null) StateIcon(c.itemState) else Icon(c.icon ?: "bolt") }
                        if (c.itemId != null) Span({ classes("key") }) { Text(c.itemId) }
                        Span({ classes("pl") }) { Marked(c.label, needle) }
                        if (c.sub.isNotEmpty()) Span({ classes("ps") }) { Text(c.sub) }
                        Span({ classes("ph") }) {
                            if (c.keys.isNotEmpty()) Kbd(*c.keys.toTypedArray())
                            KIND_OF_GROUP[c.group]?.let { Span({ classes("pk") }) { Text(it) } }
                        }
                    }
                }
                if (shown.isEmpty()) Div({ classes("cmdk-none") }) { Icon("search", "l"); Span { Text("Nothing found") } }
            }
            Div({ classes("cmdk-foot", "hide-c") }) {
                Span { Kbd("↑", "↓"); Text("Choose") }
                Span { Kbd("↵"); Text("Open") }
                Span { Kbd(">"); Text("Actions") }
                Span { Kbd("#"); Text("Items") }
                Span({ classes("end") }) { Kbd("Ctrl", "Space") }
            }
        }
    }
}

/** What a hit is, at the end of its row. The group above says it too, but that can be scrolled away. */
private val KIND_OF_GROUP = mapOf("Actions" to "Action", "Go to" to "Page", "Items" to "Item", "Wiki" to "Wiki")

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
    Div({ classes("cmdk", "keys"); attr("role", "dialog"); attr("aria-modal", "true"); attr("aria-label", "Keyboard shortcuts"); onClick { if (it.target == it.currentTarget) Ui.keys = false } }) {
        Div({ classes("cmdk-box") }) {
            Div({ classes("cmdk-in") }) {
                Icon("keyboard")
                B({ style { property("font-size", "18px"); property("flex", "1") } }) { Text("Keyboard shortcuts") }
                Button({ classes("ib"); attr("aria-label", "Close"); onClick { Ui.keys = false } }) { Icon("close") }
            }
            Div({ classes("cmdk-list", "keys-grid") }) {
                Hotkeys.CHEAT.forEach { (group, entries) ->
                    Div {
                        Div({ classes("pgh") }) { Text(group) }
                        entries.forEach { e ->
                            Div({ classes("pr", "static") }) {
                                Span({ classes("pl") }) { Text(e.label) }
                                Span({ classes("ph") }) { Kbd(*e.keys.toTypedArray()) }
                            }
                        }
                    }
                }
            }
        }
    }
}

