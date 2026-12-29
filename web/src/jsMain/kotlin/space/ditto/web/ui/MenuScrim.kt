package space.ditto.web.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.browser.document
import kotlinx.browser.window
import org.jetbrains.compose.web.dom.Div
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.MouseEvent
import org.w3c.dom.pointerevents.PointerEvent

/** Buttons that open a menu, a list or a picker. One that opens a real dialog has `data-opens-dialog`. */
private const val OPENERS = "[aria-haspopup]:not([data-opens-dialog]):not(:disabled):not([aria-disabled=true])"
private const val DIALOGS = ".itemscrim, .itemmodal, .cmdk, [role=dialog], [role=alertdialog]"

/**
 * The clear layer between an open menu and the page. A press beside the menu only closes it, and nothing there lights up.
 * The exception is a button that opens a menu itself ([MenuSwitch]): it lights up, and one press goes to its menu.
 *
 * Put it straight before the menu's own element, and in the same `key` when one menu can follow another.
 * [sheet] is a layer that dims the page, as below a dialog: it lets nothing through.
 */
@Composable
fun MenuScrim(cls: String = "scrim-clear", sheet: Boolean = false, onClose: () -> Unit) {
    val close by rememberUpdatedState(onClose)
    Div({
        classes("menuscrim", cls)
        onClick { it.stopPropagation(); close() }
        ref { el ->
            val gone = MenuSwitch.opened(el, sheet) { close() }
            onDispose { gone() }
        }
    })
}

/** Lets the pointer through an open menu's [MenuScrim] where it is over a button that opens another menu. */
object MenuSwitch {
    private class Layer(val el: HTMLElement, val opener: HTMLElement?, val sheet: Boolean, val close: () -> Unit) {
        val menu get() = el.nextElementSibling
        private var hole = ""
        val open get() = hole.isNotEmpty()

        /** Cuts a hole over [button], or closes it. Beside the button the layer still takes the pointer. */
        fun open(button: HTMLElement?) {
            val b = button?.getBoundingClientRect()
            val next = if (b == null) "" else "path(evenodd, \"M0 0H99999V99999H0ZM${b.left} ${b.top}H${b.right}V${b.bottom}H${b.left}Z\")"
            if (next == hole) return
            hole = next
            if (next.isEmpty()) { el.style.removeProperty("clip-path"); return }
            // Chrome keeps the layer as what is under a mouse that has stopped, until the layer is gone for a moment.
            el.style.setProperty("display", "none")
            el.getBoundingClientRect()
            el.style.removeProperty("display")
            el.style.setProperty("clip-path", next)
        }
    }

    private val layers = mutableListOf<Layer>()
    private var lastOpener: HTMLElement? = null
    /** Where the mouse is, or null after a touch: a finger doesn't hover. */
    private var mouse: Pair<Double, Double>? = null
    private var pressedOver: Layer? = null
    private var pressedInMenu = false

    /** After [LongPress], which takes the click that ends a long press, and before everything else that listens for clicks. */
    fun install() {
        document.addEventListener("pointermove", { point(it as PointerEvent) }, true)
        document.addEventListener("pointerdown", { ev ->
            point(ev as PointerEvent)
            pressedOver = layers.lastOrNull()
            pressedInMenu = pressedOver?.menu?.contains(ev.target as? Element) == true
        }, true)
        document.addEventListener("click", { click(it as MouseEvent) }, true)
        document.addEventListener("contextmenu", { ev ->
            lastOpener = null
            val top = layers.lastOrNull()
            // A right click on the button under the pointer is a press beside the menu too.
            if (ev.isTrusted && !ev.defaultPrevented && top != null && top.open) { stop(ev); top.close() }
        }, true)
    }

    internal fun opened(el: HTMLElement, sheet: Boolean, close: () -> Unit): () -> Unit {
        val layer = Layer(el, lastOpener, sheet, close)
        layers += layer
        aim()
        return {
            layers -= layer
            if (pressedOver === layer) pressedOver = null
            val focused = document.activeElement
            if (layer.opener?.isConnected == true && (focused == null || focused === document.body)) focus(layer.opener)
            aim()
        }
    }

    private fun point(e: PointerEvent) {
        mouse = if (e.pointerType == "touch") null else e.clientX.toDouble() to e.clientY.toDouble()
        aim()
    }

    private fun aim() {
        val top = layers.lastOrNull() ?: return
        top.open(mouse?.let { (x, y) -> openerUnder(top, x, y) })
    }

    /** The button with a menu that lies straight under the layer. */
    private fun openerUnder(top: Layer, x: Double, y: Double, touch: Boolean = false): HTMLElement? {
        if (top.sheet) return null
        top.el.style.setProperty("pointer-events", "none")
        val hit = document.elementFromPoint(x, y)
        val control = if (touch && hit != null) PressArea.controlFor(hit, x, y) else hit
        top.el.style.removeProperty("pointer-events")
        return if (top.menu?.contains(hit) == true) null else control?.closest(OPENERS) as? HTMLElement
    }

    private fun click(e: MouseEvent) {
        val target = e.target as? Element ?: return
        lastOpener = target.closest(OPENERS) as? HTMLElement
        val top = layers.lastOrNull() ?: return
        // Only a whole press beside this menu: not a key, not a click made by code, not the end of an earlier press.
        if (!e.isTrusted || e.detail == 0 || e.defaultPrevented || pressedOver !== top || pressedInMenu || top.menu?.contains(target) == true) return
        val onLayer = target === top.el
        // A dialog that opened over the menu.
        if (!onLayer && !top.open && target.closest(DIALOGS)?.contains(top.el) == false) return
        val next = if (onLayer) openerUnder(top, e.clientX.toDouble(), e.clientY.toDouble(), e.asDynamic().pointerType == "touch") else lastOpener
        if (next == null || next === top.opener) { stop(e); top.close(); return }
        focus(next)
        top.close()
        if (onLayer) { stop(e); next.click() }
    }

    private fun focus(el: HTMLElement) { el.asDynamic().focus(js("({preventScroll:true})")) }
    private fun stop(e: Event) { e.preventDefault(); e.stopImmediatePropagation() }
}
