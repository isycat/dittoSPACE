package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.launch
import kotlin.js.json
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.dom.Input
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LOGO_SVG
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.T

/**
 * Hands pairing to the companion: opens `dittospace://pair?backend=<origin>`. The tray asks yes or no, then runs
 * PKCE pairing through /pair on that backend and ends at dittospace://paired?code=. The origin comes from config.
 */
fun connectThisPc() {
    val url = "dittospace://pair?backend=" + js("encodeURIComponent")(Config.backendOrigin) as String
    window.location.href = url
    Ui.toast("Asking the dittoSPACE companion on this PC. If nothing happens, install or start it first.")
}

private val SECTIONS = listOf(
    "s-people" to ("group" to "People"), "s-projects" to ("folder" to "Projects"), "s-devices" to ("computer" to "Devices"), "s-apps" to ("apps" to "Apps"),
    "s-github" to ("hub" to "GitHub"), "s-limits" to ("shield" to "Limits"), "s-billing" to ("bolt" to "Spend guard"),
    "s-import" to ("download" to "Import"),
)

/** Settings (mockup "settings"): people, projects, devices, GitHub, limits, spend guard, import. */
@Composable
fun SettingsScreen() {
    var current by remember { mutableStateOf("s-people") }
    PageHead("Settings")
    E("div", "settings") {
        E("nav", "snav") {
            SECTIONS.forEach { (id, v) ->
                E("a", href = "/settings", attrs = buildMap {
                    put("role", "tab"); put("aria-selected", (id == current).toString()); if (id == current) put("aria-current", "page")
                }, onClick = {
                    current = id
                    document.getElementById(id)?.asDynamic()?.scrollIntoView(js("({behavior:'smooth', block:'start'})"))
                }) { Icon(v.first); T(v.second) }
            }
        }
        E("div", "col", "gap:16px;min-width:0") {
            People(); Projects(); Devices(); Apps(); GitHub(); Limits(); Billing(); Import()
        }
    }
}

@Composable
private fun Sec(id: String, title: String, actions: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    E("section", "card", attrs = mapOf("id" to id)) {
        E("div", "ch") { E("h3") { T(title) }; actions() }
        content()
    }
}

@Composable
private fun People() {
    val people = LocalPeople.current.filter { (k, p) -> k == p.id }.values.sortedWith(compareBy({ it.agent }, { it.role != "owner" }, { it.name }))
    val owner = (Session.state as? SessionState.Member)?.role == "owner"
    Sec("s-people", "People", { if (owner) E("button", "btn sm tonal", onClick = { addMember() }) { Icon("add"); T("Add member") } }) {
        E("div", "rows", "margin:0 -12px -8px") {
            people.forEach { p ->
                E("div", "hov") {
                    Avatar(p.id)
                    E("div", "grow") {
                        E("div", "t" + if (p.agent) " who bot" else "") { T(p.name) }
                        E("div", "sub") { T(if (p.agent) p.role else p.role.replaceFirstChar { it.uppercase() }) }
                    }
                    when {
                        p.agent -> E("span", "pill ter") { T("🤖 Coordinator") }
                        p.role == "owner" -> E("span", "pill pri") { T("Owner") }
                        else -> E("span", "pill") { T("Member") }
                    }
                }
            }
            if (people.isEmpty()) E("div") { E("span", "mut small") { T("The people directory is empty.") } }
        }
    }
}

/** POST /api/members (owner): a person who can sign in with that Google account or GitHub user. */
private fun addMember() = Dlg.form("Add member", listOf(
    Dlg.Field("id", "Handle", placeholder = "e.g. corin", hint = "Their @handle in chat and on items. Lowercase letters, digits and dashes.", mono = true),
    Dlg.Field("name", "Name", placeholder = "Corin"),
    Dlg.Field("google", "Google email", placeholder = "name@gmail.com", hint = "The Google account they sign in with.", required = false),
    Dlg.Field("github_id", "GitHub user id (optional)", placeholder = "e.g. 44198750", hint = "Only to sign in with GitHub instead: the number api.github.com/users/<login> shows.", required = false, mono = true),
), "Add and restart", body = RESTART_NOTE, okIcon = "person_add") { v ->
    if (v["google"].isNullOrBlank() && v["github_id"].isNullOrBlank()) throw Exception("Give the Google email or the GitHub user id they sign in with.")
    api("POST", "/api/members", json("id" to v["id"], "name" to v["name"], "google" to v["google"], "github_id" to v["github_id"]))
    afterConfigRestart("@${v["id"]!!.removePrefix("@").lowercase()}")
}

