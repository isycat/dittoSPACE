package space.ditto.web

import space.ditto.web.ui.tip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.TextArea
import kotlin.js.json
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Article
import org.jetbrains.compose.web.dom.Aside
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.DDescription
import org.jetbrains.compose.web.dom.DList
import org.jetbrains.compose.web.dom.DTerm
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Footer
import org.jetbrains.compose.web.dom.H1
import org.jetbrains.compose.web.dom.H4
import org.jetbrains.compose.web.dom.Header
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Section
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import space.ditto.web.core.LocalWebPlugins
import space.ditto.web.ui.ENUM_ORDER
import space.ditto.web.ui.EnumTag
import space.ditto.web.ui.StateIcon
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.DateField
import space.ditto.web.ui.FreeTag
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.Lbl
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.Prio
import space.ditto.web.ui.ProjectTagChip
import space.ditto.web.ui.Md
import space.ditto.web.ui.Reactions
import space.ditto.web.ui.StatePill
import space.ditto.web.ui.Who

private sealed interface ItemLoad {
    data object Loading : ItemLoad
    data object Missing : ItemLoad
    data class Ready(val item: Item) : ItemLoad
    data class Failed(val message: String) : ItemLoad
}

/** Item detail: one read of `items/{id}` when opened (no listener; the board listener carries live changes). */
@Composable
fun ItemScreen(id: String, s: SessionState.Member, inModal: Boolean = false) {
    var load: ItemLoad by remember { mutableStateOf(ItemLoad.Loading) }
    val data = LocalData.current
    DisposableEffect(id, data) {
        val curReady = (load as? ItemLoad.Ready)?.item
        val alreadyCanonical = curReady != null && curReady.id.equals(id, ignoreCase = true)
        if (!alreadyCanonical) {
            load = ItemLoad.Loading
        }
        val stop = data.watchItem(
            id,
            { i ->
                if (i == null) {
                    load = ItemLoad.Missing
                } else {
                    load = ItemLoad.Ready(i)
                    if (i.id.isNotBlank() && i.id != id) {
                        Ui.replaceItemId(id, i.id, inModal)
                    }
                }
            },
            { m -> if (!alreadyCanonical) load = ItemLoad.Failed(m) },
        )
        onDispose { stop() }
    }
    val ready = load as? ItemLoad.Ready
    DisposableEffect(ready?.item) {
        val item = ready?.item ?: return@DisposableEffect onDispose { }
        Hotkeys.shown(item, inModal)
        onDispose { Hotkeys.gone(item) }
    }
    when (val l = load) {
        ItemLoad.Loading -> Div({ classes("card", "empty") }) { Span({ classes("mut") }) { Text("Loading $id…") } }
        ItemLoad.Missing -> Div({ classes("card", "empty") }) { P { Text("$id does not exist or was removed.") } }
        is ItemLoad.Failed -> Div({ classes("banner", "err"); attr("role", "alert") }) { Icon("error"); Span { Text(l.message) } }
        is ItemLoad.Ready -> ItemDetail(l.item, me(s), inModal)
    }
}

/** The signed-in user's id in the people directory. Spike: matched by name or email. */
@Composable
fun me(s: SessionState.Member): String? {
    s.mid?.let { return it }
    val people = LocalPeople.current
    val keys = listOfNotNull(Profile.me?.id, s.user.email?.substringBefore('@'))
    return people.values.firstOrNull { p -> keys.any { it.equals(p.id, true) || it.equals(p.name, true) } }?.id
}

