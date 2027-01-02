package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import kotlinx.browser.window
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.H1
import org.jetbrains.compose.web.dom.Img
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Pre
import org.jetbrains.compose.web.dom.Section
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import org.jetbrains.compose.web.dom.TextArea
import space.ditto.core.FeedbackType
import space.ditto.core.FeedbackVibe
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LOGO_SVG
import space.ditto.web.ui.MeAvatar
import space.ditto.web.ui.PickField
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.Wordmark
import space.ditto.web.ui.openRxPicker
import org.w3c.dom.HTMLInputElement
import org.w3c.fetch.RequestInit
import kotlin.js.json
import kotlin.math.roundToInt

private data class StagedProjectOption(val id: String, val name: String, val key: String)

/** [text] is what the item will get of a text file, null for other files. [cut] means the end of it was left out. */
private data class StagedAttachmentInfo(val id: String, val name: String, val contentType: String, val size: Double, val text: String?, val cut: Boolean)

private data class SubmittedResult(
    val id: String,
    val project: String,
    val title: String,
    val approved: Boolean,
    val state: String,
    val createdBy: String,
    val url: String,
)

private data class StagedReportView(
    val token: String,
    val type: FeedbackType?,
    val vibe: FeedbackVibe?,
    val project: String,
    val app: String,
    val appName: String,
    val version: String,
    val system: String,
    val title: String,
    val description: String,
    val hasScreenshot: Boolean,
    val screenshotUrl: String?,
    val windowSize: String,
    val cropArea: String,
    val attachments: List<StagedAttachmentInfo>,
    val signedIn: Boolean,
    val actor: String,
    val actorName: String,
    val canSubmit: Boolean,
    val preApproved: Boolean,
    val canReadBacklog: Boolean,
    val projects: List<StagedProjectOption>,
    /** The most bytes one file can have. */
    val maxFileBytes: Double,
    val submitted: SubmittedResult?,
)

private val REPORT_TOKEN_RE = Regex("^[0-9a-f]{32}$")

private fun isSafeSameOriginPath(url: String, prefix: String): Boolean =
    url.startsWith(prefix) && !url.startsWith("//") && !url.contains("..") && url.none { it.code < 0x20 || it.isWhitespace() }

private fun parseSubmittedResult(d: dynamic): SubmittedResult? {
    if (d == null) return null
    val id = d.id as? String ?: return null
    return SubmittedResult(
        id = id,
        project = (d.project as? String).orEmpty(),
        title = (d.title as? String).orEmpty(),
        approved = d.approved == true,
        state = (d.state as? String).orEmpty(),
        createdBy = (d.created_by as? String).orEmpty(),
        url = (d.url as? String).orEmpty(),
    )
}

private fun parseStagedReport(d: dynamic): StagedReportView {
    val attachments = (d.attachments as? Array<dynamic>)?.map { a ->
        StagedAttachmentInfo(
            id = (a.id as? String).orEmpty(),
            name = (a.name as? String).orEmpty(),
            contentType = (a.content_type as? String).orEmpty(),
            size = (a.size as? Number)?.toDouble() ?: 0.0,
            text = a.text as? String,
            cut = a.cut == true,
        )
    }.orEmpty()
    val projects = (d.projects as? Array<dynamic>)?.map { p ->
        StagedProjectOption(
            id = (p.id as? String).orEmpty(),
            name = (p.name as? String).orEmpty().ifBlank { (p.id as? String).orEmpty() },
            key = (p.key as? String).orEmpty(),
        )
    }.orEmpty()
    return StagedReportView(
        token = (d.token as? String).orEmpty(),
        type = FeedbackType.of(d.type as? String)?.let { if (it in FeedbackType.CHOICES) it else FeedbackType.GENERAL },
        vibe = FeedbackVibe.of(d.vibe as? String),
        project = (d.project as? String).orEmpty(),
        app = (d.app as? String).orEmpty(),
        appName = (d.app_name as? String).orEmpty(),
        version = (d.version as? String).orEmpty(),
        system = (d.system as? String).orEmpty(),
        title = (d.title as? String).orEmpty(),
        description = (d.description as? String).orEmpty(),
        hasScreenshot = d.has_screenshot == true,
        screenshotUrl = d.screenshot_url as? String,
        windowSize = (d.window_size as? String).orEmpty(),
        cropArea = (d.crop_area as? String).orEmpty(),
        attachments = attachments,
        signedIn = d.signed_in == true,
        actor = (d.actor as? String) ?: "anonymous",
        actorName = (d.actor_name as? String) ?: "Anonymous",
        canSubmit = d.can_submit == true,
        preApproved = d.pre_approved == true,
        canReadBacklog = d.can_read_backlog == true,
        projects = projects,
        maxFileBytes = (d.limits?.file_bytes as? Number)?.toDouble() ?: Double.POSITIVE_INFINITY,
        submitted = parseSubmittedResult(d.submitted_item),
    )
}

