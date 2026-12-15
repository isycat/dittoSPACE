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