@Composable
private fun ItemDetail(live: Item, me: String?, inModal: Boolean = false) {
    val data = LocalData.current
    val review = if (!live.approved && canReview(live.project.ifBlank { Config.project })) rememberReview(live) else null
    // A reviewer reads the copy they approve, not whatever is newest.
    val item = review?.copy?.item ?: live
    val scope = rememberCoroutineScope()
    /** Runs a write; until the web API exists the real source refuses with a plain message. */
    fun write(block: suspend () -> Unit) {
        scope.launch {
            try { block() } catch (e: Throwable) { Ui.toast(e.message ?: "Could not save") }
        }
    }
    val react = { target: String -> { code: String -> write { data.react(item.id, target, code, me ?: error("Your member id isn't known yet. Reload and try again.")) } } }
    val itemProject = item.project.ifBlank { Config.project }
    val canWrite = Permissions.can("ITEMS_WRITE", itemProject)
    val canDelete = Permissions.can("ITEMS_DELETE", itemProject)
    val canReact = Permissions.can("REACTIONS_WRITE", itemProject)
    val isProject = item.kind == "project"
    val targetProj = item.linkedProjectInfo()
    val targetName = targetProj?.name ?: item.linkedProject
    val resolvedTitle = item.displayTitle()
    val typeChoices = if (item.linkedProject.isNotBlank()) listOf("task", "bug", "feature", "spec", "project")
        else listOf("task", "bug", "feature", "spec")
    var editing by remember(item.id) { mutableStateOf(false) }
    var editTitle by remember(item.id, item.title) { mutableStateOf(item.title) }
    var editBody by remember(item.id, item.bodyMd) { mutableStateOf(item.bodyMd) }
    var saving by remember(item.id) { mutableStateOf(false) }
    /** Whether the edit was started at the description, which then gets the caret instead of the title. */
    var editFromBody by remember(item.id) { mutableStateOf(false) }
    // Boxes ticked in the description but not saved yet, with the text they were ticked in.
    var ticked by remember(item.id) { mutableStateOf(item.bodyMd to emptyMap<Int, Boolean>()) }
    val ticks = remember(ticked, item.bodyMd) { TaskBoxes.carry(ticked.first, ticked.second, item.bodyMd) }
    if (inModal) {
        androidx.compose.runtime.DisposableEffect(editing, ticks.isNotEmpty()) {
            Ui.modalEditing = editing || ticks.isNotEmpty()
            onDispose { Ui.modalEditing = false }
        }
    }
    fun startEdit(fromBody: Boolean) {
        editTitle = item.title
        editBody = TaskBoxes.apply(item.bodyMd, ticks)
        editFromBody = fromBody
        editing = true
    }
    androidx.compose.runtime.LaunchedEffect(item.id) {
        if (Ui.editItem == item.id && canWrite) startEdit(fromBody = false)
        Ui.editItem = null
    }
    fun saveTicks() {
        if (saving) return
        saving = true
        val from = item.bodyMd
        scope.launch {
            try {
                var lost = 0
                data.editBody(item.id) { latest ->
                    lost = TaskBoxes.lost(from, ticks, latest)
                    TaskBoxes.apply(latest, TaskBoxes.carry(from, ticks, latest))
                }
                ticked = from to emptyMap()
                Ui.toast(if (lost == 0) "${item.id} updated" else "The description was changed meanwhile, and $lost of your ticks no longer had a place in it")
            } catch (e: Throwable) { Ui.toast(e.message ?: "Could not save") } finally { saving = false }
        }
    }
    fun saveEdit() {
        if ((!isProject && editTitle.isBlank()) || saving) return
        saving = true
        scope.launch {
            try {
                data.edit(item.id, editTitle.trim(), editBody)
                ticked = item.bodyMd to emptyMap()
                editing = false
                Ui.toast("${item.id} updated")
            } catch (e: Throwable) { Ui.toast(e.message ?: "Could not save") } finally { saving = false }
        }
    }

    Div({ classes("detail") }) {
        Div {
            Div({ style { property("margin", "4px 0 14px") } }) {
                if (editing && canWrite) {
                    Div({ style { property("margin-bottom", "14px") } }) {
                        Input(InputType.Text) {
                            classes("inp")
                            placeholder(if (isProject) "Optional — uses ${targetName.ifBlank { "project name" }}" else "Title")
                            attr("aria-label", "Edit title")
                            style { property("font-size", "18px"); property("font-weight", "600") }
                            value(editTitle)
                            onInput { editTitle = it.value }
                            onKeyDown { e ->
                                when {
                                    e.key == "Escape" -> {
                                        e.preventDefault(); e.stopPropagation()
                                        if (editTitle != item.title) editTitle = item.title
                                        else editing = false
                                    }
                                    e.key == "Enter" && !(e.nativeEvent as org.w3c.dom.events.KeyboardEvent).isComposing -> { e.preventDefault(); saveEdit() }
                                }
                            }
                            if (!editFromBody) ref { it.focus(); onDispose { } }
                        }
                    }
                } else {
                    Div({ classes("row", "itemtop") }) {
                        if (isProject && item.linkedProject.isNotBlank()) {
                            ProjectMark(targetName, "sm", item.linkedProject)
                        } else if (canWrite) {
                            Button({
                                classes("ib", "kindbtn")
                                attr("title", "Change type"); attr("aria-haspopup", "menu")
                                onClick { e ->
                                    e.stopPropagation()
                                    space.ditto.web.ui.openMenu(e.nativeEvent, typeChoices.map { k ->
                                        space.ditto.web.ui.MenuItem(KIND_ICON[k] ?: "assignment", k.replaceFirstChar { it.uppercase() }, lead = { KindBadge(k) }, checked = k == item.kind) {
                                            write { data.patch(item.id, json("kind" to k)); Ui.toast("Type updated") }
                                        }
                                    })
                                }
                            }) { KindBadge(item.kind) }
                        } else {
                            KindBadge(item.kind)
                        }
                        H1({ classes("grow"); style { property("margin-bottom", "0") } }) { Text(resolvedTitle) }
                        if (canWrite) Button({
                            classes("btn", "sm", "tonal")
                            attr("title", "Edit title and description"); attr("aria-label", "Edit")
                            onClick { startEdit(fromBody = false) }
                        }) { Icon("edit", "s"); Span({ classes("hide-c") }) { Text("Edit") } }
                        Button({
                            classes("ib", "s")
                            attr("title", "More actions")
                            attr("aria-label", "More actions")
                            attr("aria-haspopup", "menu")
                            onClick { e ->
                                e.stopPropagation()
                                space.ditto.web.ui.openMenu(
                                    e.nativeEvent,
                                    listOfNotNull(
                                        if (canWrite) space.ditto.web.ui.MenuItem("edit", "Edit") {
                                            startEdit(fromBody = false)
                                        } else null,
                                        space.ditto.web.ui.MenuItem("link", "Copy link") {
                                            Hotkeys.copyLink(item.id)
                                        },
                                        publicSiteMenuItem(item.project.ifBlank { Config.project }, item.id, item.isPublic, item.approved, item.state, data, scope),
                                        if (canDelete) space.ditto.web.ui.MenuItem("delete", "Delete item", danger = true, dividerBefore = true) {
                                            confirmDeleteItem(item.id, resolvedTitle, data) { if (inModal) Ui.closeItem() else Ui.navigate(Route.Backlog.path) }
                                        } else null,
                                    ),
                                )
                            }
                        }) { Icon("more_vert", "s") }
                    }
                }
                Div({ classes("row", "wrap"); style { property("gap", "6px 14px"); property("align-items", "center") } }) {
                    if (!canWrite) StatePill(item.state, big = true)
                    else StateMenu(item.state) { st -> write { data.setState(item.id, st, me ?: ""); Ui.toast("Status set to ${stateInfo(st).label}") } }
                    if (onPublicSite(item.project.ifBlank { Config.project }, item.isPublic, item.state)) Span({ classes("pill") }) { Text("Public site") }
                    if (isProject && item.linkedProject.isNotBlank()) {
                        A(withBasePath("/p/${item.linkedProject}/board"), {
                            classes("btn", "sm", "tonal", "proj-open-link")
                            attr("title", "Open $targetName board")
                        }) {
                            ProjectMark(targetName, "xs", item.linkedProject)
                            Text("Open $targetName")
                            Icon("open_in_new", "s")
                        }
                    }
                    Span({ classes("mut", "opened") }) {
                        Text("opened by ")
                        Span({ style { property("color", "var(--ink)"); property("font-weight", "600") } }) { Who(item.reporter, avatar = false) }
                        val n = item.log.count { it.bodyHtml != null }
                        val createdPart = shortDate(item.created).takeIf { it.isNotEmpty() }?.let { " on $it" } ?: ""
                        val updatedPart = ago(item.updated).takeIf { it.isNotEmpty() }?.let { " · updated $it" } ?: ""
                        Text("$createdPart$updatedPart · $n comment${if (n == 1) "" else "s"}")
                    }
                }
            }
            if (!item.approved) WaitingNotice(item, review)
            Div({ classes("tl") }) {
                fun stamp(iso: String): String {
                    val c = clock(iso)
                    if (c.isEmpty()) return ""
                    if (c.contains(' ')) return c
                    val sd = shortDate(iso)
                    return if (sd.isNotEmpty()) "$sd $c" else c
                }
                val inheritedDesc = if (isProject && item.bodyMd.isBlank()) targetProj?.description?.trim().orEmpty() else ""
                val shownBodyHtml = if (inheritedDesc.isNotBlank()) {
                    try { Markdown.toHtml(inheritedDesc) } catch (_: Throwable) {
                        "<p>" + Sanitize.escapeHtml(inheritedDesc).replace("\n", "<br>") + "</p>"
                    }
                } else {
                    item.bodyHtml
                }
                val inheritedFrom = if (inheritedDesc.isNotBlank()) targetName.ifBlank { item.linkedProject } else null
                Comment(
                    item.reporter, stamp(item.created), shownBodyHtml, item.reactions["body"].orEmpty(), "c0", null, me,
                    isAuthor = true,
                    inheritedFrom = inheritedFrom,
                    onEdit = if (canWrite && !editing) ({ startEdit(fromBody = true) }) else null,
                    ticks = ticks,
                    onTick = if (canWrite && !saving && inheritedDesc.isBlank()) ({ line, on -> ticked = item.bodyMd to ticks + (line to on) }) else null,
                    editor = if (!editing || !canWrite) null else ({
                        RichMarkdownEditor(
                            value = editBody,
                            onValue = { editBody = it },
                            placeholderText = if (isProject) "Optional — uses project description" else "Description",
                            ariaLabel = "Edit description",
                            minHeight = "140px",
                            rowCount = 8,
                            allowImages = true,
                            autofocus = editFromBody,
                            onSubmit = { saveEdit() },
                            onEscape = { editing = false },
                        )
                    }),
                    actions = if (!canWrite || (!editing && ticks.isEmpty())) null else ({
                        if (editing) Button({ classes("btn", "sm", "txt"); onClick { editing = false } }) { Text("Cancel") }
                        Button({
                            classes("btn", "sm")
                            val disReason = when {
                                saving -> "Saving…"
                                editing && !isProject && editTitle.isBlank() -> "Enter a title first"
                                else -> null
                            }
                            if (disReason != null) {
                                attr("disabled", "")
                                attr("title", disReason)
                            }
                            onClick { if (editing) saveEdit() else saveTicks() }
                        }) { Text(if (saving) "Saving…" else "Save changes") }
                    }),
                    onReact = react("body").takeIf { canReact },
                )
                // Log is stored newest first (spec §2.3); the timeline reads oldest first, like GitHub.
                item.log.reversed().filter { it.id != "c0" }.forEach { e ->
                    if (e.bodyHtml != null) Comment(e.actor, stamp(e.at), e.bodyHtml, item.reactions[e.id].orEmpty(), e.id, e.via, me, onReact = react(e.id).takeIf { canReact })
                    else Event(e)
                }
                review?.copy?.let { copy -> LocalWebPlugins.current.plugins.forEach { it.RenderReviewSection(copy.fields) } }
                if (canWrite) Composer(me, inModal = inModal) { text -> write { data.comment(item.id, me ?: error("Your member id isn't known yet. Reload and try again."), text) } }
            }
        }
        Sidebar(item, inModal)
    }
}

