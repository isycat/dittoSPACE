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
 * Whether a finger or a mouse is in use right now. `data-touch` on the page gives a finger its larger sizes. The
 * browser's own `pointer: coarse` only describes the device, and a laptop with a touch screen can say it while someone
 * works with a mouse. So it is the first guess, and the pointer that is really used decides. A pen changes nothing.
 */
object Pointer {
    val touch: Boolean get() = document.documentElement?.hasAttribute("data-touch") == true

    fun install() {
        val last = runCatching { localStorage.getItem(KEY) }.getOrNull()
        fun matches(query: String) = window.matchMedia(query).matches
        set(when (last) {
            // A tablet whose mouse is gone is a tablet again.
            "mouse" -> matches("(pointer: coarse)") && !matches("(any-pointer: fine)")
            "touch" -> matches("(any-pointer: coarse)")
            else -> matches("(pointer: coarse)")
        })
        document.addEventListener("pointermove", { ev ->
            val e = ev as PointerEvent
            if (e.pointerType == "mouse" && touch) use(false, e.clientX, e.clientY)
        }, true)
        val lifted: (Event) -> Unit = { ev ->
            val e = ev as PointerEvent
            if (e.pointerType == "touch" && !touch) window.setTimeout({ finger(e.clientX, e.clientY) }, AFTER_TAP_MS)
        }
        document.addEventListener("pointerup", lifted, true)
        document.addEventListener("pointercancel", lifted, true)
    }

    /** A finger is in use, at this place. */
    fun finger(x: Int, y: Int) { if (!touch) use(true, x, y) }

    /** Changes the sizes, and scrolls so that what lies under the pointer stays there. */
    private fun use(touch: Boolean, x: Int, y: Int) {
        val at = document.elementFromPoint(x.toDouble(), y.toDouble())
        val before = at?.getBoundingClientRect()?.top
        set(touch)
        runCatching { localStorage.setItem(KEY, if (touch) "touch" else "mouse") }
        if (at == null || before == null) return
        generateSequence(at.parentElement) { it.parentElement }.firstOrNull(::scrolls)?.let {
            it.scrollTop += at.getBoundingClientRect().top - before
        }
    }

    private fun scrolls(el: Element) = el.scrollHeight > el.clientHeight + 1 && window.getComputedStyle(el).overflowY in listOf("auto", "scroll")

    private fun set(touch: Boolean) {
        document.documentElement?.let { if (touch) it.setAttribute("data-touch", "") else it.removeAttribute("data-touch") }
    }
}
