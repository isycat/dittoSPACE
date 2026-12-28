package space.ditto.web.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.attributes.AttrsScope
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Input
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.asList
import org.w3c.dom.events.Event
import org.w3c.dom.events.MouseEvent
import space.ditto.web.REACTIONS
import space.ditto.web.Ui

/** An emoji picker request: where to anchor it (viewport px) and what to do with the pick. */
class RxPick(val left: Double, val top: Double, val bottom: Double, val right: Double, val full: Boolean, val onPick: (String) -> Unit)

/** Opens the reaction picker under (or above) the element that was clicked. [full] starts with all emojis instead of the usual reactions. */
fun openRxPicker(e: Event, full: Boolean = false, onPick: (String) -> Unit) {
    val el = (e.target as? Element)?.closest("button") ?: return
    val r = el.getBoundingClientRect()
    Ui.rxPick = RxPick(r.left, r.top, r.bottom, r.right, full, onPick)
}

private const val PICK_H = 52

/**
 * Top-level overlay layer for the reaction picker: position fixed at the app root, above every pane, clamped to the
 * viewport and flipped above the anchor when there is no room below. A transparent scrim closes it on outside click.
 */
private val FULL_EMOJIS = listOf(
    "👍" to "thumbs up yes ok approve", "👎" to "thumbs down no reject", "😄" to "smile happy laugh", "🎉" to "party tada celebrate",
    "😕" to "confused meh", "❤️" to "heart love red", "🚀" to "rocket ship launch", "👀" to "eyes look watching",
    "😀" to "grin happy", "😂" to "joy laugh cry", "🤣" to "rofl laugh", "😊" to "blush warm",
    "😍" to "heart eyes love", "🤩" to "star struck wow", "😎" to "cool sunglasses", "🤔" to "thinking hmm",
    "🤨" to "raised eyebrow skeptical", "😐" to "neutral", "😑" to "expressionless", "🙄" to "eye roll",
    "😮" to "surprised open mouth", "😱" to "scream shocked", "😭" to "cry sob sad", "😤" to "triumph steam",
    "😠" to "angry mad", "🤬" to "cursing rage", "🤯" to "mind blown explode", "🥳" to "party face",
    "🥺" to "pleading puppy", "🫡" to "salute yes sir", "🫠" to "melting", "🫥" to "dotted line invisible",
    "👏" to "clap applause", "🙌" to "raised hands hooray", "🤝" to "handshake deal agree", "🙏" to "pray thanks please",
    "💪" to "muscle strong flex", "👌" to "ok hand", "✌️" to "peace victory", "🤞" to "crossed fingers luck",
    "👋" to "wave hello bye", "🫶" to "heart hands love", "🤙" to "call me shaka", "☝️" to "point up",
    "🧡" to "orange heart", "💛" to "yellow heart", "💚" to "green heart", "💙" to "blue heart",
    "💜" to "purple heart", "🖤" to "black heart", "🤍" to "white heart", "💔" to "broken heart",
    "🔥" to "fire hot lit", "✨" to "sparkles magic clean", "⭐" to "star favorite", "🌟" to "glowing star",
    "💯" to "100 hundred perfect", "⚡" to "zap lightning fast", "💥" to "boom collision", "💫" to "dizzy star",
    "✅" to "check mark done green", "❌" to "cross mark x no error", "⚠️" to "warning alert caution", "🚫" to "prohibited no block",
    "❓" to "question help", "❗" to "exclamation important", "💡" to "bulb idea tip", "📌" to "pin pushpin",
    "🐛" to "bug insect issue", "🔧" to "wrench fix tool", "🔨" to "hammer build", "⚙️" to "gear settings config",
    "🧪" to "test tube experiment", "📦" to "package box release", "🔒" to "lock secure", "🔑" to "key auth",
    "📝" to "memo note edit doc", "📋" to "clipboard list task", "📊" to "chart stats graph", "🗑️" to "trash delete",
    "🤖" to "robot bot ai coordinator", "👾" to "alien monster game", "🧠" to "brain smart think", "🎯" to "target bullseye goal",
    "🏆" to "trophy win award", "🥇" to "gold medal first", "☕" to "coffee caffeine", "🍕" to "pizza food",
    "🐱" to "cat kitty meow", "🐶" to "dog puppy", "🦖" to "t-rex dino", "🦄" to "unicorn",
    "🌈" to "rainbow", "🌙" to "moon night", "☀️" to "sun bright", "🌊" to "wave ocean",
)