/** Big state pill that opens the top-level M3 state menu (works cleanly in modals and on mobile). */
@Composable
private fun StateMenu(state: String, onPick: (String) -> Unit) {
    Button({
        attr("type", "button")
        attr("aria-haspopup", "menu")
        attr("title", "Change state")
        onClick { e ->
            e.stopPropagation()
            val items = STATES.keys.map { st ->
                space.ditto.web.ui.MenuItem(
                    icon = stateInfo(st).icon,
                    label = stateInfo(st).label,
                    lead = { StateIcon(st) },
                    checked = st == state,
                    dividerBefore = st == "done",
                ) { onPick(st) }
            }
            space.ditto.web.ui.openMenu(e.nativeEvent, items)
        }
    }) { StatePill(state, big = true) }
}

/** Asks first. [then] runs once the item is gone. */
internal fun confirmDeleteItem(id: String, title: String, data: DataSource, then: () -> Unit = {}) {
    Dlg.confirm(
        "Delete $id?",
        "This removes \"$title\" from the backlog. It remains in the data repo's git history.",
        "Delete",
        danger = true,
    ) {
        data.delete(id)
        then()
        Ui.toast("Deleted $id")
    }
}

@Composable
private fun Comment(
    author: String, whenText: String, html: String, rx: Map<String, List<String>>, cid: String, via: String?, me: String?,
    isAuthor: Boolean = false, inheritedFrom: String? = null, onEdit: (() -> Unit)? = null,
    ticks: Map<Int, Boolean> = emptyMap(), onTick: ((Int, Boolean) -> Unit)? = null,
    editor: (@Composable () -> Unit)? = null, actions: (@Composable () -> Unit)? = null, onReact: ((String) -> Unit)?,
) {
    val people = LocalPeople.current
    // A thumbs-up from a member (not an agent) is approval (spec §2.7).
    val approvers = rx["+1"].orEmpty().filter { people[it]?.agent != true && !it.endsWith("-coord") }
    Article({ classes("cmt"); attr("id", cid) }) {
        Span({ classes("tav") }) { Avatar(author) }
        Header {
            Span({ classes("only-c") }) { Avatar(author, "s") }
            Who(author, avatar = false)
            if (isAuthor) Span({ classes("pill") }) { Text("Author") }
            via?.let { Span({ classes("via", "hide-c") }) { Text(it) } }
            if (!isAuthor && approvers.isNotEmpty()) Span({ classes("verdict") }) {
                Icon("check_circle")
                Span { Text(if (me != null && me in approvers) "You approved" else "Approved by ${approvers.joinToString { people[it]?.name ?: it }}") }
            }
            A("#$cid", {
                classes("time", "cmtlink", "end")
                attr("title", "Link to comment")
            }) { Text(whenText) }
            if (onEdit != null) Button({
                classes("ib", "s")
                attr("title", "Edit description"); attr("aria-label", "Edit description")
                onClick { onEdit() }
            }) { Icon("edit", "s") }
        }
        Div({ classes("body") }) {
            if (editor != null) editor() else Md(html, ticks = ticks, onTick = onTick)
            if (editor == null && inheritedFrom != null) {
                P({ classes("small", "mut", "proj-inherited-note") }) { Text("From $inheritedFrom") }
            }
        }
        Footer {
            Reactions(rx, me, canReact = onReact != null, onToggle = onReact ?: {})
            if (actions != null) Span({ classes("cmtact") }) { actions() }
        }
    }
}

