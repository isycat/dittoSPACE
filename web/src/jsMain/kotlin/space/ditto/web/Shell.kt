package space.ditto.web

import space.ditto.web.ui.tip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window
import org.jetbrains.compose.web.attributes.disabled
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.B
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.H1
import org.jetbrains.compose.web.dom.Img
import org.jetbrains.compose.web.dom.Header
import org.jetbrains.compose.web.dom.Main
import org.jetbrains.compose.web.dom.Nav
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import org.w3c.dom.DOMRect
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.asList
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import space.ditto.web.core.LocalWebPlugins
import space.ditto.web.ui.Icon
import space.ditto.web.ui.Kbd
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.LogoButton
import space.ditto.web.ui.ScrollHints
import space.ditto.web.ui.MenuScrim
import space.ditto.web.ui.focusMenuRowOnHover
import space.ditto.web.ui.handleMenuKeyDown

/** What the one board listener delivers. */
sealed interface BoardState {
    data object Loading : BoardState
    data class Ready(val board: Board) : BoardState
    data class Error(val code: String, val message: String) : BoardState
}

/** The data source the screens read and write through (real Firestore, or the sample backlog). */
val LocalData = compositionLocalOf<DataSource> { FirestoreData }

@Composable
fun Workspace(s: SessionState.Member) {
    LaunchedEffect(Unit) { Projects.start() }
    LaunchedEffect(Unit) { space.ditto.web.ui.PersonPop.install() }
    val project = Config.project
    LaunchedEffect(s, project) { Permissions.refresh(project) }
    DisposableEffect(s) {
        val onFocus: (org.w3c.dom.events.Event) -> Unit = { Permissions.refreshIfStale(Config.project) }
        val onVis: (org.w3c.dom.events.Event) -> Unit = {
            if (kotlinx.browser.document.asDynamic().visibilityState != "hidden") Permissions.refreshIfStale(Config.project)
        }
        kotlinx.browser.window.addEventListener("focus", onFocus)
        kotlinx.browser.document.addEventListener("visibilitychange", onVis)
        onDispose {
            kotlinx.browser.window.removeEventListener("focus", onFocus)
            kotlinx.browser.document.removeEventListener("visibilitychange", onVis)
        }
    }
    val boardCache = remember { mutableMapOf<String, Board>() }
    var board: BoardState by remember(project) {
        mutableStateOf(boardCache[project]?.let { BoardState.Ready(it) } ?: BoardState.Loading)
    }
    var people by remember { mutableStateOf(emptyMap<String, Person>()) }
    // Demo config (local preview) uses the sample backlog. Local mode uses REST directly with no Firebase.
    // The live site never shows sample data: a project with no board doc yet is simply empty.
    val data: DataSource = remember(s.guest) {
        when {
            Config.demo -> SampleData
            Config.local || s.guest -> RestData
            else -> FirestoreData
        }
    }

    // The one board listener: boards/{project}. Each update costs one read per open tab (spec §2.5).
    DisposableEffect(data, project) {
        val unsubscribe = if (project.isEmpty()) ({}) else data.watchBoard(
            project,
            { b ->
                val resolved = b ?: Board(project, emptyList(), 0)
                boardCache[project] = resolved
                board = BoardState.Ready(resolved)
            },
            { code, msg -> board = BoardState.Error(code, msg) },
        )
        onDispose { unsubscribe() }
    }
    // Nothing is live for a guest, so what is open is read again on coming back to the page, at most once a minute, and
    // every 5 minutes while it is in front.
    if (s.guest) DisposableEffect(project) {
        fun readAgain(minAge: Int) {
            if (kotlinx.browser.document.asDynamic().visibilityState != "hidden") kotlinx.coroutines.MainScope().launch { RestData.readAgain(project, minAge) }
        }
        val onVisible: (org.w3c.dom.events.Event) -> Unit = { readAgain(60_000) }
        kotlinx.browser.document.addEventListener("visibilitychange", onVisible)
        val timer = kotlinx.browser.window.setInterval({ readAgain(60_000) }, 300_000)
        onDispose {
            kotlinx.browser.document.removeEventListener("visibilitychange", onVisible)
            kotlinx.browser.window.clearInterval(timer)
        }
    }
    // People directory: one read on start, no listener.
    LaunchedEffect(data) {
        // An installation that had the AI module on still has its robots in the directory.
        fun shown(all: Map<String, Person>) = if (Features.ai) all else all.filterValues { !it.agent && it.role != "robot" }
        try { people = shown(data.people()) } catch (_: Throwable) { /* avatars fall back to ids */ }
        if (!Config.demo || Config.demoApi) try {
            val members = shown(loadMembers())
            // Only members the server knows are listed; stale sys/people entries (e.g. old sample rows) are dropped.
            if (members.isNotEmpty()) people = people.filterValues { it.agent } + members
        } catch (_: Throwable) { /* keep directory names */ }
        if (Features.ai && (!Config.demo || Config.demoApi)) try {
            val cs = CoordDir.load()
            val ids = cs.map { it.id }.toSet()
            // Only coordinators the server knows are listed; stale directory entries (old ids) are dropped.
            people = people.filterValues { !it.agent || it.id in ids } + cs.associate { c ->
                val existing = people[c.id]
                val role = existing?.role?.takeIf { it.isNotBlank() && !it.equals(c.project, ignoreCase = true) } ?: "robot"
                c.id to Person(c.id, existing?.name ?: c.id, true, role, project = c.project)
            }
            // Former ids point at the renamed coordinator.
            people = people + cs.flatMap { c -> c.aliases.mapNotNull { old -> people[c.id]?.let { old to it } } }
        } catch (_: Throwable) { /* ids that look like coordinators still render as 🤖 */ }
    }

    LaunchedEffect(PeopleChanges.rev) {
        if (PeopleChanges.rev == 0) return@LaunchedEffect
        val members = loadMembers()
        if (members.isNotEmpty()) people = people.filterValues { it.agent } + members.filterValues { Features.ai || it.role != "robot" }
    }

    CompositionLocalProvider(LocalPeople provides people, LocalData provides data) {
        NoteSubmitProjects()
        Shell(s, board)
        Palette(board)
        KeysSheet()
        space.ditto.web.ui.RxPicker()
        space.ditto.web.ui.DatePickerLayer()
        space.ditto.web.ui.MenuLayer()
        space.ditto.web.ui.AssignLayer()
        space.ditto.web.ui.PersonPopLayer()
        ItemModal(s)
        ProfileDialog(s)
        NewItemDialog(s)
        DialogLayer()
        Snack()
    }
}

