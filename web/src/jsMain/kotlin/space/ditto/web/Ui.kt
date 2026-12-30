package space.ditto.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.localStorage
import kotlinx.browser.window

/**
 * Runtime deployment prefix: `"/space"` when served under `https://example.com/space`,
 * or `""` when served at the origin root (e.g. `https://tracker.example.com`).
 */
val basePath: String = run {
    val p = window.location.pathname
    if (p == "/space" || p.startsWith("/space/")) "/space" else ""
}

/** Strip [basePath] from a pathname, returning a root-relative app path (always starting with `/`). */
fun stripBasePath(path: String): String {
    if (basePath.isEmpty()) return path
    val q = path.indexOf('?')
    val pathname = if (q >= 0) path.substring(0, q) else path
    val suffix = if (q >= 0) path.substring(q) else ""
    val stripped = when {
        pathname == basePath -> "/"
        pathname.startsWith("$basePath/") -> pathname.removePrefix(basePath)
        else -> return path
    }
    return stripped + suffix
}

/** Prefix a root-relative URL (`/api/...`, `/p/...`, `/img/...`) with [basePath], idempotently. */
fun withBasePath(path: String): String {
    if (basePath.isEmpty() || !path.startsWith("/")) return path
    val q = path.indexOf('?')
    val pathname = if (q >= 0) path.substring(0, q) else path
    val suffix = if (q >= 0) path.substring(q) else ""
    if (pathname == basePath || pathname.startsWith("$basePath/")) return path
    val prefixed = if (pathname == "/") basePath else "$basePath$pathname"
    return prefixed + suffix
}

sealed interface Route {
    /** Clean app path (History API), prefixed with [basePath] when hosted under `/space`. */
    val path: String
    data object Backlog : Route { override val path get() = withBasePath("/p/${Config.project}/items") }
    data object Board : Route { override val path get() = withBasePath("/p/${Config.project}/board") }
    data object Roadmap : Route { override val path get() = withBasePath("/p/${Config.project}/roadmap") }
    data class Item(val id: String) : Route { override val path get() = withBasePath("/p/${ItemHome.of(id)}/items/$id") }
    /** Browser review & submit page for a feedback sent from an app (/report/{token}). */
    data class ReportSubmit(val token: String) : Route { override val path get() = withBasePath("/report/$token") }
    /** What is stored about people, readable without signing in. */
    data object Privacy : Route { override val path get() = withBasePath("/privacy") }
    /** The other top-level screens (overview, chat, coordinators, deliveries, settings). */
    data class Later(val name: String) : Route { override val path get() = withBasePath(if (name == "overview") "/" else "/$name") }
    /** Per-project wiki: /p/{project}/wiki[/{a}/{b}], plus /wiki/shared[/{a}/{b}] for cross-project pages. */
    data class Wiki(val space: String? = null, val page: String = "") : Route {
        override val path get() = withBasePath(when {
            space == null -> "/p/${Config.project}/wiki"
            space == "shared" || space == "_shared" -> "/wiki/shared" + (if (page.isEmpty()) "" else "/$page")
            else -> "/p/$space/wiki" + (if (page.isEmpty()) "" else "/$page")
        })
    }
}

val LATER = listOf("overview", "activity", "flow", "chat", "coordinators", "lawbook", "deliveries", "settings")

/** Paths the app owns; anything else (/api, /companion, /img, /items/{id}.md) is left to the browser. */
fun isAppPath(p: String): Boolean {
    val first = stripBasePath(p).trim('/').substringBefore('/')
    return first.isEmpty() || first == "p" || first in LATER || first == "agents" || first == "announce" || first == "announcements" || first == "roadmap" || first == "wiki" || first == "report" || first == "privacy"
}

