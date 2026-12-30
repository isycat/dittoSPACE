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
/** The widest a carried row gets, in px. */
private const val CARRIED_MAX = 480.0
private const val EDGE_PX = 64.0
private const val SETTLE_MS = 200
private const val ASIDE_PX = 8

/** What a list does with the row that is carried over it. */
interface Landing {
    fun lift(row: HTMLElement)
    /** Called with the lifted ghost element when created, and null when drag ends. */
    fun ghost(el: HTMLElement?) {}
    /** The pointer is at this place. False when the row can't be dropped there. */
    fun aim(x: Double, y: Double): Boolean
    /** Whether letting go now moves the row. */
    fun lands(): Boolean
    /** What marks the place where the row would land, also when that is where it was. Null while nothing does. */
    fun mark(): Element?
    fun drop()
    /** Puts everything back as it was. Comes after [drop] too. */
    fun end()
}

/**
 * Moving rows by dragging. Rows carry `data-drag` (their id); the whole row is the handle. A mouse lifts it after 8 px, a
 * finger after a short press. A finger that lets go without moving gets the row's menu. What lies under the pointer
 * scrolls near its edges, and Escape puts the row back. The row leaves its place while it is carried. A [card] turns two
 * degrees, a row one, and a row also moves a little to the side.
 *
 * The browser's own drag and drop is not used: it needs a separate way for fingers, draws the carried row itself, and
 * loses the drop when the page changes under the pointer.
 *
 * Call it with the element that holds the rows; run the returned function when that element goes away.
 */
