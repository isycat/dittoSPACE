package space.ditto.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window

/**
 * When to re-read /api/runtimes. No steady polling (owner: cost; an open tab must not keep Cloud Run awake).
 * Re-reads once when the tab becomes visible again, and in a short burst (every 5 s for 2 min) after a Connect press,
 * so a card turns Connected by itself after Approve.
 */
object RuntimeRefresh {
    var tick by mutableStateOf(0)
        private set
    private var burstTimer: Int? = null
    private var burstEnd = 0.0

    init {
        document.addEventListener("visibilitychange", { if (document.asDynamic().visibilityState == "visible") tick++ })
    }

    /** Re-read once now (after a save). */
    fun now() { tick++ }

    fun burst() {
        tick++
        burstEnd = kotlin.js.Date.now() + 120_000
        if (burstTimer != null) return
        burstTimer = window.setInterval({
            if (kotlin.js.Date.now() > burstEnd) { burstTimer?.let { window.clearInterval(it) }; burstTimer = null }
            else if (document.asDynamic().visibilityState == "visible") tick++
        }, 5_000)
    }
}
