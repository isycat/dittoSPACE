package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.await
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Header
import org.jetbrains.compose.web.dom.Main
import org.jetbrains.compose.web.dom.Nav
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import space.ditto.web.fb.doc
import space.ditto.web.fb.getDoc
import space.ditto.web.fb.onSnapshot
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.Icon
import space.ditto.web.ui.Kbd
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.LogoButton
import space.ditto.web.ui.Wordmark

/** What the one board listener delivers. */
sealed interface BoardState {
    data object Loading : BoardState
    data class Ready(val board: Board) : BoardState
    data class Error(val code: String, val message: String) : BoardState
}

@Composable
fun Workspace(s: SessionState.Member) {
    var board: BoardState by remember { mutableStateOf(BoardState.Loading) }
    var people by remember { mutableStateOf(emptyMap<String, Person>()) }

    // The one Firestore listener of proof 7: boards/{project}. Each update costs one read per open tab (spec §2.5).
    DisposableEffect(Config.project) {
        val unsubscribe = onSnapshot(
            doc(Session.db, "boards", Config.project),
            { snap -> board = if (snap.exists()) BoardState.Ready(parseBoard(Config.project, snap.data())) else BoardState.Ready(Board(Config.project, emptyList(), 0)) },
            { err -> board = BoardState.Error(err.code, err.message) },
        )
        onDispose { unsubscribe() }
    }
    // People directory: one read on start, no listener.
    LaunchedEffect(Unit) {
        try {
            val snap = getDoc(doc(Session.db, "sys", "people")).await()
            if (snap.exists()) people = parsePeople(snap.data())
        } catch (_: Throwable) { /* avatars fall back to ids */ }
    }

    CompositionLocalProvider(LocalPeople provides people) {
        Shell(s, board)
        Palette(board)
        KeysSheet()
        Snack()
    }
}

private data class Dest(val route: Route, val icon: String, val label: String, val key: String)
private val DESTS = listOf(Dest(Route.Backlog, "list", "Backlog", "G B"), Dest(Route.Board, "view_kanban", "Board", "G K"))

@Composable
private fun Shell(s: SessionState.Member, board: BoardState) {
    val route = Ui.route
    val navRoute = if (route is Route.Item) Route.Backlog else route
    Div({
        classes("app"); id("shell")
        if (Ui.railOpen) classes("rail-open")
        if (Ui.drawer) classes("drawer")
    }) {
        Nav({ classes("rail"); attr("aria-label", "Main") }) {
            Div({ classes("rhead") }) {
                LogoButton("Toggle sidebar", Ui.railOpen || Ui.drawer) { Ui.toggleSidebar() }
                A(Route.Backlog.hash, { classes("wordmark", "rw") }) { Text("ditto"); org.jetbrains.compose.web.dom.B { Text("SPACE") } }
            }
            Div({ style { property("height", "12px") } })
            DESTS.forEach { DestLink(it, it.route == navRoute) }
            Span({ classes("gap") })
        }
        Div({ classes("scrim"); onClick { Ui.drawer = false } })
        Header({ classes("top") }) {
            LogoButton("Open navigation", Ui.drawer, "only-c") { Ui.toggleSidebar() }
            TopLeft(route, board)
            Div({
                classes("searchbar"); attr("role", "search"); attr("tabindex", "0"); attr("title", "Search and commands (Ctrl+Space)")
                onClick { Ui.palette = true }
                onKeyDown { if (it.key == "Enter" || it.key == " ") { it.preventDefault(); Ui.palette = true } }
            }) {
                Icon("search")
                Span({ classes("grow") }) { Text("Search or run a command") }
                Span({ classes("kbds") }) { Kbd("Ctrl", "Space") }
            }
            UserMenu(s)
        }
        Main({ classes("page"); attr("data-screen", when (route) { is Route.Item -> "item"; Route.Board -> "board"; Route.Backlog -> "backlog" }) }) {
            when (route) {
                Route.Backlog, Route.Board -> BoardScreen(board, route)
                is Route.Item -> ItemScreen(route.id, s)
            }
        }
        Nav({ classes("bottom"); attr("aria-label", "Main") }) {
            DESTS.forEach { DestLink(it, it.route == navRoute) }
        }
    }
}

@Composable
private fun DestLink(d: Dest, active: Boolean) {
    A(d.route.hash, {
        classes("dest"); if (active) attr("aria-current", "page"); attr("title", "${d.label}  ${d.key}")
    }) {
        Span({ classes("ind") }) { Icon(d.icon, "l", fill = active) }
        Span({ classes("dl") }) { Text(d.label) }
    }
}

@Composable
private fun TopLeft(route: Route, board: BoardState) {
    if (route is Route.Item) {
        Div({ classes("row"); style { property("gap", "4px") } }) {
            A(Route.Backlog.hash, { classes("ib"); attr("title", "Back  Backspace"); attr("aria-label", "Back") }) { Icon("arrow_back") }
            Span({ classes("wordmark", "hide-c"); style { property("font-size", "18px") } }) { Text(Config.projectName) }
            Span({ classes("faint", "hide-c") }) { Text("/") }
            Span({ classes("key"); style { property("font-size", "14px") } }) { Text(route.id) }
        }
    } else {
        Span({ attr("data-top-default", ""); classes("wordmark") }) { Text("ditto"); org.jetbrains.compose.web.dom.B { Text("SPACE") } }
    }
}

@Composable
private fun UserMenu(s: SessionState.Member) {
    val name = s.user.label()
    Div({ classes("anchor", "row"); style { property("gap", "4px") } }) {
        Button({ classes("ib"); attr("title", name); attr("aria-haspopup", "menu"); attr("aria-expanded", Ui.menu.toString()); onClick { Ui.menu = !Ui.menu } }) {
            Span({ classes("av") }) { Text(name.take(1).uppercase()) }
        }
        if (Ui.menu) {
            Div({ classes("scrim-clear"); onClick { Ui.menu = false } })
            Div({ classes("pop", "sheet"); attr("role", "menu"); style { property("right", "0"); property("top", "48px"); property("width", "280px") } }) {
                Div({ classes("row"); style { property("padding", "8px 12px 12px"); property("gap", "12px") } }) {
                    Span({ classes("av", "l") }) { Text(name.take(1).uppercase()) }
                    Div {
                        Div({ style { property("font-weight", "600") } }) { Text(name) }
                        Div({ classes("small", "mut") }) { Text(s.role.replaceFirstChar { it.uppercase() } + " · " + providerLabel(s)) }
                    }
                }
                MenuItem(if (Ui.theme == "dark") "light_mode" else "dark_mode", "Light or dark") { Ui.toggleTheme() }
                MenuItem("keyboard", "Keyboard shortcuts", "?") { Ui.menu = false; Ui.keys = true }
                MenuItem("logout", "Sign out") { Ui.menu = false; Session.signOutNow() }
            }
        }
    }
}

private fun providerLabel(s: SessionState.Member): String =
    when (s.user.providerData.firstOrNull()?.providerId) { "github.com" -> "GitHub"; "google.com" -> "Google"; else -> "signed in" }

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