/** Shown wherever the backend can't answer: says so plainly, never fills in sample values (owner 15:08). */
@Composable
private fun <T> Loaded(l: Load<T>, what: String, body: @Composable (T) -> Unit) {
    when (l) {
        is Load.Ready -> body(l.value)
        is Load.Loading -> E("p", "mut small") { T("Loading $what…") }
        is Load.Failed -> E("p", "mut small") { T(if (l.message == "demo") "Not available in the local preview." else "Couldn't load $what (${l.message}).") }
    }
}

@Composable
private fun Projects() {
    val coords = useApi("/api/coordinators") { (it.coordinators as Array<dynamic>).map(::parseCoord) }
    Sec("s-projects", "Projects") {
        val list = Projects.list.filter { !it.hidden }
        if (list.isEmpty()) { E("p", "mut small") { T("No projects yet. Add them in projects.yaml in the data repo.") }; return@Sec }
        E("div", "grid", "grid-template-columns:repeat(auto-fit,minmax(280px,1fr));gap:12px") {
            list.forEach { p ->
                E("div", "card flat r20 col", "gap:10px") {
                    E("div", "row") { E("div", "grow") { ProjectWordmark(p.name, "17px"); E("div", "small mut mono") { T(p.id) } } }
                    E("div", "lab") { T("Coordinators") }
                    Loaded(coords, "coordinators") { cs ->
                        val mine = cs.filter { it.project.equals(p.name, true) || it.project.equals(p.id, true) }
                        if (mine.isEmpty()) E("span", "mut small") { T("None yet") }
                        else E("div", "row wrap", "gap:6px") { mine.forEach { c -> E("span", "chip in") { Avatar(c.id, "xs"); E("span", "who bot") { T(c.id) } } } }
                    }
                }
            }
        }
        E("p", "small mut", "margin-top:12px") { T("Projects are added in projects.yaml in the data repo.") }
    }
}

@Composable
private fun Devices() {
    var reload by remember { mutableStateOf(0) }
    val devs = useApi("/api/devices", reload) { (it.devices as Array<dynamic>).map { d -> (d.id as String) to ((d.name as String?) ?: (d.id as String)) } }
    Sec("s-devices", "Devices", {
        E("button", "btn sm tonal", title = "Pair the dittoSPACE companion on this computer", onClick = { connectThisPc() }) { Icon("computer"); T("Connect this PC") }
    }) {
        Loaded(devs, "devices") { list ->
            if (list.isEmpty()) E("p", "mut small") { T("No PC is paired yet. Use Connect this PC on the computer that runs your apps.") }
            list.forEach { (id, name) ->
                E("div", "set") {
                    E("span", "av sys") { Icon("computer") }
                    E("div", "l") { E("b") { T(name) }; E("div", "mono") { T(id) } }
                    E("button", "btn sm txt", title = "Coordinators keep working but skip heavy local builds", onClick = { control(id, "quiet_on", "Quiet mode on for $name") }) { Icon("bedtime"); T("Quiet") }
                    E("button", "btn sm txt", onClick = { control(id, "quiet_off", "Quiet mode off for $name") }) { T("Not quiet") }
                    E("button", "btn sm txt", title = "Cloud coordinators are not affected", onClick = { control(id, "pause", "Local wakes paused on $name") }) { Icon("pause"); T("Pause") }
                    E("button", "btn sm txt", onClick = { control(id, "resume", "Local wakes resumed on $name") }) { Icon("play_arrow"); T("Resume") }
                }
            }
        }
    }
}

/** Sends one control command to one PC (POST /api/devices/control). */
private fun control(device: String, cmd: String, done: String) {
    kotlinx.coroutines.MainScope().launch {
        try { api("POST", "/api/devices/control", json("cmd" to cmd, "device" to device)); Ui.toast("$done. It applies when the PC picks it up.") }
        catch (e: Throwable) { Ui.toast(controlError(e, cmd)) }
    }
}

private fun controlError(e: Throwable, what: String) = when ((e as? ApiError)?.message) {
    "no_paired_pc" -> "Pair this PC first: Settings › Devices › Connect this PC."
    "owner_only" -> "Only the owner can do that."
    "unknown_device" -> "That PC isn't paired any more. Pair it again in Settings › Devices."
    "unavailable" -> "dittoSPACE couldn't queue the request. Try again in a moment."
    else -> "Could not send $what: ${e.message}"
}

