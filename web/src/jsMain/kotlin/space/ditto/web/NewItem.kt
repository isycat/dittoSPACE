package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Input
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.Prio
import space.ditto.web.ui.T
import space.ditto.web.ui.openMenu

/** New item dialog (FAB, `c`): project, kind, title, description, priority. Creates through the data source and opens the new item. */
@Composable
fun NewItemDialog(s: SessionState.Member) {
    if (!Ui.newItem) return
    val data = LocalData.current
    val me = me(s) ?: s.user.uid
    val scope = rememberCoroutineScope()
    val projectChoices = Projects.list.filter { !it.hidden || it.id == Config.project }
        .ifEmpty { listOf(ProjectInfo(Config.project, Config.projectName)) }
    var targetProject by remember { mutableStateOf(Config.project) }
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("task") }
    var prio by remember { mutableStateOf(2) }
    var busy by remember { mutableStateOf(false) }
    fun create() {
        if (title.isBlank() || busy) return
        busy = true
        scope.launch {
            try {
                val id = data.create(kind, title.trim(), prio, me, body.trim(), targetProject)
                if (targetProject != Config.project) Projects.select(targetProject)
                Ui.newItem = false
                Ui.go(Route.Item(id))
                Ui.toast("$id created")
            } catch (e: Throwable) { Ui.toast(e.message ?: "Could not create the item") } finally { busy = false }
        }
    }
    Div({
        classes("cmdk")
        attr("role", "dialog"); attr("aria-modal", "true"); attr("aria-label", "New item")
        onClick { e -> if (e.target == e.currentTarget && !busy) Ui.newItem = false }
    }) {
        Div({
            classes("cmdk-box", "newitem")
            onClick { it.stopPropagation() }
        }) {
            E("div", "cmdk-in") {
                Icon("add")
                Input(InputType.Text) {
                    placeholder("Title"); attr("aria-label", "Title"); attr("autocomplete", "off")
                    value(title); onInput { title = it.value }
                    onKeyDown { e -> if (e.key == "Enter" && (e.ctrlKey || e.metaKey)) { e.preventDefault(); create() } }
                    ref { it.focus(); onDispose { } }
                }
                E("button", "ib", title = "Close", attrs = mapOf("aria-label" to "Close"), onClick = { Ui.newItem = false }) { Icon("close") }
            }
            E("div", "newitem-body col") {
                RichMarkdownEditor(
                    value = body,
                    onValue = { body = it },
                    placeholderText = "Description",
                    ariaLabel = "Description",
                    minHeight = "104px",
                    rowCount = 4,
                    allowImages = true,
                    onSubmit = { create() },
                    onEscape = { Ui.newItem = false },
                )
                E("div", "row wrap", "gap:6px") {
                    listOf("task", "bug", "feature", "spec").forEach { k ->
                        E("button", "chip", attrs = mapOf("aria-pressed" to (kind == k).toString()), onClick = { kind = k }) { KindBadge(k); T(k.replaceFirstChar { it.uppercase() }) }
                    }
                }
            }
            E("div", "newitem-foot row wrap") {
                val chosenName = projectChoices.firstOrNull { it.id == targetProject }?.name ?: targetProject
                Button({
                    classes("chip")
                    attr("aria-label", "Project")
                    attr("aria-haspopup", "menu")
                    onClick { e ->
                        e.stopPropagation()
                        openMenu(e.nativeEvent, projectChoices.map { p ->
                            MenuItem("workspaces", p.name, lead = { ProjectMark(p.name, "xs", p.id) }, checked = p.id == targetProject) { targetProject = p.id }
                        })
                    }
                }) {
                    ProjectMark(chosenName, "xs", targetProject)
                    T(chosenName)
                    Icon("expand_more", "s")
                }
                Button({
                    classes("chip")
                    attr("aria-label", "Priority")
                    attr("aria-haspopup", "menu")
                    onClick { e ->
                        e.stopPropagation()
                        openMenu(e.nativeEvent, (0..4).map { p ->
                            MenuItem(PRIO_ICON[p], PRIO_NAME[p], lead = { Prio(p) }, checked = p == prio) { prio = p }
                        })
                    }
                }) {
                    Prio(prio)
                    Icon("expand_more", "s")
                }
                E("div", "row end", "gap:6px") {
                    E("button", "btn txt", onClick = { Ui.newItem = false }) { T("Cancel") }
                    E("button", "btn", attrs = if (title.isBlank() || busy) mapOf("disabled" to "") else emptyMap(), onClick = { create() }) { T(if (busy) "Creating…" else "Create") }
                }
            }
        }
    }
}