@Composable
private fun Composer(me: String?, inModal: Boolean = false, onSend: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    var uploading by remember { mutableStateOf(false) }
    if (inModal) {
        androidx.compose.runtime.DisposableEffect(text.isNotBlank()) {
            Ui.modalCommentDraft = text.isNotBlank()
            onDispose { Ui.modalCommentDraft = false }
        }
    }

    Div({
        classes("composer"); style { property("position", "relative") }
    }) {
        Span({ classes("tav") }) { Avatar(me ?: error("Your member id isn't known yet. Reload and try again.")) }
        RichMarkdownEditor(
            value = text,
            onValue = { text = it },
            placeholderText = "Add a comment…",
            ariaLabel = "Comment",
            minHeight = "68px",
            rowCount = 3,
            allowImages = true,
            embedded = true,
            onUploadingChange = { uploading = it },
            onSubmit = { if (text.isNotBlank() && !uploading) { onSend(text.trim()); text = "" } },
        )
        Div({ classes("tools") }) {
            Span({ classes("end", "row") }) {
                Button({
                    classes("btn", "sm")
                    val disReason = when {
                        uploading -> "Uploading picture…"
                        text.isBlank() -> "Write a comment first"
                        else -> null
                    }
                    if (disReason != null) {
                        attr("disabled", "")
                        attr("title", disReason)
                    } else {
                        tip("Post comment", "Ctrl", "Enter")
                    }
                    onClick { onSend(text.trim()); text = "" }
                }) { Text("Comment") }
            }
        }
    }
}

