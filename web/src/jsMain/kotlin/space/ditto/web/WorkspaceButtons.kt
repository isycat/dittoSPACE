package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlin.js.json
import kotlinx.browser.localStorage
import kotlinx.browser.window
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.w3c.dom.HTMLElement
import org.w3c.dom.asList
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.T
import space.ditto.web.ui.iconPath
import space.ditto.web.ui.openMenu
import space.ditto.web.ui.sortByDragging
import space.ditto.web.ui.tip
import space.ditto.web.ui.tipAttrs

/** A button at the top of Overview, to a page the team uses. The same for everyone in the workspace. */
data class WorkspaceButton(val name: String, val url: String, val icon: String) {
    val isApp: Boolean get() = url.startsWith("/")

    /** The chosen symbol. Without one, an address on another site gets the mark for that. */
    val symbol: String get() = when {
        icon.isNotEmpty() && iconPath(icon).isNotEmpty() -> icon
        url.startsWith("mailto:", ignoreCase = true) -> "mail"
        isApp -> ""
        else -> "open_in_new"
    }

    fun open() {
        when {
            isApp -> Ui.navigate(url)
            url.startsWith("mailto:", ignoreCase = true) -> Sanitize.safeUrl(url, allowRelative = false)?.let { window.location.href = it }
            else -> Sanitize.safeWindowOpen(url)
        }
    }
}

/** The buttons and the version of them that a change is based on. */
class SavedButtons(val list: List<WorkspaceButton>, val sha: String)

fun parseWorkspaceButtons(d: dynamic): SavedButtons = SavedButtons(
    (d.buttons as? Array<dynamic>).orEmpty().map { b ->
        WorkspaceButton((b.name as? String).orEmpty(), (b.url as? String).orEmpty(), (b.icon as? String).orEmpty())
    }.filter { it.name.isNotEmpty() && Sanitize.safeUrl(it.url, allowFragment = false) != null },
    (d.sha as? String).orEmpty(),
)

private suspend fun saveButtons(list: List<WorkspaceButton>, base: String): SavedButtons = parseWorkspaceButtons(
    api("PUT", "/api/overview/buttons", json(
        "base_sha" to base,
        "buttons" to list.map { json("name" to it.name, "url" to it.url, "icon" to it.icon) }.toTypedArray(),
    )),
)

/** Whether this person's Overview shows the buttons. Kept in the browser, as its hidden columns are. */
private object ButtonPrefs {
    private const val KEY = "ds-ov-hide-buttons"
    private var hidden by mutableStateOf(localStorage.getItem(KEY) == "1")
    var shown: Boolean
        get() = !hidden
        set(value) {
            hidden = !value
            if (value) localStorage.removeItem(KEY) else localStorage.setItem(KEY, "1")
        }
}

private val ICON_CHOICES = listOf(
    "" to "No icon", "menu_book" to "Book", "article" to "Page", "folder" to "Files", "calendar_month" to "Calendar", "mail" to "Mail",
    "forum" to "Chat", "videocam" to "Video call", "group" to "People", "inbox" to "Inbox", "help" to "Help", "campaign" to "News",
    "bar_chart" to "Chart", "palette" to "Design", "image" to "Picture", "code" to "Code", "cloud" to "Cloud", "computer" to "Computer",
    "key" to "Key", "shield" to "Security", "bug_report" to "Bug", "flag" to "Flag", "star" to "Star", "home" to "Home",
)

/** An address as people type it, with the start that it needs. Null when it can't be one. */
private fun addressOf(typed: String): String? {
    val t = typed.trim()
    val full = when {
        t.startsWith("/") || "://" in t || t.startsWith("mailto:", ignoreCase = true) -> t
        '@' in t && '/' !in t -> "mailto:$t"
        '.' in t.substringBefore('/') || t.startsWith("localhost") -> "https://$t"
        else -> return null
    }
    return Sanitize.safeUrl(full, allowFragment = false)
}

/** Makes a button, or changes [button]. */
private fun buttonDialog(button: WorkspaceButton?, save: suspend (WorkspaceButton) -> Unit) = Dlg.form(
    if (button == null) "New workspace button" else "Edit workspace button",
    listOf(
        Dlg.Field("name", "Name", button?.name.orEmpty(), "e.g. Handbook"),
        Dlg.Field("url", "Address", button?.url.orEmpty(), "https://example.com/handbook", hint = "A page on any site, an email address, or a page in here, such as /activity."),
        Dlg.Field("icon", "Icon", button?.icon.orEmpty(), options = ICON_CHOICES, icons = true, required = false),
    ),
    if (button == null) "Add" else "Save",
) { v ->
    val name = v["name"].orEmpty()
    if (name.length > 40) throw Exception("The name can have at most 40 characters.")
    val url = addressOf(v["url"].orEmpty()) ?: throw Exception("That isn't an address that can be opened.")
    save(WorkspaceButton(name, url, v["icon"].orEmpty()))
}

