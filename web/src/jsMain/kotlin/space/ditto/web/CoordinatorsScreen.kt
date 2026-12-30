package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.browser.window
import kotlinx.coroutines.launch
import kotlin.js.json
import org.jetbrains.compose.web.dom.Button
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.StateIcon
import space.ditto.web.ui.T
import space.ditto.web.ui.openMenu

/** One coordinator row: from GET /api/coordinators, or the mockup sample when the API is not there. -1 = not known. */
private class AgentRow(
    val id: String, val project: String, val status: String, val tone: String, val note: String,
    val runtime: String, val routeLabel: String, val cloud: Boolean,
    val wakesH: Int, val wakesD: Int,
    val action: String? = null, val actionIcon: String? = null,
    val paused: Boolean = status == "Paused", val subscriptions: List<String> = emptyList(), val live: Boolean = false,
    val claude: Boolean = false, val runtimeId: String = "",
    val wakeTrigger: String? = null,
    val wakeState: String? = null, val wakeProblem: String? = null, val wakeConfirmed: String? = null, val wakePrompt: String? = null,
    val wakePromptVersion: String? = null, val wakePromptAt: String? = null, val wakeTarget: String? = null,
    val wakeLook: String? = null, val wakeFix: String? = null, val wakeProblemRaw: String? = null, val oldTaskWakes: Boolean = false,
    val changes: String? = null, val posts: String? = null,
) {
    val promptTrouble: Boolean get() = wakePrompt == "old" || wakePrompt == "unknown" || (claude && wakeTarget == "unknown")
    /** "Prompt f5ef4e3 · reported 10:47". */
    val promptNote: String? get() = when (wakePrompt) {
        "current" -> "Prompt ${wakePromptVersion.orEmpty().take(7)} · reported ${hhmm(wakePromptAt)}"
        "old" -> "Old prompt ${wakePromptVersion.orEmpty().take(7)} · reported ${hhmm(wakePromptAt)}"
        "unknown" -> "Prompt unknown"
        else -> null
    }
    /** A new token is all it needs; the paste box has the link to its task. */
    val needsToken: Boolean get() = wakeFix == "token"
    val wakeTrouble: Boolean get() = wakeState in setOf("no_token", "refused", "on_thread", "failed", "wrapped")
}

private val AGENTS = listOf(
    AgentRow("cad-coord", "Example CAD", "Working", "pri", "CAD-142 · read 10:58", "claude-1", "Wake task", true, 4, 19),
    AgentRow("cad-ui-coord", "Example CAD", "Idle", "", "Last wake 09:30", "claude-2", "Wake task", true, 1, 4),
    AgentRow("code-coord", "Example IDE", "Idle", "", "Last wake 09:12", "codex-local", "App server", false, 1, 6),
    AgentRow("lsp-coord", "Example IDE", "Working", "pri", "CODE-57 · read 10:44", "codex-local", "App server", false, 2, 7),
    AgentRow("cmp-coord", "Example UI", "Not picked up", "warn", "Sent 10:47 · no read after 10 min", "claude-2", "Wake task", true, 2, 9, "Resend", "refresh"),
    AgentRow("d3d-coord", "Example 3D", "Paused", "err", "Loop guard · 3 events waiting", "antigravity", "Tray", false, 5, 22, "Resume", "play_arrow"),
    AgentRow("host-coord", "host", "Stale", "warn", "No inbox read for 22 min", "claude-1", "Wake task", true, 2, 8, "Wake", "send"),
    AgentRow("dsp-coord", "Example Web", "Idle", "", "Last wake 10:02", "claude-2", "Wake task", true, 3, 12),
)

/** Its thread runs in the vendor's cloud, and a member's PC sends the wakes. */
private const val CLOUD_THREAD = "Cloud thread"

