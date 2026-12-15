package space.ditto.web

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
 * "Claude wake" for a Claude runtime (Claude 1, Claude 2; owner 17:12): the dittoSPACE relay routine's API trigger
 * URL and token are pasted here and go straight to PUT /api/runtimes/{id}/wake-task (stored encrypted), never through
 * chat. One routine per Claude account wakes all of its coordinators.
 */
object WakeSetup {
    /** PUT target: /api/coordinators/{id}/wake-task (per coordinator) or /api/runtimes/{id}/wake-task (fallback). */
    var path: String? by mutableStateOf(null)
    var label: String by mutableStateOf("")
    /** The routine to open: this project's "dittoSPACE wake" task, or the account's relay routine. */
    var routine: String by mutableStateOf("")
    fun forCoordinator(id: String, projectName: String) { label = id; routine = "the \"dittoSPACE wake\" task for $projectName"; path = "/api/coordinators/$id/wake-task" }
    fun forRuntime(id: String, runtimeLabel: String) { label = runtimeLabel; routine = "the dittoSPACE relay routine on $runtimeLabel"; path = "/api/runtimes/$id/wake-task" }
}

private val FIRE_URL = Regex("""^https://api\.anthropic\.com/v1/claude_code/routines/[A-Za-z0-9_-]+/fire$""")

@Composable
fun WakeSetupDialog(onSaved: () -> Unit) {
    val id = WakeSetup.path ?: return
    val scope = rememberCoroutineScope()
    var url by remember(id) { mutableStateOf("") }
    var token by remember(id) { mutableStateOf("") }
    var busy by remember(id) { mutableStateOf(false) }
    var err by remember(id) { mutableStateOf<String?>(null) }
    val urlOk = FIRE_URL.matches(url.trim())
    fun close() { WakeSetup.path = null }
    E("div", "itemscrim", onClick = { close() })
    E("div", "itemmodal wakesetup", attrs = mapOf("role" to "dialog", "aria-modal" to "true", "aria-label" to "Wake routine for ${WakeSetup.label}")) {
        E("div", "imbar") {
            E("h3") { T("Wake routine: ${WakeSetup.label}") }
            E("button", "ib end", title = "Close  Esc", onClick = { close() }) { Icon("close") }
        }
        E("div", "imbody col", "gap:16px") {
            E("ol", "howto small", "margin:0;padding-left:20px;line-height:1.6") {
                E("li") { T("Open ${WakeSetup.routine} at "); E("a", href = "https://claude.ai/code/routines", attrs = mapOf("target" to "_blank", "rel" to "noopener")) { T("claude.ai/code/routines") }; T(".") }
                E("li") { T("Choose + → API → Generate token. Claude shows the token only once.") }
                E("li") { T("Paste the URL and the token here. They go straight to dittoSPACE and are stored encrypted.") }
            }
            E("label", "col", "gap:6px") {
                E("span", "lab") { T("Trigger URL") }
                Input(InputType.Url) { classes("inp", "mono"); value(url); attr("placeholder", "https://api.anthropic.com/v1/claude_code/routines/…/fire"); attr("autocomplete", "off"); onInput { url = it.value; err = null } }
                if (url.isNotBlank() && !urlOk) E("span", "small", "color:var(--warn)") { T("That doesn't look like a routine trigger URL (…/routines/<id>/fire).") }
            }
            E("label", "col", "gap:6px") {
                E("span", "lab") { T("Token") }
                Input(InputType.Password) { classes("inp", "mono"); value(token); attr("autocomplete", "off"); attr("spellcheck", "false"); onInput { token = it.value; err = null } }
            }
            err?.let { E("div", "banner err", attrs = mapOf("role" to "alert")) { Icon("error", fill = true); E("span") { T(it) } } }
            E("div", "row", "justify-content:flex-end;gap:8px") {
                E("button", "btn txt", onClick = { close() }) { T("Cancel") }
                E("button", "btn" + if (!urlOk || token.isBlank() || busy) " dis" else "", attrs = if (!urlOk || token.isBlank() || busy) mapOf("disabled" to "") else emptyMap(), onClick = {
                    busy = true
                    scope.launch {
                        try {
                            api("PUT", id, json("fire_url" to url.trim(), "token" to token.trim()))
                            token = ""; close(); Ui.toast("Wake routine saved for ${WakeSetup.label}"); onSaved()
                        } catch (e: Throwable) { err = "Not saved: ${e.message ?: "the server refused"}" } finally { busy = false }
                    }
                }) { Icon("check"); T(if (busy) "Saving…" else "Save") }
            }
        }
    }
}