/** With [new] in the place of [old], which someone else may have moved or removed meanwhile. */
private fun List<WorkspaceButton>.replaced(old: WorkspaceButton, new: WorkspaceButton): List<WorkspaceButton> {
    val at = indexOf(old)
    if (at < 0) throw Exception("Someone else changed or removed this button. Close this and look again.")
    return mapIndexed { i, b -> if (i == at) new else b }
}

/** One row of buttons at the top of Overview. The last ones go into a menu when they don't fit. */
@Composable
fun WorkspaceButtonsRow(saved: SavedButtons, onChanged: () -> Unit) {
    val undo = remember { UndoOffer() }
    if (ButtonPrefs.shown && saved.list.isNotEmpty()) key(saved.list) { ButtonsRow(saved, undo, onChanged) }
    UndoSnack(undo)
}

@Composable
private fun ButtonsRow(saved: SavedButtons, undo: UndoOffer, onChanged: () -> Unit) {
    val list = saved.list
    var fit by remember { mutableStateOf(list.size) }
    val canEdit by rememberUpdatedState(Permissions.can("ADMIN"))

    fun menu(at: Int): List<MenuItem> = buildList {
        if (canEdit) add(MenuItem("edit", "Edit") {
            buttonDialog(list[at]) { b -> try { saveButtons(list.replaced(list[at], b), saved.sha) } finally { onChanged() } }
        })
        add(MenuItem("visibility_off", "Hide workspace buttons") {
            ButtonPrefs.shown = false
            undo.show("Hidden. Settings can show them again.") { ButtonPrefs.shown = true }
        })
    }

    Div({
        classes("wbtns")
        attr("role", "group"); attr("aria-label", "Workspace buttons")
        ref { el ->
            val measure: () -> Unit = { fit = fitting(el) }
            measure()
            val watch = js("new ResizeObserver(measure)")
            watch.observe(el)
            // Their own width changes too, when the font arrives.
            el.children.asList().forEach { watch.observe(it) }
            onDispose { watch.disconnect() }
        }
    }) {
        list.forEachIndexed { i, b ->
            val over = i >= fit
            val attrs = buildMap {
                putAll(tipAttrs(b.url))
                if (over) put("aria-hidden", "true")
                if (!b.isApp && !b.url.startsWith("mailto:", ignoreCase = true)) { put("target", "_blank"); put("rel", "noopener noreferrer") }
            }
            E("a", "btn tonal" + if (over) " over" else "", href = b.url, attrs = attrs, menu = { menu(i) }) {
                if (b.symbol.isNotEmpty()) Icon(b.symbol)
                E("span", "ell") { T(b.name) }
            }
        }
        if (fit < list.size) Button({
            classes("btn", "tonal", "wbmore")
            attr("type", "button"); attr("aria-label", "More"); attr("aria-haspopup", "menu"); tip("More")
            onClick { e ->
                e.stopPropagation()
                openMenu(e.nativeEvent, list.drop(fit).map { b -> MenuItem(b.symbol, b.name) { b.open() } })
            }
        }) { Icon("more_horiz") }
    }
}

private const val GAP = 12.0
private const val MORE = 40.0

/** How many of the buttons in [row] fit in it, next to the one for the rest when there is a rest. */
private fun fitting(row: HTMLElement): Int {
    val room = row.getBoundingClientRect().width + .5
    val widths = row.querySelectorAll("a").asList().map { (it as HTMLElement).getBoundingClientRect().width }
    if (widths.sum() + GAP * (widths.size - 1) <= room) return widths.size
    var used = MORE
    return widths.takeWhile { used += it + GAP; used <= room }.size
}

