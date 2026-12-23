package space.ditto.web.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.window
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.dom.Input
import org.w3c.dom.Element
import org.w3c.dom.events.Event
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
                style { property("min-height", "36px"); property("padding", "0 12px"); property("font-size", "14px"); property("margin-bottom", "8px") }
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
    /** Drawn instead of [label] text when set (e.g. styled wordmarks like ditto.). */
    val labelContent: (@Composable () -> Unit)? = null,
    /** A trailing check mark: the current choice. */
    val checked: Boolean = false,
    /** Renders a subtle horizontal divider right above this menu item. */
    val dividerBefore: Boolean = false,
    val action: () -> Unit,
)

/** A small action menu drawn in the overlay layer, anchored at a button. */
class PopMenu(val left: Double, val top: Double, val bottom: Double, val right: Double, val items: List<MenuItem>)

fun openMenu(e: Event, items: List<MenuItem>) {
    val el = (e.target as? Element)?.closest("button") ?: return
    val r = el.getBoundingClientRect()
    Ui.popMenu = PopMenu(r.left, r.top, r.bottom, r.right, items)
}

private const val MENU_W = 220

@Composable
fun MenuLayer() {
    val p = Ui.popMenu ?: return
    val vw = window.innerWidth.toDouble(); val vh = window.innerHeight.toDouble()
    val coarse = window.matchMedia("(pointer: coarse)").matches
    val rowH = if (coarse) 48.0 else 44.0
    val h = p.items.size * rowH + 16.0
    val w = minOf(MENU_W.toDouble(), (vw - 16.0).coerceAtLeast(160.0))
    val left = (p.right - w).coerceIn(8.0, (vw - w - 8.0).coerceAtLeast(8.0))
    val spaceBelow = (vh - p.bottom - 14.0).coerceAtLeast(120.0)
    val spaceAbove = (p.top - 14.0).coerceAtLeast(120.0)
    val below = spaceBelow >= h || spaceBelow >= spaceAbove
    val availH = minOf(if (below) spaceBelow else spaceAbove, (vh - 16.0).coerceAtLeast(120.0))
    val actualH = minOf(h, availH)
    val top = if (below) {
        (p.bottom + 6.0).coerceAtMost((vh - actualH - 8.0).coerceAtLeast(8.0))
    } else {
        (p.top - 6.0 - actualH).coerceAtLeast(8.0)
    }
    E("div", "pickscrim", onClick = { Ui.popMenu = null })
    E(
        "div",
        "pop popmenu",
        "left:${left}px;top:${top}px;width:${w}px;max-height:${availH.toInt()}px;transform-origin:${if (below) "top" else "bottom"}",
        attrs = mapOf("role" to "menu"),
    ) {
        p.items.forEach { it ->
            if (it.dividerBefore) E("div", "mdiv", attrs = mapOf("role" to "separator"))
            E("div", "mi" + (if (it.checked) " on" else "") + (if (it.danger) " danger" else ""), attrs = mapOf("role" to "menuitem"), onClick = { Ui.popMenu = null; it.action() }) {
                val lead = it.lead
                if (lead != null) lead() else Icon(it.icon)
                val labelContent = it.labelContent
                if (labelContent != null) labelContent() else T(it.label)
                if (it.checked) E("span", "mchk", "margin-left:auto") { Icon("check") }
            }
        }
    }
}