private data class Dest(val route: Route, val icon: String, val label: String, val key: String? = null)

private fun Route.needsProject(): Boolean =
    this == Route.Backlog || this == Route.Board || this == Route.Roadmap ||
        this is Route.Item || (this is Route.Wiki && this.space == null)

private val HOME_DEST = Dest(Route.Later("overview"), "home", "Home")
private val CORE_RAIL = listOf(
    Dest(Route.Backlog, "list", "Backlog", "G B"),
    Dest(Route.Board, "view_kanban", "Board", "G K"),
    Dest(Route.Roadmap, "flag", "Roadmap", "G R"),
    Dest(Route.Wiki(), "menu_book", "Wiki", "G W"),
    Dest(Route.Later("activity"), "schedule", "Activity"),
    Dest(Route.Later("chat"), "forum", "Chat"),
)
private val SETTINGS = Dest(Route.Later("settings"), "tune", "Settings")
private val CORE_BOTTOM = listOf(
    Dest(Route.Backlog, "list", "Backlog", "G B"),
    Dest(Route.Wiki(), "menu_book", "Wiki", "G W"),
    Dest(Route.Later("chat"), "forum", "Chat"),
)

@Composable
private fun Shell(s: SessionState.Member, board: BoardState) {
    val plugins = LocalWebPlugins.current
    val pluginNav = plugins.navItems.filterNot { item -> item.permission?.let(Permissions::lacks) == true }
    val pluginRail = pluginNav.map { Dest(Route.Later(it.id), it.icon, it.label) }
    val roadmapOn = Projects.roadmapEnabled(Config.project)
    val hidden = setOfNotNull(
        Route.Roadmap.takeIf { !roadmapOn },
        Route.Later("chat").takeIf { Permissions.lacks("CHANNELS_READ_PUBLIC") },
    )
    val rail = CORE_RAIL.filterNot { it.route in hidden } + pluginRail
    val bottom = CORE_BOTTOM.filterNot { it.route in hidden } + pluginNav.filter { it.showInBottomNav }.map { Dest(Route.Later(it.id), it.icon, it.label) }
    val bottomRoutes = bottom.map { it.route }.toSet()
    val route = Ui.route
    val navRoute = when (route) {
        is Route.Item -> Route.Backlog
        is Route.Wiki -> Route.Wiki()
        Route.Later("flow") -> Route.Later("activity")
        else -> route
    }
    val noProjects = (Projects.loaded && !Projects.hasAny) || (!Projects.loaded && Config.project.isEmpty())
    val sidebarOpen = if (Ui.compact()) Ui.drawer else Ui.railOpen
    Div({
        classes("app"); id("shell")
        if (!Ui.railOpen) classes("rail-closed")
        if (Ui.drawer) classes("drawer")
        if (Ui.toggled) classes("toggled")
    }) {
        Nav({ classes("rail"); attr("aria-label", "Main") }) {
            ScrollHints("rail-scroll", nav = false) {
                DestLink(HOME_DEST, HOME_DEST.route == navRoute, extra = "rail-home")
                rail.forEach { DestLink(it, it.route == navRoute, disabled = noProjects && it.route.needsProject()) }
                Span({ classes("gap") })
                DestLink(SETTINGS, SETTINGS.route == navRoute)
            }
        }
        Div({ classes("scrim"); onClick { Ui.drawer = false } })
        Header({ classes("top") }) {
            LogoButton("Toggle sidebar", sidebarOpen) { Ui.toggleSidebar() }
            A(Route.Later("overview").path, { classes("wordmark", "brand", "hide-c") }) { Text("ditto"); B { Text("SPACE") } }
            TopLeft(route)
            Div({
                classes("searchbar"); attr("role", "search"); attr("tabindex", "0"); attr("aria-label", "Search and commands"); tip("Search and commands", "Ctrl", "Space")
                onClick { Ui.palette = true }
                onKeyDown { if (it.key == "Enter" || it.key == " ") { it.preventDefault(); Ui.palette = true } }
            }) {
                Icon("search")
                Span({ classes("grow") }) { Text("Search or run a command") }
                Span({ classes("kbds") }) { Kbd("Ctrl", "Space") }
            }
            if (Permissions.can("ITEMS_CREATE", Config.project)) {
                Button({
                    classes("btn", "top-create")
                    if (noProjects) {
                        disabled()
                        attr("aria-disabled", "true")
                        attr("title", "Create a project first")
                    } else {
                        tip("New item", "C")
                    }
                    attr("aria-label", "New item")
                    onClick { if (!noProjects) newItem() }
                }) {
                    Icon("add")
                    Span({ classes("word") }) { Text("Create") }
                }
            }
            UserMenu(s)
        }
        Main({ classes("page"); if (route == Route.Later("chat")) classes("flush"); attr("data-screen", when (route) { is Route.Item -> "item"; is Route.ReportSubmit -> "report"; Route.Board -> "board"; Route.Backlog -> "backlog"; Route.Roadmap -> "roadmap"; is Route.Later -> route.name; is Route.Wiki -> "wiki"; Route.Privacy -> "privacy" }) }) {
            if (route.needsProject() && Config.project.isEmpty()) Div({ classes("card", "empty", "first-run") }) {
                if (!Projects.loaded) {
                    Span({ classes("mut") }) { Text("Loading…") }
                } else {
                    Span({ classes("kind", "spec", "big-kind") }) { Icon("folder", "l") }
                    P({ classes("mut", "first-run-copy") }) {
                        Text(
                            if (Permissions.can("PROJECTS_WRITE")) "There are no projects yet. Create your first project to open this view."
                            else "There are no projects yet. Ask a workspace owner to create the first project.",
                        )
                    }
                    if (Permissions.can("PROJECTS_WRITE")) Button({
                        classes("btn", "pri")
                        attr("type", "button")
                        onClick { newProjectDialog("Create your first project") }
                    }) { Icon("add"); Text("Create your first project") }
                }
            }
            else when (route) {
                Route.Backlog, Route.Board -> BoardScreen(board, route, s)
                Route.Roadmap -> RoadmapScreen(Config.project, board, s)
                is Route.Item -> ItemScreen(route.id, s)
                is Route.ReportSubmit -> ReportSubmitScreen(route.token, s)
                is Route.Wiki -> WikiScreen(route)
                Route.Privacy -> PrivacyScreen()
                is Route.Later -> when (route.name) {
                    "overview" -> OverviewScreen()
                    "activity", "flow" -> FlowScreen()
                    "chat" -> if (Permissions.lacks("CHANNELS_READ_PUBLIC")) NoSuchPage() else ChatScreen(s)
                    "settings" -> SettingsScreen()
                    else -> {
                        val owner = plugins.findOwner(route.name)
                        if (owner != null) owner.RenderRoute(route.name) else NoSuchPage()
                    }
                }
            }
        }
        Nav({ classes("bottom"); attr("aria-label", "Main") }) {
            val moreActive = Ui.drawer || navRoute !in bottomRoutes
            Button({
                classes("dest")
                if (moreActive) attr("aria-current", "page")
                attr("aria-expanded", Ui.drawer.toString())
                attr("title", "More screens")
                onClick { Ui.toggleSidebar() }
            }) {
                Span({ classes("ind") }) {
                    MenuIcon("l")
                }
                Span({ classes("dl") }) { Text("More") }
            }
            bottom.forEach { DestLink(it, it.route == navRoute && !Ui.drawer, disabled = noProjects && it.route.needsProject()) }
        }
    }
}