fun carryRows(list: HTMLElement, landing: Landing, card: Boolean): () -> Unit {
    var row: HTMLElement? = null
    var ghost: HTMLElement? = null
    var pointer = -1
    var startX = 0.0; var startY = 0.0
    var x = 0.0; var y = 0.0
    var grabX = 0.0; var grabY = 0.0
    var press = 0
    var frame = 0
    /** After a drag the browser still sends a click to what lies under the pointer. */
    var swallowClick = false

    fun stop() {
        window.clearTimeout(press)
        window.cancelAnimationFrame(frame)
        val hadGhost = ghost != null
        ghost?.parentElement?.parentElement?.remove()
        ghost = null
        if (hadGhost) {
            landing.ghost(null)
            landing.end()
        }
        row?.classList?.remove("carried")
        document.body?.classList?.remove("dragging", "nodrop")
        row = null; pointer = -1
    }

    /** Scrolls the nearest element around the pointer that can, faster the nearer the pointer is to its edge. */
    fun scroll() {
        val under = document.elementFromPoint(x, y)?.takeIf { list.contains(it) } ?: list
        fun around(can: (Element) -> Boolean) = generateSequence(under) { it.parentElement }.firstOrNull(can)
        fun style(el: Element) = window.getComputedStyle(el)
        fun push(at: Double, from: Double, to: Double) =
            ((at - (to - EDGE_PX)).coerceIn(0.0, EDGE_PX) - (from + EDGE_PX - at).coerceIn(0.0, EDGE_PX)) / 4
        around { it.scrollHeight > it.clientHeight + 1 && style(it).overflowY in SCROLLS }?.let {
            val box = it.getBoundingClientRect()
            val by = push(y, box.top, box.bottom)
            if (by != 0.0) it.scrollTop += by
        }
        around { it.scrollWidth > it.clientWidth + 1 && style(it).overflowX in SCROLLS }?.let {
            val box = it.getBoundingClientRect()
            val by = push(x, box.left, box.right)
            if (by != 0.0) it.scrollLeft += by
        }
    }

    fun aim() {
        if (landing.aim(x, y)) document.body?.classList?.remove("nodrop") else document.body?.classList?.add("nodrop")
    }

    fun step() {
        val g = ghost ?: return
        g.style.transform = if (card) "translate(${x - grabX}px, ${y - grabY}px) rotate(2deg)" else "translate(${x - grabX + ASIDE_PX}px, ${y - grabY}px) rotate(1deg)"
        scroll()
        aim()
        frame = window.requestAnimationFrame { step() }
    }

    fun lift() {
        val from = row ?: return
        val box = from.getBoundingClientRect()
        val width = minOf(box.width, CARRIED_MAX)
        // Held at the same part of its width when it is carried narrower.
        grabX = (startX - box.left) * width / box.width; grabY = startY - box.top
        // Inside copies of its list's own elements, so that it keeps its look.
        fun shell(of: Element?) = (document.createElement("div") as HTMLElement).also { it.className = of?.className.orEmpty(); it.style.display = "contents" }
        val outer = shell(list); val inner = shell(from.parentElement)
        ghost = (from.cloneNode(true) as HTMLElement).also {
            it.classList.add("lifted")
            it.removeAttribute("data-drag")
            it.style.width = "${width}px"
            it.style.setProperty("transform-origin", "${grabX}px ${grabY}px")
            it.style.height = "${box.height}px"
            inner.appendChild(it); outer.appendChild(inner); document.body?.appendChild(outer)
        }
        window.asDynamic().getSelection()?.removeAllRanges()
        landing.ghost(ghost)
        landing.lift(from)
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
        if (r != null && pointer < 0 && e.button.toInt() == 0 && at.closest("input, textarea, [data-nodrag]") == null) {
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
            x = e.clientX.toDouble(); y = e.clientY.toDouble()
            val still = hypot(x - startX, y - startY) < LIFT_PX
            val held = row.takeIf { ghost != null && still && e.pointerType != "mouse" }
            val g = ghost
            if (g != null && !still) aim()
            val mark = if (still) null else landing.mark()
            if (g != null && !still && (mark != null || landing.lands())) {
                // It settles on its place while the drop is handed on.
                val to = (mark ?: g).getBoundingClientRect()
                val shell = g.parentElement?.parentElement
                g.style.transition = "transform ${SETTLE_MS}ms cubic-bezier(.2, 0, 0, 1), opacity ${SETTLE_MS}ms"
                g.style.transform = "translate(${to.left}px, ${to.top}px)"
                g.style.opacity = "0"
                window.setTimeout({ shell?.remove() }, SETTLE_MS)
                if (landing.lands()) landing.drop()
                landing.ghost(null)
                landing.end()
                ghost = null
            }
            stop()
            if (held != null) askForMenu(held, e.clientX, e.clientY)
        }
        if (swallowClick) window.setTimeout({ swallowClick = false }, 50)
    }
    val cancel = { ev: Event -> if ((ev as PointerEvent).pointerId == pointer) stop() }
    val key = { ev: Event -> if (ghost != null && (ev as KeyboardEvent).key == "Escape") { ev.preventDefault(); ev.stopPropagation(); stop() } }
    val touch = { ev: Event -> if (ghost != null) ev.preventDefault() }
    val click = { ev: Event -> if (swallowClick) { swallowClick = false; ev.preventDefault(); ev.stopPropagation() } }
    // A long press lifts the row, so the menu waits until the row is let go in its place.
    val context = { ev: Event -> if (ghost != null) { ev.preventDefault(); ev.stopPropagation() } }
    // The browser would drag a link or a picture in the row by itself, and take the pointer away. The lifted row has left
    // its place by then, so what the browser wants to drag can also be the row that moved up, one that can't be dragged.
    val native = { ev: Event -> if (ghost != null || (ev.target as? Element)?.closest("[data-drag]") != null) ev.preventDefault() }

    val active = js("({passive:false})")
    list.addEventListener("pointerdown", down)
    window.addEventListener("pointermove", move)
    window.addEventListener("pointerup", up)
    window.addEventListener("pointercancel", cancel)
    window.addEventListener("keydown", key, true)
    list.asDynamic().addEventListener("touchmove", touch, active)
    list.addEventListener("click", click, true)
    list.addEventListener("contextmenu", context, true)
    list.addEventListener("dragstart", native)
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
        list.removeEventListener("dragstart", native)
    }
}

private val SCROLLS = listOf("auto", "scroll")

/**
 * Reordering a list by dragging its rows ([carryRows]). A line shows where a row lands, and [cards] open a gap. Rows also
 * carry `data-group`. While [ordered] is false the list sorts itself, so a row can only go to another group, where it
 * comes first.
 */
fun sortByDragging(list: HTMLElement, cards: Boolean = false, ordered: () -> Boolean = { true }, onDrop: (Drop) -> Unit): () -> Unit =
    carryRows(list, SortLanding(list, cards, ordered, onDrop), cards)

private class SortLanding(val list: HTMLElement, val cards: Boolean, val ordered: () -> Boolean, val onDrop: (Drop) -> Unit) : Landing {
    /** A place between two rows, at this height: next to [beside], or null for the place that the row came from. */
    private class Place(val at: Double, val beside: HTMLElement?, val before: Boolean)

    private var row: HTMLElement? = null
    private var mark: HTMLElement? = null
    /** The rows on each side of the carried one, when they are in its group. */
    private var above: HTMLElement? = null
    private var below: HTMLElement? = null
    private var height = 0.0
    private var now: Place? = null
    /** The card that makes room for the gap. */
    private var pushed: HTMLElement? = null

