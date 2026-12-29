package space.ditto.web

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.KeyboardEvent

/**
 * Keyboard shortcuts (spec §11). Single keys and `g` sequences only when focus is not in a text field;
 * no browser or OS shortcuts are taken. Only real actions are bound: the spike binds
 * the navigation and reading actions it can perform. Write actions (assign, state, react) arrive with the web API.
 */
object Hotkeys {
    /** Item ids in on-screen order for j/k on the current list or board. Set by the screen. */
    var rows: List<String> = emptyList()
    /** The open item, for y and Shift+G. */
    val item: Item? get() = shown.lastOrNull()
    private val shown = mutableListOf<Item>()

    /** An item in a dialog lies over the page, which may itself be an item. */
    fun shown(item: Item, inDialog: Boolean) { if (inDialog) shown.add(item) else shown.add(0, item) }
    fun gone(item: Item) { shown.remove(item) }

    private var gPending = -1e9

    data class Entry(val keys: List<String>, val label: String)

    fun cheat(): List<Pair<String, List<Entry>>> {
        val proj = Config.project
        val canBacklog = Permissions.can("BACKLOG_READ", proj)
        val canWiki = Permissions.canAny("WIKI_READ_PUBLIC", "WIKI_READ_PRIVATE", project = proj)
        val canChat = Permissions.can("CHANNELS_READ_PUBLIC")
        val canAnnouncements = Permissions.canAny("CHANNELS_READ_PUBLIC", "ANNOUNCEMENTS_SEND")
        val canCreate = Permissions.can("ITEMS_CREATE", proj)
        return buildList {
            add(
                "Everywhere" to listOfNotNull(
                    Entry(listOf("Ctrl", "Space"), "Search and commands"),
                    Entry(listOf("/"), "Search and commands"),
                    Entry(listOf("?"), "This list"),
                    if (canBacklog) Entry(listOf("G", "B"), "Go to Backlog") else null,
                    if (canBacklog) Entry(listOf("G", "K"), "Go to Board") else null,
                    if (canBacklog) Entry(listOf("G", "R"), "Go to Roadmap") else null,
                    if (canWiki) Entry(listOf("G", "W"), "Go to Wiki") else null,
                    if (canAnnouncements) Entry(listOf("G", "N"), "Announcements") else null,
                    Entry(listOf("["), "Toggle the sidebar"),
                    if (canCreate) Entry(listOf("C"), "New item") else null,
                    Entry(listOf("Esc"), "Close dialog or menu"),
                ),
            )
            if (canBacklog) {
                add("Backlog and board" to listOf(Entry(listOf("J", "↓"), "Next item"), Entry(listOf("K", "↑"), "Previous item"), Entry(listOf("Enter"), "Open item"), Entry(listOf("O"), "Open item")))
                add("Item" to listOf(Entry(listOf("Y"), "Copy item link"), Entry(listOf("Shift", "G"), "Open linked GitHub issue or PR"), Entry(listOf("Backspace"), "Back to the list")))
            }
        }
    }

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
        if (e.key == "Escape") {
            if (e.defaultPrevented) return
            if (Ui.closeOverlays()) { e.preventDefault(); return }
            if (typing(e)) { (e.target as? HTMLElement)?.blur(); e.preventDefault(); return }
            if (Ui.focus >= 0) { Ui.focus = -1; e.preventDefault(); return }
            return
        }
        if (e.ctrlKey || e.metaKey || e.altKey || typing(e)) return
        if (Ui.palette || Ui.newItem) return
        // The list behind a dialog or menu stays as it is, and Enter presses the button in front.
        val covered = Dlg.cur != null || Ui.keys || Ui.menu || Profile.open || WakeSetup.path != null || Ui.popMenu != null ||
            Ui.datePick != null || Ui.rxPick != null || space.ditto.web.ui.AssignPick.req != null
        if (covered && e.key != "?") return

        val now = window.performance.now()
        if (now - gPending < 1500) {
            gPending = -1e9
            when (e.key.lowercase()) {
                "b" -> if (Config.project.isNotEmpty() && Permissions.can("BACKLOG_READ", Config.project)) { Ui.go(Route.Backlog); e.preventDefault() }
                "k" -> if (Config.project.isNotEmpty() && Permissions.can("BACKLOG_READ", Config.project)) { Ui.go(Route.Board); e.preventDefault() }
                "r" -> if (Config.project.isNotEmpty() && Permissions.can("BACKLOG_READ", Config.project) && Projects.roadmapEnabled(Config.project)) { Ui.go(Route.Roadmap); e.preventDefault() }
                "w" -> if (Config.project.isNotEmpty() && Permissions.canAny("WIKI_READ_PUBLIC", "WIKI_READ_PRIVATE", project = Config.project)) { Ui.go(Route.Wiki()); e.preventDefault() }
                "n" -> if (Permissions.canAny("CHANNELS_READ_PUBLIC", "ANNOUNCEMENTS_SEND")) { Ui.navigate("/chat/announcements"); e.preventDefault() }
            }
            return
        }
        when (e.key) {
            "/" -> { e.preventDefault(); Ui.palette = true }
            "c" -> if (Config.project.isNotEmpty() && Permissions.can("ITEMS_CREATE", Config.project)) { e.preventDefault(); Ui.newItem = true }
            "?" -> { e.preventDefault(); Ui.keys = !Ui.keys }
            "[" -> { e.preventDefault(); Ui.toggleSidebar() }
            "g" -> gPending = now
            "j", "k", "ArrowDown", "ArrowUp" -> if (Ui.route !is Route.Item && Ui.modalItem == null && rows.isNotEmpty()) {
                e.preventDefault()
                val d = if (e.key == "j" || e.key == "ArrowDown") 1 else -1
                Ui.focus = if (Ui.focus < 0) 0 else (Ui.focus + d).coerceIn(0, rows.lastIndex)
                document.querySelector("[data-row=\"${Sanitize.escapeCssAttr(rows[Ui.focus])}\"]")?.asDynamic()?.scrollIntoView(js("({block:'nearest'})"))
            }
            // Tab moves on to a button or link, and Enter then presses that one, not the row marked before.
            "Tab" -> Ui.focus = -1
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
