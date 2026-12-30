package space.ditto.web.ui

import kotlinx.browser.document
import kotlinx.browser.window
import org.jetbrains.compose.web.attributes.AttrsScope
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event

/**
 * The attributes of an element whose tooltip shows keys. A browser's own `title` tooltip can only show text, and a
 * key is always shown as a keycap ([Kbd]), so these are drawn by [Tooltips]. [label] is the words, [keys] one keycap
 * each. It does not name the element: an icon button still needs its own `aria-label`.
 */
fun tipAttrs(label: String, vararg keys: String, side: String = ""): Map<String, String> = buildMap {
    put("data-tip", label)
    if (keys.isNotEmpty()) put("data-keys", keys.joinToString(" "))
    if (side.isNotEmpty()) put("data-tip-side", side)
}

fun AttrsScope<*>.tip(label: String, vararg keys: String, side: String = "") {
    tipAttrs(label, *keys, side = side).forEach { (k, v) -> attr(k, v) }
}

/** One floating tooltip for every element with `data-tip`: on mouse hover, and on focus reached with Tab. */
object Tooltips {
    private const val DELAY_MS = 400
    private var anchor: Element? = null
    private var box: HTMLElement? = null
    private var timer = 0
    private var watch = 0
    private var tabbed = false

    fun install() {
        document.addEventListener("pointerover", { e: Event ->
            if (e.asDynamic().pointerType != "touch") {
                val el = tipped(e)
                if (el != anchor) { if (el == null) hide() else schedule(el) }
            }
        }, true)
        // The pointer left the window.
        document.addEventListener("pointerout", { e: Event -> if (e.asDynamic().relatedTarget == null) hide() }, true)
        document.addEventListener("pointerdown", { _: Event -> tabbed = false; dismiss() }, true)
        document.addEventListener("keydown", { e: Event -> tabbed = e.asDynamic().key == "Tab"; dismiss() }, true)
        // Only Tab: a dialog that focuses its close button as it opens must not show a tooltip.
        document.addEventListener("focusin", { e: Event -> if (tabbed) tipped(e)?.let { schedule(it) } }, true)
        document.addEventListener("focusout", { _: Event -> hide() }, true)
        document.addEventListener("scroll", { _: Event -> hide() }, true)
        window.addEventListener("blur", { _: Event -> hide() })
    }

    private fun tipped(e: Event): Element? = (e.target as? Element)?.closest("[data-tip]")

    private fun schedule(el: Element) {
        hide()
        anchor = el
        timer = window.setTimeout({ show(el) }, DELAY_MS)
    }

    /** Hides it, but keeps the element under the pointer as seen, so it does not come back until the pointer leaves. */
    private fun dismiss() {
        window.clearTimeout(timer)
        window.clearInterval(watch)
        box?.remove()
        box = null
    }

    private fun hide() {
        dismiss()
        anchor = null
    }

    private fun show(el: Element) {
        // Not over the menu the element has just opened.
        if (!el.isConnected || el.getAttribute("aria-expanded") == "true" && el.getAttribute("aria-haspopup") != null) return
        val label = el.getAttribute("data-tip") ?: return
        val tip = document.createElement("div") as HTMLElement
        tip.className = "keytip"
        tip.setAttribute("role", "tooltip")
        tip.appendChild(document.createTextNode(label))
        val keys = el.getAttribute("data-keys")?.split(' ')?.filter { it.isNotEmpty() }.orEmpty()
        if (keys.isNotEmpty()) {
            val caps = document.createElement("span") as HTMLElement
            caps.className = "kbds"
            keys.forEach { k -> caps.appendChild(document.createElement("kbd").also { it.textContent = k }) }
            tip.appendChild(caps)
        }
        document.body?.appendChild(tip)
        box = tip
        place(el, tip)
        // The element can be removed or renamed under the pointer (a dialog closes, the route changes).
        watch = window.setInterval({ if (!el.isConnected || el.getAttribute("data-tip") != label) hide() }, 100)
    }

    /** Under the element, or above when there is no room; [data-tip-side=right] goes beside it (the sidebar). */
    private fun place(el: Element, tip: HTMLElement) {
        val a = el.getBoundingClientRect()
        val w = tip.offsetWidth.toDouble()
        val h = tip.offsetHeight.toDouble()
        val vw = document.documentElement!!.clientWidth.toDouble()
        val vh = document.documentElement!!.clientHeight.toDouble()
        val gap = 6.0
        var left = a.left + (a.width - w) / 2
        var top = a.bottom + gap
        if (el.getAttribute("data-tip-side") == "right" && a.right + gap + w <= vw) {
            left = a.right + gap
            top = a.top + (a.height - h) / 2
        } else if (top + h > vh) {
            top = a.top - gap - h
        }
        tip.style.left = "${left.coerceIn(4.0, maxOf(4.0, vw - w - 4))}px"
        tip.style.top = "${top.coerceIn(4.0, maxOf(4.0, vh - h - 4))}px"
    }
}
