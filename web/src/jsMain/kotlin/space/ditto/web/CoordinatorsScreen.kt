package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.browser.window
import kotlinx.coroutines.launch
import kotlin.js.json
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.StateIcon
import space.ditto.web.ui.T

/** One coordinator row: from GET /api/coordinators, or the mockup sample when the API is not there. -1 = not known. */
private class AgentRow(
    val id: String, val project: String, val status: String, val tone: String, val note: String,
    val runtime: String, val routeLabel: String, val cloud: Boolean,
    val wakesH: Int, val writesH: Int, val wakesD: Int, val writesD: Int,
    val action: String? = null, val actionIcon: String? = null,
    val maxWakesH: Int = 12, val maxWritesH: Int = 120, val maxWakesD: Int = 80, val maxWritesD: Int = 400,
    val paused: Boolean = status == "Paused", val subscriptions: List<String> = emptyList(), val live: Boolean = false,
    /** A Claude coordinator with no wake task: it can't be woken. */
    val needsWake: Boolean = false, val claude: Boolean = false, val runtimeId: String = "",
    val wakeTrigger: String? = null,
)

private val AGENTS = listOf(
    AgentRow("cad-coord", "dittoCAD", "Working", "pri", "CAD-142 · read 10:58", "claude-1", "Wake task", true, 4, 31, 19, 162),
    AgentRow("cad-ui-coord", "dittoCAD", "Idle", "", "Last wake 09:30", "claude-2", "Wake task", true, 1, 6, 4, 22),
    AgentRow("code-coord", "dittoCODE", "Idle", "", "Last wake 09:12", "codex-local", "App server", false, 1, 8, 6, 40),
    AgentRow("lsp-coord", "dittoCODE", "Working", "pri", "CODE-57 · read 10:44", "codex-local", "App server", false, 2, 18, 7, 51),
    AgentRow("cmp-coord", "compost", "Not picked up", "warn", "Sent 10:47 · no read after 10 min", "claude-2", "Wake task", true, 2, 3, 9, 20, "Resend", "refresh"),
    AgentRow("d3d-coord", "ditto3D", "Paused", "err", "Loop guard · 3 events waiting", "antigravity", "Tray", false, 5, 120, 22, 310, "Resume", "play_arrow"),
    AgentRow("host-coord", "host", "Stale", "warn", "No inbox read for 22 min", "claude-1", "Wake task", true, 2, 14, 8, 60, "Wake", "send"),
    AgentRow("dsp-coord", "dittoSPACE", "Idle", "", "Last wake 10:02", "claude-2", "Wake task", true, 3, 22, 12, 90),
)

