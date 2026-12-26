package space.ditto.web

import kotlinx.browser.document
import kotlinx.browser.localStorage
import kotlinx.browser.window
import org.w3c.dom.Element
import org.w3c.dom.events.Event
import org.w3c.dom.pointerevents.PointerEvent

private const val KEY = "ds-pointer"
/** Longer than the click that follows a tap, so that nothing moves away under the finger. */
private const val AFTER_TAP_MS = 400

/**
 * Whether the page has a finger's larger sizes, `data-touch`. The browser's own `pointer: coarse` only describes the
 * device, and a laptop with a touch screen can say it while someone works with a mouse. So the page starts with the sizes
 * of the last pointer used here, and without one a wide screen that has a mouse gets the mouse's. A tap switches to the
 * finger's sizes. A mouse never changes the page it moves on: its sizes come with the next page. A pen changes nothing.
 */
object Pointer {
    val touch: Boolean get() = document.documentElement?.hasAttribute("data-touch") == true

    private var mouseUsed = false

    fun install() {
        val last = runCatching { localStorage.getItem(KEY) }.getOrNull()
        fun matches(query: String) = window.matchMedia(query).matches
        set(when (last) {
            // A tablet whose mouse is gone is a tablet again.
            "mouse" -> matches("(pointer: coarse)") && !matches("(any-pointer: fine)")
            "touch" -> matches("(any-pointer: coarse)")
            else -> matches("(pointer: coarse)") && !(matches("(any-pointer: fine)") && matches("(min-width: 840px)"))
        })
        document.addEventListener("pointermove", { ev ->
            if ((ev as PointerEvent).pointerType == "mouse" && !mouseUsed) { mouseUsed = true; remember("mouse") }
        }, true)
        val lifted: (Event) -> Unit = { ev ->
            val e = ev as PointerEvent
            if (e.pointerType == "touch" && (mouseUsed || !touch)) window.setTimeout({ finger(e.clientX, e.clientY) }, AFTER_TAP_MS)
        }
        document.addEventListener("pointerup", lifted, true)
        document.addEventListener("pointercancel", lifted, true)
    }

    /** Another page opens: the moment for a mouse to get its sizes back. */
    fun pageOpens() { if (mouseUsed && touch) set(false) }

    /** A finger is in use, at this place. The page scrolls so that what lies under it stays there. */
    fun finger(x: Int, y: Int) {
        mouseUsed = false
        remember("touch")
        if (touch) return
        val at = document.elementFromPoint(x.toDouble(), y.toDouble())
        val before = at?.getBoundingClientRect()?.top
        set(true)
        if (at == null || before == null) return
        generateSequence(at.parentElement) { it.parentElement }.firstOrNull(::scrolls)?.let {
            it.scrollTop += at.getBoundingClientRect().top - before
        }
    }

    private fun remember(pointer: String) { runCatching { localStorage.setItem(KEY, pointer) } }

    private fun scrolls(el: Element) = el.scrollHeight > el.clientHeight + 1 && window.getComputedStyle(el).overflowY in listOf("auto", "scroll")

    private fun set(touch: Boolean) {
        document.documentElement?.let { if (touch) it.setAttribute("data-touch", "") else it.removeAttribute("data-touch") }
    }
}
