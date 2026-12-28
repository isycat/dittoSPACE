package space.ditto.web.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.window
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Nav
import org.w3c.dom.HTMLElement
import org.w3c.dom.MutationObserver
import org.w3c.dom.MutationObserverInit
import kotlin.math.min

private const val STEP_PX = 240.0
private const val FADE_PX = 40.0

/**
 * A list that scrolls without a bar. It fades out at an edge with more past it, and a press on the fade scrolls on. For
 * short lists that are read or scanned. The row marked `aria-current` is kept clear of the fades when it changes.
 */
@Composable
fun ScrollHints(cls: String, nav: Boolean = true, overlay: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    var list by remember { mutableStateOf<HTMLElement?>(null) }
    var up by remember { mutableStateOf(false) }
    var down by remember { mutableStateOf(false) }

    fun scroll(way: Int) {
        val el = list ?: return
        val by = js("({})")
        by.top = way * min(STEP_PX, el.clientHeight * .8)
        by.behavior = if (window.matchMedia("(prefers-reduced-motion: reduce)").matches) "instant" else "smooth"
        el.asDynamic().scrollBy(by)
    }

    val body: @Composable () -> Unit = {
        Div({
            classes("hintlist")
            ref { el ->
                list = el
                var current: Any? = null
                val look = {
                    up = el.scrollTop > 1
                    down = el.scrollTop + el.clientHeight < el.scrollHeight - 1
                }
                val changed = {
                    val now = el.querySelector("[aria-current]")
                    if (now != null && now !== current) {
                        // A third from the top, and nothing moves if it is in view already.
                        val at = now.getBoundingClientRect(); val box = el.getBoundingClientRect()
                        if (at.top < box.top + FADE_PX || at.bottom > box.bottom - FADE_PX) el.scrollTop += at.top - box.top - box.height / 3
                    }
                    current = now
                    look()
                }
                val rows = MutationObserver { _, _ -> changed() }
                rows.observe(el, MutationObserverInit(childList = true, subtree = true, attributes = true, attributeFilter = arrayOf("aria-current")))
                val sizeChanged: () -> Unit = { look() }
                val size = js("new ResizeObserver(sizeChanged)")
                size.observe(el)
                el.onscroll = { look() }
                window.requestAnimationFrame { changed() }
                onDispose { rows.disconnect(); size.disconnect(); list = null }
            }
        }) { content() }
        listOf(Triple("up", "expand_less", -1), Triple("down", "expand_more", 1)).forEach { (side, icon, way) ->
            E("button", "hint $side", attrs = mapOf("tabindex" to "-1", "aria-hidden" to "true", "type" to "button"), onClick = { scroll(way) }) { Icon(icon) }
        }
        overlay?.invoke()
    }

    if (nav) {
        Nav({ classes("hints", *cls.split(' ').filter { it.isNotEmpty() }.toTypedArray()); if (up) classes("up"); if (down) classes("down"); attr("data-nopop", "") }) { body() }
    } else {
        Div({ classes("hints", *cls.split(' ').filter { it.isNotEmpty() }.toTypedArray()); if (up) classes("up"); if (down) classes("down"); attr("data-nopop", "") }) { body() }
    }
}
