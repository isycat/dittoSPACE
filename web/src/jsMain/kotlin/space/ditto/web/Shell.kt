package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import space.ditto.web.core.LocalWebPlugins
import space.ditto.web.ui.Icon
import space.ditto.web.ui.Kbd
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.LogoButton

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
    val data: DataSource = remember {
        when {
            Config.demo -> SampleData
            Config.local -> RestData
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

    CompositionLocalProvider(LocalPeople provides people, LocalData provides data) {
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
    Dest(Route.Later("overview"), "home", "Home"),
    Dest(Route.Backlog, "list", "Backlog", "G B"),
    Dest(Route.Later("chat"), "forum", "Chat"),
)

@Composable
private fun Shell(s: SessionState.Member, board: BoardState) {
    val plugins = LocalWebPlugins.current
    val pluginRail = plugins.navItems.map { Dest(Route.Later(it.id), it.icon, it.label) }
    val roadmapOn = Projects.roadmapEnabled(Config.project)
    val rail = (if (roadmapOn) CORE_RAIL else CORE_RAIL.filterNot { it.route == Route.Roadmap }) + pluginRail
    val bottom = CORE_BOTTOM + plugins.navItems.filter { it.showInBottomNav }.map { Dest(Route.Later(it.id), it.icon, it.label) }
    val bottomRoutes = bottom.map { it.route }.toSet()
    val route = Ui.route
    val navRoute = when (route) {
        is Route.Item -> Route.Backlog
        is Route.Wiki -> Route.Wiki()
        Route.Later("flow") -> Route.Later("activity")
        else -> route
    }
    val sidebarOpen = if (Ui.compact()) Ui.drawer else Ui.railOpen
    Div({
        classes("app"); id("shell")
        if (!Ui.railOpen) classes("rail-closed")
        if (Ui.drawer) classes("drawer")
        if (Ui.toggled) classes("toggled")
    }) {
        Nav({ classes("rail"); attr("aria-label", "Main") }) {
            rail.forEach { DestLink(it, it.route == navRoute) }
            Span({ classes("gap") })
            DestLink(SETTINGS, SETTINGS.route == navRoute)
        }
        Div({ classes("scrim"); onClick { Ui.drawer = false } })
        Header({ classes("top") }) {
            LogoButton("Toggle sidebar", sidebarOpen) { Ui.toggleSidebar() }
            A(Route.Later("overview").path, { classes("wordmark", "brand", "hide-c") }) { Text("ditto"); B { Text("SPACE") } }
            TopLeft(route)
            Div({
                classes("searchbar"); attr("role", "search"); attr("tabindex", "0"); attr("title", "Search and commands (Ctrl+Space)")
                onClick { Ui.palette = true }
                onKeyDown { if (it.key == "Enter" || it.key == " ") { it.preventDefault(); Ui.palette = true } }
            }) {
                Icon("search")
                Span({ classes("grow") }) { Text("Search or run a command") }
                Span({ classes("kbds") }) { Kbd("Ctrl", "Space") }
            }
            if (Permissions.can("ITEMS_CREATE", Config.project)) {
                Button({
                    classes("btn", "hide-c")
                    attr("title", "New item  C")
                    attr("aria-label", "New item")
                    onClick { newItem() }
                }) {
                    Icon("add")
                    Text("Create")
                }
                Button({
                    classes("ib", "on", "only-c", "top-create")
                    attr("title", "New item")
                    attr("aria-label", "New item")
                    onClick { newItem() }
                }) {
                    Icon("add")
                }
            }
            UserMenu(s)
        }
        Main({ classes("page"); if (route == Route.Later("chat")) classes("flush"); attr("data-screen", when (route) { is Route.Item -> "item"; is Route.ReportSubmit -> "report"; Route.Board -> "board"; Route.Backlog -> "backlog"; Route.Roadmap -> "roadmap"; is Route.Later -> route.name; is Route.Wiki -> "wiki" }) }) {
            val needsProject = route == Route.Backlog || route == Route.Board || route == Route.Roadmap ||
                route is Route.Item || (route is Route.Wiki && route.space == null)
            if (needsProject && Config.project.isEmpty()) Div({ classes("card", "empty") }) {
                Span({ classes("mut") }) { Text(if (Projects.loaded) "There are no projects yet." else "No project open yet.") }
                if (Projects.loaded && Permissions.can("PROJECTS_WRITE")) Button({ classes("btn"); onClick { newProjectDialog() } }) { Icon("add"); Text("New project") }
            }
            else when (route) {
                Route.Backlog, Route.Board -> BoardScreen(board, route, s)
                Route.Roadmap -> RoadmapScreen(Config.project)
                is Route.Item -> ItemScreen(route.id, s)
                is Route.ReportSubmit -> ReportSubmitScreen(route.token, s)
                is Route.Wiki -> WikiScreen(route)
                is Route.Later -> when (route.name) {
                    "overview" -> OverviewScreen()
                    "activity", "flow" -> FlowScreen()
                    "chat" -> ChatScreen(s)
                    "settings" -> SettingsScreen()
                    else -> {
                        val owner = plugins.findOwner(route.name)
                        if (owner != null) owner.RenderRoute(route.name) else NoSuchPage()
                    }
                }
            }
        }
        Nav({ classes("bottom"); attr("aria-label", "Main") }) {
            bottom.forEach { DestLink(it, it.route == navRoute && !Ui.drawer) }
            val moreActive = Ui.drawer || navRoute !in bottomRoutes
            Button({
                classes("dest")
                if (moreActive) attr("aria-current", "page")
                attr("aria-expanded", Ui.drawer.toString())
                attr("title", "More screens")
                onClick { Ui.toggleSidebar() }
            }) {
                Span({ classes("ind") }) {
                    Icon("more_horiz", "l")
                }
                Span({ classes("dl") }) { Text("More") }
            }
        }
    }
}

private fun newItem() { Ui.newItem = true }

@Composable
private fun DestLink(d: Dest, active: Boolean) {
    A(d.route.path, {
        classes("dest"); if (active) attr("aria-current", "page"); attr("title", if (d.key != null) "${d.label}  ${d.key}" else d.label)
        // On a phone, tapping Chat while a channel is open shows the channel list (the stream only fits one pane).
        if (active && d.route == Route.Later("chat")) onClick { ChatUi.rooms = true }
    }) {
        Span({ classes("ind") }) {
            Icon(d.icon, "l")
        }
        Span({ classes("dl") }) { Text(d.label) }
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

@Composable
private fun TopLeft(route: Route) {
    when (route) {
        is Route.Item -> Div({ classes("row"); style { property("gap", "4px") } }) {
            A(Route.Backlog.path, { classes("ib"); attr("title", "Back  Backspace"); attr("aria-label", "Back") }) { Icon("arrow_back") }
            A(Route.Backlog.path, { classes("row", "hide-c"); style { property("gap", "8px"); property("color", "inherit"); property("text-decoration", "none") } }) {
                ProjectMark(); ProjectWordmark(Config.projectName)
            }
            Span({ classes("faint", "hide-c") }) { Text("/") }
            Span({ classes("key"); style { property("font-size", "14px") } }) { Text(route.id) }
        }
        Route.Backlog, Route.Board, Route.Roadmap, is Route.Wiki -> {
            val isSharedWiki = route is Route.Wiki && (route.space == "shared" || route.space == "_shared")
            Button({
                classes("row", "projpill"); attr("title", if (route is Route.Wiki) "Switch space" else "Switch project"); attr("aria-haspopup", "menu")
                onClick { e ->
                    val view = when (route) { Route.Board -> "board"; Route.Roadmap -> "roadmap"; is Route.Wiki -> "wiki"; else -> "items" }
                    val projItems = Projects.list.filter { !it.hidden || it.id == Config.project }.ifEmpty { listOf(ProjectInfo(Config.project, Config.projectName)) }.map { p ->
                        space.ditto.web.ui.MenuItem("folder", p.name, lead = { ProjectMark(p.name, "xs", p.id) }, checked = !isSharedWiki && p.id == Config.project) { Ui.navigate("/p/${p.id}/$view") }
                    }
                    val items = if (route is Route.Wiki) {
                        val sharedItem = space.ditto.web.ui.MenuItem(
                            "public",
                            "Shared",
                            lead = { Span({ classes("mark", "xs", "emo") }) { Text("🌐") } },
                            checked = isSharedWiki,
                        ) { Ui.navigate("/wiki/shared") }
                        listOf(sharedItem) + projItems
                    } else projItems
                    space.ditto.web.ui.openMenu(e.nativeEvent, items)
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
        A(Route.Backlog.path, { classes("btn", "tonal") }) { Icon("list"); Text("Open the backlog") }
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
            Div({ classes("scrim-clear"); onClick { Ui.menu = false } })
            Div({ classes("pop", "sheet"); attr("role", "menu"); style { property("right", "0"); property("top", "48px"); property("width", "280px") } }) {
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
    Div({ classes("mi"); attr("role", "menuitem"); attr("tabindex", "0"); onClick { onClick() }; onKeyDown { if (it.key == "Enter") onClick() } }) {
        Icon(icon); Span { Text(label) }
        if (key != null) Span({ classes("end") }) { Kbd(key) }
    }
}

@Composable
private fun Snack() {
    Div({ classes("snack"); if (Ui.snack != null) classes("on"); attr("role", "status"); attr("aria-live", "polite") }) { Text(Ui.snack ?: "") }
}