@Composable
fun RxPicker() {
    val p = Ui.rxPick ?: return
    var expanded by remember(p) { mutableStateOf(p.full) }
    var query by remember(p) { mutableStateOf("") }
    val vw = window.innerWidth.toDouble(); val vh = window.innerHeight.toDouble()
    val w = if (expanded) 320.0 else if (vw < 420.0) 9 * 34.0 + 8 * 2.0 + 12.0 else 9 * 40.0 + 8 * 2.0 + 12.0
    val actualW = minOf(w, (vw - 16.0).coerceAtLeast(160.0))
    val h = if (expanded) minOf(340.0, (vh - 16.0).coerceAtLeast(180.0)) else PICK_H.toDouble()
    val left = p.left.coerceIn(8.0, (vw - actualW - 8.0).coerceAtLeast(8.0))
    val below = p.bottom + 6 + h <= vh - 8
    val top = if (below) p.bottom + 6 else (p.top - 6 - h).coerceAtLeast(8.0)
    E("div", "pickscrim", onClick = { Ui.rxPick = null })
    if (!expanded) {
        E("div", "pop rxpick rx", "left:${left}px;top:${top}px;max-width:${actualW}px;transform-origin:${if (below) "top" else "bottom"}", attrs = mapOf("role" to "menu", "aria-label" to "Add reaction")) {
            REACTIONS.forEach { (code, emoji) ->
                E("button", "z", title = emoji, onClick = { Ui.rxPick = null; p.onPick(code) }) { E("span", "e") { T(emoji) } }
            }
            E("button", "z", title = "More emojis", attrs = mapOf("aria-label" to "More emojis"), onClick = { expanded = true }) { Icon("more_horiz", "s") }
        }
    } else {
        E("div", "pop rxpick full", "left:${left}px;top:${top}px;width:${actualW}px;transform-origin:${if (below) "top" else "bottom"}", attrs = mapOf("role" to "dialog", "aria-label" to "Emoji picker")) {
            Input(InputType.Search) {
                classes("inp")
                placeholder("Search emoji…")
                attr("aria-label", "Search emoji")
                style { property("margin-bottom", "8px") }
                value(query)
                onInput { query = it.value }
                ref { it.focus(); onDispose { } }
            }
            val q = query.trim().lowercase()
            val list = if (q.isEmpty()) FULL_EMOJIS else FULL_EMOJIS.filter { (e, k) -> e.contains(q) || k.contains(q) }
            E("div", "rxgrid") {
                list.forEach { (emoji, kw) ->
                    val code = REACTIONS.firstOrNull { it.second == emoji }?.first ?: emoji
                    E("button", "z", title = kw.substringBefore(' '), onClick = { Ui.rxPick = null; p.onPick(code) }) { E("span", "e") { T(emoji) } }
                }
            }
        }
    }
}

/** One entry of a [PopMenu]. */
class MenuItem(
    val icon: String, val label: String, val danger: Boolean = false,
    /** Drawn instead of [icon] when set (e.g. a project's own icon). */
    val lead: (@Composable () -> Unit)? = null,
    /** Drawn instead of [label] text when set (e.g. a styled wordmark). */
    val labelContent: (@Composable () -> Unit)? = null,
    /** Greyed text at the right end, such as a shortcut or trailing detail. */
    val hint: String? = null,
    /** The current choice: filled, with a check mark at the right (before any shortcut or detail). */
    val checked: Boolean = false,
    /** Renders a subtle horizontal divider right above this menu item. */
    val dividerBefore: Boolean = false,
    /** Optional count shown straight after the label, 8px apart. */
    val count: Int? = null,
    /** Optional keyboard shortcut keys shown at the right end, after any check mark. */
    val keys: List<String> = emptyList(),
    val action: () -> Unit,
)

