package space.ditto.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.browser.localStorage
import kotlinx.browser.window
import kotlinx.coroutines.await
import org.w3c.fetch.RequestInit

/**
 * The optional modules this server runs, from its own /api/health. Each is off unless the server says it is on, and
 * then nothing of it is shown and none of its API is called.
 */
object Features {
    private const val CACHE = "ds-modules"
    private var modules: List<String> by mutableStateOf(if (Config.demo) listOf("ai") else emptyList())

    /** Robots: their pages, settings, mentions and marks. Off as well for somebody who may not see robots. */
    val ai: Boolean get() = "ai" in modules && !Permissions.lacks("ROBOTS_READ")

    /** MCP endpoint (`/mcp`) is mounted on this server. */
    val mcp: Boolean get() = "mcp" in modules

    /** Time from ActivityWatch on the Activity page. */
    val activityWatch: Boolean get() = "activitywatch" in modules

    /** "people", with [robots] added where robots can be meant too. */
    fun people(robots: String = "and coordinators"): String = if (ai) "people $robots" else "people"

    /** Read once, before the workspace opens. Without an answer, the last known modules stay. */
    suspend fun load() {
        if (Config.demo) return
        modules = try {
            val res = window.fetch(withBasePath("/api/health"), RequestInit(cache = "no-store".asDynamic())).await()
            if (!res.ok) error("HTTP ${res.status}")
            val list = (res.json().await().asDynamic().plugins as Array<String>).toList()
            localStorage.setItem(CACHE, list.joinToString(","))
            list
        } catch (_: Throwable) {
            localStorage.getItem(CACHE).orEmpty().split(',')
        }
    }
}