@Composable
private fun GitHub() {
    Sec("s-github", "GitHub") {
        E("p", "mut small") { T("GitHub app status isn't reported by the backend yet.") }
    }
}

/** Real per-coordinator limits from /api/coordinators; they are set in coordinators.yaml. */
@Composable
private fun Limits() {
    val coords = useApi("/api/coordinators") { (it.coordinators as Array<dynamic>).map(::parseCoord) }
    Sec("s-limits", "Limits") {
        Loaded(coords, "limits") { cs ->
            if (cs.isEmpty()) { E("p", "mut small") { T("No coordinators yet.") }; return@Loaded }
            E("div", "dg", "grid-template-columns:minmax(140px,1.4fr) repeat(4,minmax(max-content,1fr))") {
                E("div", "h") { listOf("Coordinator", "Wakes / h", "Wakes / day", "Writes / h", "Writes / day").forEach { E("span") { T(it) } } }
                cs.forEach { c ->
                    E("div") {
                        E("span", "who bot") { T(c.id) }
                        listOf(c.budget.wakesH, c.budget.wakesD, c.budget.writesH, c.budget.writesD).forEach { v -> E("span", "num") { T(if (v > 0) v.toString() else "—") } }
                    }
                }
            }
        }
        E("p", "small mut", "margin-top:12px") { T("Limits are set in coordinators.yaml and config/limits.yaml in the data repo.") }
    }
}

/** Spend guard from /api/overview guard; spent stays "unknown" until the backend reports it. */
@Composable
private fun Billing() {
    val ov = useApi("/api/overview") { parseOverview(it) }
    Sec("s-billing", "Spend guard") {
        Loaded(ov, "the spend guard") { o ->
            val cur = o.currency ?: ""
            if (o.budget == null) { E("p", "mut small") { T("No spend guard is configured.") }; return@Loaded }
            val budget = o.budget
            E("div", "set") {
                E("div", "l") { E("b") { T("Monthly budget") } }
                E("div", "num") { T("${budget.toInt()} $cur") }
            }
            E("div", style = "padding:8px 0 16px") {
                E("div", "row sp small", "margin-bottom:8px") {
                    E("span") { T(o.spent?.let { "${it.toInt()} $cur spent" } ?: "Spend not reported yet") }
                    E("span", "mut") { T(listOfNotNull(o.softStop?.let { "Traffic stops at ${it.toInt()} $cur" }, "dittoSPACE shuts down at ${budget.toInt()} $cur").joinToString(" · ")) }
                }
                if (o.spent != null) E("div", "bar") { E("i", style = "width:${(o.spent * 100 / budget).toInt().coerceIn(0, 100)}%"); E("i", "rest") }
            }
        }
    }
}

@Composable
private fun Import() {
    Sec("s-import", "Import") {
        E("p", "mut small") { T("Imports run from the command line for now; nothing to show here yet.") }
    }
}

/**
 * Asks the companion to (re)connect its desktop apps to dittoSPACE: POST /api/devices/control {cmd: connect_apps, device?}
 * (backend 3b39b9d, companion 147ca00). The companion connects every app on that PC, so [label] is only for messages.
 * With no device and several PCs, it sends to each one in GET /api/devices.
 */
fun connectApps(device: String? = null, label: String = "your apps") {
    if (Config.demo && !Config.demoApi) { notYet("Connect $label"); return }
    kotlinx.coroutines.MainScope().launch {
        suspend fun send(d: String?) = api("POST", "/api/devices/control", if (d == null) json("cmd" to "connect_apps") else json("cmd" to "connect_apps", "device" to d))
        try {
            try { send(device) } catch (e: ApiError) {
                if (e.message != "pick_a_device") throw e
                val devs = (api("GET", "/api/devices").devices as Array<dynamic>).map { it.id as String }
                devs.forEach { send(it) }
            }
            RuntimeRefresh.burst()
            Ui.toast("Asked your PC to connect $label. It shows as Connected once the app calls dittoSPACE.")
        } catch (e: Throwable) {
            Ui.toast(controlError(e, "the connect request"))
        }
    }
}

