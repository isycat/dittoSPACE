package space.ditto.web

import kotlinx.browser.document
import kotlinx.browser.localStorage
import kotlinx.browser.window

/** The smallest side of a screen, in CSS pixels, from which it is not a phone. */
private const val PHONE_MAX = 600

/**
 * Gives a phone a finger's larger sizes, `data-touch` on the page. Everything else has one set of sizes. It is chosen
 * once, before the first paint, and never changes while the app is open: a laptop with a touch screen is used with a
 * mouse and a finger by turns, and nothing may move under either of them.
 */
fun chooseSizes() {
    val phone = window.matchMedia("(pointer: coarse)").matches && minOf(window.screen.width, window.screen.height) < PHONE_MAX
    if (phone) document.documentElement?.setAttribute("data-touch", "")
    // Older versions kept the pointer used last.
    runCatching { localStorage.removeItem("ds-pointer") }
}