fun parseRoute(path: String): Route {
    // Old hash links (#/item/CAD-1, #/chat) still work.
    val parts = stripBasePath(path.removePrefix("#")).trim('/').split('/')
    return when (parts.firstOrNull()) {
        "p" -> when (parts.getOrNull(2)) {
            "board" -> Route.Board
            "roadmap" -> Route.Roadmap
            "wiki" -> Route.Wiki(parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.lowercase(), parts.drop(3).filter { it.isNotBlank() }.joinToString("/").lowercase())
            "items" -> parts.getOrNull(3)?.takeIf { it.isNotBlank() }?.let { Route.Item(it) } ?: Route.Backlog
            else -> Route.Backlog
        }
        "backlog" -> Route.Backlog
        "board" -> Route.Board
        "roadmap" -> Route.Roadmap
        "agents" -> Route.Later("coordinators")
        "announce", "announcements" -> Route.Later("chat")
        "wiki" -> Route.Wiki(parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.lowercase(), parts.drop(2).filter { it.isNotBlank() }.joinToString("/").lowercase())
        "report" -> parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { Route.ReportSubmit(it) } ?: Route.Later("overview")
        "privacy" -> Route.Privacy
        in LATER -> Route.Later(parts.first())
        "item" -> parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { Route.Item(it) } ?: Route.Backlog
        else -> Route.Later("overview")
    }
}

/** Current location as an app path: a legacy #/… hash wins, so old links keep working. */
private fun currentPath(): String = window.location.hash.takeIf { it.startsWith("#/") } ?: stripBasePath(window.location.pathname)

/** The project of each item that was opened over a page of another project. All others belong to [Config.project]. */
object ItemHome {
    private val projects = mutableMapOf<String, String>()
    private val PROJECT_ID = Regex("[a-z0-9_-]+")

    fun of(id: String): String = projects[id.uppercase()] ?: Config.project

    fun set(id: String, project: String) {
        val p = project.trim().lowercase()
        if (PROJECT_ID.matches(p)) projects[id.uppercase()] = p
    }

    /** The item [oldId] is now called [newId]. */
    fun rename(oldId: String, newId: String) { projects[oldId.uppercase()]?.let { projects[newId.uppercase()] = it } }
}

/** ?item={id} on the current URL, with &project={project} when the item is from another project than the page. */
private fun itemParam(): String? {
    val params = org.w3c.dom.url.URLSearchParams(window.location.search)
    val id = params.get("item")?.takeIf { it.isNotBlank() } ?: return null
    params.get("project")?.let { ItemHome.set(id, it) }
    return id
}

private fun itemUrl(id: String): String {
    val home = ItemHome.of(id)
    return window.location.pathname + "?item=" + encodeURIComponent(id) + if (home == Config.project) "" else "&project=" + encodeURIComponent(home)
}

private external fun encodeURIComponent(s: String): String

/** /chat/{channel}[/{seq}] opens that channel; /p/{project}/… opens that project (and optional ?state= / ?filter=). */
private fun applyChatPath(p: String) {
    val cleanPath = p.substringBefore('?')
    val query = p.substringAfter('?', "")
    val parts = stripBasePath(cleanPath.removePrefix("#")).trim('/').split('/')
    if (parts.firstOrNull() == "p") {
        parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { Projects.select(it) }
        val view = parts.getOrNull(2)
        if (view == "items" || view == "board" || view == null) {
            val searchStr = if (query.isNotEmpty()) "?$query" else window.location.search
            if (searchStr.isNotEmpty()) {
                val params = org.w3c.dom.url.URLSearchParams(searchStr)
                val st = params.get("state")?.trim()?.takeIf { it.isNotEmpty() }
                val flt = params.get("filter")?.trim()?.takeIf { it.isNotEmpty() }
                if (st != null || flt != null) {
                    BacklogPrefs.applyUrlFilter(st, flt)
                }
                // "Submit item" on the public site. The address is cleaned, so a reload doesn't ask again.
                if (view == "items" && params.get("new") == "1") {
                    Ui.newItem = true
                    window.history.replaceState(null, "", window.location.pathname)
                }
            }
        }
    }
    if (parts.firstOrNull() == "announce" || parts.firstOrNull() == "announcements") {
        ChatUi.view = "announcements"
    }
    if (parts.firstOrNull() == "chat") {
        val seg = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
        // /chat/threads, /chat/mentions and /chat/announcements are views, not channels.
        ChatUi.view = seg?.takeIf { it in CHAT_VIEWS }
        if (seg != null && ChatUi.view == null) { ChatUi.channel = seg; ChatUi.focus = parts.getOrNull(2)?.toLongOrNull() ?: 0 }
    }
}