    private fun group(r: HTMLElement) = r.getAttribute("data-group").orEmpty()

    /** Rows of a folded group take no room on the screen. */
    private fun rows() = list.querySelectorAll("[data-drag]").asList().map { it as HTMLElement }.filter { it.closest(".shut") == null }

    override fun lift(row: HTMLElement) {
        val all = rows()
        val i = all.indexOf(row)
        this.row = row
        above = all.getOrNull(i - 1)?.takeIf { group(it) == group(row) }
        below = all.getOrNull(i + 1)?.takeIf { group(it) == group(row) }
        height = row.getBoundingClientRect().height
        // The only row of its group keeps its room, or there would be no way back.
        if (above == null && below == null) row.classList.add("alone")
        mark = (document.createElement("div") as HTMLElement).also {
            it.className = if (cards) "dropgap" else "dropline"
            if (cards) { it.style.height = "${height}px"; it.style.borderRadius = window.getComputedStyle(row).borderRadius }
            document.body?.appendChild(it)
        }
    }

    private fun places(from: HTMLElement): List<Place> {
        val all = rows().filter { it !== from }
        val places = all.flatMapIndexed { i, r ->
            val box = r.getBoundingClientRect()
            val prev = all.getOrNull(i - 1)?.takeIf { group(it) == group(r) }
            if (!ordered() && (prev != null || group(r) == group(from))) return@flatMapIndexed emptyList()
            val top = if (prev != null) (prev.getBoundingClientRect().bottom + box.top) / 2 else box.top - 4 - if (pushed === r && now?.before == true) height / 2 else 0.0
            listOfNotNull(
                Place(top, r.takeIf { it !== below }, true),
                Place(box.bottom + 4 + if (pushed === r && now?.before == false) height / 2 else 0.0, r.takeIf { it !== above }, false)
                    .takeIf { ordered() && all.getOrNull(i + 1)?.let(::group) != group(r) },
            )
        }
        val own = when {
            above == null && below == null -> listOf(from)
            ordered() -> return places
            else -> all.filter { group(it) == group(from) }
        }
        // Anywhere among these is where the row came from.
        return places + Place(y.coerceIn(own.first().getBoundingClientRect().top, own.last().getBoundingClientRect().bottom), null, true)
    }

    private var y = 0.0

    override fun aim(x: Double, y: Double): Boolean {
        val from = row ?: return false
        val mark = mark ?: return false
        this.y = y
        val gap = mark.getBoundingClientRect()
        // Over the open gap it stays, so the gap doesn't jump.
        val place = if (cards && now != null && gap.height > 0 && y >= gap.top && y <= gap.bottom) now else places(from).minByOrNull { abs(it.at - y) }
        now = place
        show(from, mark, place)
        return place != null
    }

    private fun show(from: HTMLElement, mark: HTMLElement, place: Place?) {
        // The row that the place is next to, also when that is where the row came from.
        val beside = place?.let { it.beside ?: if (!ordered()) null else if (above == null && below == null) from else if (it.before) below else above }
        val room = height + (beside?.parentElement?.let { window.getComputedStyle(it).getPropertyValue("row-gap").removeSuffix("px").toDoubleOrNull() } ?: 0.0)
        if (pushed !== beside) unpush()
        if (cards && beside != null && beside !== from) {
            pushed = beside
            beside.style.marginTop = if (place.before) "${room}px" else ""
            beside.style.marginBottom = if (place.before) "" else "${room}px"
        }
        mark.style.display = if (beside == null) "none" else ""
        if (beside == null) return
        val box = beside.getBoundingClientRect()
        mark.style.left = "${box.left}px"
        mark.style.width = "${box.width}px"
        mark.style.top = when {
            cards -> "${if (beside === from) box.top else if (place.before) box.top - room else box.bottom + room - height}px"
            else -> "${place.at.takeIf { beside !== from } ?: box.top}px"
        }
    }

    private fun unpush() {
        pushed?.style?.let { it.marginTop = ""; it.marginBottom = "" }
        pushed = null
    }

    override fun lands() = now?.beside != null
    override fun mark(): Element? = mark?.takeIf { it.style.display != "none" }

    override fun drop() {
        val place = now ?: return
        val beside = place.beside ?: return
        onDrop(Drop(row?.getAttribute("data-drag").orEmpty(), beside.getAttribute("data-drag").orEmpty(), place.before, group(beside)))
    }

    override fun end() {
        unpush()
        mark?.remove()
        row?.classList?.remove("alone")
        row = null; mark = null; above = null; below = null; now = null
    }
}
