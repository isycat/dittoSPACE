package space.ditto.web.ui

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.events.MouseEvent
import org.w3c.dom.pointerevents.PointerEvent
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.truncate

/** Nearer to the starting point than this, nothing scrolls. */
private const val REST_PX = 15.0
/** The speed in px per ms is the distance to the power [CURVE], times [SPEED]: about what Chrome does. */
private const val CURVE = 2.2
private const val SPEED = 0.00004
/** After a long frame, such as in a tab that was hidden, it does not jump. */
private const val LONGEST_FRAME_MS = 50.0

/**
 * Scrolling with the middle mouse button for a [board] that scrolls sideways and has columns that scroll up and down.
 * As in the browser: hold the button and move, or click it, move, and click or press a key to end.
 *
 * The browser's own is replaced here because it picks one element by the first few pixels of the movement and stays with
 * it: a hand that starts a little sideways scrolls the board, and the column no longer moves. Here the pointer's larger
 * distance from the starting point decides at every moment: up and down is the [column] under it, sideways the board.
 *
 * [onChange] hears when it starts and ends. Run the returned function when the board goes away.
 */
fun middleScroll(board: HTMLElement, column: (Element) -> HTMLElement?, onChange: (Boolean) -> Unit): () -> Unit {
    var marker: HTMLElement? = null
    var tall: HTMLElement? = null
    var startX = 0.0; var startY = 0.0
    var x = 0.0; var y = 0.0
    /** The part of a pixel that is still to be scrolled. */
    var restX = 0.0; var restY = 0.0
    var frame = 0
    var last = 0.0
    /** The press that ends it does nothing else, and neither does its click. */
    var swallow = false

    fun stop() {
        val m = marker ?: return
        window.cancelAnimationFrame(frame)
        m.remove()
        marker = null; tall = null
        document.body?.classList?.remove("middlescroll")
        onChange(false)
    }

    fun speed(way: Double) = if (abs(way) < REST_PX) 0.0 else sign(way) * abs(way).pow(CURVE) * SPEED

    fun step(now: Double) {
        val ms = (now - last).coerceIn(0.0, LONGEST_FRAME_MS)
        last = now
        val dx = x - startX; val dy = y - startY
        if (abs(dy) >= abs(dx)) {
            restX = 0.0; restY += speed(dy) * ms
            val by = truncate(restY)
            if (by != 0.0) { restY -= by; tall?.let { it.scrollTop += by } }
        } else {
            restY = 0.0; restX += speed(dx) * ms
            val by = truncate(restX)
            if (by != 0.0) { restX -= by; board.scrollLeft += by }
        }
        frame = window.requestAnimationFrame(::step)
    }

    fun isTall(el: HTMLElement) = el.scrollHeight > el.clientHeight + 1

    val start = { ev: Event ->
        val e = ev as MouseEvent
        val at = e.target as? Element
        // On a link the middle button opens a new tab.
        if (e.button.toInt() == 1 && marker == null && at != null && at.closest("a[href], input, textarea") == null) {
            // On a screen too low for the board, a short column leaves up and down to the page.
            tall = column(at)?.takeIf(::isTall) ?: generateSequence(board.parentElement) { it.parentElement }
                .firstOrNull { it is HTMLElement && isTall(it) && window.getComputedStyle(it).overflowY in listOf("auto", "scroll") } as? HTMLElement
            if (tall != null || board.scrollWidth > board.clientWidth + 1) {
                e.preventDefault()
                startX = e.clientX.toDouble(); startY = e.clientY.toDouble(); x = startX; y = startY
                restX = 0.0; restY = 0.0
                marker = (document.createElement("div") as HTMLElement).also {
                    it.className = "middlemark"
                    it.setAttribute("aria-hidden", "true")
                    it.style.left = "${startX}px"; it.style.top = "${startY}px"
                    document.body?.appendChild(it)
                }
                document.body?.classList?.add("middlescroll")
                last = window.performance.now()
                frame = window.requestAnimationFrame(::step)
                onChange(true)
            }
        }
    }
    val down = { ev: Event ->
        swallow = marker != null
        if (swallow) { stop(); ev.stopPropagation() }
    }
    val move = { ev: Event ->
        val e = ev as PointerEvent
        if (e.pointerType == "mouse") { x = e.clientX.toDouble(); y = e.clientY.toDouble() }
    }
    val up = { ev: Event ->
        // Let go near the starting point it was a click, and goes on until the next one.
        if (marker != null && (ev as MouseEvent).button.toInt() == 1 && maxOf(abs(x - startX), abs(y - startY)) >= REST_PX) stop()
        if (swallow) window.setTimeout({ swallow = false }, 50)
    }
    val ending = { ev: Event -> if (swallow) { ev.preventDefault(); ev.stopPropagation() } }
    val key = { ev: Event ->
        if (marker != null) {
            stop()
            if ((ev as KeyboardEvent).key == "Escape") { ev.preventDefault(); ev.stopPropagation() }
        }
    }
    val leave = { _: Event -> stop() }

    val presses = listOf("mousedown", "click", "auxclick", "contextmenu")
    window.addEventListener("pointerdown", down, true)
    presses.forEach { window.addEventListener(it, ending, true) }
    board.addEventListener("mousedown", start)
    window.addEventListener("pointermove", move)
    window.addEventListener("mouseup", up, true)
    window.addEventListener("keydown", key, true)
    window.addEventListener("wheel", leave)
    window.addEventListener("blur", leave)
    return {
        stop()
        window.removeEventListener("pointerdown", down, true)
        presses.forEach { window.removeEventListener(it, ending, true) }
        board.removeEventListener("mousedown", start)
        window.removeEventListener("pointermove", move)
        window.removeEventListener("mouseup", up, true)
        window.removeEventListener("keydown", key, true)
        window.removeEventListener("wheel", leave)
        window.removeEventListener("blur", leave)
    }
}
