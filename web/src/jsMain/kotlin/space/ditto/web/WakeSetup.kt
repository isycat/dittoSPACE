package space.ditto.web

import space.ditto.web.ui.tipAttrs
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.dom.Input
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.T
import kotlin.js.json

/**
 * "Claude wake" for a Claude runtime (Claude 1, Claude 2): the dittoSPACE relay routine's API trigger
 * URL and token are pasted here and go straight to PUT /api/runtimes/{id}/wake-task (stored encrypted), never through
 * chat. One routine per Claude account wakes all of its coordinators.
 */
object WakeSetup {
    /** PUT target: /api/coordinators/{id}/wake-task (per coordinator) or /api/runtimes/{id}/wake-task (fallback). */
    var path: String? by mutableStateOf(null)
    var label: String by mutableStateOf("")
    /** The routine to open: this project's "dittoSPACE wake" task, or the account's relay routine. */
    var routine: String by mutableStateOf("")
    /** Direct link to the task on claude.ai when its trigger id is known. */
    var taskUrl: String by mutableStateOf("https://claude.ai/code/routines")
    /** The task's fire URL when its trigger id is known (it follows from the id), else null: then the URL is pasted too. */
    var fireUrl: String? by mutableStateOf(null)
    private val SAFE_ID = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$""")
    fun forCoordinator(id: String, projectName: String, trigger: String? = null) {
        if (!SAFE_ID.matches(id)) return
        val enc = js("encodeURIComponent")(id) as String
        label = id; routine = "the \"dittoSPACE wake\" task for $projectName"; path = "/api/coordinators/$enc/wake-task"
        val ok = trigger != null && Regex("^trig_[A-Za-z0-9]+$").matches(trigger)
        taskUrl = if (ok) "https://claude.ai/code/routines/$trigger" else "https://claude.ai/code/routines"
        fireUrl = if (ok) "https://api.anthropic.com/v1/claude_code/routines/$trigger/fire" else null
    }
    fun forRuntime(id: String, runtimeLabel: String) {
        if (!SAFE_ID.matches(id)) return
        val enc = js("encodeURIComponent")(id) as String
        label = runtimeLabel; routine = "the dittoSPACE relay routine on $runtimeLabel"; path = "/api/runtimes/$enc/wake-task"; taskUrl = "https://claude.ai/code/routines"; fireUrl = null
    }
}

/** The buttons for [fix], the one step that repairs a coordinator's wake task: "token" or "own". */
@Composable
fun WakeSteps(id: String, project: String, trigger: String?, fix: String?) {
    val canWakeWrite = Permissions.can("ROBOTS_WAKE_WRITE")
    when (fix) {
        "token" -> if (canWakeWrite) E("div", "row wrap", "gap:8px") {
            if (trigger != null) E("a", "btn sm out", href = "https://claude.ai/code/routines/$trigger", attrs = mapOf("target" to "_blank", "rel" to "noopener noreferrer")) { Icon("open_in_new", "s"); T("Open the task") }
            E("button", "btn sm tonal", onClick = { WakeSetup.forCoordinator(id, Follows.projectName(project), trigger) }) { Icon("alarm", "s"); T("Paste token") }
        }
        "own" -> if (canWakeWrite) E("div", "row wrap small", "gap:4px 8px") {
            E("span") { T("Send this in the main chat of ${Follows.projectName(project)}:") }
            CopyLine("/dittospace own $project")
        }
    }
}

/** Claude's own answer, for whoever wants to see it. */
@Composable
fun RawAnswer(raw: String?, shown: String?) {
    if (raw.isNullOrBlank() || raw.equals(shown, ignoreCase = true)) return
    E("details", "howto small") {
        E("summary") { T("Details") }
        E("div", "mono mut", "overflow-wrap:anywhere;white-space:pre-wrap;font-size:12px") { T(raw) }
    }
}

private val FIRE_URL = Regex("""^https://api\.anthropic\.com/v1/claude_code/routines/[A-Za-z0-9_-]+/fire$""")

@Composable
fun WakeSetupDialog(onSaved: () -> Unit) {
    val id = WakeSetup.path ?: return
    if (!Permissions.can("ROBOTS_WAKE_WRITE")) return
    val scope = rememberCoroutineScope()
    val known = WakeSetup.fireUrl
    var url by remember(id, known) { mutableStateOf(known ?: "") }
    var token by remember(id) { mutableStateOf("") }
    var busy by remember(id) { mutableStateOf(false) }
    var err by remember(id) { mutableStateOf<String?>(null) }
    val urlOk = FIRE_URL.matches(url.trim())
    // Read when Enter is pressed: what was typed just before may not be drawn yet.
    fun canSave() = FIRE_URL.matches(url.trim()) && token.isNotBlank() && !busy
    val ready = canSave()
    fun close() { WakeSetup.path = null }
    fun save() {
        if (!canSave()) return
        busy = true
        scope.launch {
            try {
                val res = api("PUT", id, json("fire_url" to url.trim(), "token" to token.trim()))
                val problem = res?.wake_error as String?
                token = ""; onSaved()
                if (problem == null) { close(); Ui.toast("Token saved. ${WakeSetup.label} gets a wake now.") }
                else err = "Token saved, but the first wake was not sent: $problem"
            } catch (e: Throwable) { err = "Not saved: ${e.message ?: "the server refused"}" } finally { busy = false }
        }
    }
    E("div", "itemscrim", onClick = { close() })
    E("div", "itemmodal dsdlg wakesetup", attrs = mapOf("role" to "dialog", "aria-modal" to "true", "aria-label" to "Wake routine for ${WakeSetup.label}")) {
        E("div", "imbar") {
            E("h3") { T("Wake routine: ${WakeSetup.label}") }
            E("button", "ib end", attrs = mapOf("aria-label" to "Close") + tipAttrs("Close", "Esc"), onClick = { close() }) { Icon("close") }
        }
        E("div", "imbody col") {
            E("ol", "howsteps") {
                E("li") { T("Open ${WakeSetup.routine}: "); E("a", href = WakeSetup.taskUrl, attrs = mapOf("target" to "_blank", "rel" to "noopener noreferrer")) { T(WakeSetup.taskUrl.removePrefix("https://")) }; T(".") }
                E("li") { T("Click Edit, then + in the Trigger row → API → Generate token. Claude shows the token only once.") }
                E("li") { T(if (known != null) "Paste the token here. It goes straight to dittoSPACE and is stored encrypted." else "Paste the URL and the token here. They go straight to dittoSPACE and are stored encrypted.") }
            }
            if (known == null) E("label", "dlgrow") {
                E("span", "lab") { T("Trigger URL") }
                Input(InputType.Url) { classes("inp", "mono"); value(url); attr("placeholder", "https://api.anthropic.com/v1/claude_code/routines/…/fire"); attr("autocomplete", "off"); onInput { url = it.value; err = null } }
                if (url.isNotBlank() && !urlOk) E("span", "small", "color:var(--warn)") { T("That doesn't look like a routine trigger URL (…/routines/<id>/fire).") }
            }
            E("label", "dlgrow") {
                E("span", "lab") { T("Token") }
                Input(InputType.Password) { classes("inp", "mono"); value(token); attr("autocomplete", "off"); attr("spellcheck", "false"); onInput { token = it.value; err = null }; onKeyDown { if (it.key == "Enter") { it.preventDefault(); save() } }; ref { if (known != null) it.focus(); onDispose { } } }
            }
            err?.let { E("div", "banner err", attrs = mapOf("role" to "alert")) { Icon("error"); E("span") { T(it) } } }
        }
        E("div", "dlgfoot") {
            E("button", "btn out", onClick = { close() }) { T("Cancel") }
            E("button", "btn" + if (!ready) " dis" else "", attrs = if (!ready) mapOf("disabled" to "") else emptyMap(), onClick = { save() }) { T(if (busy) "Saving…" else "Save") }
        }
    }
}
