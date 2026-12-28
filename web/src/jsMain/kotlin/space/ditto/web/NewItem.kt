package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import space.ditto.web.ui.DateField
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.PickField
import space.ditto.web.ui.Prio
import space.ditto.web.ui.T
import space.ditto.web.ui.openMenu

/** New item dialog (FAB, `c`): project, kind, title, description, priority. Creates through the data source and opens the new item. */
@Composable
fun NewItemDialog(s: SessionState.Member) {
    if (!Ui.newItem) return
    if (Projects.loaded && Projects.list.none { !it.hidden } && Config.project.isEmpty()) {
        LaunchedEffect(Unit) {
            Ui.newItem = false
            newProjectDialog("Create your first project") { Ui.newItem = true }
        }
        return
    }
    val data = LocalData.current
    val me = me(s) ?: s.user.uid
    val scope = rememberCoroutineScope()
    val projectChoices = Projects.list.filter { !it.hidden || it.id == Config.project }
        .ifEmpty { listOf(ProjectInfo(Config.project, Config.projectName)) }
    var targetProject by remember { mutableStateOf(Config.project) }
    var linkedProject by remember { mutableStateOf("") }
    var epics by remember { mutableStateOf<List<RoadmapEntry>>(emptyList()) }
    var selectedEpic by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("task") }
    var prio by remember { mutableStateOf(2) }
    var deadline by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(targetProject, Ui.newItem) {
        selectedEpic = ""
        if (linkedProject == targetProject) linkedProject = ""
        if (Config.demo && !Config.demoApi) {
            epics = emptyList()
            return@LaunchedEffect
        }
        epics = try {
            parseRoadmapData(api("GET", "/api/roadmap/$targetProject")).entries
                .filter { it.state != "done" && it.state != "dropped" }
        } catch (_: Throwable) {
            emptyList()
        }
    }
    val isProject = kind == "project"
    val linkableProjects = Projects.list.filter { !it.hidden && it.id != targetProject }
    val pickedLinked = Projects.byId(linkedProject)
    val canSubmit = !busy && if (isProject) linkedProject.isNotBlank() else title.isNotBlank()
    fun create() {
        if (!canSubmit) return
        busy = true
        scope.launch {
            try {
                val id = data.create(
                    kind = kind,
                    title = title.trim(),
                    priority = prio,
                    me = me,
                    bodyMd = body.trim(),
                    project = targetProject,
                    roadmap = selectedEpic,
                    deadline = deadline.trim(),
                    linkedProject = if (isProject) linkedProject else "",
                )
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
                    placeholder(if (isProject) "Optional — uses ${pickedLinked?.name ?: "project name"}" else "Title")
                    attr("aria-label", "Title"); attr("autocomplete", "off")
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
                    placeholderText = if (isProject) "Optional — uses project description" else "Description",
                    ariaLabel = "Description",
                    minHeight = "104px",
                    rowCount = 4,
                    allowImages = true,
                    onSubmit = { create() },
                    onEscape = { Ui.newItem = false },
                )
                E("div", "row wrap", "gap:6px") {
                    listOf("task", "bug", "feature", "spec", "project").forEach { k ->
                        E("button", "chip", attrs = mapOf("aria-pressed" to (kind == k).toString()), onClick = { kind = k }) { KindBadge(k); T(k.replaceFirstChar { it.uppercase() }) }
                    }
                }
                if (isProject) {
                    E("div", "tf newitem-target") {
                        E("label") { T("Target project") }
                        if (linkableProjects.isEmpty()) {
                            E("span", "small mut") { T("No other projects available to link.") }
                        } else {
                            PickField(
                                value = linkedProject.ifBlank { "Choose a project…" },
                                options = linkableProjects.map { it.id to it.name },
                                label = "Target project",
                            ) { linkedProject = it }
                        }
                    }
                }
            }
            E("div", "newitem-foot row wrap") {
                val chosenName = projectChoices.firstOrNull { it.id == targetProject }?.name ?: targetProject
                val projKey = Projects.keyOf(targetProject)
                val activeEpic = epics.firstOrNull { it.slug == selectedEpic }
                val activeSub = activeEpic?.subPrefix?.takeIf { it.isNotBlank() }
                val previewPrefix = if (activeSub != null) "$projKey-$activeSub" else projKey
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
                    attr("aria-label", "Epic")
                    attr("aria-haspopup", "menu")
                    onClick { e ->
                        e.stopPropagation()
                        val epicItems = listOf(
                            MenuItem("flag", "No epic", checked = selectedEpic.isEmpty()) { selectedEpic = "" },
                        ) + epics.map { ep ->
                            val suffix = if (ep.subPrefix.isNotEmpty()) " ($projKey-${ep.subPrefix})" else ""
                            MenuItem("flag", "${ep.title}$suffix", checked = ep.slug == selectedEpic) { selectedEpic = ep.slug }
                        }
                        openMenu(e.nativeEvent, epicItems)
                    }
                }) {
                    Icon("flag", "s")
                    T(activeEpic?.title ?: "No epic")
                    Icon("expand_more", "s")
                }
                E("span", "pill mono", title = "Auto-assigned item ID prefix") {
                    T("$previewPrefix-#")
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
                DateField(deadline, "Deadline", cls = "chip", empty = "Deadline") { deadline = it }
                E("div", "row end", "gap:6px") {
                    E("button", "btn txt", onClick = { Ui.newItem = false }) { T("Cancel") }
                    E("button", "btn", attrs = if (!canSubmit) mapOf("disabled" to "") else emptyMap(), onClick = { create() }) { T(if (busy) "Creating…" else "Create") }
                }
            }
        }
    }
}