private fun newItem() { Ui.newItem = true }

@Composable
private fun DestLink(d: Dest, active: Boolean, extra: String = "", disabled: Boolean = false) {
    if (disabled) {
        Button({
            classes("dest"); if (extra.isNotEmpty()) classes(extra)
            attr("type", "button")
            disabled()
            attr("aria-disabled", "true")
            attr("title", "${d.label} — create a project first")
        }) {
            Span({ classes("ind") }) {
                Icon(d.icon, "l")
            }
            Span({ classes("dl") }) { Text(d.label) }
        }
        return
    }
    A(d.route.path, {
        classes("dest"); if (extra.isNotEmpty()) classes(extra); if (active) attr("aria-current", "page"); tip(d.label, *d.key?.split(" ")?.toTypedArray().orEmpty(), side = "right")
        // On a phone, tapping Chat while a channel is open shows the channel list (the stream only fits one pane).
        if (active && d.route == Route.Later("chat")) onClick { ChatUi.rooms = true }
    }) {
        Span({ classes("ind") }) {
            Icon(d.icon, "l")
        }
        Span({ classes("dl") }) { Text(d.label) }
    }
}

private const val MENU_ICON_PATH =
    "M160-240q-17 0-28.5-11.5T120-280q0-17 11.5-28.5T160-320h640q17 0 28.5 11.5T840-280q0 17-11.5 28.5T800-240H160Z" +
        "M160-440q-17 0-28.5-11.5T120-480q0-17 11.5-28.5T160-520h640q17 0 28.5 11.5T840-480q0 17-11.5 28.5T800-440H160Z" +
        "M160-640q-17 0-28.5-11.5T120-680q0-17 11.5-28.5T160-720h640q17 0 28.5 11.5T840-680q0 17-11.5 28.5T800-640H160Z"