/** UI state that is not data: route, sidebar, overlays, keyboard focus. */
object Ui {
    var route: Route by mutableStateOf(parseRoute(currentPath()))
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
    /** Goes up with every item created here, so a page that stays open can show it. */
    var itemsCreated: Int by mutableStateOf(0)
    /** Open emoji picker, drawn in the top-level overlay layer so no pane clips it. */
    var rxPick: space.ditto.web.ui.RxPick? by mutableStateOf(null)
    var popMenu: space.ditto.web.ui.PopMenu? by mutableStateOf(null)
    var datePick: space.ditto.web.ui.DateRequest? by mutableStateOf(null)
    /** Item shown in the quick-view modal (?item= on the current URL). */
    /** The item that opens ready to edit, set by "Edit" in a row's menu. */
    var editItem: String? = null
    var modalItem: String? by mutableStateOf(itemParam())
        private set
    /** True while the quick-view item modal has an open edit form, unsaved ticks, or typed comment draft. */
    var modalEditing: Boolean by mutableStateOf(false)
    var modalCommentDraft: Boolean by mutableStateOf(false)
    private var modalPushed = false
    /** History entries this page pushed itself; 0 means Back would leave the app, so "leave chat" goes to Overview. */
    private var pushes = 0

    /** Goes to wherever you came from, or to Overview when this was the first page. */
    fun back() {
        if (pushes > 0) window.history.back() else navigate(Route.Later("overview").path)
    }
    /** Index of the keyboard-focused row in the current list or board (j/k). */
    var focus: Int by mutableStateOf(-1)
    var theme: String by mutableStateOf(localStorage.getItem("ds-theme") ?: "dark")
        private set
    var snack: String? by mutableStateOf(null)
        private set
    private var snackTimer = 0

    init {
        val start = currentPath()
        applyChatPath(start)
        // Legacy hash link or bare "/": rewrite the address bar to the clean path without a new history entry.
        val clean = if (start.startsWith("#/") || start == "/" || start.isEmpty()) route.path else null
        if (clean != null) window.history.replaceState(null, "", clean + window.location.search)
        else if (start == "/chat" || start == "/chat/") window.history.replaceState(null, "", withBasePath("/chat/" + ChatUi.channel))
        window.addEventListener("popstate", {
            if (pushes > 0) pushes--
            val p = currentPath()
            applyChatPath(p)
            route = parseRoute(p)
            modalItem = itemParam(); modalPushed = false
            drawer = false
        })
        // Shallow navigation: same-origin links to app paths update the route without a page load.
        document.addEventListener("click", { e ->
            val me = e as org.w3c.dom.events.MouseEvent
            if (Ui.focus >= 0 && (e.target as? org.w3c.dom.Element)?.closest("[data-row], button, a, input, textarea, [role='menu'], [role='dialog']") == null) {
                Ui.focus = -1
            }
            if (me.defaultPrevented || me.button.toInt() != 0 || me.ctrlKey || me.metaKey || me.shiftKey || me.altKey) return@addEventListener
            val a = (e.target as? org.w3c.dom.Element)?.closest("a[href]") as? org.w3c.dom.HTMLAnchorElement ?: return@addEventListener
            if (a.target.isNotEmpty() || a.hasAttribute("download") || a.origin != window.location.origin) return@addEventListener
            val raw = a.getAttribute("href") ?: return@addEventListener
            if (raw.startsWith("#") && !raw.startsWith("#/") && Markdown.followFragment(a)) { e.preventDefault(); return@addEventListener }
            val p = if (raw.startsWith("#/")) raw else a.pathname
            if (!raw.startsWith("#/") && !isAppPath(p)) return@addEventListener
            e.preventDefault()
            navigate(if (raw.startsWith("#/")) parseRoute(raw).path else p + a.search)
        })
    }