private fun eventIcon(what: String): Pair<String, String> = when {
    what.startsWith("approved") -> "thumb_up" to "ok"
    what.startsWith("state") || what.startsWith("moved") -> "pending" to "pri"
    what.startsWith("assigned") -> "person" to ""
    what.startsWith("claimed") -> "lock" to "pri"
    what.startsWith("linked") -> "link" to ""
    what.startsWith("created") -> "add" to ""
    else -> "history" to ""
}

@Composable
private fun Event(e: LogEntry) {
    val (icon, tone) = eventIcon(e.what)
    Div({ classes("ev") }) {
        Span({ classes("evi"); if (tone.isNotEmpty()) classes(tone) }) { Icon(icon) }
        Who(e.actor, avatar = false)
        Span { Text(e.what) }
        e.via?.let { Span({ classes("via", "hide-c") }) { Text(it) } }
        Span({ classes("time") }) { Text(clock(e.at)) }
    }
}

@Composable
private fun Sidebar(item: Item, inModal: Boolean = false) {
    val people = LocalPeople.current
    val itemProject = item.project.ifBlank { Config.project }
    val canWrite = Permissions.can("ITEMS_WRITE", itemProject)
    val canDelete = Permissions.can("ITEMS_DELETE", itemProject)
    val isProject = item.kind == "project"
    Aside({ classes("card", "r20", "sb"); }) {
        if (!isProject) {
            Section {
                Div({ classes("row", "sbhead") }) {
                    H4({ classes("grow") }) { Text("Assignees") }
                    if (canWrite) org.jetbrains.compose.web.dom.Button({
                        classes("ib", "s"); attr("title", "Assign"); attr("aria-label", "Assign ${Features.people("or coordinators")}"); attr("aria-haspopup", "dialog")
                        onClick { e -> space.ditto.web.ui.AssignPick.open(e.nativeEvent, item.id, item.assignees) }
                    }) { Icon("person_add") }
                }
                Div({ classes("col"); style { property("gap", "10px") } }) {
                    if (item.assignees.isEmpty()) Span({ classes("mut", "small") }) { Text("Nobody yet") }
                    item.assignees.forEach { a ->
                        Div({ classes("row") }) {
                            Avatar(a, "s")
                            Span({ classes("grow", "who"); if (people[a]?.agent ?: CoordDir.looksLikeCoordinator(a)) classes("bot") }) { Text(people[a]?.name ?: a) }
                            if (a == item.claim) Span({ classes("pill", "pri") }) { Text("Working") }
                        }
                    }
                    item.claim?.let { Span({ classes("claim") }) { Icon("lock"); Text(claimText(people[it]?.name ?: it, item.claimUntil)) } }
                }
            }
        }
        Section {
            val data = LocalData.current
            val scope = rememberCoroutineScope()
            val allEnums = CORE_ENUM_TAGS + space.ditto.web.core.LocalWebPlugins.current.itemEnumTags
            fun patchField(what: String, body: dynamic) {
                scope.launch {
                    try { data.patch(item.id, body); Ui.toast("$what updated") }
                    catch (e: Throwable) { Ui.toast(e.message ?: "Could not update $what") }
                }
            }
            H4 { Text("Details") }
            DList({ classes("kv") }) {
                DTerm { Text("Priority") }
                DDescription {
                    if (canWrite) {
                        Button({
                            classes("kvbtn")
                            attr("title", "Change priority"); attr("aria-haspopup", "menu")
                            onClick { e ->
                                e.stopPropagation()
                                space.ditto.web.ui.openMenu(e.nativeEvent, (0..4).map { p ->
                                    space.ditto.web.ui.MenuItem(PRIO_ICON[p], PRIO_NAME[p], lead = { Prio(p) }, checked = p == item.priority) {
                                        patchField("Priority", json("priority" to "P$p"))
                                    }
                                })
                            }
                        }) { Prio(item.priority); Span({ classes("mut") }) { Text(PRIO_NAME[item.priority]) } }
                    } else {
                        Span({ classes("row"); style { property("gap", "6px"); property("align-items", "center") } }) {
                            Prio(item.priority); Span({ classes("mut") }) { Text(PRIO_NAME[item.priority]) }
                        }
                    }
                }
                if (isProject || item.linkedProject.isNotBlank()) {
                    val hostProjectId = item.project.ifBlank { Config.project }
                    val target = item.linkedProjectInfo()
                    val targetLabel = target?.name ?: item.linkedProject.ifBlank { "None" }
                    val linkable = Projects.list.filter { !it.hidden && it.id != hostProjectId }
                    DTerm { Text("Linked project") }
                    DDescription({ classes("row", "wrap"); style { property("gap", "6px"); property("align-items", "center") } }) {
                        if (item.linkedProject.isNotBlank()) {
                            A(withBasePath("/p/${item.linkedProject}/board"), {
                                classes("proj-meta-link")
                                attr("title", "Open $targetLabel")
                            }) {
                                ProjectMark(targetLabel, "xs", item.linkedProject)
                                Span({ classes("ell") }) { Text(targetLabel) }
                                Icon("open_in_new", "s")
                            }
                        } else {
                            Span({ classes("mut") }) { Text("None") }
                        }
                        if (canWrite && linkable.isNotEmpty()) {
                            Button({
                                classes("ib", "s")
                                attr("title", "Change linked project")
                                attr("aria-label", "Change linked project")
                                attr("aria-haspopup", "menu")
                                onClick { e ->
                                    e.stopPropagation()
                                    space.ditto.web.ui.openMenu(e.nativeEvent, linkable.map { p ->
                                        space.ditto.web.ui.MenuItem(
                                            icon = "folder",
                                            label = p.name,
                                            lead = { ProjectMark(p.name, "xs", p.id) },
                                            checked = p.id == item.linkedProject,
                                        ) {
                                            patchField("Linked project", json("linked_project" to p.id))
                                        }
                                    })
                                }
                            }) { Icon(if (item.linkedProject.isBlank()) "add" else "edit", "s") }
                        }
                    }
                }
                DTerm { Text("Type") }
                DDescription {
                    val typeChoices = if (item.linkedProject.isNotBlank()) listOf("task", "bug", "feature", "spec", "project")
                        else listOf("task", "bug", "feature", "spec")
                    if (canWrite) {
                        Button({
                            classes("kvbtn")
                            attr("title", "Change type"); attr("aria-haspopup", "menu")
                            onClick { e ->
                                e.stopPropagation()
                                space.ditto.web.ui.openMenu(e.nativeEvent, typeChoices.map { k ->
                                    space.ditto.web.ui.MenuItem(KIND_ICON[k] ?: "assignment", k.replaceFirstChar { it.uppercase() }, lead = { KindBadge(k) }, checked = k == item.kind) {
                                        patchField("Type", json("kind" to k))
                                    }
                                })
                            }
                        }) { KindBadge(item.kind); Text(item.kind.replaceFirstChar { it.uppercase() }) }
                    } else {
                        Span({ classes("row"); style { property("gap", "6px"); property("align-items", "center") } }) {
                            KindBadge(item.kind); Text(item.kind.replaceFirstChar { it.uppercase() })
                        }
                    }
                }
                DTerm { Text("Deadline") }
                DDescription({ classes("row", "wrap"); style { property("gap", "6px"); property("align-items", "center") } }) {
                    if (canWrite) {
                        DateField(item.deadline, "Deadline") { next ->
                            if (next != item.deadline) patchField("Deadline", json("deadline" to next))
                        }
                    } else if (item.deadline.isBlank()) {
                        Span({ classes("mut") }) { Text("None") }
                    } else {
                        Span { Text(item.deadline) }
                    }
                    if (item.deadline.isNotBlank()) {
                        deadlineRelative(item.deadline)?.let { (dLabel, dTone) ->
                            Span({
                                classes("pill", "due-chip")
                                if (dTone.isNotEmpty()) classes(dTone)
                            }) { Text(dLabel) }
                        }
                    }
                }
                allEnums.forEach { spec ->
                    val cur = item.enumTags[spec.key].orEmpty()
                    DTerm { Text(spec.label) }
                    DDescription({ classes("row", "wrap"); style { property("gap", "4px") } }) {
                        if (canWrite) {
                            Button({
                                classes("kvbtn")
                                attr("title", "Change ${spec.label}"); attr("aria-haspopup", "menu")
                                onClick { e ->
                                    e.stopPropagation()
                                    val items = spec.values.map { v ->
                                        space.ditto.web.ui.MenuItem(if (v in cur) "check" else "label", v) {
                                            val m = js("{}")
                                            m[spec.key] = v
                                            patchField(spec.label, json("enum_tags" to m))
                                        }
                                    } + if (cur.isNotEmpty()) listOf(
                                        space.ditto.web.ui.MenuItem("close", "Clear ${spec.label}") {
                                            val m = js("{}")
                                            m[spec.key] = null
                                            patchField(spec.label, json("enum_tags" to m))
                                        },
                                    ) else emptyList()
                                    space.ditto.web.ui.openMenu(e.nativeEvent, items)
                                }
                            }) {
                                if (cur.isEmpty()) {
                                    Span({ classes("mut"); style { property("font-weight", "400") } }) { Text("None") }
                                    Icon("expand_more", "s")
                                } else {
                                    cur.forEach { EnumTag(spec.key, it) }
                                }
                            }
                        } else if (cur.isEmpty()) {
                            Span({ classes("mut") }) { Text("None") }
                        } else {
                            cur.forEach { EnumTag(spec.key, it) }
                        }
                    }
                }
                DTerm { Text("Tags") }
                DDescription({ classes("row", "wrap"); style { property("gap", "6px"); property("align-items", "center") } }) {
                    item.tags.forEach { t ->
                        ProjectTagChip(t, onRemove = if (canWrite) ({ patchField("Tag", json("tags_remove" to arrayOf(t))) }) else null)
                    }
                    val inheritedTags = item.inheritedProjectTags()
                    if (inheritedTags.isNotEmpty()) {
                        val fromName = item.linkedProjectInfo()?.name ?: item.linkedProject
                        inheritedTags.forEach { t ->
                            Span({ classes("ftag-inherited") }) {
                                FreeTag(t, title = "From project $fromName")
                            }
                        }
                    }
                    if (!canWrite && item.tags.isEmpty() && inheritedTags.isEmpty()) {
                        Span({ classes("mut") }) { Text("None") }
                    }
                    if (canWrite) Button({
                        classes("ib", "s")
                        attr("title", "Add tag"); attr("aria-label", "Add tag")
                        onClick {
                            Dlg.form(
                                "Add tag",
                                listOf(Dlg.Field("tag", "Tag", placeholder = "e.g. ui, perf, migration")),
                                "Add",
                            ) { v ->
                                val tag = v["tag"].orEmpty().trim().lowercase()
                                if (tag.isNotEmpty()) {
                                    data.patch(item.id, json("tags_add" to arrayOf(tag)))
                                    Ui.toast("Tag added")
                                }
                            }
                        }
                    }) { Icon("add", "s") }
                }
                if (item.area.isNotEmpty()) { DTerm { Text("Area") }; DDescription { Lbl(item.area) } }
                item.goal?.let { DTerm { Text("Goal") }; DDescription { Text(it) } }
                item.thread?.let { DTerm { Text("Thread") }; DDescription { Text(it) } }
            }
        }
        if (Projects.roadmapEnabled(item.project.ifBlank { Config.project })) {
            Section { H4 { Text("Roadmap") }; ItemRoadmapField(item, inModal) }
        }
        item.doneWhen?.let { Section { H4 { Text("Done when") }; P({ style { property("font-size", "13px"); property("line-height", "18px"); property("color", "var(--mut)"); property("margin", "0") } }) { Text(it) } } }
        Section {
            Div({ classes("row", "sbhead") }) {
                H4({ classes("grow") }) { Text("Links") }
                if (canWrite) Button({
                    classes("ib", "s"); attr("title", "Add link"); attr("aria-label", "Add link")
                    onClick { addItemLink(item) }
                }) { Icon("add") }
            }
            if (item.links.isEmpty()) Span({ classes("mut", "small") }) { Text("No links yet") }
            Div { item.links.forEach { LinkRow(item, it, canWrite) } }
        }
        Section {
            val data = LocalData.current
            Div({ classes("row", "wrap") }) {
                // Raw markdown for robots and agents (spec §11).
                A(withBasePath("/items/${item.id}.md"), { classes("btn", "sm", "txt"); style { property("margin-left", "-12px") } }) { Icon("description"); Text("Raw markdown") }
                Button({ classes("btn", "sm", "txt"); tip("Copy item link", "Y"); onClick { Hotkeys.copyLink(item.id) } }) { Icon("link"); Text("Copy link") }
                if (canDelete) Button({
                    classes("btn", "sm", "txt")
                    style { property("color", "var(--err)") }
                    attr("title", "Delete item")
                    onClick { confirmDeleteItem(item.id, item.displayTitle(), data) { if (inModal) Ui.closeItem() else Ui.navigate(Route.Backlog.path) } }
                }) { Icon("delete", "s"); Text("Delete") }
            }
        }
    }
}