@Composable
private fun MenuIcon(cls: String = "") {
    Span({ classes("ico"); attr("aria-hidden", "true") }) {
        DisposableEffect(cls) {
            while (scopeElement.firstChild != null) scopeElement.removeChild(scopeElement.firstChild!!)
            val svg = document.createElementNS("http://www.w3.org/2000/svg", "svg")
            svg.setAttribute("class", if (cls.isEmpty()) "i" else "i $cls")
            svg.setAttribute("viewBox", "0 -960 960 960")
            val path = document.createElementNS("http://www.w3.org/2000/svg", "path")
            path.setAttribute("d", MENU_ICON_PATH)
            svg.appendChild(path)
            scopeElement.appendChild(svg)
            onDispose { }
        }
    }
}

/** A project's name as shown beside its mark. */
@Composable
fun ProjectWordmark(name: String) {
    Span({ classes("projname") }) {
        Span({ classes("nw") }) {
            Text(name)
        }
    }
}

/** The project's letter tile (its image, emoji or first letter), also used by chat for project channels. */
@Composable
fun ProjectMark(name: String = Config.projectName, size: String = "sm", project: String = Config.project) {
    val p = Projects.byId(project)
    val safeImg = p?.iconImage?.let { Sanitize.safeImageUrl(it) }
    when {
        safeImg != null -> Span({ classes("mark", size, "pic") }) {
            Img(safeImg, alt = "") { attr("draggable", "false"); attr("referrerpolicy", "no-referrer") }
        }
        p != null && p.icon.isNotEmpty() -> Span({ classes("mark", size, "emo") }) { Text(p.icon) }
        else -> Span({ classes("mark", size) }) { B { Text(name.take(1).uppercase()) } }
    }
}