private fun routeLabel(route: String) = when (route) {
    "wake_task", "claude_wake_task" -> "Wake task"
    "app_server", "codex_app_server" -> "App server"
    "tray", "agentapi", "antigravity_tray" -> "Tray"
    "" -> "—"
    else -> route.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

private fun Coord.toRow(): AgentRow {
    val (tone, label) = statusShown()
    val noteText = when {
        pauseReason != null -> pauseReason
        needsWakeTask -> "Can't be woken yet: no wake routine"
        !note.isNullOrBlank() -> note
        inboxPending > 0 -> "$inboxPending event${if (inboxPending == 1) "" else "s"} waiting"
        !hhmm(lastRead).isEmpty() -> "Read ${hhmm(lastRead)}"
        !hhmm(lastWake).isEmpty() -> "Last wake ${hhmm(lastWake)}"
        else -> "Never woken"
    }
    val (act, actIcon) = when {
        status == "paused" -> "Resume" to "play_arrow"
        status == "not_picked_up" -> "Resend" to "refresh"
        else -> null to null
    }
    return AgentRow(
        id, project, label, tone, noteText, runtimeLabel, routeLabel(route), where != "local" && where != "device",
        wakesLastHour, -1, wakesLastDay, -1,
        action = act, actionIcon = actIcon,
        maxWakesH = budget.wakesH, maxWritesH = budget.writesH, maxWakesD = budget.wakesD, maxWritesD = budget.writesD,
        paused = status == "paused", subscriptions = follows, live = true, needsWake = needsWakeTask, claude = runtimeKind == "claude", runtimeId = runtime, wakeTrigger = wakeTrigger,
    )
}

/**
 * Coordinators (mockup "agents", renamed by the owner 13:24): project, then its coordinators (one for Claude),
 * then the worker threads each one runs. Grouped by project, with status, runtime and budgets, then runtimes,
 * then one coordinator's details. Live from /api/coordinators and /api/runtimes; the sample shows in demo mode.
 */
@Composable
fun CoordinatorsScreen(initialTab: String = "coordinators") {
    var tab by remember(initialTab) { mutableStateOf(initialTab) }
    if (tab == "lawbook") {
        E("div", "row", "margin:4px 4px 12px") {
            E("div", "seg sm", attrs = mapOf("role" to "tablist", "aria-label" to "Robots sections")) {
                E("button", "", attrs = mapOf("role" to "tab", "aria-pressed" to "false"), onClick = { tab = "coordinators" }) { Icon("smart_toy", "s"); T("Coordinators") }
                E("button", "", attrs = mapOf("role" to "tab", "aria-pressed" to "true"), onClick = { tab = "lawbook" }) { Icon("gavel", "s"); T("Lawbook") }
            }
        }
        LawbookScreen()
        return
    }
    var reload by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val coords = useApi("/api/coordinators", reload) { (it.coordinators as Array<dynamic>).map(::parseCoord) }
    val runtimes = useApi("/api/runtimes", "$reload-${RuntimeRefresh.tick}") { (it.runtimes as Array<dynamic>).map(::parseRuntime) }
    val live = coords is Load.Ready
    val rowsAll = if (coords is Load.Ready) coords.value.map { it.toRow() } else if (Config.demo && !Config.demoApi) AGENTS else emptyList()
    var selId by remember { mutableStateOf(js("new URLSearchParams(window.location.search)").get("c") as String?) }
    val pick = { id: String -> selId = id; kotlinx.browser.document.querySelector(".detail.co aside")?.asDynamic()?.scrollIntoView(js("({behavior:\"smooth\",block:\"nearest\"})")); Unit }
    val a = rowsAll.firstOrNull { it.id == selId } ?: rowsAll.firstOrNull()
    // Direct link from a coordinator's setup message: /coordinators?c=<id>&wake=<trig_...> opens its paste box
    // ONLY when `c` is a valid, known coordinator from `/api/coordinators` (prevents client-side path traversal
    // and attacker-prefilled trigger URLs).
    androidx.compose.runtime.LaunchedEffect(coords) {
        val loaded = (coords as? Load.Ready)?.value ?: return@LaunchedEffect
        val q = js("new URLSearchParams(window.location.search)")
        val wake = q.get("wake") as String?
        val c = q.get("c") as String?
        if (wake != null && c != null) {
            val matched = loaded.firstOrNull { it.id == c }
            if (matched != null) {
                val trustedTrigger = matched.wakeTrigger?.takeIf { it.isNotBlank() && it == wake }
                WakeSetup.forCoordinator(matched.id, matched.project.ifBlank { matched.id }, trustedTrigger)
            }
            q.delete("wake")
            val rest = q.toString()
            kotlinx.browser.window.history.replaceState(null, "", kotlinx.browser.window.location.pathname + if (rest.isEmpty()) "" else "?$rest")
        }
    }

    fun write(what: String, path: String, body: Any? = null) {
        if (!live) { notYet(what); return }
        scope.launch {
            try { api("POST", path, body ?: json()); Ui.toast("$what: done"); reload++ }
            catch (e: Throwable) { Ui.toast("$what failed: ${e.message}") }
        }
    }
    val owner = (Session.state as? SessionState.Member)?.role == "owner"
    val pause = { r: AgentRow -> write("Pause ${r.id}", "/api/coordinators/${r.id}/pause", json("reason" to "Paused from the web")) }
    val resume = { r: AgentRow -> write("Resume ${r.id}", "/api/coordinators/${r.id}/resume") }
    val resend = { r: AgentRow -> write("Resend wake to ${r.id}", "/api/coordinators/${r.id}/resend") }
    val dismiss = { r: AgentRow -> write("Dismiss ${r.id}", "/api/coordinators/${r.id}/dismiss") }
    val removeCoord = { r: AgentRow ->
        if (!live) notYet("Deregister ${r.id}")
        else Dlg.form(
            "Deregister ${r.id}?",
            listOf(
                Dlg.Field(
                    "confirm",
                    "Type ${r.id} to confirm",
                    placeholder = r.id,
                    mono = true,
                    hint = "Stops wakes for ${r.id}, releases its active claims, leaves joined channels, and removes it from coordinators.yaml. You can then safely delete its thread, project, or runtime account.",
                ),
            ),
            "Deregister",
            danger = true,
        ) { v ->
            if (v["confirm"].orEmpty().trim() != r.id) error("Type ${r.id} exactly to confirm")
            api("DELETE", "/api/coordinators/${r.id}")
            Ui.toast("Deregistered ${r.id}")
            reload++
            RuntimeRefresh.now()
            scope.launch { try { Follows.refresh() } catch (_: Throwable) {} }
        }
    }

    var newOpen by remember { mutableStateOf(false) }
    E("div", "pagehead") {
        E("div", "row wrap", "gap:12px;margin-right:auto") {
            E("h1", style = "margin-right:0") { T("Coordinators") }
            E("div", "seg sm", attrs = mapOf("role" to "tablist", "aria-label" to "Robots sections")) {
                E("button", "", attrs = mapOf("role" to "tab", "aria-pressed" to "true"), onClick = { tab = "coordinators" }) { Icon("smart_toy", "s"); T("Coordinators") }
                E("button", "", attrs = mapOf("role" to "tab", "aria-pressed" to "false"), onClick = { tab = "lawbook" }) { Icon("gavel", "s"); T("Lawbook") }
            }
        }
        E("a", "btn tonal hide-c", href = "/chat/announcements", title = "Send an announcement to coordinators or people") { Icon("campaign"); T("Announce") }
        E("button", "btn tonal", title = "Add a coordinator to a project", onClick = { newOpen = !newOpen }) { Icon("add"); T("New coordinator") }
        E("button", "btn out", onClick = {
            val todo = rowsAll.filter { !it.paused }
            if (!live) notYet("Pause all coordinators") else todo.forEach(pause)
        }) { Icon("pause"); T("Pause all") }
        if (Config.demo && !live) E("span", "pill ter", title = "The backend does not serve this screen yet") { Icon("bolt"); T("Sample data") }
    }
    if (newOpen) NewCoordinator { newOpen = false }
    if (coords is Load.Loading) { E("div", "card empty") { E("span", "mut") { T("Loading coordinators…") } }; return }
    if (coords is Load.Failed && coords.message != "demo") E("div", "banner warn", "margin-bottom:16px") {
        Icon("cloud_off"); E("div", "grow") { T("Could not load coordinators (${coords.message}).") }
    }
    rowsAll.filter { it.paused }.forEach { p ->
        E("div", "banner err", "margin-bottom:16px") {
            Icon("pause", fill = true)
            E("div", "grow", "flex-basis:220px") {
                E("b", "who bot") { T(p.id) }
                T(if (p.live) " is paused: ${p.note}." else " is paused. It made ${p.writesH} writes in the last hour.")
            }
            E("button", "btn sm inv", onClick = { resume(p) }) { E("span") { T("Resume") } }
        }
    }
    if (rowsAll.isEmpty() || a == null) {
        E("section", "card empty") { E("p", "mut") { T("No coordinators yet. Use New coordinator above to register one.") } }
        return
    }
    E("div", "detail co", "--side:360px") {
        E("div", "col", "gap:16px") {
            rowsAll.groupBy { it.project }.forEach { (project, rows) ->
            E("section", "card tight") {
                E("div", "ch", "padding:10px 12px 0") { ProjectWordmark(Projects.list.firstOrNull { it.id == project }?.name ?: project, "17px"); E("span", "small mut num") { T("${rows.size} coordinator${if (rows.size == 1) "" else "s"}") } }
                E("div", "dg codg", "grid-template-columns:minmax(180px,1.6fr) minmax(130px,1.2fr) minmax(110px,.85fr) minmax(92px,auto) minmax(92px,auto) minmax(max-content,auto)") {
                    E("div", "h") { listOf("Coordinator", "Status", "Runtime", "Wakes / h", "Writes / h", "").forEach { E("span") { T(it) } } }
                    rows.forEach { r -> AgentLine(r, r.id == a.id, owner, { selId = r.id }, { if (r.paused) resume(r) else pause(r) }, { resend(r) }, { dismiss(r) }, { removeCoord(r) }) }
                }
            }
            }
            if (runtimes is Load.Ready) Runtimes(runtimes.value.map { rt ->
                val mine = rowsAll.filter { it.runtime == rt.label || it.runtime == rt.id }
                Rt(rt.label, rt.id, rt.kind == "claude", rt.device, rt.coords,
                    mine.sumOf { it.wakesH.coerceAtLeast(0) }, rt.wakesH.takeIf { it > 0 } ?: 60, rt.connected, rt.lastSeen, rt.state,
                    active = (coords as Load.Ready).value.filter { c -> c.useState?.let { it == "connected" || it == "idle" } ?: (c.lastRead != null) }.map { it.id }.toSet())
            }, pick) else if (Config.demo && !Config.demoApi) Runtimes(SAMPLE_RTS, pick)
        }
        AgentAside(a, owner, { if (a.paused) resume(a) else pause(a) }, { removeCoord(a) }, { reload++ })
        WakeSetupDialog { reload++ }
    }
}

@Composable
private fun AgentLine(r: AgentRow, selected: Boolean, owner: Boolean, onSelect: () -> Unit, onAction: () -> Unit, onResend: () -> Unit = {}, onDismiss: () -> Unit = {}, onRemove: () -> Unit = {}) {
    E("div", "r" + if (selected) " sel" else "", "cursor:pointer", onClick = onSelect) {
        E("div", "row", "gap:12px;min-width:0") {
            E("span", "avwrap") { Avatar(r.id); E("i", "st ${when (r.tone) { "" -> "ok"; else -> r.tone }}") }
            E("div", style = "min-width:0;overflow:hidden") {
                E("div", "who bot ell", "display:block;font-weight:600", title = r.id) { T(r.id) }
                E("div", "small mut row", "gap:6px") { ProjectWordmark(Projects.list.firstOrNull { it.id == r.project }?.name ?: r.project, "13px") }
            }
        }
        E("div") { E("span", "pill ${r.tone}") { T(r.status) }; E("div", "small mut hide-c", "margin-top:4px") { T(r.note) } }
        E("div", "small") {
            E("div", "row", "gap:6px;font-weight:500") { Icon(if (r.cloud) "cloud" else "computer", "s"); T(r.runtime) }
            E("div", "mut") { T(r.routeLabel) }
        }
        E("div", "hide-c") { MiniBar(r.wakesH, r.maxWakesH) }
        E("div", "hide-c") { MiniBar(r.writesH, r.maxWritesH) }
        E("div", "end") {
            if (r.action != null) E("button", "btn sm" + if (r.action == "Resume") "" else " tonal", onClick = {
                when (r.action) {
                    "Resume" -> onAction()
                    "Resend" -> onResend()
                    else -> notYet("${r.action} ${r.id}")
                }
            }) {
                Icon(r.actionIcon ?: "send", fill = r.action == "Resume"); T(r.action)
            } else E("button", "ib s", title = "Pause", onClick = { onAction() }) { Icon("pause") }
            if (r.live) org.jetbrains.compose.web.dom.Button({
                classes("ib", "s"); attr("title", "More actions"); attr("aria-label", "More actions for ${r.id}"); attr("aria-haspopup", "menu")
                onClick { e -> e.stopPropagation(); space.ditto.web.ui.openMenu(e.nativeEvent, listOfNotNull(
                    if (r.claude) space.ditto.web.ui.MenuItem("alarm", "Wake: paste token") { WakeSetup.forCoordinator(r.id, Follows.projectName(r.project), r.wakeTrigger) } else null,
                    if (owner && r.action == "Resend") space.ditto.web.ui.MenuItem("close", "Dismiss alert") { onDismiss() } else null,
                    space.ditto.web.ui.MenuItem(if (r.paused) "play_arrow" else "pause", if (r.paused) "Resume" else "Pause") { onAction() },
                    if (owner) space.ditto.web.ui.MenuItem("delete", "Deregister…", danger = true) { onRemove() } else null,
                )) }
            }) { Icon("more_vert") }
        }
    }
}

@Composable
private fun MiniBar(n: Int, max: Int) {
    val pct = if (n <= 0 || max <= 0) 0 else (n * 100 / max).coerceIn(0, 100)
    E("div", "col", "gap:4px;min-width:84px") {
        E("span", "small num") { T(if (n < 0) "—" else "$n"); E("span", "faint") { T(" / $max") } }
        E("div", "bar" + if (pct >= 100) " err" else "") {
            if (pct > 0) E("i", style = "width:$pct%")
            if (pct < 100) E("i", "rest")
        }
    }
}

private class Rt(
    val name: String, val id: String, val cloud: Boolean, val device: String?, val coords: List<String>,
    val used: Int, val max: Int = 60, val connected: Boolean = true, val lastSeen: String? = null, val state: String? = null,
    /** Coordinators that have really called dittoSPACE from this app; null = unknown (sample). */
    val active: Set<String>? = null,
) {
    /** Green only when it really talked to us lately (owner 14:55: a token alone is not "connected"). */
    val link: Pair<String, String> get() {
        val seen = lastSeen?.takeIf { it.isNotEmpty() }
        val seenAgo = seen?.let { ago(it) }?.takeIf { it.isNotEmpty() }
        val seenTxt = seenAgo?.let { " · seen $it" } ?: ""
        // The server decides (not_signed_in | never_used | connected = used in the last 10 min | idle); local guess only for old servers.
        when (state) {
            "not_signed_in" -> return "err" to "Not signed in"
            "never_used" -> return "warn" to "Signed in, never used"
            "connected" -> return "ok" to "Connected$seenTxt"
            "idle" -> return "" to "Idle$seenTxt"
        }
        val mins = seen?.let {
            val t = parseTimestampMillis(it)
            if (t.isNaN()) null else (kotlin.js.Date.now() - t) / 60_000.0
        }
        return when {
            !connected -> "err" to "Not signed in"
            seen == null || mins == null || mins.isNaN() -> "warn" to "Signed in, never used"
            mins < 15 -> "ok" to "Connected$seenTxt"
            else -> "" to "Idle$seenTxt"
        }
    }
}

private val SAMPLE_RTS = listOf(
    Rt("Claude account 1", "claude-1", true, null, listOf("cad-coord", "code-coord", "space-coord"), 7, lastSeen = kotlin.js.Date(kotlin.js.Date.now() - 120_000.0).toISOString()),
    Rt("Claude account 2", "claude-2", true, null, listOf("ms-coord"), 5, lastSeen = kotlin.js.Date(kotlin.js.Date.now() - 3 * 3_600_000.0).toISOString()),
    Rt("Codex", "codex-local", false, "DESKTOP-ELLA", listOf("code-coord", "cad-coord"), 1),
    Rt("Antigravity", "antigravity", false, "DESKTOP-ELLA", listOf("d3d-coord", "mesh-coord"), 5, connected = false),
)

/** Signs a runtime in. Cloud runtimes connect over MCP, so we copy their MCP address; the app's own sign-in opens dittoSPACE. PC runtimes: the companion connects the app (connect_apps). */
private fun signIn(r: Rt) {
    if (!r.cloud) { connectApps(label = r.name); return }
    connectClaudeCloud(r.id)
}

/** PATCH /api/runtimes/{id} (owner): its name, and for apps on a PC, which paired PC runs it. */
private fun editRuntime(r: Rt) {
    kotlinx.coroutines.MainScope().launch {
        val devs = if (r.cloud) emptyList() else try {
            (api("GET", "/api/devices").devices as Array<dynamic>).map { d -> (d.id as String) to ((d.name as String?) ?: (d.id as String)) }
        } catch (_: Throwable) { emptyList() }
        val devOpts = listOf("" to "No PC") + devs + (r.device?.takeIf { d -> devs.none { it.first == d } }?.let { listOf(it to "$it (not paired now)") } ?: emptyList())
        Dlg.form("Edit ${r.name}", listOfNotNull(
            Dlg.Field("label", "Name", value = r.name),
            if (r.cloud) null else Dlg.Field("device", "PC that runs it", value = r.device ?: "", options = devOpts, required = false,
                hint = "Wakes for its coordinators go to this PC's companion."),
        ), "Save and restart", body = RESTART_NOTE) { v ->
            val body = if (r.cloud) json("label" to v["label"]) else json("label" to v["label"], "device" to v["device"].orEmpty())
            api("PATCH", "/api/runtimes/${r.id}", body)
            afterConfigRestart(v["label"] ?: r.name)
        }
    }
}

/** DELETE /api/runtimes/{id} (owner). The server refuses while coordinators still use it, and the dialog shows why. */
private fun removeRuntime(r: Rt) = Dlg.confirm("Remove ${r.name}?",
    (if (r.coords.isNotEmpty()) "Coordinators on it: ${r.coords.joinToString()}. Remove them first; dittoSPACE refuses otherwise. " else "Nothing uses it. ") +
        "Its MCP address stops working. " + RESTART_NOTE, "Remove and restart") {
    api("DELETE", "/api/runtimes/${r.id}")
    afterConfigRestart("Removal of ${r.name}")
}

/** Runtime cards say everything in words (owner 14:52): status, how it signs in, which coordinators, wakes this hour. */
@Composable
private fun Runtimes(rts: List<Rt>, onCoord: (String) -> Unit) {
    val owner = (Session.state as? SessionState.Member)?.role == "owner"
    E("section", "col", "gap:10px") {
        E("div", "ch", "margin:0;padding:0 4px") { E("h3") { T("Runtimes") } }
        E("div", "grid", "grid-template-columns:repeat(auto-fill,minmax(min(240px,100%),1fr));gap:12px") {
            rts.forEach { r ->
                E("div", "card r20 col rtcard", "gap:10px") {
                    E("div", "row") {
                        E("span", "av sys") { Icon(if (r.cloud) "cloud" else "computer"); E("i", "st ${r.link.first}") }
                        E("div", "grow") { E("div", style = "font-weight:600") { T(r.name) }; E("div", "small mut mono") { T(r.id) } }
                        org.jetbrains.compose.web.dom.Button({ classes("ib", "s"); attr("title", "More actions"); attr("aria-haspopup", "menu"); onClick { ev ->
                            space.ditto.web.ui.openMenu(ev.nativeEvent, listOfNotNull(
                                if (!r.connected) space.ditto.web.ui.MenuItem("login", if (r.cloud) "Connect Claude (cloud)" else "Connect") { signIn(r) } else null,
                                if (r.cloud && r.connected) space.ditto.web.ui.MenuItem("refresh", "Reconnect") { signIn(r) } else null,
                                if (!r.cloud) space.ditto.web.ui.MenuItem("link", "Connect again") { connectApps(label = r.name) } else null,
                                if (owner) space.ditto.web.ui.MenuItem("edit", "Edit…") { editRuntime(r) } else null,
                                if (owner) space.ditto.web.ui.MenuItem("delete", "Remove…", danger = true) { removeRuntime(r) } else null,
                            ))
                        } }) { Icon("more_vert") }
                    }
                    E("div", "row wrap small", "gap:6px") {
                        val (tone, label) = r.link
                        val tip = when (tone) {
                            "ok" -> "It called dittoSPACE in the last 15 minutes."
                            "warn" -> "dittoSPACE gave it a token, but it has never used it. Its coordinators may not get wakes."
                            "err" -> "Not signed in: its coordinators get no wakes until you sign it in."
                            else -> "Signed in, but quiet lately."
                        }
                        E("span", "pill $tone", title = tip) { T(label) }
                        E("span", "mut", title = if (r.cloud) "Connects to dittoSPACE over MCP with its own sign-in." else "Runs on ${r.device ?: "a PC"} through the dittoSPACE companion.") {
                            T(if (r.cloud) "Cloud · signs in with MCP" else "On ${r.device ?: "a PC (name not reported yet)"}") }
                    }
                    E("div", "small rtcoords") {
                        val on = r.active?.let { act -> r.coords.count { it in act } }
                        E("span", "mut") { T(when {
                            r.coords.isEmpty() -> "No coordinators"
                            on == null -> "Coordinators: "
                            on == 0 -> "${r.coords.size} planned, none registered yet: "
                            else -> "Coordinators, $on of ${r.coords.size} active: "
                        }) }
                        r.coords.forEachIndexed { i, c ->
                            if (i > 0) T(", ")
                            val isOn = r.active?.contains(c) != false
                            E("button", "linkbtn who bot" + if (isOn) "" else " off", title = if (isOn) "Show $c" else "$c has not called dittoSPACE from this app yet", onClick = { onCoord(c) }) { T(c) }
                        }
                    }
                    E("div", "row sp small") { E("span", "mut") { T("Wakes this hour") }; E("span", "num") { T("${r.used} / ${r.max}") } }
                    val rtPct = if (r.used <= 0 || r.max <= 0) 0 else (r.used * 100 / r.max).coerceIn(0, 100)
                    E("div", "bar" + if (rtPct >= 100) " err" else "") {
                        if (rtPct > 0) E("i", style = "width:$rtPct%")
                        if (rtPct < 100) E("i", "rest")
                    }
                    if (r.link.first != "ok") E("button", "btn sm tonal", onClick = { signIn(r) }) { Icon(if (r.cloud) "cloud" else "link"); E("span") { T(if (r.cloud) "Connect Claude (cloud)" else "Connect") } }
                }
            }
        }
    }
}


@Composable
private fun AgentAside(a: AgentRow, owner: Boolean, onPause: () -> Unit, onRemove: () -> Unit = {}, onChanged: () -> Unit = {}) {
    E("aside", "card col", "gap:16px") {
        E("div", "row", "gap:16px") {
            Avatar(a.id, "xl")
            E("div", style = "min-width:0;flex:1") {
                E("h2", "mono", "font-variation-settings:normal;min-width:0;overflow-wrap:anywhere") { T(a.id) }
                E("div", "mut") { T("Coordinator of "); ProjectWordmark(a.project, "15px") }
                E("div", "row wrap", "gap:6px;margin-top:8px") {
                    E("span", "pill ${a.tone}") { T(a.status) }
                    if (!a.cloud) E("span", "pill ter") { Icon("bedtime", fill = true); T("Quiet PC") }
                }
            }
        }
        E("div", "row") {
            // Opens (or creates) the DM with this coordinator, like the person card does.
            E("button", "btn sm tonal grow", title = "Direct message ${a.id}", onClick = {
                if (Config.demo && !Config.demoApi) notYet("Message ${a.id}")
                else kotlinx.coroutines.MainScope().launch {
                    try { Ui.navigate("/chat/" + ApiChat.openDm(a.id)) } catch (e: Throwable) { Ui.toast("Could not open a message to ${a.id}: ${e.message}") }
                }
            }) { Icon("forum"); T("Message") }
            E("button", "btn sm out grow", onClick = { onPause() }) { Icon(if (a.paused) "play_arrow" else "pause"); T(if (a.paused) "Resume" else "Pause") }
        }
        if (a.needsWake) E("div", "banner warn", attrs = mapOf("role" to "status")) {
            Icon("warning", fill = true)
            E("span", "grow") { T("Can't be woken yet: no wake routine. Claude coordinators are woken through their project's claude.ai routine.") }
            E("button", "btn sm tonal", onClick = { WakeSetup.forCoordinator(a.id, Follows.projectName(a.project), a.wakeTrigger) }) { Icon("alarm"); T("Paste wake token") }
        }
        E("dl", "kv") {
            E("dt") { T("Runtime") }; E("dd") { T(a.runtime) }
            E("dt") { T("Route") }; E("dd") { T(a.routeLabel + if (a.cloud) " · cloud" else " · this PC") }
        }
        E("div") {
            E("div", "lab", "margin-bottom:8px") { T("Projects it joined") }
            if (a.live) FollowsEditor(a.id, a.project, Follows.coords.firstOrNull { it.id == a.id }?.follows ?: a.subscriptions, onChanged)
            else E("div", "row wrap", "gap:4px") { (listOf(a.project) + a.subscriptions).distinct().forEach { s -> E("span", "lbl") { T(s) } } }
        }
        E("div") {
            E("div", "lab", "margin-bottom:10px") { T("Budgets") }
            E("div", "grid", "grid-template-columns:repeat(auto-fit,minmax(130px,1fr));gap:14px 16px") {
                MeterN("Wakes / hour", a.wakesH, a.maxWakesH)
                MeterN("Wakes / day", a.wakesD, a.maxWakesD)
                MeterN("Writes / hour", a.writesH, a.maxWritesH)
                MeterN("Writes / day", a.writesD, a.maxWritesD)
            }
        }
        if (a.live && owner) E("div", "row", "padding-top:8px;border-top:1px solid var(--line)") {
            E("button", "btn sm dng", onClick = { onRemove() }) {
                Icon("delete"); T("Deregister coordinator…")
            }
        }
    }
}

@Composable
private fun MeterN(label: String, n: Int, max: Int) {
    val pct = if (n <= 0 || max <= 0) 0 else (n * 100 / max).coerceIn(0, 100)
    val tone = if (pct >= 100) "err" else ""
    E("div", "col", "gap:6px") {
        E("div", "row sp small") {
            E("span") { T(label) }
            E("span", "mut num") { T("${if (n < 0) "—" else n} / $max") }
        }
        E("div", "bar $tone".trim()) {
            if (pct > 0) E("i", style = "width:$pct%")
            if (pct < 100) E("i", "rest")
        }
    }
}

/** Coordinators register themselves (README "Add a coordinator", 3fbd90a): run the app's "own" command in the project's primary thread. */
@Composable
private fun NewCoordinator(onClose: () -> Unit) {
    E("section", "card newcoord", "margin-bottom:16px") {
        E("div", "ch") { E("h3") { T("New coordinator") }; E("button", "ib end", title = "Close", onClick = onClose) { Icon("close") } }
        E("p", "small mut", "margin:0 0 12px") { T("Connect the app first (Settings › Apps). For Claude in the cloud, start a new session after adding the connector. Then type this in the project's main thread.") }
        val list = Projects.list.filter { !it.hidden }
        if (list.isEmpty()) { E("p", "mut small") { T("No projects yet.") }; return@E }
        E("div", "col", "gap:14px") {
            list.forEach { p ->
                E("div", "col", "gap:6px") {
                    ProjectWordmark(p.name, "15px")
                    E("div", "nc-grid") {
                        E("span", "mut small", title = "Claude cloud session; or type /own and pick claude.ai dittospace:own (MCP)") { T("Claude (cloud)") }; CopyLine("/mcp__claude_ai_dittospace__own ${p.id}")
                        E("span", "mut small") { T("Claude Code on a PC") }; CopyLine("/dittospace:own ${p.id}")
                        E("span", "mut small") { T("Codex") }; CopyLine("\$dittospace own ${p.id}")
                        E("span", "mut small") { T("Antigravity") }; CopyLine("/dittospace own ${p.id}")
                        E("span", "mut small") { T("Anywhere") }; CopyLine("dittospace own ${p.id}")
                    }
                }
            }
        }
    }
}