/** A small action menu drawn in the overlay layer: under the button it belongs to, or at the pointer after a right click. */
class PopMenu(val left: Double, val top: Double, val bottom: Double, val right: Double, val items: List<MenuItem>, val wide: Boolean = false)

fun openMenu(e: Event, items: List<MenuItem>, wide: Boolean = false) {
    val el = (e.target as? Element)?.closest("button") ?: return
    val r = el.getBoundingClientRect()
    Ui.popMenu = PopMenu(r.left, r.top, r.bottom, r.right, items, wide)
}

/** The same menu at the pointer. Used for right clicks, long presses and the keyboard's menu key. */
fun openMenuAt(e: MouseEvent, items: List<MenuItem>) {
    if (items.isEmpty()) return
    e.preventDefault()
    e.stopPropagation()
    val x = e.clientX.toDouble()
    val y = e.clientY.toDouble()
    Ui.popMenu = PopMenu(x, y, y, x, items)
}

/**
 * Gives a row or card its menu: right click, a long press by touch ([LongPress]), and the menu key or Shift F10 while the
 * row or something in it has the focus. Shift with a right click keeps the browser's own menu within reach.
 */
fun AttrsScope<Element>.rowMenu(items: () -> List<MenuItem>) {
    attr("data-menu", "")
    addEventListener("contextmenu") { ev ->
        val e = ev.nativeEvent as MouseEvent
        if (!e.shiftKey) openMenuAt(e, items())
    }
}

/** A field that opens our own list instead of the browser's. [options] are value and label. */
@Composable
fun PickField(value: String, options: List<Pair<String, String>>, label: String, autofocus: Boolean = false, onPick: (String) -> Unit) {
    Button({
        classes("inp", "pick"); attr("type", "button"); attr("aria-haspopup", "menu"); attr("aria-label", label)
        onClick { e ->
            e.preventDefault(); e.stopPropagation()
            openMenu(e.nativeEvent, options.map { (k, text) -> MenuItem("", text, checked = k == value) { onPick(k) } }, wide = true)
        }
        if (autofocus) ref { it.focus(); onDispose { } }
    }) {
        E("span", "grow ell") { T(options.firstOrNull { it.first == value }?.second ?: value) }
        E("span", "end") { Icon("expand_more", "s") }
    }
}

private const val EDGE = 8.0

/** Places the menu once its real size is known: under its anchor or, without room, above it, always inside the window. */
private fun placeMenu(el: HTMLElement, p: PopMenu) {
    val vw = window.innerWidth.toDouble(); val vh = window.innerHeight.toDouble()
    val point = p.left == p.right
    if (p.wide) el.style.minWidth = "${p.right - p.left}px"
    val gap = if (point) 0.0 else 4.0
    val roomBelow = vh - p.bottom - gap - EDGE
    val roomAbove = p.top - gap - EDGE
    val w = el.offsetWidth.toDouble()
    val h = el.offsetHeight.toDouble()
    val below = h <= roomBelow || roomBelow >= roomAbove
    val height = minOf(h, if (below) roomBelow else roomAbove).coerceAtLeast(minOf(h, 120.0))
    val fromRight = !point && !p.wide && p.left > vw / 2
    val left = (if (fromRight) p.right - w else p.left).coerceIn(EDGE, (vw - w - EDGE).coerceAtLeast(EDGE))
    val top = (if (below) p.bottom + gap else p.top - gap - height).coerceIn(EDGE, (vh - height - EDGE).coerceAtLeast(EDGE))
    el.style.left = "${left}px"
    el.style.top = "${top}px"
    el.style.maxHeight = "${height}px"
    el.style.setProperty("transform-origin", (if (below) "top" else "bottom") + (if (fromRight) " right" else " left"))
}