private fun placeProjectMenu(el: HTMLElement, anchor: DOMRect) {
    val vw = window.innerWidth.toDouble()
    val vh = window.innerHeight.toDouble()
    val edge = 8.0
    val gap = 4.0
    val roomBelow = vh - anchor.bottom - gap - edge
    val roomAbove = anchor.top - gap - edge
    val w = el.offsetWidth.toDouble()
    val h = el.offsetHeight.toDouble()
    val below = h <= roomBelow || roomBelow >= roomAbove
    val maxCap = minOf(520.0, vh - 24.0)
    val avail = minOf(maxCap, if (below) roomBelow else roomAbove).coerceAtLeast(120.0)
    val height = minOf(h, avail)
    val left = anchor.left.coerceIn(edge, (vw - w - edge).coerceAtLeast(edge))
    val top = (if (below) anchor.bottom + gap else anchor.top - gap - height).coerceIn(edge, (vh - height - edge).coerceAtLeast(edge))
    el.style.left = "${left}px"
    el.style.top = "${top}px"
    el.style.maxHeight = "${avail}px"
    el.style.setProperty("transform-origin", if (below) "top left" else "bottom left")
}

@Composable
private fun TopLeft(route: Route) {
    var projMenuRect by remember { mutableStateOf<DOMRect?>(null) }
    var projMenuSeq by remember { mutableStateOf(0) }
    LaunchedEffect(route, Config.project) { projMenuRect = null }
    DisposableEffect(projMenuRect) {
        if (projMenuRect == null) return@DisposableEffect onDispose { }
        val onKey: (Event) -> Unit = { e ->
            if ((e as KeyboardEvent).key == "Escape") {
                e.preventDefault()
                e.stopPropagation()
                projMenuRect = null
            }
        }
        val onResize: (Event) -> Unit = { projMenuRect = null }
        document.addEventListener("keydown", onKey, true)
        window.addEventListener("resize", onResize)
        onDispose {
            document.removeEventListener("keydown", onKey, true)
            window.removeEventListener("resize", onResize)
        }
    }
    when (route) {
        is Route.Item -> Div({ classes("row", "itempath") }) {
            A(Route.Backlog.path, { classes("ib"); tip("Back", "Backspace"); attr("aria-label", "Back") }) { Icon("arrow_back") }
            A(Route.Backlog.path, { classes("row", "itemproj") }) {
                ProjectMark(); ProjectWordmark(Config.projectName)
            }
            Span({ classes("faint", "itemproj") }) { Text("/") }
            Span({ classes("key"); style { property("font-size", "14px") } }) { Text(route.id) }
        }
        Route.Backlog, Route.Board, Route.Roadmap, is Route.Wiki -> {
            val isSharedWiki = route is Route.Wiki && (route.space == "shared" || route.space == "_shared")
            val menuOpen = projMenuRect != null
            Button({
                classes("row", "projpill")
                attr("title", if (route is Route.Wiki) "Switch space" else "Switch project")
                attr("aria-haspopup", "menu")
                attr("aria-expanded", menuOpen.toString())
                onClick { e ->
                    if (projMenuRect != null) {
                        projMenuRect = null
                    } else {
                        val btn = (e.nativeEvent.target as? Element)?.closest("button")
                        if (btn != null) {
                            projMenuSeq++
                            projMenuRect = btn.getBoundingClientRect()
                        }
                    }
                }
            }) {
                if (isSharedWiki) {
                    Span({ classes("mark", "sm", "emo") }) { Text("🌐") }
                    Span({ classes("projname") }) {
                        Span({ classes("nw") }) { Text("Shared") }
                    }
                } else {
                    ProjectMark(); ProjectWordmark(Config.projectName)
                }
                Icon("expand_more", "s")
            }
            val anchorRect = projMenuRect
            if (anchorRect != null) {
                val view = when (route) { Route.Board -> "board"; Route.Roadmap -> "roadmap"; is Route.Wiki -> "wiki"; else -> "items" }
                val projList = Projects.list.filter { !it.hidden || it.id == Config.project }.ifEmpty { listOf(ProjectInfo(Config.project, Config.projectName)) }
                key(projMenuSeq) {
                    MenuScrim("pickscrim") { projMenuRect = null }
                    Div({
                        classes("pop", "popmenu", "projmenu")
                        attr("role", "menu")
                        attr("tabindex", "-1")
                        onKeyDown { e ->
                            val menu = e.currentTarget as? HTMLElement ?: return@onKeyDown
                            handleMenuKeyDown(e.nativeEvent as KeyboardEvent, menu, onClose = { projMenuRect = null })
                        }
                        ref { el ->
                            val before = document.activeElement as? HTMLElement
                            placeProjectMenu(el, anchorRect)
                            el.focus()
                            onDispose { if (document.activeElement == null || document.activeElement === document.body) before?.focus() }
                        }
                        onMouseMove { e ->
                            val menu = e.currentTarget as? HTMLElement ?: return@onMouseMove
                            focusMenuRowOnHover(e.nativeEvent as org.w3c.dom.events.MouseEvent, menu)
                        }
                        addEventListener("contextmenu") { it.preventDefault() }
                    }) {
                        ScrollHints("projmenu-scroll", nav = false) {
                            if (route is Route.Wiki) {
                                Div({
                                    classes("mi"); if (isSharedWiki) classes("on")
                                    attr("role", "menuitemradio")
                                    attr("aria-checked", isSharedWiki.toString())
                                    if (isSharedWiki) attr("aria-current", "true")
                                    attr("tabindex", "-1")
                                    onClick { projMenuRect = null; Ui.navigate("/wiki/shared") }
                                }) {
                                    Span({ classes("mark", "xs", "emo") }) { Text("🌐") }
                                    Span({ classes("grow", "ell") }) { Text("Shared") }
                                    if (isSharedWiki) Span({ classes("mchk") }) { Icon("check") }
                                }
                            }
                            projList.forEach { p ->
                                val checked = !isSharedWiki && p.id == Config.project
                                Div({
                                    classes("mi"); if (checked) classes("on")
                                    attr("role", "menuitemradio")
                                    attr("aria-checked", checked.toString())
                                    if (checked) attr("aria-current", "true")
                                    attr("tabindex", "-1")
                                    onClick { projMenuRect = null; Ui.navigate("/p/${p.id}/$view") }
                                }) {
                                    ProjectMark(p.name, "xs", p.id)
                                    Span({ classes("grow", "ell") }) { Text(p.name) }
                                    if (checked) Span({ classes("mchk") }) { Icon("check") }
                                }
                            }
                        }
                        if (Permissions.can("PROJECTS_WRITE")) {
                            Div({ classes("projmenu-foot") }) {
                                Div({ classes("mdiv"); attr("role", "separator") })
                                Div({
                                    classes("mi")
                                    attr("role", "menuitem")
                                    attr("tabindex", "-1")
                                    onClick { projMenuRect = null; newProjectDialog() }
                                }) {
                                    Icon("add")
                                    Span({ classes("grow") }) { Text("New project") }
                                }
                            }
                        }
                    }
                }
            }
        }
        else -> {}
    }
}

