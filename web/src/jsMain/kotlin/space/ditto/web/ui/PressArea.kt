package space.ditto.web.ui

import kotlinx.browser.document
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.asList
import org.w3c.dom.events.Event
import org.w3c.dom.events.MouseEvent
import org.w3c.dom.events.MouseEventInit
import kotlin.math.abs

/** What a finger can hit, in both directions, however small the control is drawn. */
private const val AREA_PX = 48.0
/** A longer press is a drag or asks for a menu. */
private const val TAP_MS = 280.0

private const val CONTROLS = "button, [role=button], a.btn, a.ib, a.chip, input[type=checkbox], input[type=radio]"

/**
 * Gives every control a press area of at least 48 px for a finger. A tap that hits no control goes to the nearest one
 * whose area it is in. The areas are not elements, so nothing shows, nothing moves, and none covers its neighbour.
 */
object PressArea {
    private var downAt = 0.0

    fun install() {
        document.addEventListener("pointerdown", { downAt = it.timeStamp.toDouble() }, true)
        document.addEventListener("click", ::redirect, true)
    }

    private fun redirect(ev: Event) {
        val e = ev as MouseEvent
        if (!e.isTrusted || e.defaultPrevented || e.asDynamic().pointerType != "touch" || e.timeStamp.toDouble() - downAt > TAP_MS) return
        val hit = e.target as? Element ?: return
        val control = controlFor(hit, e.clientX.toDouble(), e.clientY.toDouble()) as? HTMLElement ?: return
        if (control === hit) return
        e.preventDefault(); e.stopPropagation()
        val box = control.getBoundingClientRect()
        control.dispatchEvent(MouseEvent("click", MouseEventInit(
            clientX = (box.left + box.width / 2).toInt(), clientY = (box.top + box.height / 2).toInt(), bubbles = true, cancelable = true,
        )))
    }

    /** What a tap that hit [hit] is for: [hit] itself, or the nearest control when it hit none. */
    internal fun controlFor(hit: Element, x: Double, y: Double): Element {
        if (hit.closest("$CONTROLS, a, input, textarea, select, label, summary, [contenteditable=true]") != null) return hit
        return document.querySelectorAll(CONTROLS).asList().map { it as HTMLElement }
            .mapNotNull { c -> distance(c, x, y)?.let { c to it } }
            .sortedBy { it.second }.firstOrNull { reachable(it.first) }?.first ?: hit
    }

    /** How far the point is from the control's edge, or null when it is outside its area. */
    private fun distance(c: HTMLElement, x: Double, y: Double): Double? {
        val b = c.getBoundingClientRect()
        if (b.width == 0.0 || b.height == 0.0) return null
        val dx = abs(x - (b.left + b.width / 2)); val dy = abs(y - (b.top + b.height / 2))
        if (dx > maxOf(b.width, AREA_PX) / 2 || dy > maxOf(b.height, AREA_PX) / 2) return null
        return maxOf(dx - b.width / 2, 0.0) + maxOf(dy - b.height / 2, 0.0)
    }

    /** Not switched off, and not under a dialog or a menu. */
    private fun reachable(c: HTMLElement): Boolean {
        if (c.matches(":disabled")) return false
        val b = c.getBoundingClientRect()
        return document.elementFromPoint(b.left + b.width / 2, b.top + b.height / 2)?.let { c.contains(it) } == true
    }
}