/** Settings: the workspace's buttons, for admins to change and for everyone to show or hide. */
@Composable
internal fun WorkspaceButtonsSettings(undo: UndoOffer) {
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    val load = useApi("/api/overview/buttons", tick) { parseWorkspaceButtons(it) }
    /** What was saved since [load]. One state for good, as the dragging below keeps the first one it sees. */
    var newest by remember { mutableStateOf<SavedButtons?>(null) }
    val saved = newest ?: (load as? Load.Ready)?.value
    val latest by rememberUpdatedState(saved)
    var busy by remember { mutableStateOf(false) }
    val canEdit = Permissions.can("ADMIN") && saved != null

    /** Someone else changed them, so theirs are loaded. */
    fun reloadAfter(e: Throwable) {
        if ((e as? ApiError)?.status == 409) { newest = null; tick++ }
    }

    suspend fun change(next: (List<WorkspaceButton>) -> List<WorkspaceButton>) {
        val cur = latest ?: return
        try { newest = saveButtons(next(cur.list), cur.sha) } catch (e: Throwable) { reloadAfter(e); throw e }
    }

    /** Shows the change at once and puts the old buttons back when it can't be saved. */
    fun changeNow(what: String, next: (List<WorkspaceButton>) -> List<WorkspaceButton>, onSaved: () -> Unit = {}) {
        val cur = latest ?: return
        if (busy) return
        busy = true
        newest = SavedButtons(next(cur.list), cur.sha)
        scope.launch {
            try {
                newest = saveButtons(next(cur.list), cur.sha)
                onSaved()
            } catch (e: Throwable) {
                newest = cur
                reloadAfter(e)
                Ui.toast("$what: ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    E("section", "set-sec", attrs = mapOf("id" to "s-buttons")) {
        E("div", "set-sh") {
            E("h2") { T("Workspace buttons") }
            if (canEdit) E(
                "button", "set-ib",
                attrs = mapOf("type" to "button", "aria-label" to "New workspace button", "aria-haspopup" to "dialog", "data-opens-dialog" to "") + tipAttrs("New workspace button"),
                onClick = { buttonDialog(null) { b -> change { it + b } } },
            ) { Icon("add") }
        }
        Div({
            classes("set-list")
            ref { el ->
                val end = sortByDragging(el) { d ->
                    val from = d.moved.toIntOrNull() ?: return@sortByDragging
                    val to = d.beside.toIntOrNull() ?: return@sortByDragging
                    changeNow("Could not move it", { list ->
                        val rest = list.withIndex().filter { it.index != from }
                        val at = rest.indexOfFirst { it.index == to } + if (d.before) 0 else 1
                        rest.map { it.value }.toMutableList().apply { add(at, list[from]) }
                    })
                }
                onDispose { end() }
            }
        }) {
            E("div", "set-piece") {
                Button({
                    classes("set-row", "set-switch")
                    attr("type", "button"); attr("role", "switch"); attr("aria-checked", ButtonPrefs.shown.toString())
                    onClick { ButtonPrefs.shown = !ButtonPrefs.shown }
                }) {
                    E("span", "set-name") { E("span", "set-name-main") { T("Show on my Overview") } }
                    E("span", "switch")
                }
            }
            saved?.list?.forEachIndexed { i, b ->
                E("div", "set-piece", attrs = if (canEdit) mapOf("data-drag" to i.toString(), "data-group" to "") else emptyMap()) {
                    E("div", "set-row") {
                        val opens = if (canEdit) mapOf("type" to "button", "aria-haspopup" to "dialog", "data-opens-dialog" to "") else emptyMap()
                        E(if (canEdit) "button" else "div", "set-wb", attrs = opens, onClick = if (canEdit) ({
                            buttonDialog(b) { edited -> change { list -> list.replaced(b, edited) } }
                        }) else null) {
                            Icon(b.symbol.ifEmpty { "link" }, "s")
                            E("span", "set-name") { E("span", "set-name-main") { T(b.name) } }
                            E("span", "set-val") { T(b.url.removePrefix("https://")) }
                        }
                        if (canEdit) E(
                            "button", "set-ib rm",
                            attrs = mapOf("type" to "button", "aria-label" to "Remove ${b.name}") + tipAttrs("Remove"),
                            onClick = {
                                changeNow("Could not remove ${b.name}", { list -> list.filterIndexed { at, _ -> at != i } }) {
                                    undo.show("Removed ${b.name}") { change { list -> list.toMutableList().apply { add(i.coerceAtMost(size), b) } } }
                                }
                            },
                        ) { Icon("close") }
                    }
                }
            }
        }
        val note = when {
            load is Load.Failed && saved == null -> "The buttons could not be loaded: ${load.message}"
            saved == null -> "Loading…"
            saved.list.isNotEmpty() -> null
            canEdit -> "No buttons yet. Add the pages your team opens every day, and they stand at the top of everyone's Overview."
            else -> "No buttons yet. An admin can add some."
        }
        note?.let { E("p", "set-role-note") { T(it) } }
    }
}
