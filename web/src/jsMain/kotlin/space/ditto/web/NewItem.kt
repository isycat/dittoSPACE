package space.ditto.web

import space.ditto.web.ui.tipAttrs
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
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import space.ditto.web.ui.DateField
import space.ditto.web.ui.E
import space.ditto.web.ui.FreeTag
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.Prio
import space.ditto.web.ui.StateIcon
import space.ditto.web.ui.T
import space.ditto.web.ui.dialogBehavior
import space.ditto.web.ui.openMenu
import space.ditto.web.ui.tagHue

/** New item dialog (FAB, `c`): project, kind, title, description, state, priority. Creates through the data source and opens the new item over the current page. */
@Composable
fun NewItemDialog(s: SessionState.Member) {
    if (!Ui.newItem) return
    if (Projects.loaded && Projects.list.none { !it.hidden } && Config.project.isEmpty()) {
        LaunchedEffect(Unit) {
            Ui.newItem = false
            if (Permissions.can("PROJECTS_WRITE")) newProjectDialog("Create your first project") { Ui.newItem = true }
            else Ui.toast("No projects exist yet.")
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
    var state by remember { mutableStateOf(NEW_ITEM_STATES.first()) }
    var prio by remember { mutableStateOf(2) }
    var deadline by remember { mutableStateOf("") }
    var tags by remember { mutableStateOf<List<String>>(emptyList()) }
    var tagInput by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var askDiscard by remember { mutableStateOf(false) }

    fun mergeTags(existing: List<String>, raw: String): List<String> {
        val next = existing.toMutableList()
        val seen = existing.mapTo(mutableSetOf()) { it.lowercase() }
        raw.split(',', '\n').forEach { part ->
            val t = part.trim()
            if (t.isNotEmpty() && seen.add(t.lowercase())) next += t
        }
        return next
    }
    fun commitTagInput() {
        if (tagInput.isBlank()) return
        tags = mergeTags(tags, tagInput)
        tagInput = ""
    }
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
    val canCreateHere = Permissions.can("ITEMS_CREATE", targetProject)
    // Without it, who does the item and when is not the sender's to say, and the server refuses it.
    val canPlan = Permissions.can("ITEMS_WRITE", targetProject)
    val waits = !Permissions.can("ITEMS_CREATE_APPROVED", targetProject)
    // Asked again when Enter is pressed, which can come before what was typed last is drawn.
    fun canSubmit() = !busy && Permissions.can("ITEMS_CREATE", targetProject) && if (kind == "project") linkedProject.isNotBlank() else title.isNotBlank()
    fun create() {
        if (!canSubmit()) return
        val finalTags = mergeTags(tags, tagInput)
        tags = finalTags
        tagInput = ""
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
                    linkedProject = if (kind == "project") linkedProject else "",
                    tags = finalTags,
                    state = state,
                )
                Ui.newItem = false
                Ui.itemsCreated++
                Ui.openItem(id, targetProject)
                Ui.toast(if (waits) "$id sent in. It waits for approval." else "$id created")
            } catch (e: Throwable) { Ui.toast(e.message ?: "Could not create the item") } finally { busy = false }
        }
    }
    fun leave() {
        if (busy || askDiscard) return
        if (title.isNotBlank() || body.isNotBlank() || tags.isNotEmpty() || tagInput.isNotBlank()) askDiscard = true
        else Ui.newItem = false
    }
    val behavior = dialogBehavior(
        dragHandleSelector = ".cmdk-in",
        onEnter = { if (!askDiscard) create() },
        onEscape = { leave() },
    )
    Div({
        classes("cmdk")
        attr("role", "dialog"); attr("aria-modal", "true"); attr("aria-label", "New item")
        onClick { e -> if (e.target == e.currentTarget && !busy) askDiscard = true }
    }) {
        Div({
            classes("cmdk-box", "newitem")
            onClick { it.stopPropagation() }
            ref(behavior)
        }) {
            E("div", "cmdk-in") {
                Icon("add")
                Input(InputType.Text) {
                    placeholder(if (isProject) (pickedLinked?.name ?: "Title") else "Title")
                    attr("aria-label", "Title"); attr("autocomplete", "off")
                    value(title); onInput { title = it.value }
                    onKeyDown { e ->
                        when {
                            e.key == "Enter" && !(e.nativeEvent as org.w3c.dom.events.KeyboardEvent).isComposing -> { e.preventDefault(); create() }
                            e.key == "Escape" && title.isNotEmpty() -> { e.preventDefault(); e.stopPropagation(); title = "" }
                        }
                    }
                    ref { it.focus(); onDispose { } }
                }
                E("button", "ib", attrs = mapOf("aria-label" to "Close") + tipAttrs("Close", "Esc"), onClick = { Ui.newItem = false }) { Icon("close") }
            }
            E("div", "newitem-body col") {
                RichMarkdownEditor(
                    value = body,
                    onValue = { body = it },
                    placeholderText = if (isProject) (pickedLinked?.description?.takeIf { it.isNotBlank() } ?: "Description") else "Description",
                    ariaLabel = "Description",
                    minHeight = "104px",
                    rowCount = 4,
                    allowImages = true,
                    onSubmit = { create() },
                    onEscape = { leave() },
                )
                E("div", "row wrap", "gap:6px") {
                    listOfNotNull("task", "bug", "feature", "spec", "project".takeIf { canPlan }).forEach { k ->
                        E("button", "chip", attrs = mapOf("aria-pressed" to (kind == k).toString()), onClick = { kind = k }) { KindBadge(k); T(k.replaceFirstChar { it.uppercase() }) }
                    }
                }
                if (isProject) {
                    E("div", "row wrap newitem-target", "gap:8px;align-items:center") {
                        if (linkableProjects.isEmpty()) {
                            E("span", "small mut") { T("No other projects available to link.") }
                        } else {
                            Button({
                                classes("chip")
                                attr("type", "button")
                                attr("aria-label", "Target project")
                                attr("aria-haspopup", "menu")
                                attr("aria-pressed", (pickedLinked != null).toString())
                                onClick { e ->
                                    e.stopPropagation()
                                    openMenu(e.nativeEvent, linkableProjects.map { p ->
                                        MenuItem("folder", p.name, lead = { ProjectMark(p.name, "xs", p.id) }, checked = p.id == linkedProject) { linkedProject = p.id }
                                    })
                                }
                            }) {
                                if (pickedLinked != null) {
                                    ProjectMark(pickedLinked.name, "xs", pickedLinked.id)
                                    T(pickedLinked.name)
                                } else {
                                    Icon("folder", "s")
                                    T("Target project")
                                }
                                Icon("expand_more", "s")
                            }
                        }
                    }
                }
                E("div", "row wrap newitem-tags", "gap:6px;align-items:center") {
                    Icon("tag", "s")
                    if (isProject && pickedLinked != null) {
                        val ownLower = tags.mapTo(mutableSetOf()) { it.lowercase() }
                        pickedLinked.tags.filter { it.lowercase() !in ownLower }.forEach { pt ->
                            Span({ classes("ftag-inherited") }) { FreeTag(pt, title = "Inherited from ${pickedLinked.name}") }
                        }
                    }
                    tags.forEach { t ->
                        Span({
                            classes("ftag", "newitem-tag")
                            style { property("--tag-h", tagHue(t).toString()) }
                        }) {
                            Text(t)
                            Button({
                                classes("ib", "s")
                                attr("type", "button")
                                attr("title", "Remove $t")
                                attr("aria-label", "Remove $t")
                                onClick { tags = tags.filterNot { it.equals(t, ignoreCase = true) } }
                            }) { Icon("close", "s") }
                        }
                    }
                    Input(InputType.Text) {
                        classes("newitem-tag-in")
                        placeholder(if (tags.isEmpty()) "Add tags…" else "Add tag…")
                        attr("aria-label", "Tags")
                        attr("autocomplete", "off")
                        value(tagInput)
                        onInput { ev ->
                            val v = ev.value
                            if (v.contains(',')) {
                                tags = mergeTags(tags, v)
                                tagInput = ""
                            } else {
                                tagInput = v
                            }
                        }
                        onKeyDown { e ->
                            when {
                                e.key == "Enter" && (e.ctrlKey || e.metaKey) -> { e.preventDefault(); create() }
                                e.key == "Enter" -> {
                                    e.preventDefault()
                                    commitTagInput()
                                }
                                e.key == "Backspace" && tagInput.isEmpty() && tags.isNotEmpty() -> {
                                    tags = tags.dropLast(1)
                                }
                            }
                        }
                        onBlur { commitTagInput() }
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
                if (canPlan) {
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
                }
                E("span", "pill mono", title = "Auto-assigned item ID prefix") {
                    T("$previewPrefix-#")
                }
                if (canPlan) {
                    Button({
                        classes("chip")
                        attr("aria-label", "State: ${stateInfo(state).label}")
                        attr("aria-haspopup", "menu")
                        onClick { e ->
                            e.stopPropagation()
                            openMenu(e.nativeEvent, NEW_ITEM_STATES.map { st ->
                                MenuItem(stateInfo(st).icon, stateInfo(st).label, checked = st == state) { state = st }
                            })
                        }
                    }) {
                        StateIcon(state)
                        T(stateInfo(state).label)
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
                    DateField(deadline, "Deadline", cls = "chip", empty = "Deadline") { deadline = it }
                }
                E("div", "row end", "gap:8px") {
                    E("button", "btn txt", onClick = { Ui.newItem = false }) { T("Cancel") }
                    val disabledReason = when {
                        busy -> "Creating…"
                        !canCreateHere -> "You don't have permission to create items in this project"
                        isProject && linkedProject.isBlank() -> "Choose a target project first"
                        !isProject && title.isBlank() -> "Enter a title first"
                        else -> null
                    }
                    E("button", "btn", title = disabledReason, attrs = if (!canSubmit()) mapOf("disabled" to "") else emptyMap(), onClick = { create() }) { T(if (busy) "Creating…" else "Create") }
                }
            }
        }
    }
    DiscardConfirmDialog(
        open = askDiscard,
        onContinue = { askDiscard = false },
        onDiscard = { askDiscard = false; Ui.newItem = false },
    )
}