/** A file someone added on this page: on its way, or refused with [problem]. Once it has arrived the server lists it. */
private data class AddedFile(val key: Int, val name: String, val size: Double, val problem: String? = null)

/** Sends one file as it is, in a request of its own, so a big one never sits in the page or the server as text. */
private suspend fun sendReportFile(token: String, file: dynamic): StagedAttachmentInfo {
    val name = file.name as String
    val init = RequestInit(
        method = "POST",
        headers = json("Content-Type" to (file.type as String).ifEmpty { "application/octet-stream" }, "Accept" to "application/json"),
        body = file,
        credentials = "same-origin".asDynamic(),
    )
    val res = window.fetch(withBasePath("/api/reports/stage/$token/files?name=" + js("encodeURIComponent")(name)), init).await()
    val data: dynamic = try { JSON.parse<dynamic>(res.text().await()) } catch (_: Throwable) { null }
    if (!res.ok) throw Exception((data?.message as? String) ?: "Not sent (${res.status})")
    return StagedAttachmentInfo(data.id as String, data.name as String, data.content_type as String, (data.size as Number).toDouble(), text = null, cut = false)
}

/** Tells added files apart; their names can repeat. */
private var nextKey = 0

private fun fileSize(bytes: Double): String = when {
    bytes < 1000 -> "${bytes.toInt()} B"
    bytes < 1_000_000 -> "${(bytes / 1000).roundToInt()} kB"
    else -> "${(bytes / 100_000).roundToInt() / 10.0} MB"
}

@Composable
private fun FileRow(name: String, note: String, removeLabel: String?, bad: Boolean = false, opened: Boolean? = null, onOpen: () -> Unit = {}, onRemove: () -> Unit = {}) {
    Div({ classes("filerow"); if (bad) classes("bad"); if (bad) attr("role", "alert") }) {
        Icon(if (bad) "error" else "attach_file", "s")
        if (opened == null) Span({ classes("grow", "ell"); attr("title", name) }) { Text(name) }
        else Button({
            classes("grow", "filename"); attr("type", "button"); attr("aria-expanded", opened.toString()); attr("title", "Show the text of $name")
            onClick { onOpen() }
        }) { Span({ classes("ell") }) { Text(name) }; Icon(if (opened) "expand_less" else "expand_more", "s") }
        Span({ classes("filenote") }) { Text(note) }
        if (removeLabel != null) Button({
            classes("ib", "s"); attr("type", "button"); attr("title", "Remove"); attr("aria-label", removeLabel)
            onClick { onRemove() }
        }) { Icon("close", "s") }
    }
}

