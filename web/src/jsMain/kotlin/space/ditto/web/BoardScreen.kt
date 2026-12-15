package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.H1
import org.jetbrains.compose.web.dom.Header
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Section
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import space.ditto.web.ui.Avatars
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.Lbl
import space.ditto.web.ui.Prio
import space.ditto.web.ui.StatePill

/** Backlog list (state groups as cards) and board (lanes), both from the one board doc. */
@Composable
fun BoardScreen(board: BoardState, route: Route) {
    val listView = route == Route.Backlog
    Div({ classes("pagehead"); style { property("gap", "10px") } }) {
        H1({ classes("hide-c") }) { Text(Config.projectName) }
        Div({ classes("seg") }) {
            A(Route.Backlog.hash, { if (listView) attr("aria-current", "page") }) { Icon("list"); Text("List") }
            A(Route.Board.hash, { if (!listView) attr("aria-current", "page") }) { Icon("view_kanban"); Text("Board") }
        }
        if (board is BoardState.Ready) {
            Span({ classes("small", "mut", "num", "end") }) { Text("${board.board.rows.size} open · ${board.board.doneCount} done") }
        }
    }
    when (board) {
        BoardState.Loading -> Div({ classes("card", "empty") }) { Span({ classes("mut") }) { Text("Loading board…") } }
        is BoardState.Error -> Div({ classes("banner", "err"); attr("role", "alert") }) {
            Icon("error", fill = true)
            Span({ classes("grow") }) { Text(if (board.code == "permission-denied") "This account can't read the board." else "Board unavailable: ${board.message}") }
        }
        is BoardState.Ready -> if (listView) ListView(board.board) else LanesView(board.board)
    }
}

private fun order(rows: List<BoardRow>, states: List<String>): List<BoardRow> =
    states.flatMap { st -> rows.filter { it.state == st }.sortedWith(compareBy({ it.priority }, { it.id })) }

@Composable
private fun FocusRows(ids: List<String>) {
    DisposableEffect(ids) {
        Hotkeys.rows = ids
        if (Ui.focus > ids.lastIndex) Ui.focus = -1
        onDispose { Hotkeys.rows = emptyList() }
    }
}

@Composable
private fun ListView(board: Board) {
    val ordered = order(board.rows, LIST_ORDER)
    FocusRows(ordered.map { it.id })
    if (ordered.isEmpty()) {
        Div({ classes("card", "empty") }) { P({ classes("mut") }) { Text("No open items.") } }
        return
    }
    Div({ classes("igroups") }) {
        LIST_ORDER.forEach { st ->
            val rows = ordered.filter { it.state == st }
            if (rows.isEmpty()) return@forEach
            Section({ classes("igroup") }) {
                Header {
                    StatePill(st)
                    Span({ classes("small", "mut", "num") }) { Text(rows.size.toString()) }
                }
                Div({ classes("ilist") }) {
                    rows.forEach { r -> ItemRow(r, ordered.indexOf(r) == Ui.focus) }
                }
            }
        }
    }
}

@Composable
private fun ItemRow(r: BoardRow, focused: Boolean) {
    if (r.invalid != null) {
        Div({ classes("it", "bad"); attr("data-row", r.id); if (focused) classes("kf") }) {
            Span({ classes("kind", "bug") }) { Icon("error", fill = true) }
            Div({ classes("ttl") }) { Span({ classes("mono") }) { Text(r.id) }; Span({ classes("pill", "err") }) { Text("Can't read") } }
            Div({ classes("meta"); style { property("color", "var(--err)") } }) { Text(r.invalid) }
        }
        return
    }
    A(Route.Item(r.id).hash, { classes("it"); attr("data-row", r.id); if (focused) classes("kf") }) {
        KindBadge(r.kind)
        Div({ classes("ttl") }) { Span { Text(r.title) }; Lbl(r.area) }
        Div({ classes("meta") }) {
            Span({ classes("key") }) { Text(r.id) }
            Prio(r.priority)
            Span { Text("updated ${ago(r.updated)}") }
        }
        Div({ classes("side") }) {
            r.claim?.let { Span({ classes("claim", "hide-c"); attr("title", "Claimed") }) { Icon("lock", fill = true); Text(it) } }
            Avatars(r.assignees)
        }
    }
}

@Composable
private fun LanesView(board: Board) {
    val ordered = order(board.rows, LANE_ORDER)
    FocusRows(ordered.map { it.id })
    Div({ classes("board") }) {
        LANE_ORDER.forEach { st ->
            val rows = ordered.filter { it.state == st }
            Section({ classes("lane"); attr("aria-label", stateInfo(st).label) }) {
                Header {
                    StatePill(st)
                    Span({ classes("small", "mut", "num", "cnt") }) { Text(rows.size.toString()) }
                }
                rows.forEach { r ->
                    A(Route.Item(r.id).hash, { classes("tc"); attr("data-row", r.id); if (ordered.indexOf(r) == Ui.focus) classes("kf") }) {
                        Div({ classes("row") }) {
                            KindBadge(r.kind)
                            Span({ classes("key") }) { Text(r.id) }
                            Span({ classes("end") }) { Prio(r.priority, label = false) }
                        }
                        Div({ classes("ttl") }) { Text(r.title) }
                        r.claim?.let { Span({ classes("claim") }) { Icon("lock", fill = true); Text(it) } }
                        org.jetbrains.compose.web.dom.Footer {
                            Lbl(r.area)
                            Span({ classes("end") }) { Avatars(r.assignees) }
                        }
                    }
                }
            }
        }
        Section({ classes("lane"); style { property("min-height", "0") }; attr("aria-label", "Done") }) {
            Header {
                StatePill("done")
                Span({ classes("small", "mut", "num", "cnt") }) { Text(board.doneCount.toString()) }
            }
        }
    }
}