/** One linked page, pull request or address: what it is called, what kind it is, and a button that takes the link away. */
@Composable
private fun LinkRow(item: Item, l: Link, canWrite: Boolean) {
    val scope = rememberCoroutineScope()
    val web = if (l.type in setOf("wiki", "depends_on", "blocks")) null else Sanitize.safeUrl(l.url, allowRelative = false, allowFragment = false) ?: return
    val href: String
    val icon: String
    val name: String
    val note: String
    when (l.type) {
        "wiki" -> {
            val space = l.id.substringBefore('/')
            val page = l.id.substringAfter('/', "")
            href = wikiUrl(space, page); icon = "menu_book"; name = page.ifEmpty { space }; note = "Wiki page"
        }
        "depends_on", "blocks" -> {
            if (l.id.isEmpty()) return
            href = if (l.id.contains('/')) withBasePath("/p/${l.id.substringBefore('/')}/items/${l.id.substringAfter('/')}") else Route.Item(l.id).path
            icon = "link"; name = l.id; note = if (l.type == "blocks") "Blocks" else "Depends on"
        }
        "pr" -> {
            val number = l.id.trim().removePrefix("#").ifEmpty { Regex("/pull/(\\d+)").find(web!!)?.groupValues?.get(1).orEmpty() }
            val state = l.status.trim().lowercase()
            href = web!!; icon = "merge"
            name = listOf(if (number.isEmpty()) "" else "#$number", l.label.orEmpty()).filter { it.isNotBlank() }.joinToString(" ").ifEmpty { githubShort(web) }
            note = if (state.isEmpty()) "PR" else "PR, $state"
        }
        else -> {
            href = web!!; name = githubShort(web)
            icon = when (l.type) { "issue" -> "adjust"; "commit" -> "commit"; "code" -> "code"; else -> "link" }
            note = when (l.type) { "issue" -> "Issue"; "commit" -> "Commit"; "code" -> "Code"; "repo" -> "Repository"; else -> "" }
        }
    }
    val text = if (l.type == "pr") name else l.label?.ifBlank { null } ?: name
    Div({ classes("linkrow") }) {
        A(href, { attr("title", if (web != null) web else l.id); if (web != null) { attr("target", "_blank"); attr("rel", "noopener noreferrer") } }) {
            Icon(icon); Span({ classes("grow", "ell") }) { Text(text) }
        }
        if (note.isNotEmpty()) Span({ classes("note") }) { Text(note) }
        if (canWrite && web != null) Button({
            classes("ib", "s"); attr("title", "Remove link"); attr("aria-label", "Remove link to $text")
            onClick {
                scope.launch {
                    try { api("DELETE", "/api/items/${ItemHome.of(item.id)}/${item.id}/links", json("type" to l.type, "url" to l.url)); reloadItemData(item.id); Ui.toast("Link removed") }
                    catch (e: Throwable) { Ui.toast(e.message ?: "Could not remove the link") }
                }
            }
        }) { Icon("close") }
    }
}