/** The files that go with the feedback. The text of a text file can be read here; it comes from outside, so it is only ever a text node. */
@Composable
private fun ReportFiles(files: List<StagedAttachmentInfo>, added: List<AddedFile>, onAdd: (List<dynamic>) -> Unit, onRemove: (StagedAttachmentInfo) -> Unit, onForget: (AddedFile) -> Unit) {
    var open by remember { mutableStateOf<String?>(null) }
    var picker: HTMLInputElement? by remember { mutableStateOf(null) }
    Div({ classes("col"); style { property("gap", "4px") } }) {
        Div({ classes("row") }) {
            Span({ classes("lab", "grow") }) { Text("Files") }
            Input(InputType.File) {
                attr("multiple", ""); attr("hidden", ""); attr("aria-hidden", "true"); attr("tabindex", "-1")
                ref { picker = it; onDispose { picker = null } }
                onChange {
                    val input = it.target.asDynamic()
                    onAdd((js("Array").from(input.files) as Array<dynamic>).toList())
                    input.value = ""
                }
            }
            Button({ classes("btn", "txt"); attr("type", "button"); onClick { picker?.click() } }) { Icon("attach_file"); Text("Attach files") }
        }
        if (files.isNotEmpty() || added.isNotEmpty()) Div({ classes("filelist") }) {
            for (file in files) {
                val isOpen = open == file.id
                FileRow(file.name, fileSize(file.size), "Remove ${file.name}", opened = file.text?.let { isOpen }, onOpen = { open = if (isOpen) null else file.id }) { onRemove(file) }
                if (isOpen && file.text != null) Div({ classes("filetext") }) {
                    if (file.cut) P({ classes("mut", "small") }) { Text("This file is too long. Only the part below is sent.") }
                    Pre({
                        classes("ex")
                        attr("tabindex", "0") // scrolls with the keyboard
                        attr("role", "region")
                        attr("aria-label", "Text of ${file.name}")
                    }) { Text(file.text) }
                }
            }
            for (file in added) key(file.key) {
                if (file.problem == null) FileRow(file.name, "Sending…", null)
                else FileRow(file.name, file.problem, "Remove ${file.name}", bad = true) { onForget(file) }
            }
        }
    }
}

private fun descriptionHint(type: FeedbackType?): String = when (type) {
    FeedbackType.BUG -> "What went wrong, and what did you expect?"
    FeedbackType.FEATURE -> "What would you like to be able to do?"
    FeedbackType.QUESTION, FeedbackType.GENERAL, null -> "What would you like to tell us?"
}

/** Must be chosen before the feedback can be submitted. Each type has the icon and color of the item it becomes. */
@Composable
private fun TypePicker(selected: FeedbackType?, onSelect: (FeedbackType) -> Unit) {
    Div({ classes("reportpick") }) {
        Span({ classes("lab") }) { Text("Type (required)") }
        Div({ classes("seg"); attr("role", "group"); attr("aria-label", "Type of feedback, required") }) {
            for (type in FeedbackType.CHOICES) {
                Button({
                    attr("type", "button")
                    attr("aria-pressed", (type == selected).toString())
                    onClick { onSelect(type) }
                }) {
                    Span({ classes("kind", type.itemKind) }) { Icon(KIND_ICON.getValue(type.itemKind)) }
                    Text(type.label)
                }
            }
        }
    }
}

/** Optional. One of the faces or any other emoji. Pressing the selected one again clears it. */
@Composable
private fun VibePicker(selected: FeedbackVibe?, onSelect: (FeedbackVibe?) -> Unit) {
    Div({ classes("reportpick") }) {
        Span({ classes("lab") }) { Text("Vibe (optional)") }
        Div({ classes("vibes"); attr("role", "group"); attr("aria-label", "Vibe, optional") }) {
            val custom = selected?.takeIf { it !in FeedbackVibe.FACES }
            for (vibe in FeedbackVibe.FACES + listOfNotNull(custom)) {
                val name = vibe.label.ifEmpty { "Other emoji ${vibe.emoji}" }
                Button({
                    if (vibe == FeedbackVibe.CONFUSED) classes("vibe", "apart") else classes("vibe")
                    attr("type", "button")
                    attr("title", name)
                    attr("aria-label", name)
                    attr("aria-pressed", (vibe == selected).toString())
                    onClick { onSelect(if (vibe == selected) null else vibe) }
                }) { Text(vibe.emoji) }
            }
            Button({
                classes("vibe", "more")
                attr("type", "button")
                attr("title", "Other emoji")
                attr("aria-label", "Choose another emoji")
                attr("aria-haspopup", "dialog")
                onClick { e ->
                    openRxPicker(e.nativeEvent, full = true) { code ->
                        FeedbackVibe.of(REACTIONS.firstOrNull { it.first == code }?.second ?: code)?.let(onSelect)
                    }
                }
            }) { Icon("add_reaction"); Icon("expand_more", "s") }
            Span({ classes("mut", "small") }) { Text(selected?.label.orEmpty()) }
        }
    }
}

