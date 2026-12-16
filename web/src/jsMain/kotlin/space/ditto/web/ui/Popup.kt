package space.ditto.web.ui

import androidx.compose.runtime.Composable
import kotlinx.browser.window
import org.w3c.dom.Element
import org.w3c.dom.events.Event
import space.ditto.web.REACTIONS
import space.ditto.web.Ui

/** An emoji picker request: where to anchor it (viewport px) and what to do with the pick. */
class RxPick(val left: Double, val top: Double, val bottom: Double, val right: Double, val onPick: (String) -> Unit)

/** Opens the reaction picker under (or above) the element that was clicked. */
fun openRxPicker(e: Event, onPick: (String) -> Unit) {
    val el = (e.target as? Element)?.closest("button") ?: return
    val r = el.getBoundingClientRect()
    Ui.rxPick = RxPick(r.left, r.top, r.bottom, r.right, onPick)
}

private const val PICK_W = 8 * 40 + 16
private const val PICK_H = 52

/**
 * Top-level overlay layer for the reaction picker: position fixed at the app root, above every pane, clamped to the
 * viewport and flipped above the anchor when there is no room below. A transparent scrim closes it on outside click.
 */
@Composable
fun RxPicker() {
    val p = Ui.rxPick ?: return
    val vw = window.innerWidth.toDouble(); val vh = window.innerHeight.toDouble()
    val left = p.left.coerceIn(8.0, (vw - PICK_W - 8).coerceAtLeast(8.0))
    val below = p.bottom + 6 + PICK_H <= vh - 8
    val top = if (below) p.bottom + 6 else (p.top - 6 - PICK_H).coerceAtLeast(8.0)
    E("div", "pickscrim", onClick = { Ui.rxPick = null })
    E("div", "pop rxpick rx", "left:${left}px;top:${top}px;transform-origin:${if (below) "top" else "bottom"}", attrs = mapOf("role" to "menu", "aria-label" to "Add reaction")) {
        REACTIONS.forEach { (code, emoji) ->
            E("button", "z", title = emoji, onClick = { Ui.rxPick = null; p.onPick(code) }) { E("span", "e") { T(emoji) } }
        }
    }
}

/** One entry of a [PopMenu]. */
class MenuItem(
    val icon: String, val label: String, val danger: Boolean = false,
    /** Drawn instead of [icon] when set (e.g. a project's own icon). */
    val lead: (@Composable () -> Unit)? = null,
    /** A trailing check mark: the current choice. */
    val checked: Boolean = false,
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
    val h = p.items.size * 44.0 + 16
    val left = (p.right - MENU_W).coerceIn(8.0, (vw - MENU_W - 8).coerceAtLeast(8.0))
    val below = p.bottom + 6 + h <= vh - 8
    val top = if (below) p.bottom + 6 else (p.top - 6 - h).coerceAtLeast(8.0)
    E("div", "pickscrim", onClick = { Ui.popMenu = null })
    E("div", "pop popmenu", "left:${left}px;top:${top}px;width:${MENU_W}px;transform-origin:${if (below) "top" else "bottom"}", attrs = mapOf("role" to "menu")) {
        p.items.forEach { it ->
            E("div", "mi" + if (it.danger) " danger" else "", attrs = mapOf("role" to "menuitem"), onClick = { Ui.popMenu = null; it.action() }) {
                val lead = it.lead
                if (lead != null) lead() else Icon(it.icon)
                T(it.label)
                if (it.checked) E("span", "", "margin-left:auto;display:inline-grid") { Icon("check") }
            }
        }
    }
}
