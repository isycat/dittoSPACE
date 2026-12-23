package space.ditto.web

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
import space.ditto.web.ui.ENUM_ORDER
import space.ditto.web.ui.EnumTag
import space.ditto.web.ui.StateIcon
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.Lbl
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.Prio
import space.ditto.web.ui.RawHtml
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
        Hotkeys.item = ready?.item
        onDispose { Hotkeys.item = null }
    }
    when (val l = load) {
        ItemLoad.Loading -> Div({ classes("card", "empty") }) { Span({ classes("mut") }) { Text("Loading $id…") } }
        ItemLoad.Missing -> Div({ classes("card", "empty") }) { P { Text("$id does not exist or was removed.") } }
        is ItemLoad.Failed -> Div({ classes("banner", "err"); attr("role", "alert") }) { Icon("error", fill = true); Span { Text(l.message) } }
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
    val review = if (live.state == WAITING_STATE && canReview(live.project.ifBlank { Config.project })) rememberReview(live) else null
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
    var editing by remember(item.id) { mutableStateOf(false) }
    var editTitle by remember(item.id, item.title) { mutableStateOf(item.title) }
    var editBody by remember(item.id, item.bodyMd) { mutableStateOf(item.bodyMd) }
    var saving by remember(item.id) { mutableStateOf(false) }
    fun saveEdit() {
        if (editTitle.isBlank() || saving) return
        saving = true
        scope.launch {
            try {
                data.edit(item.id, editTitle.trim(), editBody)
                editing = false
                Ui.toast("${item.id} updated")
            } catch (e: Throwable) { Ui.toast(e.message ?: "Could not save") } finally { saving = false }
        }
    }

    Div({ style { property("margin", "4px 4px 18px") } }) {
        if (editing) {
            Div({ classes("col"); style { property("gap", "10px"); property("margin-bottom", "14px") } }) {
                Input(InputType.Text) {
                    classes("inp")
                    placeholder("Title")
                    attr("aria-label", "Edit title")
                    style { property("font-size", "18px"); property("font-weight", "600") }
                    value(editTitle)
                    onInput { editTitle = it.value }
                    onKeyDown { e ->
                        if (e.key == "Escape") { e.preventDefault(); editing = false }
                        if (e.key == "Enter" && (e.ctrlKey || e.metaKey)) { e.preventDefault(); saveEdit() }
                    }
                }
                RichMarkdownEditor(
                    value = editBody,
                    onValue = { editBody = it },
                    placeholderText = "Description",
                    ariaLabel = "Edit description",
                    minHeight = "140px",
                    rowCount = 8,
                    allowImages = true,
                    onSubmit = { saveEdit() },
                    onEscape = { editing = false },
                )
                Div({ classes("row"); style { property("gap", "8px") } }) {
                    Button({ classes("btn", "sm"); if (editTitle.isBlank() || saving) attr("disabled", ""); onClick { saveEdit() } }) {
                        Text(if (saving) "Saving…" else "Save changes")
                    }
                    Button({ classes("btn", "sm", "txt"); onClick { editing = false; editTitle = item.title; editBody = item.bodyMd } }) {
                        Text("Cancel")
                    }
                }
            }
        } else {
            Div({ classes("row"); style { property("gap", "10px"); property("align-items", "center"); property("margin-bottom", "12px") } }) {
                Button({
                    classes("ib", "s")
                    style { property("padding", "0"); property("border-radius", "12px") }
                    attr("title", "Change kind"); attr("aria-haspopup", "menu")
                    onClick { e ->
                        e.stopPropagation()
                        space.ditto.web.ui.openMenu(e.nativeEvent, listOf("task", "bug", "feature", "spec").map { k ->
                            space.ditto.web.ui.MenuItem(KIND_ICON[k] ?: "assignment", k.replaceFirstChar { it.uppercase() }, lead = { KindBadge(k) }, checked = k == item.kind) {
                                write { data.patch(item.id, json("kind" to k)); Ui.toast("Kind updated") }
                            }
                        })
                    }
                }) { KindBadge(item.kind) }
                H1({ classes("grow"); style { property("margin-bottom", "0") } }) { Text(item.title) }
                Button({
                    classes("btn", "sm", "tonal")
                    attr("title", "Edit title and description")
                    onClick { editTitle = item.title; editBody = item.bodyMd; editing = true }
                }) { Icon("edit", "s"); Text("Edit") }
                Button({
                    classes("ib", "s")
                    attr("title", "More actions")
                    attr("aria-label", "More actions")
                    attr("aria-haspopup", "menu")
                    onClick { e ->
                        e.stopPropagation()
                        space.ditto.web.ui.openMenu(
                            e.nativeEvent,
                            listOf(
                                space.ditto.web.ui.MenuItem("edit", "Edit") {
                                    editTitle = item.title; editBody = item.bodyMd; editing = true
                                },
                                space.ditto.web.ui.MenuItem("link", "Copy link") {
                                    Hotkeys.copyLink(item.id)
                                },
                                space.ditto.web.ui.MenuItem("delete", "Delete item", danger = true, dividerBefore = true) {
                                    confirmDeleteItem(item, data, inModal)
                                },
                            ),
                        )
                    }
                }) { Icon("more_vert", "s") }
            }
        }
        Div({ classes("row", "wrap"); style { property("gap", "8px 10px"); property("align-items", "center") } }) {
            if (item.state == WAITING_STATE) StatePill(item.state, big = true)
            else StateMenu(item.state) { st -> write { data.setState(item.id, st, me ?: ""); Ui.toast("Status set to ${stateInfo(st).label}") } }
            Span({ classes("mut") }) {
                Text("opened by ")
                Span({ style { property("color", "var(--ink)"); property("font-weight", "600") } }) { Who(item.reporter, avatar = false) }
                val n = item.log.count { it.bodyHtml != null }
                val createdPart = shortDate(item.created).takeIf { it.isNotEmpty() }?.let { " on $it" } ?: ""
                val updatedPart = ago(item.updated).takeIf { it.isNotEmpty() }?.let { " · updated $it" } ?: ""
                Text("$createdPart$updatedPart · $n comment${if (n == 1) "" else "s"}")
            }
        }
    }
    if (item.state == WAITING_STATE) Div({ classes("banner", "warn"); style { property("flex-wrap", "wrap"); property("margin-bottom", "16px") } }) {
        Icon("schedule", fill = true)
        Span({ classes("grow") }) {
            Text(if (item.reporter.isBlank()) "Waiting for approval." else "Waiting for approval, sent by ${item.reporter}.")
            if (review != null) Text(" Approve is at the end of the report.")
        }
    }
    Div({ classes("detail") }) {
        Div({ classes("col"); style { property("gap", "14px") } }) {
            Div({ classes("tl") }) {
                fun stamp(iso: String): String {
                    val c = clock(iso)
                    if (c.isEmpty()) return ""
                    if (c.contains(' ')) return c
                    val sd = shortDate(iso)
                    return if (sd.isNotEmpty()) "$sd $c" else c
                }
                Comment(
                    item.reporter, stamp(item.created), item.bodyHtml, item.reactions["body"].orEmpty(), "c0", null, me,
                    isAuthor = true,
                    onEdit = { editTitle = item.title; editBody = item.bodyMd; editing = true },
                    onReact = react("body"),
                )
                // Log is stored newest first (spec §2.3); the timeline reads oldest first, like GitHub.
                item.log.reversed().filter { it.id != "c0" }.forEach { e ->
                    if (e.bodyHtml != null) Comment(e.actor, stamp(e.at), e.bodyHtml, item.reactions[e.id].orEmpty(), e.id, e.via, me, onReact = react(e.id))
                    else Event(e)
                }
                if (review != null) ReviewCard(review)
                Composer(me) { text -> write { data.comment(item.id, me ?: error("Your member id isn't known yet. Reload and try again."), text) } }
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

private fun confirmDeleteItem(item: Item, data: DataSource, inModal: Boolean) {
    Dlg.confirm(
        "Delete ${item.id}?",
        "This removes \"${item.title}\" from the backlog. It remains in the data repo's git history.",
        "Delete",
        danger = true,
    ) {
        data.delete(item.id)
        if (inModal) Ui.closeItem() else Ui.navigate(Route.Backlog.path)
        Ui.toast("Deleted ${item.id}")
    }
}

@Composable
private fun Comment(
    author: String, whenText: String, html: String, rx: Map<String, List<String>>, cid: String, via: String?, me: String?,
    isAuthor: Boolean = false, onEdit: (() -> Unit)? = null, onReact: (String) -> Unit,
) {
    val people = LocalPeople.current
    // A thumbs-up from a member (not an agent) is approval (spec §2.7).
    val approvers = rx["+1"].orEmpty().filter { people[it]?.agent != true && !it.endsWith("-coord") }
    Article({ classes("cmt"); attr("id", cid) }) {
        Span({ classes("tav") }) { Avatar(author) }
        Header {
            Span({ classes("only-c") }) { Avatar(author, "s") }
            Who(author, avatar = false)
            if (isAuthor) Span({ classes("pill", "line"); style { property("height", "20px") } }) { Text("Author") }
            via?.let { Span({ classes("via", "hide-c") }) { Text(it) } }
            if (!isAuthor && approvers.isNotEmpty()) Span({ classes("verdict") }) {
                Icon("check_circle", fill = true)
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
        Div({ classes("body") }) { RawHtml(html) { classes("rawtext") } }
        Footer { Reactions(rx, me, onToggle = onReact) }
    }
}

@Composable
private fun Composer(me: String?, onSend: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    var uploading by remember { mutableStateOf(false) }

    Div({
        classes("composer"); style { property("position", "relative") }
    }) {
        Span({ classes("tav") }) { Avatar(me ?: error("Your member id isn't known yet. Reload and try again.")) }
        RichMarkdownEditor(
            value = text,
            onValue = { text = it },
            placeholderText = "Add a comment…",
            ariaLabel = "Comment",
            minHeight = "88px",
            rowCount = 4,
            allowImages = true,
            embedded = true,
            onUploadingChange = { uploading = it },
            onSubmit = { if (text.isNotBlank() && !uploading) { onSend(text.trim()); text = "" } },
        )
        Div({ classes("tools") }) {
            Span({ classes("end", "row") }) {
                Button({
                    classes("btn", "sm"); if (text.isBlank() || uploading) attr("disabled", "")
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
    Aside({ classes("card", "r20", "sb"); style { property("padding", "4px 16px") } }) {
        Section {
            Div({ classes("row", "sbhead") }) {
                H4({ classes("grow") }) { Text("Assignees") }
                org.jetbrains.compose.web.dom.Button({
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
                item.claim?.let { Span({ classes("claim") }) { Icon("lock", fill = true); Text(claimText(people[it]?.name ?: it, item.claimUntil)) } }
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
                    Button({
                        classes("btn", "sm", "txt")
                        style { property("padding", "2px 6px"); property("min-height", "26px"); property("margin-left", "-6px") }
                        attr("title", "Change priority"); attr("aria-haspopup", "menu")
                        onClick { e ->
                            e.stopPropagation()
                            space.ditto.web.ui.openMenu(e.nativeEvent, (0..4).map { p ->
                                space.ditto.web.ui.MenuItem(PRIO_ICON[p], PRIO_NAME[p], lead = { Prio(p) }, checked = p == item.priority) {
                                    patchField("Priority", json("priority" to "P$p"))
                                }
                            })
                        }
                    }) { Prio(item.priority); Text(" "); Span({ classes("mut") }) { Text(PRIO_NAME[item.priority]) } }
                }
                DTerm { Text("Kind") }
                DDescription {
                    Button({
                        classes("btn", "sm", "txt")
                        style { property("padding", "2px 6px"); property("min-height", "26px"); property("margin-left", "-6px") }
                        attr("title", "Change kind"); attr("aria-haspopup", "menu")
                        onClick { e ->
                            e.stopPropagation()
                            space.ditto.web.ui.openMenu(e.nativeEvent, listOf("task", "bug", "feature", "spec").map { k ->
                                space.ditto.web.ui.MenuItem(KIND_ICON[k] ?: "assignment", k.replaceFirstChar { it.uppercase() }, lead = { KindBadge(k) }, checked = k == item.kind) {
                                    patchField("Kind", json("kind" to k))
                                }
                            })
                        }
                    }) { KindBadge(item.kind); Text(item.kind.replaceFirstChar { it.uppercase() }) }
                }
                DTerm { Text("Deadline") }
                DDescription({ classes("row", "wrap"); style { property("gap", "6px"); property("align-items", "center") } }) {
                    Div({ classes("due-field") }) {
                        Icon("schedule", "s")
                        Input(InputType.Date) {
                            classes("due-date-in")
                            attr("aria-label", "Deadline")
                            value(item.deadline)
                            onChange { e ->
                                val next = e.value.trim()
                                if (next != item.deadline) {
                                    patchField("Deadline", json("deadline" to next))
                                }
                            }
                        }
                        if (item.deadline.isNotBlank()) {
                            Button({
                                classes("ftag-x")
                                attr("type", "button")
                                attr("title", "Clear deadline")
                                attr("aria-label", "Clear deadline")
                                onClick { patchField("Deadline", json("deadline" to "")) }
                            }) { Icon("close", "s") }
                        }
                    }
                    if (item.deadline.isNotBlank()) {
                        val (dLabel, dTone) = deadlineDisplay(item.deadline)
                        Span({
                            classes("pill", "due-chip")
                            if (dTone.isNotEmpty()) classes(dTone)
                        }) { Text(dLabel) }
                    }
                }
                allEnums.forEach { spec ->
                    val cur = item.enumTags[spec.key].orEmpty()
                    DTerm { Text(spec.label) }
                    DDescription({ classes("row", "wrap"); style { property("gap", "4px") } }) {
                        Button({
                            classes("btn", "sm", "txt")
                            style { property("padding", "2px 6px"); property("min-height", "26px"); property("margin-left", "-6px") }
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
                    }
                }
                DTerm { Text("Tags") }
                DDescription({ classes("row", "wrap"); style { property("gap", "6px"); property("align-items", "center") } }) {
                    item.tags.forEach { t ->
                        Span({ classes("ftag") }) {
                            Text(t)
                            Button({
                                classes("ftag-x")
                                attr("title", "Remove tag $t"); attr("aria-label", "Remove tag $t")
                                onClick { patchField("Tag", json("tags_remove" to arrayOf(t))) }
                            }) { Icon("close", "s") }
                        }
                    }
                    Button({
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
        Section { H4 { Text("Roadmap") }; ItemRoadmapField(item, inModal) }
        item.doneWhen?.let { Section { H4 { Text("Done when") }; P({ style { property("font-size", "13.5px") } }) { Text(it) } } }
        Section {
            Div({ classes("row", "sbhead") }) {
                H4({ classes("grow") }) { Text("Links") }
                Button({
                    classes("ib", "s"); attr("title", "Add link"); attr("aria-label", "Add link")
                    onClick { addItemLink(item) }
                }) { Icon("add") }
            }
            if (item.links.isEmpty()) Span({ classes("mut", "small") }) { Text("No links yet") }
            item.links.forEach { l ->
                when (l.type) {
                    "wiki" -> {
                        val sp = l.id.substringBefore('/')
                        val pg = l.id.substringAfter('/', "")
                        A(wikiUrl(sp, pg), { classes("dev"); style { property("color", "inherit"); property("text-decoration", "none") } }) {
                            Span({ style { property("color", "var(--pri)") } }) { Icon("menu_book") }
                            Div({ classes("grow") }) {
                                Div({ style { property("font-weight", "500") } }) { Text(l.label?.ifBlank { null } ?: pg.ifEmpty { sp }) }
                                Div({ classes("small", "mut", "mono") }) { Text("wiki:${l.id}") }
                            }
                        }
                    }
                    "depends_on", "blocks" -> if (l.id.isNotEmpty()) {
                        val href = if (l.id.contains('/')) withBasePath("/p/${l.id.substringBefore('/')}/items/${l.id.substringAfter('/')}") else Route.Item(l.id).path
                        A(href, { classes("dev"); style { property("color", "inherit"); property("text-decoration", "none") } }) {
                            Span({ style { property("color", "var(--mut)") } }) { Icon("link") }
                            Div({ classes("grow") }) {
                                Div({ style { property("font-weight", "500") } }) { Text(l.label?.ifBlank { null } ?: l.id) }
                                Div({ classes("small", "mut") }) { Text(l.type.replace('_', ' ')) }
                            }
                        }
                    }
                    "pr" -> Sanitize.safeUrl(l.url, allowRelative = false, allowFragment = false)?.let { safeHref ->
                        val prStatus = l.status.trim().lowercase()
                        val (pillLabel, pillTone, iconColor) = when (prStatus) {
                            "open" -> Triple("Open", "ok", "var(--ok)")
                            "draft" -> Triple("Draft", "", "var(--mut)")
                            "merged" -> Triple("Merged", "pri", "var(--pri)")
                            "closed" -> Triple("Closed", "err", "var(--err)")
                            else -> Triple(prStatus.replaceFirstChar { it.uppercase() }, "", "var(--ok)")
                        }
                        val prNum = l.id.trim().let { raw ->
                            when {
                                raw.startsWith("#") -> raw
                                raw.isNotEmpty() -> "#$raw"
                                else -> Regex("/pull/(\\d+)").find(safeHref)?.let { "#${it.groupValues[1]}" }.orEmpty()
                            }
                        }
                        val prTitle = l.label?.ifBlank { null } ?: githubShort(safeHref)
                        A(safeHref, { classes("dev"); attr("target", "_blank"); attr("rel", "noopener noreferrer"); style { property("color", "inherit"); property("text-decoration", "none") } }) {
                            Span({ style { property("color", iconColor) } }) { Icon("merge") }
                            Div({ classes("grow") }) {
                                Div({ classes("row", "wrap"); style { property("gap", "6px"); property("align-items", "center") } }) {
                                    if (prNum.isNotEmpty()) Span({ classes("mono", "small"); style { property("font-weight", "600") } }) { Text(prNum) }
                                    if (pillLabel.isNotEmpty()) Span({
                                        classes("pill")
                                        if (pillTone.isNotEmpty()) classes(pillTone)
                                        style { property("height", "20px"); property("padding", "0 8px"); property("font-size", "11px") }
                                    }) { Text(pillLabel) }
                                }
                                Div({ style { property("font-weight", "500") } }) { Text(prTitle) }
                                Div({ classes("small", "mut", "mono") }) { Text(githubShort(safeHref)) }
                            }
                        }
                    }
                    else -> Sanitize.safeUrl(l.url, allowRelative = false, allowFragment = false)?.let { safeHref ->
                        A(safeHref, { classes("dev"); attr("target", "_blank"); attr("rel", "noopener noreferrer"); style { property("color", "inherit"); property("text-decoration", "none") } }) {
                            Span({ style { property("color", if (l.type == "code" || l.type == "commit") "var(--mut)" else "var(--ok)") } }) {
                                Icon(when (l.type) { "pr" -> "merge"; "issue" -> "adjust"; "commit" -> "commit"; "code" -> "code"; else -> "link" })
                            }
                            Div({ classes("grow") }) {
                                Div({ style { property("font-weight", "500") } }) { Text(l.label?.ifBlank { null } ?: githubShort(safeHref)) }
                                Div({ classes("small", "mut", "mono") }) { Text(githubShort(safeHref)) }
                            }
                        }
                    }
                }
            }
        }
        Section {
            val data = LocalData.current
            Div({ classes("row", "wrap") }) {
                // Raw markdown for robots and agents (spec §11).
                A(withBasePath("/items/${item.id}.md"), { classes("btn", "sm", "txt"); style { property("margin-left", "-12px") } }) { Icon("description"); Text("Raw markdown") }
                Button({ classes("btn", "sm", "txt"); attr("title", "Copy item link  Y"); onClick { Hotkeys.copyLink(item.id) } }) { Icon("link"); Text("Copy link") }
                Button({
                    classes("btn", "sm", "txt")
                    style { property("color", "var(--err)") }
                    attr("title", "Delete item")
                    onClick { confirmDeleteItem(item, data, inModal) }
                }) { Icon("delete", "s"); Text("Delete") }
            }
        }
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
        api("POST", "/api/items/${Config.project}/${item.id}/links", body)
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
