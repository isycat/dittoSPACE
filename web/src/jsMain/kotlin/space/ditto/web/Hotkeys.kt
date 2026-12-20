package space.ditto.web

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.KeyboardEvent

/**
 * Keyboard shortcuts (spec §11). Single keys and `g` sequences only when focus is not in a text field;
 * no browser or OS shortcuts are taken. Only real actions are bound (owner ruling 2026-12-15): the spike binds
 * the navigation and reading actions it can perform. Write actions (assign, state, react) arrive with the web API.
 */
object Hotkeys {
    /** Item ids in on-screen order for j/k on the current list or board. Set by the screen. */
    var rows: List<String> = emptyList()
    /** The open item, for y and Shift+G. */
    var item: Item? = null

    private var gPending = -1e9

    data class Entry(val keys: List<String>, val label: String)

    val CHEAT: List<Pair<String, List<Entry>>> = listOf(
        "Everywhere" to listOf(
            Entry(listOf("Ctrl", "Space"), "Search and commands"), Entry(listOf("/"), "Search and commands"),
            Entry(listOf("?"), "This list"), Entry(listOf("G", "B"), "Go to Backlog"), Entry(listOf("G", "K"), "Go to Board"), Entry(listOf("G", "R"), "Go to Roadmap"), Entry(listOf("G", "W"), "Go to Wiki"), Entry(listOf("G", "N"), "Announcements"),
            Entry(listOf("["), "Toggle the sidebar"), Entry(listOf("C"), "New item"), Entry(listOf("Esc"), "Close dialog or menu"),
        ),
        "Backlog and board" to listOf(Entry(listOf("J"), "Next item"), Entry(listOf("K"), "Previous item"), Entry(listOf("Enter"), "Open item"), Entry(listOf("O"), "Open item")),
        "Item" to listOf(Entry(listOf("Y"), "Copy item link"), Entry(listOf("Shift", "G"), "Open linked GitHub issue or PR"), Entry(listOf("Backspace"), "Back to the list")),
    )

    fun install() {
        document.addEventListener("keydown", { e -> onKey(e as KeyboardEvent) })
    }

    private fun typing(e: KeyboardEvent): Boolean {
        val t = e.target as? HTMLElement ?: return false
        return t.tagName == "INPUT" || t.tagName == "TEXTAREA" || t.tagName == "SELECT" || t.isContentEditable
    }

    private fun onKey(e: KeyboardEvent) {
        if (Session.state !is SessionState.Member) return
        // Ctrl+Space works everywhere, also inside text fields.
        if (e.ctrlKey && (e.code == "Space" || e.key == " ")) { e.preventDefault(); Ui.keys = false; Ui.palette = !Ui.palette; return }
        if (e.key == "Escape") { if (Ui.closeOverlays()) e.preventDefault(); return }
        if (e.ctrlKey || e.metaKey || e.altKey || typing(e)) return
        if (Ui.palette || Ui.newItem) return

        val now = window.performance.now()
        if (now - gPending < 1500) {
            gPending = -1e9
            when (e.key.lowercase()) {
                "b" -> { Ui.go(Route.Backlog); e.preventDefault() }
                "k" -> { Ui.go(Route.Board); e.preventDefault() }
                "r" -> { Ui.go(Route.Roadmap); e.preventDefault() }
                "w" -> { Ui.go(Route.Wiki()); e.preventDefault() }
                "n" -> { Ui.navigate("/chat/announcements"); e.preventDefault() }
            }
            return
        }
        when (e.key) {
            "/" -> { e.preventDefault(); Ui.palette = true }
            "c" -> { e.preventDefault(); Ui.newItem = true }
            "?" -> { e.preventDefault(); Ui.keys = !Ui.keys }
            "[" -> { e.preventDefault(); Ui.toggleSidebar() }
            "g" -> gPending = now
            "j", "k" -> if (Ui.route !is Route.Item && Ui.modalItem == null && rows.isNotEmpty()) {
                e.preventDefault()
                val d = if (e.key == "j") 1 else -1
                Ui.focus = if (Ui.focus < 0) 0 else (Ui.focus + d).coerceIn(0, rows.lastIndex)
                document.querySelector("[data-row=\"${Sanitize.escapeCssAttr(rows[Ui.focus])}\"]")?.asDynamic()?.scrollIntoView(js("({block:'nearest'})"))
            }
            "Enter", "o" -> if (Ui.route !is Route.Item && Ui.modalItem == null && Ui.focus in rows.indices) { e.preventDefault(); Ui.openItem(rows[Ui.focus]) }
            "y" -> item?.let { copyLink(it.id) }
            "G" -> item?.links?.firstOrNull { it.type == "pr" || it.type == "issue" }?.let { Sanitize.safeWindowOpen(it.url, allowRelative = false) }
            "Backspace" -> if (Ui.route is Route.Item) { e.preventDefault(); window.history.back() }
        }
    }

    fun copyLink(id: String) {
        val url = window.location.origin + Route.Item(id).path
        window.navigator.asDynamic().clipboard?.writeText(url)
        Ui.toast("Link to $id copied")
    }
}