private fun routeLabel(route: String) = when (route) {
    "wake_task", "claude_wake_task", "claude-wake-task" -> "Wake task"
    "app_server", "codex_app_server", "codex-app-server" -> "App server"
    "tray", "agentapi", "antigravity_tray", "antigravity-sidecar" -> "Tray"
    "codex-cloud", "antigravity-cloud" -> CLOUD_THREAD
    "" -> "—"
    else -> route.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

private fun ofLimit(used: Int, limit: Int): String? = if (used < 0 || limit < 0) null else "$used of $limit"

private fun Coord.toRow(): AgentRow {
    val (tone, label) = statusShown()
    val noteText = when {
        pauseReason != null -> pauseReason
        limitStop != null -> "${hhmm(limitStopAt)} ${limitStop.replaceFirstChar { it.uppercase() }}"
        wakeBroken -> wakeCause(wakeState, wakeFix, wakeProblem, wakeTrigger, oldTaskWakes) ?: "Its wakes need a repair"
        !note.isNullOrBlank() -> note
        inboxPending > 0 -> "$inboxPending event${if (inboxPending == 1) "" else "s"} waiting"
        !hhmm(lastRead).isEmpty() -> "Read ${hhmm(lastRead)}"
        !hhmm(lastWake).isEmpty() -> "Last wake ${hhmm(lastWake)}"
        !hhmm(lastSeen).isEmpty() -> "Last used ${hhmm(lastSeen)}"
        else -> "No wakes recorded"
    }
    val (act, actIcon) = when {
        status == "paused" -> "Resume" to "play_arrow"
        status == "not_picked_up" && !wakeBroken -> "Resend" to "refresh"
        else -> null to null
    }
    return AgentRow(
        id, project, label, tone, noteText, runtimeLabel, routeLabel(route), runtimeKind == "claude" || route.endsWith("-cloud"),
        wakesLastHour, wakesLastDay,
        action = act, actionIcon = actIcon,
        paused = status == "paused", subscriptions = follows, live = true, claude = runtimeKind == "claude", runtimeId = runtime, wakeTrigger = wakeTrigger,
        wakeState = wakeState, wakeProblem = wakeProblem, wakeConfirmed = wakeConfirmed, wakePrompt = wakePrompt,
        wakePromptVersion = wakePromptVersion, wakePromptAt = wakePromptAt, wakeTarget = wakeTarget, wakeLook = wakeLook,
        wakeFix = wakeFix, wakeProblemRaw = wakeProblemRaw, oldTaskWakes = oldTaskWakes,
        changes = ofLimit(changesLastHour, changesPerHour), posts = ofLimit(postsLastHour, postsPerHour),
    )
}

/** Coordinators or the lawbook, beside the page's title. */
@Composable
private fun RobotTabs(tab: String, onPick: (String) -> Unit) {
    E("div", "seg viewseg", attrs = mapOf("role" to "tablist", "aria-label" to "Robots sections")) {
        listOf(Triple("coordinators", "smart_toy", "Coordinators"), Triple("lawbook", "gavel", "Lawbook")).forEach { (id, icon, label) ->
            E("button", attrs = mapOf("role" to "tab", "aria-pressed" to (id == tab).toString()), onClick = { onPick(id) }) { Icon(icon, "s"); T(label) }
        }
    }
}

/**
 * Coordinators (mockup "agents"): project, then its coordinators (one for Claude),
 * then the worker threads each one runs. Grouped by project, with status, runtime and budgets, then runtimes,
 * then one coordinator's details. Live from /api/coordinators and /api/runtimes; the sample shows in demo mode.
 */
@Composable
fun CoordinatorsScreen(initialTab: String = "coordinators") {
    var tab by remember(initialTab) { mutableStateOf(initialTab) }
    if (tab == "lawbook") {
        LawbookScreen { RobotTabs(tab) { tab = it } }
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
    val a = rowsAll.firstOrNull { it.id == selId }

    DisposableEffect(selId) {
        if (selId == null) {
            onDispose { }
        } else {
            val onDown: (org.w3c.dom.events.Event) -> Unit = { ev ->
                val el = ev.target as? org.w3c.dom.Element
                if (el != null &&
                    el.closest(".detail.co aside, .detail.co .dg > .r, .pop, .itemmodal, .itemscrim, .menuscrim") == null
                ) {
                    selId = null
                }
            }
            val onKey: (org.w3c.dom.events.Event) -> Unit = { ev ->
                if ((ev as? org.w3c.dom.events.KeyboardEvent)?.key == "Escape" &&
                    Ui.popMenu == null && Dlg.cur == null && !Ui.palette
                ) {
                    selId = null
                }
            }
            kotlinx.browser.document.addEventListener("pointerdown", onDown, true)
            window.addEventListener("keydown", onKey)
            onDispose {
                kotlinx.browser.document.removeEventListener("pointerdown", onDown, true)
                window.removeEventListener("keydown", onKey)
            }
        }
    }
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
            if (matched != null && Permissions.can("ROBOTS_WAKE_WRITE")) {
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
    val canManage = Permissions.can("ROBOTS_MANAGE")
    val canWakeWrite = Permissions.can("ROBOTS_WAKE_WRITE")
    val canDmRobot = Permissions.can("CHAT_DM_ROBOT")
    val canAnnounce = Permissions.can("ANNOUNCEMENTS_SEND")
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
    var pauseFilter by remember { mutableStateOf("all") } // "all" | "active" | "paused"
    var wakeFilter by remember { mutableStateOf("") } // "" | "attention" | wakeShown label
    var runtimeFilter by remember { mutableStateOf("") } // "" | runtime label
    E("div", "pagehead") {
        E("div", "row wrap", "gap:12px;margin-right:auto") {
            RobotTabs(tab) { tab = it }
        }
        if (canAnnounce) E("a", "btn hide-c", href = "/chat/announcements", title = "Send an announcement to coordinators or people") { Icon("campaign"); T("Announce") }
        if (canManage) E("button", "btn tonal", title = "Add a coordinator to a project", onClick = { newOpen = !newOpen }) { Icon("add"); T("New coordinator") }
        if (canManage) E("button", "btn out", onClick = {
            val todo = rowsAll.filter { !it.paused }
            if (!live) notYet("Pause all coordinators") else todo.forEach(pause)
        }) { Icon("pause"); T("Pause all") }
        if (Config.demo && !live) E("span", "pill ter", title = "The backend does not serve this screen yet") { Icon("bolt"); T("Sample data") }
    }
    if (canManage && newOpen) NewCoordinator { newOpen = false }
    if (coords is Load.Loading) { E("div", "card empty") { E("span", "mut") { T("Loading coordinators…") } }; return }
    if (coords is Load.Failed && coords.message != "demo") E("div", "banner warn", "margin-bottom:16px") {
        Icon("cloud_off"); E("div", "grow") { T("Could not load coordinators (${coords.message}).") }
    }
    if (rowsAll.isEmpty()) {
        E("section", "card empty") { E("p", "mut") { T("No coordinators yet. Use New coordinator above to register one.") } }
        return
    }
    WakeSummary(rowsAll.filter { it.live && !it.paused }, pick)
    val pausedCount = rowsAll.count { it.paused }
    val activeCount = rowsAll.size - pausedCount
    val attentionCount = rowsAll.count { it.wakeTrouble || it.promptTrouble }
    val wakeCounts = rowsAll.groupingBy { wakeShown(it.wakeState).second }.eachCount()
    val runtimeCounts = rowsAll.map { it.runtime.ifBlank { "Unknown" } }.groupingBy { it }.eachCount()
    val filtered = rowsAll.filter { r ->
        val okPause = when (pauseFilter) {
            "active" -> !r.paused
            "paused" -> r.paused
            else -> true
        }
        val okWake = when (wakeFilter) {
            "" -> true
            "attention" -> r.wakeTrouble || r.promptTrouble
            else -> wakeShown(r.wakeState).second == wakeFilter
        }
        val okRuntime = runtimeFilter.isEmpty() || r.runtime.ifBlank { "Unknown" } == runtimeFilter
        okPause && okWake && okRuntime
    }
    val hasFilter = pauseFilter != "all" || wakeFilter.isNotEmpty() || runtimeFilter.isNotEmpty()

    E("div", "detail co" + if (a == null) " no-aside" else "", "--side:360px") {
        E("div", "col", "gap:16px") {
            if (runtimes is Load.Ready) Runtimes(runtimes.value.map { rt ->
                val mine = rowsAll.filter { it.runtime == rt.label || it.runtime == rt.id }
                Rt(rt.label, rt.id, rt.kind == "claude", rt.device, rt.coords,
                    if (mine.any { it.wakesH < 0 }) null else mine.sumOf { it.wakesH }, rt.lastSeen, rt.state)
            }, pick) else if (Config.demo && !Config.demoApi) Runtimes(SAMPLE_RTS, pick)

            E("div", "row wrap co-filters", "gap:8px;align-items:center") {
                E("div", "seg sm", attrs = mapOf("role" to "group", "aria-label" to "Filter by paused state")) {
                    listOf(
                        Triple("all", "All", rowsAll.size),
                        Triple("active", "Active", activeCount),
                        Triple("paused", "Paused", pausedCount),
                    ).forEach { (key, label, n) ->
                        E("button", attrs = mapOf("type" to "button", "aria-pressed" to (pauseFilter == key).toString()), onClick = { pauseFilter = key }) {
                            T("$label ")
                            E("b", "num") { T(n.toString()) }
                        }
                    }
                }
                Button({
                    classes("chip")
                    attr("type", "button")
                    attr("aria-haspopup", "menu")
                    attr("aria-pressed", wakeFilter.isNotEmpty().toString())
                    onClick { ev ->
                        val items = buildList {
                            add(MenuItem("", "All wake statuses", hint = rowsAll.size.toString(), checked = wakeFilter.isEmpty()) { wakeFilter = "" })
                            if (attentionCount > 0) {
                                add(MenuItem("warning", "Needs attention", hint = attentionCount.toString(), checked = wakeFilter == "attention") { wakeFilter = "attention" })
                            }
                            wakeCounts.entries.sortedBy { it.key.lowercase() }.forEach { (label, n) ->
                                add(MenuItem("", label, hint = n.toString(), checked = wakeFilter == label) { wakeFilter = label })
                            }
                        }
                        openMenu(ev.nativeEvent, items)
                    }
                }) {
                    Icon(if (wakeFilter.isNotEmpty()) "check" else "alarm")
                    T(
                        when (wakeFilter) {
                            "" -> "Wake status"
                            "attention" -> "Wake: Needs attention"
                            else -> "Wake: $wakeFilter"
                        },
                    )
                    Icon("expand_more")
                }
                Button({
                    classes("chip")
                    attr("type", "button")
                    attr("aria-haspopup", "menu")
                    attr("aria-pressed", runtimeFilter.isNotEmpty().toString())
                    onClick { ev ->
                        val items = buildList {
                            add(MenuItem("", "All runtimes", hint = rowsAll.size.toString(), checked = runtimeFilter.isEmpty()) { runtimeFilter = "" })
                            runtimeCounts.entries.sortedBy { it.key.lowercase() }.forEach { (rtName, n) ->
                                add(MenuItem("", rtName, hint = n.toString(), checked = runtimeFilter == rtName) { runtimeFilter = rtName })
                            }
                        }
                        openMenu(ev.nativeEvent, items)
                    }
                }) {
                    Icon(if (runtimeFilter.isNotEmpty()) "check" else "computer")
                    T(if (runtimeFilter.isEmpty()) "Runtime" else "Runtime: $runtimeFilter")
                    Icon("expand_more")
                }
                if (hasFilter) {
                    E("button", "btn sm txt", attrs = mapOf("type" to "button"), onClick = {
                        pauseFilter = "all"; wakeFilter = ""; runtimeFilter = ""
                    }) { Icon("close", "s"); T("Clear") }
                }
            }

            if (filtered.isEmpty()) {
                E("section", "card empty") {
                    E("p", "mut") { T("No coordinators match this filter.") }
                    E("button", "btn sm tonal", "margin-top:8px", attrs = mapOf("type" to "button"), onClick = {
                        pauseFilter = "all"; wakeFilter = ""; runtimeFilter = ""
                    }) { T("Clear filters") }
                }
            } else {
                filtered.groupBy { it.project }.forEach { (project, rows) ->
                E("section", "card tight") {
                    E("div", "ch codgh") { ProjectMark(Projects.list.firstOrNull { it.id == project }?.name ?: project, "sm", project); E("h3") { T(Projects.list.firstOrNull { it.id == project }?.name ?: project) }; E("span", "small mut num") { T("${rows.size} coordinator${if (rows.size == 1) "" else "s"}") } }
                    E("div", "dg codg", "grid-template-columns:minmax(180px,1.6fr) minmax(130px,1.2fr) minmax(110px,.85fr) minmax(130px,1fr) 108px") {
                        E("div", "h") { listOf("Coordinator", "Status", "Runtime", "Wakes", "").forEach { E("span") { T(it) } } }
                        rows.forEach { r -> AgentLine(r, r.id == a?.id, canManage, canWakeWrite, canDmRobot, { selId = r.id }, { if (r.paused) resume(r) else pause(r) }, { resend(r) }, { dismiss(r) }, { removeCoord(r) }, { pick(r.id) }) }
                    }
                }
                }
            }
        }
        a?.let { AgentAside(it, canManage, canDmRobot, { if (it.paused) resume(it) else pause(it) }, { removeCoord(it) }, { reload++ }) }
        WakeSetupDialog { reload++ }
    }
}

@Composable
private fun AgentLine(r: AgentRow, selected: Boolean, canManage: Boolean, canWakeWrite: Boolean, canDmRobot: Boolean, onSelect: () -> Unit, onAction: () -> Unit, onResend: () -> Unit = {}, onDismiss: () -> Unit = {}, onRemove: () -> Unit = {}, onShow: () -> Unit = {}) {
    fun fixWakes() = if (r.needsToken) WakeSetup.forCoordinator(r.id, Follows.projectName(r.project), r.wakeTrigger) else onShow()
    fun rowActions() = listOfNotNull(
        if (canDmRobot) MenuItem("forum", "Message") { messageCoordinator(r.id) } else null,
        if (canManage && r.action == "Resend") MenuItem(r.actionIcon ?: "send", "Resend wake") { onResend() } else null,
        // Without a token, "Wake: paste token" below is the repair.
        if (canWakeWrite && (r.wakeTrouble || r.promptTrouble) && !(r.needsToken && r.claude)) MenuItem("alarm", "Fix wakes") { fixWakes() } else null,
        if (canWakeWrite && r.claude) MenuItem("alarm", "Wake: paste token") { WakeSetup.forCoordinator(r.id, Follows.projectName(r.project), r.wakeTrigger) } else null,
        if (canManage && r.action == "Resend") MenuItem("close", "Dismiss alert") { onDismiss() } else null,
        if (canManage) MenuItem(if (r.paused) "play_arrow" else "pause", if (r.paused) "Resume" else "Pause") { onAction() } else null,
        if (canManage) MenuItem("delete", "Deregister…", danger = true) { onRemove() } else null,
    )
    E("div", "r" + if (selected) " sel" else "", "cursor:pointer", onClick = onSelect, menu = if (r.live && rowActions().isNotEmpty()) ::rowActions else null) {
        E("div", "row", "gap:12px;min-width:0") {
            Avatar(r.id)
            E("div", "who bot ell", "display:block;font-weight:600", title = r.id) { T(r.id) }
        }
        E("div") { E("span", "pill ${r.tone}") { T(r.status) }; E("div", "sub hide-c", "margin-top:2px") { T(r.note) } }
        E("div") {
            E("div", "row", "gap:6px") { Icon(if (r.cloud) "cloud" else "computer", "s"); T(r.runtime) }
            E("div", "sub") { T(r.routeLabel) }
        }
        E("div") {
            val (tone, label) = wakeShown(r.wakeState)
            E("span", "pill $tone") { T(label) }
            hhmm(r.wakeConfirmed).takeIf { it.isNotEmpty() }?.let { E("div", "sub", "margin-top:2px") { T("Confirmed $it") } }
            r.promptNote?.let { E("div", "sub") { T(it) } }
            if (canWakeWrite && r.live && (r.wakeTrouble || r.promptTrouble)) E("button", "btn sm tonal", "margin-top:6px", title = "Fix the wakes of ${r.id}", onClick = { fixWakes() }) { Icon("alarm", "s"); T("Fix") }
        }
        E("div", "end") {
            when (r.action) {
                "Resume" -> if (canManage) E("button", "btn sm", onClick = { onAction() }) { Icon(r.actionIcon ?: "play_arrow"); T(r.action) }
                "Resend" -> if (canManage) E("button", "btn sm tonal", onClick = { onResend() }) { Icon(r.actionIcon ?: "refresh"); T(r.action) }
                null -> if (canManage) E("button", "ib", title = "Pause", onClick = { onAction() }) { Icon("pause") }
                else -> if (canManage) E("button", "btn sm tonal", onClick = { notYet("${r.action} ${r.id}") }) { Icon(r.actionIcon ?: "send"); T(r.action) }
            }
        }
    }
}

/** A count from the server; negative = the server doesn't know. */
private fun count(n: Int): String = if (n < 0) "Not known" else "$n"

private class Rt(
    val name: String, val id: String, val cloud: Boolean, val device: String?, val coords: List<String>,
    /** Wakes of its coordinators in the last hour; null = not known. */
    val used: Int?, val lastSeen: String? = null, val state: String? = null,
) {
    val link: Pair<String, String> get() = useShown(state, lastSeen)
}

private val SAMPLE_RTS = listOf(
    Rt("Claude account 1", "claude-1", true, null, listOf("cad-coord", "code-coord", "space-coord"), 7, state = "connected", lastSeen = kotlin.js.Date(kotlin.js.Date.now() - 120_000.0).toISOString()),
    Rt("Claude account 2", "claude-2", true, null, listOf("ms-coord"), 5, state = "idle", lastSeen = kotlin.js.Date(kotlin.js.Date.now() - 3 * 3_600_000.0).toISOString()),
    Rt("Codex", "codex-local", false, "DESKTOP-ALEX", listOf("code-coord", "cad-coord"), 1),
    Rt("Antigravity", "antigravity", false, "DESKTOP-ALEX", listOf("d3d-coord", "mesh-coord"), 5, state = "not_signed_in"),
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

/** Runtime cards say everything in words: status, how it signs in, which coordinators, wakes this hour. */
@Composable
private fun Runtimes(rts: List<Rt>, onCoord: (String) -> Unit) {
    val canManage = Permissions.can("ROBOTS_MANAGE")
    E("section", "col", "gap:10px") {
        E("div", "ch", "margin:4px 0 0;padding:0 4px") { E("h3") { T("Runtimes") } }
        E("div", "grid", "grid-template-columns:repeat(auto-fill,minmax(min(240px,100%),1fr));gap:12px") {
            rts.forEach { r ->
                fun cardActions() = listOfNotNull(
                    if (canManage && r.cloud) MenuItem("refresh", "Reconnect") { signIn(r) } else null,
                    if (canManage && !r.cloud) MenuItem("link", "Connect again") { connectApps(label = r.name) } else null,
                    if (canManage) MenuItem("edit", "Edit…") { editRuntime(r) } else null,
                    if (canManage) MenuItem("delete", "Remove…", danger = true) { removeRuntime(r) } else null,
                )
                E("div", "card r20 col rtcard", "gap:10px", attrs = mapOf("tabindex" to "0"), menu = if (canManage) ::cardActions else null) {
                    E("div", "row") {
                        E("span", "av sys") { Icon(if (r.cloud) "cloud" else "computer") }
                        E("div", "grow") { E("div", style = "font-weight:600") { T(r.name) }; E("div", "small mut mono") { T(r.id) } }
                    }
                    E("div", "row wrap small", "gap:6px") {
                        val (tone, label) = r.link
                        val tip = when (tone) {
                            "ok" -> "It called dittoSPACE in the last 10 minutes."
                            "err" -> "Not signed in: its coordinators get no wakes until you sign it in."
                            else -> if (r.state == null) "No call from this app has been recorded yet." else "It has not called dittoSPACE in the last 10 minutes."
                        }
                        E("span", "pill $tone", title = tip) { T(label) }
                        E("span", "mut", title = if (r.cloud) "Connects to dittoSPACE over MCP with its own sign-in." else "Runs on ${r.device ?: "a PC"} through the dittoSPACE companion.") {
                            T(if (r.cloud) "Cloud · signs in with MCP" else "On ${r.device ?: "a PC (name not reported yet)"}") }
                    }
                    E("div", "small rtcoords") {
                        E("span", "mut") { T(if (r.coords.isEmpty()) "No coordinators" else "${r.coords.size} coordinator${if (r.coords.size == 1) "" else "s"}: ") }
                        r.coords.forEachIndexed { i, c ->
                            if (i > 0) T(", ")
                            E("button", "linkbtn who bot", title = "Show $c", onClick = { onCoord(c) }) { T(c) }
                        }
                    }
                    E("div", "row sp small") { E("span", "mut") { T("Wakes in the last hour") }; E("span", "num") { T(count(r.used ?: -1)) } }
                    if (canManage && r.link.first != "ok") E("button", "btn sm tonal", onClick = { signIn(r) }) { Icon(if (r.cloud) "cloud" else "link"); E("span") { T(if (r.cloud) "Connect Claude (cloud)" else "Connect") } }
                }
            }
        }
    }
}


/** Opens (or creates) the DM with this coordinator, like the person card does. */
private fun messageCoordinator(id: String) {
    if (Config.demo && !Config.demoApi) { notYet("Message $id"); return }
    kotlinx.coroutines.MainScope().launch {
        try { Ui.navigate("/chat/" + ApiChat.openDm(id)) } catch (e: Throwable) { Ui.toast("Could not open a message to $id: ${e.message}") }
    }
}

@Composable
private fun AgentAside(a: AgentRow, canManage: Boolean, canDmRobot: Boolean, onPause: () -> Unit, onRemove: () -> Unit = {}, onChanged: () -> Unit = {}) {
    E("aside", "card col coaside", "gap:12px") {
        E("div", "row", "gap:14px") {
            Avatar(a.id, "l")
            E("div", style = "min-width:0;flex:1") {
                E("div", "mono", "font-weight:600;overflow-wrap:anywhere") { T(a.id) }
                E("div", "mut") { T("Coordinator of " + (Projects.list.firstOrNull { it.id == a.project }?.name ?: a.project)) }
                E("div", "row wrap", "gap:6px;margin-top:4px") {
                    E("span", "pill ${a.tone}") { T(a.status) }
                }
            }
        }
        if (canDmRobot || canManage) E("div", "row") {
            if (canDmRobot) E("button", "btn sm tonal", title = "Direct message ${a.id}", onClick = { messageCoordinator(a.id) }) { Icon("forum"); T("Message") }
            if (canManage) E("button", "btn sm out", onClick = { onPause() }) { Icon(if (a.paused) "play_arrow" else "pause"); T(if (a.paused) "Resume" else "Pause") }
        }
        if (a.live) WakeFix(a)
        E("dl", "kv") {
            E("dt") { T("Runtime") }; E("dd") { T(a.runtime) }
            E("dt") { T("Route") }; E("dd") { T(a.routeLabel + if (a.routeLabel == CLOUD_THREAD) " · woken through a PC" else if (a.cloud) " · cloud" else " · this PC") }
        }
        E("div") {
            E("div", "lab", "margin-bottom:8px") { T("Projects it joined") }
            if (a.live) FollowsEditor(a.id, a.project, Follows.coords.firstOrNull { it.id == a.id }?.follows ?: a.subscriptions, onChanged)
            else E("div", "row wrap", "gap:4px") { (listOf(a.project) + a.subscriptions).distinct().forEach { s -> E("span", "lbl") { T(s) } } }
        }
        E("div") {
            E("div", "lab", "margin-bottom:4px") { T("Wakes") }
            E("dl", "kv") {
                E("dt") { T("State") }; E("dd") { T(wakeShown(a.wakeState).second) }
                E("dt") { T("Last confirmed") }; E("dd", "num") { T(hhmm(a.wakeConfirmed).ifEmpty { "None recorded" }) }
                if (a.claude) { E("dt") { T("Goes to") }; E("dd") { T(when (a.wakeTarget) { "main" -> "Main chat"; "thread" -> "A thread"; else -> "Unknown: never reported" }) } }
                if (a.claude) { E("dt") { T("Prompt") }; E("dd") { T(when (a.wakePrompt) { "current" -> "Up to date"; "old" -> "Out of date"; else -> "Unknown: never reported" }) } }
                if (a.claude) { E("dt") { T("Arrive as") }; E("dd") { T(when (a.wakeLook) { "line" -> "One line with a link"; "wrapped" -> "The line with extra text around it"; else -> "Unknown: never reported" }) } }
                if (a.wakePromptVersion != null) {
                    E("dt") { T("Prompt version") }; E("dd", "mono") { T(a.wakePromptVersion) }
                    E("dt") { T("Reported") }; E("dd", "num") { T(hhmm(a.wakePromptAt)) }
                }
                E("dt") { T("Last hour") }; E("dd", "num") { T(count(a.wakesH)) }
                E("dt") { T("Last 24 hours") }; E("dd", "num") { T(count(a.wakesD)) }
            }
        }
        if (a.changes != null && a.posts != null) E("div") {
            E("div", "lab", "margin-bottom:4px") { T("Used of its hourly limit") }
            E("dl", "kv") {
                E("dt") { T("Changes") }; E("dd", "num") { T(a.changes) }
                E("dt") { T("Chat posts") }; E("dd", "num") { T(a.posts) }
            }
        }
        if (a.live && canManage) E("div", "row", "padding-top:8px;border-top:1px solid var(--line)") {
            E("button", "btn sm txt errt", onClick = { onRemove() }) {
                Icon("delete"); T("Deregister coordinator…")
            }
        }
    }
}

/** One line that says whether anything is wrong with the wakes of the coordinators that are not paused. */
@Composable
private fun WakeSummary(rows: List<AgentRow>, onCoord: (String) -> Unit) {
    if (rows.isEmpty()) return
    val works = rows.count { it.wakeState == "works" }
    val trouble = rows.filter { it.wakeTrouble }
    val prompts = rows.filter { it.promptTrouble && it !in trouble }
    E("div", "banner" + if (trouble.isEmpty()) "" else " warn", "margin-bottom:16px", attrs = mapOf("role" to "status")) {
        Icon(if (trouble.isEmpty()) "alarm" else "warning")
        E("div", "grow") {
            T("$works of ${rows.size} confirmed their last wake.")
            listOf("Wakes need a repair: " to trouble, "Prompt old or unknown: " to prompts).filter { it.second.isNotEmpty() }.forEach { (what, which) ->
                E("div", "small mut") {
                    T(what)
                    which.forEachIndexed { i, r ->
                        if (i > 0) T(", ")
                        E("button", "linkbtn who bot", title = "Show ${r.id}", onClick = { onCoord(r.id) }) { T(r.id) }
                    }
                }
            }
        }
    }
}

/** What is wrong with a coordinator's wakes or its prompt, and only the step that repairs it. */
@Composable
private fun WakeFix(a: AgentRow) {
    if (!a.wakeTrouble && !a.promptTrouble) return
    val cause = wakeCause(a.wakeState, a.wakeFix, a.wakeProblem, a.wakeTrigger, a.oldTaskWakes) ?: when (a.wakePrompt) {
        "current" -> "It has not reported whether its wake task goes to the main chat."
        "old" -> "Its wake task has an old prompt."
        else -> "It has not reported which prompt its wake task has."
    }
    E("div", "banner" + if (a.wakeTrouble) " warn" else "", attrs = mapOf("role" to "status")) {
        Icon(if (a.wakeTrouble) "warning" else "info")
        E("div", "grow col", "gap:8px;min-width:0") {
            E("span") { T(cause) }
            WakeSteps(a.id, a.project, a.wakeTrigger, a.wakeFix)
            if (a.wakeState == "failed") E("a", "btn sm txt", href = Route.Later("deliveries").path) { Icon("send"); T("See what went wrong") }
            RawAnswer(a.wakeProblemRaw, a.wakeProblem)
        }
    }
}

/** Coordinators register themselves (README "Add a coordinator", 3fbd90a): run the app's "own" command in the project's primary thread. */
@Composable
private fun NewCoordinator(onClose: () -> Unit) {
    E("section", "card newcoord", "margin-bottom:16px") {
        E("div", "ch") { E("h3") { T("New coordinator") }; E("button", "ib end", title = "Close", onClick = onClose) { Icon("close") } }
        E("p", "small mut", "margin:0 0 12px") { T("Connect the app first (Settings › Apps). For Claude in the cloud, start a new session after adding the connector. Then type this in the project's main chat or thread.") }
        val list = Projects.list.filter { !it.hidden }
        if (list.isEmpty()) { E("p", "mut small") { T("No projects yet.") }; return@E }
        E("div", "col", "gap:14px") {
            list.forEach { p ->
                E("div", "col", "gap:6px") {
                    ProjectWordmark(p.name)
                    E("div", "nc-grid") {
                        E("span", "mut small") { T("Claude (cloud)") }; CopyLine("/dittospace own ${p.id}")
                        E("span", "mut small") { T("Claude Code on a PC") }; CopyLine("/dittospace:dittospace own ${p.id}")
                        E("span", "mut small") { T("Codex") }; CopyLine("\$dittospace own ${p.id}")
                        E("span", "mut small") { T("Antigravity") }; CopyLine("/dittospace own ${p.id}")
                        E("span", "mut small") { T("Anywhere") }; CopyLine("dittospace own ${p.id}")
                    }
                }
            }
        }
    }
}