/**
 * Review & confirm page for feedback sent from an app (`/report/{token}`).
 * Works both when signed into dittoSPACE (submits under the user, pre-approved when AccessControl
 * grants `ITEMS_CREATE_APPROVED` for the target project) and when signed out (submits anonymously
 * as pending approval, with optional sign-in right on the page).
 */
@Composable
fun ReportSubmitScreen(token: String, sessionState: SessionState) {
    val scope = rememberCoroutineScope()
    var loading by remember(token) { mutableStateOf(true) }
    var loadError by remember(token) { mutableStateOf<String?>(null) }
    var report by remember(token) { mutableStateOf<StagedReportView?>(null) }
    var chosenType by remember(token) { mutableStateOf<FeedbackType?>(null) }
    var chosenVibe by remember(token) { mutableStateOf<FeedbackVibe?>(null) }
    var editedTitle by remember(token) { mutableStateOf("") }
    var editedDesc by remember(token) { mutableStateOf("") }
    var editedProject by remember(token) { mutableStateOf("") }
    var initializedFields by remember(token) { mutableStateOf(false) }
    var submitting by remember(token) { mutableStateOf(false) }
    var submitError by remember(token) { mutableStateOf<String?>(null) }
    var submitted by remember(token) { mutableStateOf<SubmittedResult?>(null) }
    var files by remember(token) { mutableStateOf<List<StagedAttachmentInfo>>(emptyList()) }
    var added by remember(token) { mutableStateOf<List<AddedFile>>(emptyList()) }
    var dropping by remember(token) { mutableStateOf(false) }
    val sending = added.any { it.problem == null }

    val sessionKey = when (sessionState) {
        SessionState.Loading -> "loading"
        is SessionState.Checking -> "checking"
        SessionState.SignedOut -> "signed_out"
        is SessionState.Failed -> "failed"
        is SessionState.NotMember, is SessionState.NoNewAccounts -> "not_member"
        is SessionState.Member -> "member:${sessionState.mid ?: sessionState.user.uid}:${sessionState.role}"
    }

    LaunchedEffect(token, sessionKey) {
        // Wait for initial Firebase auth state check so a signed-in user gets their session cookie first.
        if (sessionState is SessionState.Loading || sessionState is SessionState.Checking) return@LaunchedEffect
        if (!REPORT_TOKEN_RE.matches(token)) {
            loading = false
            loadError = "Invalid feedback link."
            return@LaunchedEffect
        }
        loading = report == null
        loadError = null
        try {
            val parsed = parseStagedReport(api("GET", "/api/reports/stage/$token"))
            report = parsed
            if (!initializedFields) {
                chosenType = parsed.type
                chosenVibe = parsed.vibe
                editedTitle = parsed.title
                editedDesc = parsed.description
                editedProject = parsed.project
                files = parsed.attachments
                initializedFields = true
            }
            if (parsed.submitted != null) {
                submitted = parsed.submitted
            }
        } catch (e: Throwable) {
            loadError = e.message ?: "Could not load this feedback (it may have expired)."
        } finally {
            loading = false
        }
    }

    /** A file that can't go says why. The others go all the same. */
    fun addFiles(picked: List<dynamic>) {
        val max = report?.maxFileBytes ?: return
        val new = picked.map { file ->
            val size = (file.size as Number).toDouble()
            AddedFile(nextKey++, file.name as String, size, if (size > max) "Too big to send" else null) to file
        }
        added = added + new.map { it.first }
        scope.launch {
            for ((entry, file) in new) {
                if (entry.problem != null) continue
                try {
                    val arrived = sendReportFile(token, file)
                    files = files + arrived
                    added = added.filter { it.key != entry.key }
                } catch (e: Throwable) {
                    added = added.map { if (it.key == entry.key) it.copy(problem = e.message ?: "Not sent") else it }
                }
            }
        }
    }

    fun removeFile(file: StagedAttachmentInfo) {
        scope.launch {
            try { api("DELETE", "/api/reports/stage/$token/files/${file.id}"); files = files.filter { it.id != file.id } }
            catch (e: Throwable) { submitError = "${file.name} was not removed: ${e.message ?: "the server didn't answer"}" }
        }
    }

    fun submitNow() {
        val current = report ?: return
        val type = chosenType ?: return
        if (submitting || sending || editedTitle.isBlank() || !current.canSubmit) return
        submitting = true
        submitError = null
        scope.launch {
            try {
                val payload = json(
                    "type" to type.id,
                    "vibe" to chosenVibe?.id,
                    "project" to editedProject.ifBlank { current.project },
                    "title" to editedTitle.trim(),
                    "description" to editedDesc.trim(),
                )
                val res = api("POST", "/api/reports/stage/$token/submit", payload)
                submitted = parseSubmittedResult(res)
            } catch (e: Throwable) {
                submitError = e.message ?: "Could not submit the feedback."
            } finally {
                submitting = false
            }
        }
    }

    Div({
        classes("bare")
        style {
            property("min-height", "100vh")
            property("display", "flex")
            property("justify-content", "center")
            property("align-items", "flex-start")
            property("padding", "32px 16px")
        }
    }) {
        Section({
            classes("card", "report")
            if (dropping) classes("dropping")
            val open = report != null && submitted == null
            onDragOver { e ->
                if (open && (e.dataTransfer?.types?.any { it == "Files" } == true)) { e.preventDefault(); dropping = true }
            }
            onDragLeave { e -> if ((e.currentTarget as? org.w3c.dom.Node)?.contains(e.nativeEvent.asDynamic().relatedTarget as? org.w3c.dom.Node) != true) dropping = false }
            onDrop { e ->
                dropping = false
                val dropped = e.dataTransfer?.files?.asDynamic() ?: return@onDrop
                if (!open || dropped.length == 0) return@onDrop
                e.preventDefault()
                addFiles((js("Array").from(dropped) as Array<dynamic>).toList())
            }
        }) {
            Div({ classes("row"); style { property("gap", "10px"); property("margin-bottom", "18px"); property("align-items", "center") } }) {
                Span({ classes("mark", "logo") }) { RawHtml(LOGO_SVG) }
                Wordmark("22px")
                Span({ classes("pill", "ter"); style { property("margin-left", "auto") } }) {
                    Icon("forum", "s")
                    Text("Feedback")
                }
            }

            when {
                sessionState is SessionState.Loading || sessionState is SessionState.Checking || loading -> {
                    Div({ classes("row"); style { property("gap", "10px"); property("padding", "24px 0") } }) {
                        Span({ classes("mut") }) { Text("Loading feedback…") }
                    }
                }
                loadError != null -> {
                    Div({ classes("banner", "err"); attr("role", "alert") }) {
                        Icon("error")
                        Span({ classes("grow") }) { Text(loadError!!) }
                    }
                }
                submitted != null -> {
                    val item = submitted!!
                    Div({ classes("col"); style { property("gap", "16px") } }) {
                        Div({ classes("row"); style { property("gap", "10px"); property("align-items", "center") } }) {
                            Icon("check_circle", "l")
                            H1({ style { property("margin", "0") } }) {
                                Text("Feedback submitted")
                            }
                        }
                        P({ classes("mut"); style { property("margin", "0") } }) {
                            Text("Filed as ")
                            Span({ classes("key") }) { Text(item.id) }
                            Text(" in ")
                            Span({ classes("mono") }) { Text(item.project) }
                            Text(" by ")
                            Span({ classes("mono") }) { Text(if (item.createdBy == "anonymous") "anonymous" else "@${item.createdBy}") }
                            Text(".")
                        }
                        Div({ classes("row", "wrap"); style { property("gap", "8px") } }) {
                            Span({ classes("pill", if (item.approved) "ok" else "warn") }) {
                                Icon(if (item.approved) "check_circle" else "schedule", "s")
                                Text(if (item.approved) "Pre-approved" else "Pending approval")
                            }
                        }
                        Div({ classes("row", "wrap"); style { property("gap", "10px"); property("margin-top", "8px") } }) {
                            val safeItemUrl = if (report?.canReadBacklog == true && isSafeSameOriginPath(item.url, "/p/")) {
                                Sanitize.safeUrl(item.url, allowRelative = true, allowFragment = false)
                            } else {
                                null
                            }
                            if (safeItemUrl != null) {
                                A(withBasePath(safeItemUrl), { classes("btn", "tonal") }) {
                                    Icon("open_in_new", "s")
                                    Text("Open ${item.id}")
                                }
                            }
                            if (report?.signedIn == true) {
                                A(withBasePath("/"), { classes("btn", "out") }) { Text("Go to dittoSPACE") }
                            }
                        }
                    }
                }
                report != null -> {
                    val r = report!!
                    Div({ classes("col"); style { property("gap", "16px") } }) {
                        Div {
                            H1({ style { property("margin", "0 0 6px") } }) {
                                Text("Review and submit feedback")
                            }
                            P({ classes("mut", "small"); style { property("margin", "0") } }) {
                                Text("From ${r.appName.ifBlank { r.project }}")
                                if (r.version.isNotBlank()) Text(" · ${r.version}")
                                if (r.system.isNotBlank()) Text(" · ${r.system}")
                            }
                        }

                        // Identity & approval status banner
                        Div({
                            classes("banner")
                            style {
                                property("display", "flex")
                                property("flex-wrap", "wrap")
                                property("align-items", "center")
                                property("gap", "10px")
                            }
                        }) {
                            if (r.signedIn) {
                                MeAvatar(r.actor, r.actorName, "s")
                                Span({ classes("grow", "small") }) {
                                    Text("Submitting as ")
                                    Span({ classes("mono") }) { Text("@${r.actor}") }
                                    Text(if (r.preApproved) " · Pre-approved for ${editedProject.ifBlank { r.project }}" else " · Pending approval")
                                    if (Config.privacy) {
                                        Text(" · ")
                                        A(Route.Privacy.path, { classes("linkbtn"); attr("target", "_blank"); attr("rel", "noopener") }) { Text("Privacy") }
                                    }
                                }
                                Span({ classes("pill", if (r.preApproved) "ok" else "warn") }) {
                                    Text(if (r.preApproved) "Pre-approved" else "Needs approval")
                                }
                            } else {
                                Icon("person")
                                Span({ classes("grow", "small") }) {
                                    Text("Submitting anonymously · Pending approval")
                                    if (Config.privacy) {
                                        Text(" · ")
                                        A(Route.Privacy.path, { classes("linkbtn"); attr("target", "_blank"); attr("rel", "noopener") }) { Text("Privacy") }
                                    }
                                }
                                Div({ classes("row", "wrap"); style { property("gap", "4px") } }) {
                                    val busy = Session.busy
                                    if ("google" in Config.providers) {
                                        Button({
                                            classes("btn", "out")
                                            if (busy != null) attr("disabled", "")
                                            onClick { Session.signIn("google") }
                                        }) { Text(if (busy == "google") "Signing in…" else "Sign in with Google") }
                                    }
                                    if ("github" in Config.providers) {
                                        Button({
                                            classes("btn", "out")
                                            if (busy != null) attr("disabled", "")
                                            onClick { Session.signIn("github") }
                                        }) { Text(if (busy == "github") "Signing in…" else "Sign in with GitHub") }
                                    }
                                }
                            }
                        }

                        if (!r.canSubmit) {
                            Div({ classes("banner", "err"); attr("role", "alert") }) {
                                Icon("lock")
                                Span({ classes("grow", "small") }) {
                                    Text("Your account does not have permission to create items for this project. Sign in with an authorized account.")
                                }
                            }
                        }

                        Div({ classes("reportpicks") }) {
                            TypePicker(chosenType) { chosenType = it }
                            VibePicker(chosenVibe) { chosenVibe = it }
                        }

                        Div({ classes("reportline") }) {
                            Div({ classes("col", "grow"); style { property("gap", "4px") } }) {
                                Span({ classes("lab") }) { Text("Title") }
                                Input(InputType.Text) {
                                    classes("inp")
                                    placeholder("Short summary")
                                    attr("aria-label", "Feedback title")
                                    value(editedTitle)
                                    onInput { editedTitle = it.value }
                                }
                            }

                            if (r.projects.size > 1) {
                                Div({ classes("col"); style { property("gap", "4px") } }) {
                                    Span({ classes("lab") }) { Text("Project") }
                                    PickField(editedProject, r.projects.map { it.id to "${it.name} (${it.key})" }, "Project") { editedProject = it }
                                }
                            }
                        }

                        // Description
                        Div({ classes("col"); style { property("gap", "4px") } }) {
                            Span({ classes("lab") }) { Text("Description") }
                            RichMarkdownEditor(
                                value = editedDesc,
                                onValue = { editedDesc = it },
                                placeholderText = descriptionHint(chosenType),
                                ariaLabel = "Feedback description",
                                allowImages = false,
                            )
                        }

                        // Screenshot preview
                        val safeShotUrl = r.screenshotUrl
                            ?.takeIf { r.hasScreenshot && isSafeSameOriginPath(it, "/api/reports/stage/") }
                            ?.let { Sanitize.safeImageUrl(it) }
                        if (safeShotUrl != null) {
                            Div({ classes("col"); style { property("gap", "4px") } }) {
                                Span({ classes("lab") }) { Text("Screenshot") }
                                Img(src = withBasePath(safeShotUrl), alt = "Feedback screenshot") {
                                    attr("referrerpolicy", "no-referrer")
                                    classes("reportshot")
                                }
                            }
                        }

                        if (r.windowSize.isNotBlank() || r.cropArea.isNotBlank()) {
                            Div({ classes("row", "wrap"); style { property("gap", "4px") } }) {
                                if (r.windowSize.isNotBlank()) Span({ classes("pill") }) { Text("Window ${r.windowSize}") }
                                if (r.cropArea.isNotBlank()) Span({ classes("pill") }) { Text("Crop ${r.cropArea}") }
                            }
                        }

                        ReportFiles(files, added, ::addFiles, ::removeFile) { gone -> added = added.filter { it.key != gone.key } }

                        if (submitError != null) {
                            Div({ classes("banner", "err"); attr("role", "alert") }) {
                                Icon("error")
                                Span({ classes("grow", "small") }) { Text(submitError!!) }
                            }
                        }

                        // Action buttons
                        Div({ classes("row"); style { property("gap", "10px"); property("justify-content", "flex-end"); property("align-items", "center"); property("flex-wrap", "wrap"); property("margin-top", "6px") } }) {
                            if (chosenType == null && r.canSubmit) {
                                Span({ classes("mut", "small") }) { Text("Choose a type to submit.") }
                            }
                            val blocked = submitting || sending || chosenType == null || editedTitle.isBlank() || !r.canSubmit
                            Button({
                                classes("btn")
                                if (blocked) { classes("dis"); attr("disabled", "") }
                                onClick { submitNow() }
                            }) {
                                Icon("send", "s")
                                Text(
                                    when {
                                        submitting -> "Submitting…"
                                        sending -> "Sending files…"
                                        r.signedIn -> "Submit as @${r.actor}"
                                        else -> "Submit anonymously"
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