/** Moves the keyboard focus inside a menu; [step] 0 jumps to the first entry and null to the last. */
private fun moveIn(menu: HTMLElement, step: Int?) {
    val rows = menu.querySelectorAll("[role^=menuitem]").asList().map { it as HTMLElement }
    if (rows.isEmpty()) return
    val at = rows.indexOf(document.activeElement)
    val next = when {
        step == null -> rows.lastIndex
        step == 0 -> 0
        at < 0 -> if (step > 0) 0 else rows.lastIndex
        else -> (at + step + rows.size) % rows.size
    }
    rows[next].focus()
}

@Composable
fun MenuLayer() {
    val p = Ui.popMenu ?: return
    val choice = p.items.any { it.checked }
    E("div", "pickscrim", onClick = { Ui.popMenu = null })
    key(p) {
        Div({
            classes("pop", "popmenu"); attr("role", "menu"); attr("tabindex", "-1")
            onKeyDown { e ->
                val menu = e.currentTarget as? HTMLElement ?: return@onKeyDown
                when (e.key) {
                    "ArrowDown" -> { e.preventDefault(); moveIn(menu, 1) }
                    "ArrowUp" -> { e.preventDefault(); moveIn(menu, -1) }
                    "Home" -> { e.preventDefault(); moveIn(menu, 0) }
                    "End" -> { e.preventDefault(); moveIn(menu, null) }
                    "Tab" -> { e.preventDefault(); Ui.popMenu = null }
                    "Enter", " " -> (document.activeElement as? HTMLElement)?.takeIf { it !== menu }?.let { e.preventDefault(); it.click() }
                }
                if (e.key != "Escape") e.stopPropagation()
            }
            ref { el ->
                val before = document.activeElement as? HTMLElement
                placeMenu(el, p)
                el.focus()
                onDispose { if (document.activeElement == null || document.activeElement === document.body) before?.focus() }
            }
            onMouseMove { e ->
                val menu = e.currentTarget as? HTMLElement ?: return@onMouseMove
                val active = document.activeElement as? HTMLElement
                if (active != null && active !== menu && menu.contains(active)) menu.focus()
            }
            onMouseLeave { e ->
                val menu = e.currentTarget as? HTMLElement ?: return@onMouseLeave
                val active = document.activeElement as? HTMLElement
                if (active != null && active !== menu && menu.contains(active)) menu.focus()
            }
            addEventListener("contextmenu") { it.preventDefault() }
        }) {
            p.items.forEach { item ->
                if (item.dividerBefore) E("div", "mdiv", attrs = mapOf("role" to "separator"))
                E(
                    "div", "mi" + (if (item.checked) " on" else "") + (if (item.danger) " danger" else ""),
                    attrs = mapOf("role" to if (choice) "menuitemradio" else "menuitem", "tabindex" to "-1") +
                        if (choice) mapOf("aria-checked" to item.checked.toString()) else emptyMap(),
                    onClick = { Ui.popMenu = null; item.action() },
                ) {
                    val lead = item.lead
                    if (lead != null) lead() else if (item.icon.isNotEmpty()) Icon(item.icon)
                    val rowCount = item.count?.toString()
                        ?: item.hint?.takeIf { choice && it.isNotEmpty() && it.all(Char::isDigit) }
                    val rowHint = if (rowCount != null && item.count == null) null else item.hint
                    val labelContent = item.labelContent
                    if (rowCount != null) {
                        if (labelContent != null) labelContent() else E("span", "ell") { T(item.label) }
                        E("span", "mi-cnt num") { T(rowCount) }
                    } else {
                        if (labelContent != null) labelContent() else E("span", "grow") { T(item.label) }
                    }
                    if (item.checked) E("span", "mchk") { Icon("check") }
                    if (item.keys.isNotEmpty()) {
                        E("span", "end kbds") { Kbd(*item.keys.toTypedArray()) }
                    } else {
                        rowHint?.let { E("span", "end") { T(it) } }
                    }
                }
            }
        }
    }
}