/** The page of a module that this server does not run. */
@Composable
private fun NoSuchPage() {
    Div({ classes("pagehead") }) { H1 { Text("Page not found") } }
    Div({ classes("card", "empty", "later") }) {
        Span({ classes("kind", "spec", "big-kind") }) { Icon("search", "l") }
        P({ classes("mut") }) { Text("This server has no such page.") }
        if (Config.project.isEmpty()) {
            A(Route.Later("overview").path, { classes("btn", "tonal") }) { Icon("home"); Text("Go home") }
        } else {
            A(Route.Backlog.path, { classes("btn", "tonal") }) { Icon("list"); Text("Open the backlog") }
        }
    }
}

@Composable
private fun UserMenu(s: SessionState.Member) {
    LaunchedEffect(Unit) { Profile.load() }
    val name = myName(s)
    Div({ classes("anchor", "row"); style { property("gap", "4px") } }) {
        Button({ classes("ib"); attr("title", name); attr("aria-haspopup", "menu"); attr("aria-expanded", Ui.menu.toString()); onClick { Ui.menu = !Ui.menu } }) {
            space.ditto.web.ui.MeAvatar(me(s), name)
        }
        if (Ui.menu) {
            MenuScrim { Ui.menu = false }
            Div({
                classes("pop", "sheet")
                attr("role", "menu")
                attr("tabindex", "-1")
                style { property("right", "0"); property("top", "48px"); property("width", "280px") }
                onKeyDown { e ->
                    val menu = e.currentTarget as? HTMLElement ?: return@onKeyDown
                    handleMenuKeyDown(e.nativeEvent as KeyboardEvent, menu, onClose = { Ui.menu = false })
                }
                onMouseMove { e ->
                    val menu = e.currentTarget as? HTMLElement ?: return@onMouseMove
                    focusMenuRowOnHover(e.nativeEvent as org.w3c.dom.events.MouseEvent, menu)
                }
                ref { el ->
                    val before = document.activeElement as? HTMLElement
                    el.focus()
                    onDispose { if (document.activeElement == null || document.activeElement === document.body) before?.focus() }
                }
            }) {
                Div({ classes("row"); style { property("padding", "8px 12px 12px"); property("gap", "12px") } }) {
                    space.ditto.web.ui.MeAvatar(me(s), name, "l")
                    Div {
                        Div({ style { property("font-weight", "600") } }) { Text(name) }
                        Div({ classes("small", "mut") }) { Text(s.role.replaceFirstChar { it.uppercase() } + " · " + providerLabel(s)) }
                    }
                }
                MenuItem("account_circle", "Edit profile") { Ui.menu = false; Profile.open = true }
                MenuItem(if (Ui.theme == "dark") "light_mode" else "dark_mode", "Light or dark") { Ui.toggleTheme() }
                if (Features.ai && !Config.local && Permissions.can("ROBOTS_MANAGE")) MenuItem("computer", "Connect this PC") { Ui.menu = false; connectThisPc() }
                MenuItem("keyboard", "Keyboard shortcuts", "?") { Ui.menu = false; Ui.keys = true }
                MenuItem("logout", "Sign out") { Ui.menu = false; Session.signOutNow() }
            }
        }
    }
}

private fun providerLabel(s: SessionState.Member): String =
    when (s.user.providerData.firstOrNull()?.providerId) { "github.com" -> "GitHub"; "google.com" -> "Google"; else -> if (Config.demo) "demo" else "signed in" }

@Composable
private fun MenuItem(icon: String, label: String, key: String? = null, onClick: () -> Unit) {
    Div({ classes("mi"); attr("role", "menuitem"); attr("tabindex", "-1"); onClick { onClick() } }) {
        Icon(icon); Span({ classes("grow") }) { Text(label) }
        if (key != null) Span({ classes("end") }) { Kbd(key) }
    }
}

@Composable
private fun Snack() {
    Div({ classes("snack"); if (Ui.snack != null) classes("on"); attr("role", "status"); attr("aria-live", "polite") }) { Text(Ui.snack ?: "") }
}
