package space.ditto.web.ui

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.Element
import org.w3c.dom.events.Event
import org.w3c.dom.events.MouseEvent
import org.w3c.dom.events.MouseEventInit
import org.w3c.dom.pointerevents.PointerEvent
import space.ditto.web.Pointer
import kotlin.math.hypot

private const val HOLD_MS = 500
private const val SLIP_PX = 10.0

/** Opens the menu of the row at [target], where a finger is held, as a right click there would. */
fun askForMenu(target: Element, x: Int, y: Int) {
    // First, so that the menu is measured at its size for a finger.
    Pointer.finger(x, y)
    target.dispatchEvent(MouseEvent("contextmenu", MouseEventInit(clientX = x, clientY = y, bubbles = true, cancelable = true)))
}

/**
 * A finger held on a row with a menu ([rowMenu]) opens it. Android sends `contextmenu` for that by itself, iPhones and
 * iPads don't, so it is timed here for all of them.
 */
object LongPress {
    private var timer = 0
    private var x = 0
    private var y = 0
    private var opened = false
    private var row: Element? = null

    fun install() {
        document.addEventListener("pointerdown", { ev ->
            val e = ev as PointerEvent
            stop()
            opened = false
            val at = e.target as? Element
            val held = at?.closest("[data-menu]")
            if (e.pointerType == "touch" && e.isPrimary && held != null && at.closest("input, textarea") == null) {
                row = held
                held.setAttribute("data-held", "")
                x = e.clientX; y = e.clientY
                timer = window.setTimeout({
                    // A row that can be dragged is in the air by now. It opens its menu when it is let go where it was.
                    if (document.body?.classList?.contains("dragging") != true) { opened = true; askForMenu(at, x, y) }
                }, HOLD_MS)
            }
        }, true)
        document.addEventListener("pointermove", { ev ->
            val e = ev as PointerEvent
            if (hypot((e.clientX - x).toDouble(), (e.clientY - y).toDouble()) > SLIP_PX) stop()
        }, true)
        val end: (Event) -> Unit = { stop() }
        document.addEventListener("pointerup", end, true)
        document.addEventListener("pointercancel", end, true)
        // The browser's own answer to the same press: its menu event, and the click when the finger lifts.
        document.addEventListener("contextmenu", { e -> if (opened && e.isTrusted) swallow(e) else stop() }, true)
        document.addEventListener("click", { e -> if (opened && e.isTrusted) { opened = false; swallow(e) } }, true)
    }

    private fun stop() {
        window.clearTimeout(timer)
        row?.removeAttribute("data-held")
        row = null
    }

    private fun swallow(e: Event) { e.preventDefault(); e.stopPropagation() }
}