    /** Push [p0] (an app path, with or without [basePath]) and show it. */
    fun navigate(p0: String) {
        val safePath = Sanitize.safeUrl(p0, allowRelative = true, allowFragment = false)?.takeIf { it.startsWith("/") } ?: return
        // Bare /chat is always a channel path, so Back from it leaves chat instead of landing on a second /chat entry.
        val appPath = stripBasePath(safePath)
        val p = if (appPath == "/chat") "/chat/" + ChatUi.channel else appPath
        val full = withBasePath(p)
        val here = window.location.pathname + window.location.search
        val inChat = stripBasePath(window.location.pathname).startsWith("/chat/") && p.startsWith("/chat/")
        if (here != full) {
            // Switching channel or view inside chat replaces the entry: one Back leaves chat, not channel by channel.
            if (inChat) window.history.replaceState(null, "", full) else { window.history.pushState(null, "", full); pushes++ }
        }
        applyChatPath(p)
        route = parseRoute(p.substringBefore('?'))
        modalItem = null; modalPushed = false
        drawer = false
        window.scrollTo(0.0, 0.0)
    }

    fun go(r: Route) = navigate(r.path)

    /** Open an item from a list or the board: as a modal over the current view (?item=). [project] is its project when that may not be the open one. */
    fun openItem(id: String, project: String = "") {
        if (project.isNotBlank()) ItemHome.set(id, project)
        val url = itemUrl(id)
        if (modalItem == null) { window.history.pushState(null, "", url); modalPushed = true; pushes++ } else window.history.replaceState(null, "", url)
        modalItem = id
    }

    fun closeItem() {
        if (modalItem == null) return
        modalItem = null
        modalEditing = false
        modalCommentDraft = false
        if (modalPushed) { modalPushed = false; window.history.back() } else window.history.replaceState(null, "", window.location.pathname)
    }

    /**
     * Silently replaces a legacy proxy alias ID with [canonicalId] in the browser URL and
     * active modal/route state via `history.replaceState` with zero extra navigation.
     */
    fun replaceItemId(oldId: String, canonicalId: String, inModal: Boolean = false) {
        if (canonicalId.isBlank() || oldId == canonicalId) return
        ItemHome.rename(oldId, canonicalId)
        if (inModal || (modalItem != null && modalItem.equals(oldId, ignoreCase = true))) {
            window.history.replaceState(null, "", itemUrl(canonicalId))
            modalItem = canonicalId
            return
        }
        val curRoute = route
        if (curRoute is Route.Item && curRoute.id.equals(oldId, ignoreCase = true)) {
            val nextRoute = Route.Item(canonicalId)
            window.history.replaceState(null, "", nextRoute.path + window.location.search)
            route = nextRoute
        }
    }

    fun compact() = window.matchMedia("(max-width: 599px)").matches

    /** The `[ ]` logo and the `[` hotkey: on compact screens a drawer, otherwise the rail. */
    fun toggleSidebar() {
        toggled = true
        if (compact()) { drawer = !drawer; return }
        railOpen = !railOpen
        localStorage.setItem("ds-rail", if (railOpen) "1" else "0")
    }

    /** Only reachable from the user dropdown (no bar button, hotkey or palette entry). */
    fun toggleTheme() {
        theme = if (theme == "dark") "light" else "dark"
        localStorage.setItem("ds-theme", theme)
        if (theme == "light") document.documentElement?.setAttribute("data-theme", "light")
        else document.documentElement?.removeAttribute("data-theme")
    }

    fun closeOverlays(): Boolean {
        // A menu or the date picker lies over the dialog that opened it, so it goes first.
        if (popMenu != null) { popMenu = null; return true }
        if (datePick != null) { datePick = null; return true }
        if (Dlg.close()) return true
        if (space.ditto.web.ui.PersonPop.at != null) { space.ditto.web.ui.PersonPop.at = null; return true }
        if (space.ditto.web.ui.AssignPick.req != null) { space.ditto.web.ui.AssignPick.req = null; return true }
        if (WakeSetup.path != null) { WakeSetup.path = null; return true }
        val any = palette || keys || menu || drawer || newItem || rxPick != null
        if (!any && Profile.open) { Profile.open = false; return true }
        if (!any && modalItem != null) { closeItem(); return true }
        rxPick = null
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
