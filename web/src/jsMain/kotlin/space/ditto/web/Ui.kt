package space.ditto.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.localStorage
import kotlinx.browser.window

sealed interface Route {
    val hash: String
    data object Backlog : Route { override val hash = "#/backlog" }
    data object Board : Route { override val hash = "#/board" }
    data class Item(val id: String) : Route { override val hash = "#/item/$id" }
    /** Screens of the approved design that are not built yet (overview, chat, agents, deliveries, settings). */
    data class Later(val name: String) : Route { override val hash = "#/$name" }
}

val LATER = listOf("overview", "chat", "coordinators", "deliveries", "settings")

fun parseRoute(hash: String): Route {
    val parts = hash.removePrefix("#").trim('/').split('/')
    return when (parts.firstOrNull()) {
        "board" -> Route.Board
        "agents" -> Route.Later("coordinators") // old link
        in LATER -> Route.Later(parts.first())
        "item" -> parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { Route.Item(it) } ?: Route.Backlog
        else -> Route.Backlog
    }
}

/** UI state that is not data: route, sidebar, overlays, keyboard focus. */
object Ui {
    var route: Route by mutableStateOf(parseRoute(window.location.hash))
        private set
    /** Desktop/tablet: the standard rail is shown; closed hides it completely. Remembered per browser. */
    var railOpen: Boolean by mutableStateOf(localStorage.getItem("ds-rail").let { it != "0" && it != "closed" })
        private set
    /** Set after the first toggle so the bracket bounce and rail spring play only on a real toggle, not on load. */
    var toggled: Boolean by mutableStateOf(false)
        private set
    /** Compact: modal navigation drawer. */
    var drawer: Boolean by mutableStateOf(false)
    var palette: Boolean by mutableStateOf(false)
    var keys: Boolean by mutableStateOf(false)
    var menu: Boolean by mutableStateOf(false)
    var newItem: Boolean by mutableStateOf(false)
    /** Open emoji picker, drawn in the top-level overlay layer so no pane clips it. */
    var rxPick: space.ditto.web.ui.RxPick? by mutableStateOf(null)
    var popMenu: space.ditto.web.ui.PopMenu? by mutableStateOf(null)
    /** Index of the keyboard-focused row in the current list or board (j/k). */
    var focus: Int by mutableStateOf(-1)
    var theme: String by mutableStateOf(localStorage.getItem("ds-theme") ?: "dark")
        private set
    var snack: String? by mutableStateOf(null)
        private set
    private var snackTimer = 0

    init {
        window.addEventListener("hashchange", {
            route = parseRoute(window.location.hash)
            drawer = false
        })
    }

    fun go(r: Route) {
        if (window.location.hash != r.hash) window.location.hash = r.hash else route = r
    }

    fun compact() = window.matchMedia("(max-width: 599px)").matches

    /** The `[ ]` logo and the `[` hotkey: on compact screens a drawer, otherwise the rail. */
    fun toggleSidebar() {
        toggled = true
        if (compact()) { drawer = !drawer; return }
        railOpen = !railOpen
        localStorage.setItem("ds-rail", if (railOpen) "1" else "0")
    }

    /** Only reachable from the user dropdown (owner ruling 2026-12-15: no bar button, hotkey or palette entry). */
    fun toggleTheme() {
        theme = if (theme == "dark") "light" else "dark"
        localStorage.setItem("ds-theme", theme)
        if (theme == "light") document.documentElement?.setAttribute("data-theme", "light")
        else document.documentElement?.removeAttribute("data-theme")
    }

    fun closeOverlays(): Boolean {
        val any = palette || keys || menu || drawer || newItem || rxPick != null || popMenu != null
        rxPick = null; popMenu = null
        if (!any && ChatUi.side != null) { ChatUi.side = null; return true }
        palette = false; keys = false; menu = false; drawer = false; newItem = false
        return any
    }

    fun toast(text: String) {
        snack = text
        window.clearTimeout(snackTimer)
        snackTimer = window.setTimeout({ snack = null }, 2600)
    }
}