private fun addItemLink(item: Item) {
    val types = listOf("wiki" to "Wiki page (<space>/<path>)", "pr" to "GitHub PR", "commit" to "Commit", "issue" to "GitHub issue", "code" to "Code permalink (40-hex SHA)", "url" to "URL", "repo" to "Repository")
    Dlg.form("Add link to ${item.id}", listOf(
        Dlg.Field("type", "Type", "wiki", options = types),
        Dlg.Field("target", "URL or wiki path", placeholder = "dittospace/design/wiki or https://github.com/...", mono = true),
        Dlg.Field("label", "Label (optional)", placeholder = "Short description", required = false),
    ), "Add link", okIcon = "link") { v ->
        val typ = v["type"].orEmpty()
        val tgt = v["target"].orEmpty().trim()
        if (typ != "wiki" && Sanitize.safeUrl(tgt, allowRelative = false, allowFragment = false) == null) {
            error("Use an https://, http://, or mailto: URL")
        }
        val body = if (typ == "wiki") json("type" to typ, "id" to tgt, "label" to v["label"].orEmpty().trim())
        else json("type" to typ, "url" to tgt, "label" to v["label"].orEmpty().trim())
        api("POST", "/api/items/${ItemHome.of(item.id)}/${item.id}/links", body)
        reloadItemData(item.id)
        Ui.toast("Link added")
    }
}

/** https://github.com/example/cad/pull/318 -> cad#318 */
private fun githubShort(url: String): String {
    Regex("github\\.com/[^/]+/([^/]+)/(?:pull|issues)/(\\d+)").find(url)?.let { return "${it.groupValues[1]}#${it.groupValues[2]}" }
    Regex("github\\.com/[^/]+/([^/]+)/commit/([0-9a-f]{7})").find(url)?.let { return it.groupValues[2] }
    return url.substringAfter("://")
}
