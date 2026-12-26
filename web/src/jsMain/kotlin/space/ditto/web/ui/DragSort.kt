package space.ditto.web.ui

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.asList
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.pointerevents.PointerEvent
import kotlin.math.abs
import kotlin.math.hypot

/** Where a dragged row was let go: next to the row [beside], above it when [before], in that row's [group]. */
class Drop(val moved: String, val beside: String, val before: Boolean, val group: String)

private const val LIFT_PX = 8.0
private const val PRESS_MS = 280
private const val EDGE_PX = 64.0
private const val SETTLE_MS = 200

/**
 * Reordering a list by dragging. Rows carry `data-drag` (their id) and `data-group`; the whole row is the handle. A
 * mouse lifts it after 8 px, a finger after a short press. A finger that lets go without moving gets the row's menu.
 * A line shows where it lands, the list scrolls near an edge,
 * and Escape puts the row back.
 *
 * Call it with the element that holds the rows; run the returned function when that element goes away.
 */
fun sortByDragging(list: HTMLElement, onDrop: (Drop) -> Unit): () -> Unit {
    var row: HTMLElement? = null
    var ghost: HTMLElement? = null
    var line: HTMLElement? = null
    var pointer = -1
    var startX = 0.0; var startY = 0.0
    var x = 0.0; var y = 0.0
    var grabX = 0.0; var grabY = 0.0
    var press = 0
    var frame = 0
    var target: Drop? = null
    /** After a drag the browser still sends a click to what lies under the pointer. */
    var swallowClick = false

    fun rows() = list.querySelectorAll("[data-drag]").asList().map { it as HTMLElement }
    fun scroller(): Element? = generateSequence(list.parentElement) { it.parentElement }
        .firstOrNull { it.scrollHeight > it.clientHeight + 1 && window.getComputedStyle(it).overflowY in listOf("auto", "scroll") }

    fun stop() {
        window.clearTimeout(press)
        window.cancelAnimationFrame(frame)
        row?.classList?.remove("carried")
        document.body?.classList?.remove("dragging")
        ghost?.remove(); line?.remove()
        row = null; ghost = null; line = null; target = null; pointer = -1
    }

    fun aim() {
        val from = row ?: return
        val mark = line ?: return
        val all = rows()
        class Gap(val at: Double, val beside: HTMLElement, val before: Boolean)
        val gaps = all.flatMapIndexed { i, r ->
            val box = r.getBoundingClientRect()
            val group = r.getAttribute("data-group")
            val above = all.getOrNull(i - 1)?.takeIf { it.getAttribute("data-group") == group }
            val top = if (above != null) (above.getBoundingClientRect().bottom + box.top) / 2 else box.top - 4
            listOfNotNull(
                Gap(top, r, true),
                Gap(box.bottom + 4, r, false).takeIf { all.getOrNull(i + 1)?.getAttribute("data-group") != group },
            )
        }
        val gap = gaps.minByOrNull { abs(it.at - y) } ?: return
        val i = all.indexOf(from)
        val group = gap.beside.getAttribute("data-group").orEmpty()
        val sameGroup = group == from.getAttribute("data-group").orEmpty()
        // Next to itself is where it already is.
        val stays = gap.beside === from ||
            sameGroup && (gap.before && all.getOrNull(i + 1) === gap.beside || !gap.before && all.getOrNull(i - 1) === gap.beside)
        target = if (stays) null else Drop(from.getAttribute("data-drag").orEmpty(), gap.beside.getAttribute("data-drag").orEmpty(), gap.before, group)
        val box = gap.beside.getBoundingClientRect()
        mark.style.display = if (stays) "none" else ""
        mark.style.left = "${box.left}px"
        mark.style.width = "${box.width}px"
        mark.style.top = "${gap.at - 1}px"
    }

    fun step() {
        val g = ghost ?: return
        g.style.transform = "translate(${x - grabX}px, ${y - grabY}px)"
        scroller()?.let { s ->
            val box = s.getBoundingClientRect()
            val up = (box.top + EDGE_PX - y).coerceIn(0.0, EDGE_PX)
            val down = (y - (box.bottom - EDGE_PX)).coerceIn(0.0, EDGE_PX)
            if (up > 0 || down > 0) {
                val by = js("({behavior:'instant'})")
                by.top = (down - up) / 4
                s.asDynamic().scrollBy(by)
            }
        }
        aim()
        frame = window.requestAnimationFrame { step() }
    }

    fun lift() {
        val from = row ?: return
        val box = from.getBoundingClientRect()
        grabX = startX - box.left; grabY = startY - box.top
        ghost = (from.cloneNode(true) as HTMLElement).also {
            it.classList.add("lifted")
            it.removeAttribute("data-drag")
            it.style.width = "${box.width}px"
            it.style.height = "${box.height}px"
            document.body?.appendChild(it)
        }
        line = (document.createElement("div") as HTMLElement).also { it.className = "dropline"; document.body?.appendChild(it) }
        from.classList.add("carried")
        document.body?.classList?.add("dragging")
        swallowClick = true
        step()
    }

    val down = { ev: Event ->
        val e = ev as PointerEvent
        val at = e.target as? Element
        val r = at?.closest("[data-drag]") as? HTMLElement
        swallowClick = false
        if (r != null && pointer < 0 && e.button.toInt() == 0 && at.closest("a, input, textarea, [data-nodrag]") == null) {
            row = r; pointer = e.pointerId
            startX = e.clientX.toDouble(); startY = e.clientY.toDouble(); x = startX; y = startY
            if (e.pointerType != "mouse") press = window.setTimeout({
                window.navigator.asDynamic().vibrate?.call(window.navigator, 10)
                lift()
            }, PRESS_MS)
        }
    }
    val move = { ev: Event ->
        val e = ev as PointerEvent
        if (e.pointerId == pointer) {
            x = e.clientX.toDouble(); y = e.clientY.toDouble()
            if (ghost == null && hypot(x - startX, y - startY) >= LIFT_PX) { if (e.pointerType == "mouse") lift() else stop() }
        }
    }
    val up = { ev: Event ->
        val e = ev as PointerEvent
        if (e.pointerId == pointer) {
            val still = hypot(x - startX, y - startY) < LIFT_PX
            val held = row.takeIf { ghost != null && still && e.pointerType != "mouse" }
            val drop = target.takeIf { !still }
            val mark = line
            val g = ghost
            if (g != null && mark != null && drop != null) {
                // Let it settle on its place, then hand the drop on.
                val top = mark.getBoundingClientRect().top; val left = mark.getBoundingClientRect().left
                ghost = null
                g.style.transition = "transform ${SETTLE_MS}ms cubic-bezier(.2, 0, 0, 1), opacity ${SETTLE_MS}ms"
                g.style.transform = "translate(${left}px, ${top}px)"
                g.style.opacity = "0"
                window.setTimeout({ g.remove() }, SETTLE_MS)
            }
            stop()
            if (drop != null) onDrop(drop)
            if (held != null) askForMenu(held, e.clientX, e.clientY)
        }
    }
    val cancel = { ev: Event -> if ((ev as PointerEvent).pointerId == pointer) stop() }
    val key = { ev: Event -> if (ghost != null && (ev as KeyboardEvent).key == "Escape") { ev.preventDefault(); ev.stopPropagation(); stop() } }
    val touch = { ev: Event -> if (ghost != null) ev.preventDefault() }
    val click = { ev: Event -> if (swallowClick) { swallowClick = false; ev.preventDefault(); ev.stopPropagation() } }
    // A long press lifts the row, so the menu waits until the row is let go in its place.
    val context = { ev: Event -> if (ghost != null) { ev.preventDefault(); ev.stopPropagation() } }

    val active = js("({passive:false})")
    list.addEventListener("pointerdown", down)
    window.addEventListener("pointermove", move)
    window.addEventListener("pointerup", up)
    window.addEventListener("pointercancel", cancel)
    window.addEventListener("keydown", key, true)
    list.asDynamic().addEventListener("touchmove", touch, active)
    list.addEventListener("click", click, true)
    list.addEventListener("contextmenu", context, true)
    return {
        stop()
        list.removeEventListener("pointerdown", down)
        window.removeEventListener("pointermove", move)
        window.removeEventListener("pointerup", up)
        window.removeEventListener("pointercancel", cancel)
        window.removeEventListener("keydown", key, true)
        list.removeEventListener("touchmove", touch)
        list.removeEventListener("click", click, true)
        list.removeEventListener("contextmenu", context, true)
    }
}
