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
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.H1
import org.jetbrains.compose.web.dom.Img
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Section
import org.jetbrains.compose.web.dom.Select
import org.jetbrains.compose.web.dom.Option
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import org.jetbrains.compose.web.dom.TextArea
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LOGO_SVG
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.Wordmark
import kotlin.js.json

private data class StagedProjectOption(val id: String, val name: String, val key: String)

private data class StagedAttachmentInfo(val name: String, val contentType: String, val size: Int)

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
            name = (a.name as? String).orEmpty(),
            contentType = (a.content_type as? String).orEmpty(),
            size = (a.size as? Number)?.toInt() ?: 0,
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
        submitted = parseSubmittedResult(d.submitted_item),
    )
}

/**
 * Review & confirm page for desktop bug reports (`/report/{token}`).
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
    var editedTitle by remember(token) { mutableStateOf("") }
    var editedDesc by remember(token) { mutableStateOf("") }
    var editedProject by remember(token) { mutableStateOf("") }
    var initializedFields by remember(token) { mutableStateOf(false) }
    var submitting by remember(token) { mutableStateOf(false) }
    var submitError by remember(token) { mutableStateOf<String?>(null) }
    var submitted by remember(token) { mutableStateOf<SubmittedResult?>(null) }

    val sessionKey = when (sessionState) {
        SessionState.Loading -> "loading"
        is SessionState.Checking -> "checking"
        SessionState.SignedOut -> "signed_out"
        is SessionState.Failed -> "failed"
        is SessionState.NotMember -> "not_member"
        is SessionState.Member -> "member:${sessionState.mid ?: sessionState.user.uid}:${sessionState.role}"
    }

    LaunchedEffect(token, sessionKey) {
        // Wait for initial Firebase auth state check so a signed-in user gets their session cookie first.
        if (sessionState is SessionState.Loading || sessionState is SessionState.Checking) return@LaunchedEffect
        if (!REPORT_TOKEN_RE.matches(token)) {
            loading = false
            loadError = "Invalid bug report link."
            return@LaunchedEffect
        }
        loading = report == null
        loadError = null
        try {
            val parsed = parseStagedReport(api("GET", "/api/reports/stage/$token"))
            report = parsed
            if (!initializedFields) {
                editedTitle = parsed.title
                editedDesc = parsed.description
                editedProject = parsed.project
                initializedFields = true
            }
            if (parsed.submitted != null) {
                submitted = parsed.submitted
            }
        } catch (e: Throwable) {
            loadError = e.message ?: "Could not load this bug report (it may have expired)."
        } finally {
            loading = false
        }
    }

    fun submitNow() {
        val current = report ?: return
        if (submitting || editedTitle.isBlank() || !current.canSubmit) return
        submitting = true
        submitError = null
        scope.launch {
            try {
                val payload = json(
                    "project" to editedProject.ifBlank { current.project },
                    "title" to editedTitle.trim(),
                    "description" to editedDesc.trim(),
                )
                val res = api("POST", "/api/reports/stage/$token/submit", payload)
                submitted = parseSubmittedResult(res)
            } catch (e: Throwable) {
                submitError = e.message ?: "Could not submit bug report."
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
            classes("card")
            style {
                property("width", "100%")
                property("max-width", "760px")
                property("padding", "28px")
            }
        }) {
            Div({ classes("row"); style { property("gap", "12px"); property("margin-bottom", "20px"); property("align-items", "center") } }) {
                Span({ classes("mark", "logo") }) { RawHtml(LOGO_SVG) }
                Wordmark("24px")
                Span({ classes("pill", "ter"); style { property("margin-left", "auto") } }) {
                    Icon("bug_report", "s")
                    Text("Bug report")
                }
            }

            when {
                sessionState is SessionState.Loading || sessionState is SessionState.Checking || loading -> {
                    Div({ classes("row"); style { property("gap", "10px"); property("padding", "24px 0") } }) {
                        Span({ classes("mut") }) { Text("Loading bug report…") }
                    }
                }
                loadError != null -> {
                    Div({ classes("banner", "err"); attr("role", "alert") }) {
                        Icon("error", fill = true)
                        Span({ classes("grow") }) { Text(loadError!!) }
                    }
                }
                submitted != null -> {
                    val item = submitted!!
                    Div({ classes("col"); style { property("gap", "16px") } }) {
                        Div({ classes("row"); style { property("gap", "10px"); property("align-items", "center") } }) {
                            Icon("check_circle", "l", fill = true)
                            H1({ style { property("margin", "0"); property("font-size", "22px") } }) {
                                Text("Bug report submitted")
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
                                Icon(if (item.approved) "verified" else "hourglass_top", "s")
                                Text(if (item.approved) "Pre-approved" else "Pending approval (${item.state})")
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
                            H1({ style { property("margin", "0 0 6px"); property("font-size", "22px") } }) {
                                Text("Review and submit bug report")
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
                                Icon(if (r.preApproved) "verified_user" else "person", fill = true)
                                Span({ classes("grow", "small") }) {
                                    Text("Submitting as ")
                                    Span({ classes("mono") }) { Text("@${r.actor}") }
                                    Text(if (r.preApproved) " · Pre-approved for ${editedProject.ifBlank { r.project }}" else " · Pending approval")
                                }
                                Span({ classes("pill", if (r.preApproved) "ok" else "warn") }) {
                                    Text(if (r.preApproved) "Pre-approved" else "Triage")
                                }
                            } else {
                                Icon("person_off")
                                Span({ classes("grow", "small") }) {
                                    Text("Submitting anonymously · Pending approval")
                                }
                                Div({ classes("row", "wrap"); style { property("gap", "6px") } }) {
                                    val busy = Session.busy
                                    if ("google" in Config.providers) {
                                        Button({
                                            classes("btn", "sm", "out")
                                            if (busy != null) attr("disabled", "")
                                            onClick { Session.signIn("google") }
                                        }) { Text(if (busy == "google") "Signing in…" else "Sign in with Google") }
                                    }
                                    if ("github" in Config.providers) {
                                        Button({
                                            classes("btn", "sm", "out")
                                            if (busy != null) attr("disabled", "")
                                            onClick { Session.signIn("github") }
                                        }) { Text(if (busy == "github") "Signing in…" else "Sign in with GitHub") }
                                    }
                                }
                            }
                        }

                        if (!r.canSubmit) {
                            Div({ classes("banner", "err"); attr("role", "alert") }) {
                                Icon("lock", fill = true)
                                Span({ classes("grow", "small") }) {
                                    Text("Your account does not have permission to create items for this project. Sign in with an authorized account.")
                                }
                            }
                        }

                        // Project & Title
                        Div({ classes("col"); style { property("gap", "6px") } }) {
                            Span({ classes("lab") }) { Text("Title") }
                            Input(InputType.Text) {
                                classes("inp")
                                placeholder("Short summary of the bug")
                                attr("aria-label", "Bug report title")
                                value(editedTitle)
                                onInput { editedTitle = it.value }
                            }
                        }

                        if (r.projects.size > 1) {
                            Div({ classes("col"); style { property("gap", "6px") } }) {
                                Span({ classes("lab") }) { Text("Project") }
                                Select({
                                    classes("inp")
                                    attr("aria-label", "Project")
                                    onChange { e -> editedProject = e.value.orEmpty() }
                                }) {
                                    for (p in r.projects) {
                                        Option(p.id, { if (p.id == editedProject) attr("selected", "") }) {
                                            Text("${p.name} (${p.key})")
                                        }
                                    }
                                }
                            }
                        }

                        // Description
                        Div({ classes("col"); style { property("gap", "6px") } }) {
                            Span({ classes("lab") }) { Text("Description") }
                            TextArea {
                                classes("inp")
                                attr("rows", "5")
                                attr("aria-label", "Bug report description")
                                placeholder("What went wrong, and what did you expect?")
                                value(editedDesc)
                                onInput { editedDesc = it.value }
                            }
                        }

                        // Screenshot preview
                        val safeShotUrl = r.screenshotUrl
                            ?.takeIf { r.hasScreenshot && isSafeSameOriginPath(it, "/api/reports/stage/") }
                            ?.let { Sanitize.safeImageUrl(it) }
                        if (safeShotUrl != null) {
                            Div({ classes("col"); style { property("gap", "6px") } }) {
                                Span({ classes("lab") }) { Text("Screenshot") }
                                Img(src = withBasePath(safeShotUrl), alt = "Bug report screenshot") {
                                    attr("referrerpolicy", "no-referrer")
                                    style {
                                        property("max-width", "100%")
                                        property("max-height", "360px")
                                        property("object-fit", "contain")
                                        property("border-radius", "8px")
                                        property("border", "1px solid var(--line)")
                                        property("background", "#0d0f12")
                                    }
                                }
                            }
                        }

                        // Attachments / Diagnostics summary
                        if (r.attachments.isNotEmpty() || r.windowSize.isNotBlank() || r.cropArea.isNotBlank()) {
                            Div({ classes("row", "wrap"); style { property("gap", "6px") } }) {
                                if (r.windowSize.isNotBlank()) {
                                    Span({ classes("chip", "mono") }) { Text("Window ${r.windowSize}") }
                                }
                                if (r.cropArea.isNotBlank()) {
                                    Span({ classes("chip", "mono") }) { Text("Crop ${r.cropArea}") }
                                }
                                for (att in r.attachments) {
                                    Span({ classes("chip", "mono") }) {
                                        Icon("attach_file", "s")
                                        Text(att.name)
                                    }
                                }
                            }
                        }

                        if (submitError != null) {
                            Div({ classes("banner", "err"); attr("role", "alert") }) {
                                Icon("error", fill = true)
                                Span({ classes("grow", "small") }) { Text(submitError!!) }
                            }
                        }

                        // Action buttons
                        Div({ classes("row"); style { property("gap", "10px"); property("justify-content", "flex-end"); property("margin-top", "6px") } }) {
                            Button({
                                classes("btn", "lg")
                                if (submitting || editedTitle.isBlank() || !r.canSubmit) attr("disabled", "")
                                onClick { submitNow() }
                            }) {
                                Icon("send", "s")
                                Text(
                                    when {
                                        submitting -> "Submitting…"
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
