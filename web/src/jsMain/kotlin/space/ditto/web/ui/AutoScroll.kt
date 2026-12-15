package space.ditto.web.ui

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import kotlin.math.abs
import kotlin.math.sign

/**
 * Middle-mouse autoscroll everywhere, like the other ditto apps (owner 15:59/16:00).
 *
 * Root cause of "randomly doesn't work": the browser's own autoscroll does not start when the middle button is
 * pressed on a link, and most rows here are links (backlog rows, chat rooms, overview rows, menus); on Linux and
 * macOS browsers it doesn't exist at all. So we do it ourselves, the same on every element and OS:
 * press and drag = scroll while held; press and release without moving = sticky mode until the next click or Esc.
 * A quick middle click on a link that doesn't move still opens it in a new tab.
 */
object AutoScroll {
    private const val DEAD = 12.0        // px around the anchor that don't scroll
    private const val DRAG = 6.0         // px of movement that turns it into press-and-drag
    private var installed = false
    var active = false
        private set
    private var sticky = false
    private var moved = false
    private var ox = 0.0; private var oy = 0.0
    private var mx = 0.0; private var my = 0.0
    private var tx: Element? = null; private var ty: Element? = null
    private var fx = 0.0; private var fy = 0.0   // fractional carry, so slow speeds still move
    private var raf = 0
    private var mark: HTMLElement? = null

    fun install() {
        if (installed) return
        installed = true
        document.addEventListener("mousedown", ::down, js("({capture:true})"))
        document.addEventListener("mousemove", { e -> if (active) { val d: dynamic = e; mx = d.clientX; my = d.clientY; if (abs(mx - ox) > DRAG || abs(my - oy) > DRAG) moved = true } }, js("({capture:true})"))
        document.addEventListener("mouseup", ::up, js("({capture:true})"))
        // A middle click that scrolled must not also open a link in a new tab.
        document.addEventListener("auxclick", { e -> if (suppressAux) { e.preventDefault(); e.stopPropagation(); suppressAux = false } }, js("({capture:true})"))
        document.addEventListener("keydown", { e -> if (active && (e.asDynamic().key == "Escape")) { stop(); e.preventDefault(); e.stopPropagation() } }, js("({capture:true})"))
        document.addEventListener("click", { e -> if (suppressClick) { suppressClick = false; e.preventDefault(); e.stopPropagation() } }, js("({capture:true})"))
        window.addEventListener("blur", { stop() })
    }
    private var suppressAux = false
    private var suppressClick = false

    private fun down(e: Event) {
        val d: dynamic = e
        if (active) { stop(); e.preventDefault(); e.stopPropagation(); suppressAux = d.button == 1; suppressClick = d.button == 0; return } // any click ends sticky mode
        if (d.button != 1) return
        val t = e.target as? Element ?: return
        if (t.closest("input, textarea, select, [contenteditable=''], [contenteditable='true'], [data-noautoscroll]") != null) return
        tx = scrollable(t, horizontal = true); ty = scrollable(t, horizontal = false)
        if (tx == null && ty == null) return
        e.preventDefault()   // stop the browser's own autoscroll (or paste on Linux) so they don't fight
        ox = d.clientX; oy = d.clientY; mx = ox; my = oy
        active = true; sticky = false; moved = false; fx = 0.0; fy = 0.0
        showMark(tx != null, ty != null)
        raf = window.requestAnimationFrame(::tick)
    }

    private fun up(e: Event) {
        val d: dynamic = e
        if (!active || d.button != 1) return
        if (moved) { suppressAux = true; stop() }
        else { sticky = true; suppressAux = false }   // let a plain middle click on a link still open it
    }

    private fun speed(delta: Double): Double {
        val a = abs(delta) - DEAD
        if (a <= 0) return 0.0
        // Gentle near the anchor, quick far away (px per frame).
        return sign(delta) * (a * 0.09 + a * a * 0.0016).coerceAtMost(60.0)
    }

    private fun tick(@Suppress("UNUSED_PARAMETER") ts: Double) {
        if (!active) return
        fx += speed(mx - ox); fy += speed(my - oy)
        val sx = fx.toInt(); val sy = fy.toInt()
        fx -= sx; fy -= sy
        if (sx != 0) tx?.let { it.scrollLeft = it.scrollLeft + sx }
        if (sy != 0) ty?.let { it.scrollTop = it.scrollTop + sy }
        if (sx != 0 || sy != 0) suppressAux = true
        updateCursor()
        raf = window.requestAnimationFrame(::tick)
    }

    fun stop() {
        if (!active) return
        active = false; sticky = false
        window.cancelAnimationFrame(raf)
        mark?.remove(); mark = null
        document.documentElement?.classList?.remove("autoscrolling", "as-n", "as-s", "as-e", "as-w")
        // Let scroll-end handlers (board lane snap) run now.
        listOfNotNull(tx, ty).distinct().forEach { it.dispatchEvent(Event("scrollend")) }
        tx = null; ty = null
    }

    private fun scrollable(start: Element, horizontal: Boolean): Element? {
        var el: Element? = start
        while (el != null && el != document.documentElement) {
            val cs = window.getComputedStyle(el)
            val ov = if (horizontal) cs.overflowX else cs.overflowY
            val can = if (horizontal) el.scrollWidth > el.clientWidth + 1 else el.scrollHeight > el.clientHeight + 1
            if (can && (ov == "auto" || ov == "scroll" || ov == "overlay")) return el
            el = el.parentElement
        }
        val root = document.scrollingElement ?: return null
        val can = if (horizontal) root.scrollWidth > root.clientWidth + 1 else root.scrollHeight > root.clientHeight + 1
        return if (can) root else null
    }

    private fun showMark(h: Boolean, v: Boolean) {
        val m = document.createElement("div") as HTMLElement
        m.className = "asmark" + (if (h) " h" else "") + (if (v) " v" else "")
        m.style.left = "${ox}px"; m.style.top = "${oy}px"
        document.body?.appendChild(m)
        mark = m
        document.documentElement?.classList?.add("autoscrolling")
    }

    private fun updateCursor() {
        val c = document.documentElement?.classList ?: return
        val dx = mx - ox; val dy = my - oy
        c.toggle("as-n", dy < -DEAD); c.toggle("as-s", dy > DEAD); c.toggle("as-w", dx < -DEAD); c.toggle("as-e", dx > DEAD)
    }
}
