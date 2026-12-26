package space.ditto.web

import kotlinx.browser.document
import kotlinx.browser.localStorage
import kotlinx.browser.window
import space.ditto.web.ui.PressArea

/** From this width on, in CSS pixels, a window has the smaller sizes. */
private const val WIDE = 600

/**
 * Gives a narrow window a finger's larger sizes, `data-touch` on the page, and a phone too when it is held sideways, so
 * that turning it changes nothing. Everything else has one set of sizes, and a finger's larger areas ([PressArea]). It
 * is chosen once, before the first paint, and never changes while the app is open: a laptop with a touch screen is used with a
 * mouse and a finger by turns, and nothing may move under either of them.
 */
fun chooseSizes() {
    val phone = window.matchMedia("(pointer: coarse)").matches && minOf(window.screen.width, window.screen.height) < WIDE
    if (phone || window.innerWidth < WIDE) document.documentElement?.setAttribute("data-touch", "")
    // Older versions kept the pointer used last.
    runCatching { localStorage.removeItem("ds-pointer") }
}