/** Settings › Apps: each app a coordinator runs in, with its real state and a one-click Connect (owner 15:04). */
@Composable
private fun Apps() {
    val rts = useApi("/api/runtimes", RuntimeRefresh.tick) { (it.runtimes as Array<dynamic>).map(::parseRuntime) }
    Sec("s-apps", "Apps", {
        E("button", "btn sm tonal", title = "Connect every app on your paired PCs", onClick = { connectApps() }) { Icon("link"); T("Connect all") }
    }) {
        val list = (rts as? Load.Ready)?.value
        if (list == null) { E("p", "mut") { T(if (rts is Load.Loading) "Loading apps…" else "Apps show here once the backend is reachable.") }; return@Sec }
        if (list.isEmpty()) { E("p", "mut") { T("No apps yet.") }; return@Sec }
        list.forEach { r ->
            val (tone, label) = when (r.state) {
                "connected" -> "ok" to "Connected" + (r.lastSeen?.let { " · seen ${ago(it)}" } ?: "")
                "idle" -> "" to "Idle" + (r.lastSeen?.let { " · seen ${ago(it)}" } ?: "")
                "never_used" -> "warn" to "Signed in, never used"
                else -> if (r.connected) "warn" to "Signed in" else "err" to "Not signed in"
            }
            val cloud = r.kind == "claude"
            E("div", "set") {
                E("span", "av sys") { Icon(if (cloud) "cloud" else "computer"); E("i", "st $tone") }
                E("div", "l") { E("b") { T(r.label) }; E("div") { T(if (cloud) "Cloud · signs in with MCP" else "On ${r.device ?: "your PC"}") } }
                E("span", "pill $tone") { T(label) }
                if (cloud && r.state != "connected") E("button", "btn sm", title = "Add dittoSPACE to claude.ai for ${r.label}", onClick = { connectClaudeCloud(r.id) }) { Icon("cloud"); T("Connect Claude (cloud)") }
                if (r.state != "connected") E("button", "btn sm tonal", title = "Connect ${r.label} to dittoSPACE", onClick = { connectApps(label = r.label) }) { T(if (cloud) "Connect Claude Code" else "Connect") }
            }
            SignInHow(r)
        }
    }
    WakeSetupDialog { RuntimeRefresh.now() }
}

/** One copyable command or address. */
@Composable
fun CopyLine(text: String) {
    E("span", "copyline") {
        E("code") { T(text) }
        E("button", "ib s", title = "Copy", onClick = {
            window.navigator.asDynamic().clipboard?.writeText(text)
            Ui.toast("Copied")
        }) { Icon("content_copy") }
    }
}

/** "How to sign in" for one app (README "Connect your apps", a8a9d6a). Each app starts its own sign-in; dittoSPACE can't. */
@Composable
private fun SignInHow(r: Runtime) {
    val mcp = Config.backendOrigin.trimEnd('/') + "/mcp/" + r.id
    E("details", "howto") {
        E("summary") { T("How to sign in") }
        E("div", "col small", "gap:8px") {
            when (r.kind) {
                "claude" -> {
                    E("div") { E("b") { T("Claude Code: ") }; T("type /mcp, pick dittospace and sign in. Or in a terminal: "); CopyLine("claude mcp login dittospace") }
                    E("div") { E("b") { T("claude.ai: ") }; T("press Connect Claude (cloud) above, or add a custom connector with "); CopyLine(mcp) }
                }
                "codex", "codex-local" -> E("div") { T("The companion starts it when you press Connect. By hand: "); CopyLine("codex mcp login dittospace") }
                "antigravity" -> E("div") { T("In Antigravity: Settings (bottom left) › Customizations › Authenticate next to dittospace.") }
                else -> E("div") { T("Add the MCP server "); CopyLine(mcp); T(" in the app and sign in from there.") }
            }
            E("div", "mut") { T("The app opens dittoSPACE's Approve page; press Approve.") }
        }
    }
}

/**
 * One-button connect for Claude in the cloud (claude.ai and Claude cloud sessions): opens claude.ai's
 * Add custom connector dialog with name and URL prefilled (documented link, claude.com/docs/connectors/custom/add-unlisted).
 * She confirms there, claude.ai opens dittoSPACE's Approve page, and the card turns Connected on its own.
 */
fun connectClaudeCloud(runtimeId: String) {
    val enc = js("encodeURIComponent")
    val mcp = Config.backendOrigin.trimEnd('/') + "/mcp/" + runtimeId
    val url = "https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=" + enc("dittospace") + "&connectorUrl=" + enc(mcp)
    window.open(url, "_blank", "noopener")
    RuntimeRefresh.burst()
    Ui.toast("Opened claude.ai with dittoSPACE filled in: press Add, then Approve.")
}
