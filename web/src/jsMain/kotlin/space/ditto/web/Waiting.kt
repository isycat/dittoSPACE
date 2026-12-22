package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.T

/** Only an owner sees the review buttons; the server checks the permission again. */
@Composable
fun canReview(): Boolean = (Session.state as? SessionState.Member)?.role == "owner"

/** Approve and Dismiss for a report that waits for approval. */
@Composable
fun ReviewButtons(project: String, id: String, onDone: () -> Unit = {}) {
    val data = LocalData.current
    val scope = rememberCoroutineScope()
    var busy by remember(project, id) { mutableStateOf(false) }
    fun review(approve: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                data.review(project, id, approve)
                Ui.toast(if (approve) "Approved. $id is in Backlog." else "Dismissed. $id is in Dropped.")
                onDone()
            } catch (e: Throwable) {
                Ui.toast(e.message ?: "Could not save")
            } finally {
                busy = false
            }
        }
    }
    E("div", "row acts", "gap:4px") {
        E("button", "btn sm tonal", onClick = { review(true) }) { T("Approve") }
        E("button", "btn sm txt", onClick = { review(false) }) { T("Dismiss") }
    }
}

/** One waiting report, as in the "Needs you" mockup. */
@Composable
fun WaitingRow(project: String, id: String, kind: String, title: String, reporter: String, updated: String, projectName: String? = null, onDone: () -> Unit = {}) {
    E("div", "hov", "align-items:flex-start;flex-wrap:wrap") {
        E("span", "kind $kind", "margin-top:2px") { Icon(KIND_ICON[kind] ?: "assignment", fill = kind == "bug") }
        E("div", "grow", "flex-basis:240px;min-width:0") {
            E("a", "t", "color:inherit;text-decoration:none;overflow-wrap:anywhere", href = "/p/$project/items/$id") { T(title) }
            E("div", "sub") {
                E("span", "mono") { T(id) }
                T(listOfNotNull(projectName, reporter.ifBlank { null }?.let { "by $it" }, ago(updated).ifEmpty { null }).joinToString("") { " · $it" })
            }
        }
        if (canReview()) ReviewButtons(project, id, onDone)
    }
}

/** The waiting reports of one project, above its backlog list or board. */
@Composable
fun WaitingCard(project: String, rows: List<BoardRow>) {
    if (rows.isEmpty()) return
    E("section", "card", "margin-bottom:16px") {
        E("div", "ch") {
            E("div", "row", "gap:8px") {
                E("h3") { T("Waiting for approval") }
                E("span", "bdg") { T("${rows.size}") }
            }
        }
        E("div", "rows", "margin:0 -12px -8px") {
            rows.forEach { WaitingRow(project, it.id, it.kind, it.title, it.reporter, it.updated) }
        }
    }
}
