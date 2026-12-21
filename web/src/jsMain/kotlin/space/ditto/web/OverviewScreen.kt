package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.browser.localStorage
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.dom.Button
import kotlin.js.json
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.Avatars
import space.ditto.web.ui.Bold
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LOGO_SVG
import space.ditto.web.ui.Prio
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.StatePill
import space.ditto.web.ui.T

/**
 * Per-user Overview layout preferences persisted in localStorage:
 * - Optional top quick-buttons grid (`showButtons`)
 * - Optional/custom togglable columns on the Projects table (`hiddenCols`)
 */
private object OverviewPrefs {
    private const val K_BUTTONS = "ds-ov-show-buttons"
    private const val K_HIDDEN_COLS = "ds-ov-hidden-cols"

    var showButtons: Boolean by mutableStateOf(localStorage.getItem(K_BUTTONS) != "0")
        private set

    var hiddenCols: Set<String> by mutableStateOf(
        localStorage.getItem(K_HIDDEN_COLS)?.split('\u001F')?.filter { it.isNotBlank() }?.toSet() ?: emptySet(),
    )
        private set

    fun toggleButtons() {
        showButtons = !showButtons
        localStorage.setItem(K_BUTTONS, if (showButtons) "1" else "0")
    }

    fun isColVisible(key: String): Boolean = key !in hiddenCols

    fun toggleCol(key: String) {
        hiddenCols = if (key in hiddenCols) hiddenCols - key else hiddenCols + key
        localStorage.setItem(K_HIDDEN_COLS, hiddenCols.joinToString("\u001F"))
    }
}

/**
 * Global Overview screen:
 * - Optional top workspace quick-buttons grid (user toggleable)
 * - Full Projects table with Priority (expandable to 5 high-priority items), Status, In progress,
 *   Blocked (clickable to filtered backlog), Open, Coordinator, and user-preferenced custom columns
 * - Needs you / Activity / Last 24 hours
 * - Bottom left: "Coming up" (deadline items) · Bottom right: "Completed (last 14 days)"
 */
@Composable
fun OverviewScreen() {
    var reload by remember { mutableStateOf(0) }
    val load = useApi("/api/overview", reload) { parseOverview(it) }
    val coords = useApi("/api/coordinators", reload) { (it.coordinators as Array<dynamic>).map(::parseCoord) }
    val canSeeOverview = load is Load.Ready || Config.demo

    E("div", "ovhead row wrap") {
        E("h1", "grow") { T("Overview") }
        E(
            "button",
            "chip",
            title = if (OverviewPrefs.showButtons) "Hide top workspace buttons" else "Show top workspace buttons",
            attrs = mapOf("type" to "button", "aria-pressed" to OverviewPrefs.showButtons.toString()),
            onClick = { OverviewPrefs.toggleButtons() },
        ) {
            Icon("visibility", "s")
            T(if (OverviewPrefs.showButtons) "Quick buttons" else "Show quick buttons")
        }
        E("a", "chip", href = Route.Later("flow").path, title = "Open Time in phase view") {
            Icon("schedule", "s")
            T("Phase time")
        }
    }

    if (OverviewPrefs.showButtons) {
        HomeProjectsGrid(canSeeBacklog = canSeeOverview)
    }

    if (load is Load.Ready) {
        LiveOverview(load.value, (coords as? Load.Ready)?.value.orEmpty()) { reload++ }
        return
    }
    val isForbidden = load is Load.Failed && (load.message.contains("forbidden", ignoreCase = true) || load.message.contains("403"))
    if (isForbidden) return
    if (load is Load.Loading) { E("div", "card empty") { E("span", "mut") { T("Loading…") } }; return }
    if (load is Load.Failed && load.message != "demo") {
        E("div", "banner warn", "margin-bottom:16px") { Icon("cloud_off"); E("div", "grow") { T("Could not load the overview (${load.message}).") } }
        return
    }
    E("div", "grid cols-2") {
        E("div", "col", "gap:16px") {
            NeedsYou()
            Projects()
        }
        E("div", "col", "gap:16px") {
            Activity()
            Today()
            Devices()
        }
    }
}

@Composable
private fun HomeProjectsGrid(canSeeBacklog: Boolean) {
    val visibleProjects = Projects.list.filter { !it.hidden }
    val targetView = if (canSeeBacklog) "items" else "wiki"
    E("div", "wspaces", "margin-bottom:20px") {
        E("a", "card wspace", href = "/wiki/shared") {
            E("span", "mark md emo") { T("🌐") }
            E("div", "col", "gap:2px;min-width:0") {
                E("span", "wordmark", "font-size:15px") {
                    E("span", "nw") { T("ditto"); Bold(".", "color:var(--pri)") }
                }
            }
        }
        visibleProjects.forEach { p ->
            E("a", "card wspace", href = "/p/${p.id}/$targetView") {
                ProjectMark(p.name, "md", p.id)
                E("div", "col", "gap:2px;min-width:0") {
                    ProjectWordmark(p.name, "15px")
                }
            }
        }
    }
}

/** Page title; the "Sample data" badge only ever shows in the local demo preview (owner 15:08: no sample data on the live site). */
@Composable
fun PageHead(title: String, sample: Boolean = false, extra: @Composable () -> Unit = {}) {
    E("div", "pagehead") {
        E("h1") { T(title) }
        extra()
        if (sample) E("span", "pill ter", title = "The backend does not serve this screen yet") { Icon("bolt"); T("Sample data") }
    }
}

/** Only the local demo preview (sample data, no backend) reaches this: every action on the live site is wired up. */
fun notYet(what: String) = Ui.toast(if (Config.demo) "Local preview: $what needs the live backend." else "$what: the server didn't answer. Reload and try again.")

// ---------------------------------------------------------------- sample fallback (demo mode only)

@Composable
private fun NeedsYou() {
    var approved by remember { mutableStateOf<String?>(null) }
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Needs you") }; E("span", "bdg") { T("5") } }
        E("div", "rows", "margin:0 -12px -8px") {
            E("div", "hov", "align-items:flex-start;flex-wrap:wrap") {
                Avatar("cmp-coord", "s")
                E("div", "grow", "flex-basis:240px") {
                    E("div", "t") { T("Reconnect timeout of 30 s for the bin sensor?") }
                    E("div", "sub") {
                        E("span", "who bot") { T("cmp-coord") }; T(" asked for approval on ")
                        E("a", "key", href = Route.Item("CMP-33").path) { T("CMP-33") }; T(" · 10:49 ")
                        if (approved != null) E("span", "verdict" + if (approved == "-1") " no" else "") {
                            Icon(if (approved == "-1") "cancel" else "check_circle", fill = true)
                            E("span") { T(if (approved == "-1") "You said no" else "You approved") }
                        }
                    }
                }
                E("div", "rx acts") {
                    listOf("+1" to "👍", "-1" to "👎").forEach { (code, e) ->
                        E("button", if (approved == code) "me" else "n", "background:var(--sc-hh)", title = if (code == "+1") "Approve" else "Say no",
                            onClick = { approved = if (approved == code) null else code }) { E("span", "e") { T(e) } }
                    }
                }
            }
            NeedRow("pause", "bug", { E("span", "who bot") { T("d3d-coord") }; T(" is paused") }, "Loop guard: 120 writes in the last hour · 3 events waiting") {
                E("button", "btn sm", onClick = { notYet("Resume d3d-coord") }) { T("Resume") }
            }
            NeedRow("schedule", "task", { E("span", "who bot") { T("cmp-coord") }; T(" has not picked up a wake") }, "Sent 10:47 · no inbox read after 10 min") {
                E("button", "btn sm tonal", onClick = { notYet("Resend the wake") }) { T("Resend") }
            }
        }
    }
}

@Composable
private fun NeedRow(
    icon: String, kind: String, title: @Composable () -> Unit, sub: String?, subMono: String? = null, subRest: String = "",
    actions: @Composable () -> Unit,
) {
    E("div", "hov", "align-items:flex-start;flex-wrap:wrap") {
        E("span", "kind $kind", "margin-top:2px") { Icon(icon, fill = true) }
        E("div", "grow", "flex-basis:240px") {
            E("div", "t") { title() }
            E("div", "sub") {
                subMono?.let { E("span", "mono") { T(it) } }
                T(sub ?: subRest)
            }
        }
        E("div", "row acts", "gap:4px") { actions() }
    }
}

private class Proj(val mark: String, val name: String, val accent: String?, val open: Int, val split: List<Int>, val agent: String, val status: String, val tone: String)

private val PROJECTS = listOf(
    Proj("C", "dittoCAD", null, 38, listOf(6, 5, 3, 2, 22), "cad-coord", "Working", "pri"),
    Proj("C", "dittoCODE", "var(--ditto-code)", 24, listOf(4, 3, 2, 0, 15), "code-coord", "Idle", ""),
    Proj("[]", "dittoSPACE", null, 29, listOf(5, 4, 2, 1, 17), "dsp-coord", "Idle", ""),
)
private val SPLIT = listOf("var(--ter)" to "Ready", "var(--pri)" to "In progress", "var(--warn)" to "In review", "var(--err)" to "Blocked", "var(--sec-c)" to "Backlog")

@Composable
private fun Projects() {
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Projects") }; E("button", "btn sm txt", onClick = { notYet("New project") }) { Icon("add"); T("New") } }
        E("div", "rows", "margin:0 -12px") {
            PROJECTS.forEach { p ->
                E("a", href = Route.Backlog.path) {
                    if (p.mark == "[]") E("span", "mark logo") { RawHtml(LOGO_SVG) }
                    else E("span", "mark", p.accent?.let { "color:$it" }) { E("b", style = "font:700 22px/1 var(--md-sys-typescale-font)") { T(p.mark) } }
                    E("div", "grow") {
                        E("div", "row sp", "margin-bottom:8px") {
                            ProjectWordmark(p.name, "17px")
                            E("span", "small mut num") { T("${p.open} open") }
                        }
                        E("div", "split") {
                            p.split.forEachIndexed { i, n -> if (n > 0) E("i", style = "flex:$n;background:${SPLIT[i].first}") }
                        }
                    }
                    Icon("chevron_right")
                }
            }
        }
    }
}

@Composable
private fun Activity() {
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Activity") } }
        E("div", "rows", "margin:0 -12px -8px") {
            Act({ Avatar("cad-coord", "s") }, "10:58") { E("span", "who bot") { T("cad-coord") }; T(" moved "); ItemKey("CAD-142"); T(" to "); Bold("In progress", "color:var(--ink)") }
        }
    }
}

@Composable
fun ItemKey(id: String) = E("a", "key", href = Route.Item(id).path) { T(id) }

@Composable
private fun Act(av: @Composable () -> Unit, time: String, href: String? = null, text: @Composable () -> Unit) {
    E(if (href != null) "a" else "div", style = "align-items:flex-start", href = href) {
        av()
        E("div", "grow") { E("span", "mut") { text() } }
        E("span", "time") { T(time) }
    }
}

@Composable
private fun Today() {
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Today") }; E("span", "small mut") { T("resets 00:00 UTC") } }
        E("div", "col", "gap:16px") {
            Meter("Wakes", "47 / 400", 12)
        }
    }
}

@Composable
fun Meter(label: String, value: String, pct: Int, tone: String = "") {
    val clamped = pct.coerceIn(0, 100)
    E("div", "col", "gap:6px") {
        E("div", "row sp small") { E("span") { T(label) }; E("span", "mut num") { T(value) } }
        E("div", "bar $tone") {
            if (clamped > 0) E("i", style = "width:$clamped%")
            if (clamped < 100) E("i", "rest")
        }
    }
}

@Composable
private fun Devices() {
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Devices") } }
        E("div", "row", "gap:12px") {
            E("span", "av sys l") { Icon("computer"); E("i", "st ok") }
            E("div", "grow") { E("div", style = "font-weight:600") { T("DESKTOP-ELLA") }; E("div", "small mut") { T("Online") } }
        }
    }
}

// ---------------------------------------------------------------- live (GET /api/overview + /api/coordinators)

private val STATE_COLOR = mapOf(
    "inbox" to "var(--mut)", "backlog" to "var(--sec-c)", "ready" to "var(--ter)", "in_progress" to "var(--pri)",
    "review" to "var(--warn)", "blocked" to "var(--err)",
)

@Composable
private fun LiveOverview(o: Overview, coords: List<Coord>, onReload: () -> Unit) {
    E("div", "col", "gap:16px") {
        // Primary full-width Projects overview table with expandable 5-item Priority rows & custom columns
        LiveProjects(o, coords, onReload)

        // Middle row: Needs you | Activity + Last 24 hours
        E("div", "grid cols-2") {
            E("div", "col", "gap:16px") {
                LiveAttention(coords, o, onReload)
            }
            E("div", "col", "gap:16px") {
                LiveActivity(o.recent)
                LiveToday(o)
            }
        }

        // Bottom row: Bottom left = "Coming up" (deadlines) | Bottom right = "Completed (last 14 days)"
        E("div", "grid cols-2 ov-bottom") {
            LiveComingUp(o.comingUp)
            LiveCompleted14d(o.completed14d, o.completed14dTotal)
        }
    }
    WakeSetupDialog { onReload() }
}

@Composable
private fun LiveAttention(coords: List<Coord>, o: Overview, onReload: () -> Unit) {
    val scope = rememberCoroutineScope()
    val owner = (Session.state as? SessionState.Member)?.role == "owner"
    val trouble = coords.filter { it.status in setOf("paused", "stale", "not_picked_up") || it.needsWakeTask }
    val dismissible = trouble.filter { it.status == "not_picked_up" || it.status == "stale" }
    val failed = o.deliveries24h["failed"] ?: 0
    E("section", "card") {
        E("div", "ch") {
            E("div", "row", "gap:8px") {
                E("h3") { T("Needs you") }
                if (trouble.size + (if (failed > 0) 1 else 0) > 0) E("span", "bdg") { T("${trouble.size + if (failed > 0) 1 else 0}") }
            }
            if (owner && dismissible.size >= 2) E("button", "btn sm txt", onClick = {
                scope.launch {
                    var ok = 0
                    for (c in dismissible) {
                        try { api("POST", "/api/coordinators/${c.id}/dismiss", json()); ok++ } catch (_: Throwable) {}
                    }
                    if (ok > 0) { Ui.toast("Dismissed $ok alert${if (ok == 1) "" else "s"}"); onReload() }
                }
            }) { Icon("close", "s"); T("Dismiss all") }
        }
        if (trouble.isEmpty() && failed == 0) { E("p", "mut", "margin:0") { T("Nothing right now.") }; return@E }
        E("div", "rows", "margin:0 -12px") {
            trouble.forEach { c ->
                val (tone, label) = c.statusShown()
                E("div", "hov", "align-items:center;flex-wrap:wrap;gap:10px") {
                    E("a", "row grow", "gap:12px;min-width:180px;text-decoration:none;color:inherit", href = "/coordinators?c=${c.id}") {
                        Avatar(c.id, "s")
                        E("div", "grow") {
                            E("div", "t who bot") { T(c.id) }
                            E("div", "sub") { T(c.pauseReason ?: if (c.needsWakeTask) "No wake routine yet. Paste one to wake it." else "${c.project} · ${c.runtimeLabel}") }
                        }
                    }
                    E("span", "pill $tone") { T(label) }
                    when {
                        c.status == "paused" -> E("button", "btn sm", onClick = {
                            scope.launch {
                                try { api("POST", "/api/coordinators/${c.id}/resume", json()); Ui.toast("Resumed ${c.id}"); onReload() }
                                catch (e: Throwable) { Ui.toast("Resume failed: ${e.message}") }
                            }
                        }) { Icon("play_arrow", "s", fill = true); T("Resume") }
                        c.needsWakeTask -> E("button", "btn sm tonal", onClick = {
                            WakeSetup.forCoordinator(c.id, Follows.projectName(c.project), c.wakeTrigger)
                        }) { Icon("alarm", "s"); T("Paste token") }
                        owner && c.status == "not_picked_up" -> {
                            E("button", "btn sm tonal", onClick = {
                                scope.launch {
                                    try { api("POST", "/api/coordinators/${c.id}/resend", json()); Ui.toast("Wake re-sent to ${c.id}"); onReload() }
                                    catch (e: Throwable) { Ui.toast("Resend failed: ${e.message}") }
                                }
                            }) { Icon("refresh", "s"); T("Resend") }
                            E("button", "btn sm txt", title = "Dismiss alert", onClick = {
                                scope.launch {
                                    try { api("POST", "/api/coordinators/${c.id}/dismiss", json()); Ui.toast("Dismissed ${c.id}"); onReload() }
                                    catch (e: Throwable) { Ui.toast("Dismiss failed: ${e.message}") }
                                }
                            }) { Icon("close", "s"); T("Dismiss") }
                        }
                        owner && c.status == "stale" -> E("button", "btn sm txt", title = "Dismiss alert", onClick = {
                            scope.launch {
                                try { api("POST", "/api/coordinators/${c.id}/dismiss", json()); Ui.toast("Dismissed ${c.id}"); onReload() }
                                catch (e: Throwable) { Ui.toast("Dismiss failed: ${e.message}") }
                            }
                        }) { Icon("close", "s"); T("Dismiss") }
                    }
                }
            }
            if (failed > 0) E("a", href = Route.Later("deliveries").path) {
                E("span", "kind bug") { Icon("error", fill = true) }
                E("div", "grow") { E("div", "t") { T("$failed failed wake${if (failed == 1) "" else "s"} in the last 24 h") } }
                Icon("chevron_right")
            }
        }
    }
}

@Composable
private fun LiveProjects(o: Overview, coords: List<Coord>, onReload: () -> Unit) {
    val owner = (Session.state as? SessionState.Member)?.role == "owner"
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showGlobalFeed by remember { mutableStateOf(false) }

    fun pidOf(x: String) = Projects.list.firstOrNull { it.id.equals(x, true) || it.name.equals(x, true) }?.id ?: x.lowercase()
    fun infoOf(id: String) = Projects.list.firstOrNull { it.id.equals(id, true) }
    fun nameOf(id: String) = infoOf(id)?.name ?: id

    val byProjectCoords = coords.groupBy { pidOf(it.project) }
    val counts = o.byProject.entries.groupBy({ pidOf(it.key) }, { it.value }).mapValues { it.value.sum() }
    val stateByProj: Map<String, Map<String, Int>> = buildMap {
        o.byProjectState.forEach { (rawProj, stMap) ->
            val pid = pidOf(rawProj)
            val prev = get(pid).orEmpty().toMutableMap()
            stMap.forEach { (st, n) -> prev[st] = (prev[st] ?: 0) + n }
            put(pid, prev)
        }
    }
    val prioByProj: Map<String, List<OverviewItem>> = buildMap {
        o.projectPriorityItems.forEach { (rawProj, list) ->
            val pid = pidOf(rawProj)
            put(pid, (get(pid).orEmpty() + list).distinctBy { it.id }.take(5))
        }
    }

    val hidden = Projects.list.filter { it.hidden }.map { it.id }.toSet()
    val known = Projects.list.filter { !it.hidden }.map { it.id }
    val names = (known + counts.keys + byProjectCoords.keys).distinct().filter { it !in hidden }.sortedByDescending { counts[it] ?: 0 }

    // Discover all custom column keys configured across visible projects (e.g. "Azure DevOps")
    val customColKeys = names
        .flatMap { pid -> infoOf(pid)?.customFields?.keys.orEmpty() }
        .distinct()

    val showStatus = OverviewPrefs.isColVisible("status")
    val showOpen = OverviewPrefs.isColVisible("open")
    val showCoord = OverviewPrefs.isColVisible("coordinator")
    val visibleCustomCols = customColKeys.filter { OverviewPrefs.isColVisible("cf:$it") }

    E("section", "card") {
        E("div", "ch") {
            E("h3") { T("Projects") }
            E("span", "small mut num") { T("${names.size} project${if (names.size == 1) "" else "s"}" + (o.openItems?.let { " · $it open" } ?: "")) }
            if (o.highPriorityFeed.isNotEmpty()) {
                E(
                    "button",
                    "chip",
                    title = "Top priorities across all projects (one per project, then fill up to ${o.highPriorityFeed.size}; deadlines today/tomorrow first)",
                    attrs = mapOf("type" to "button", "aria-pressed" to showGlobalFeed.toString()),
                    onClick = { showGlobalFeed = !showGlobalFeed },
                ) {
                    Icon("bolt", "s")
                    T("Top priorities")
                }
            }
            Button({
                classes("btn", "sm", "txt")
                attr("type", "button")
                attr("title", "Choose visible columns (saved per user)")
                attr("aria-haspopup", "menu")
                onClick { e ->
                    e.stopPropagation()
                    val colItems = buildList {
                        add(space.ditto.web.ui.MenuItem("flag", "Status", checked = OverviewPrefs.isColVisible("status")) { OverviewPrefs.toggleCol("status") })
                        add(space.ditto.web.ui.MenuItem("list", "Open total", checked = OverviewPrefs.isColVisible("open")) { OverviewPrefs.toggleCol("open") })
                        add(space.ditto.web.ui.MenuItem("smart_toy", "Coordinator", checked = OverviewPrefs.isColVisible("coordinator")) { OverviewPrefs.toggleCol("coordinator") })
                        customColKeys.forEach { ck ->
                            add(space.ditto.web.ui.MenuItem("link", ck, checked = OverviewPrefs.isColVisible("cf:$ck")) { OverviewPrefs.toggleCol("cf:$ck") })
                        }
                    }
                    space.ditto.web.ui.openMenu(e.nativeEvent, colItems)
                }
            }) { Icon("tune", "s"); T("Columns") }
            if (owner) E("button", "btn sm txt", onClick = { newProjectDialog { onReload() } }) { Icon("add"); T("New") }
        }

        if (showGlobalFeed && o.highPriorityFeed.isNotEmpty()) {
            E("div", "ov-feed card flat r20", "margin-bottom:14px") {
                E("div", "row sp wrap", "margin-bottom:8px") {
                    E("span", "lab") { T("Top priorities across projects · one per project, then fill") }
                    E("span", "small mut") { T("Due today/tomorrow → priority → task order") }
                }
                E("div", "ov-exp-list") {
                    o.highPriorityFeed.forEach { item ->
                        OverviewPriorityItemRow(item, showProject = true)
                    }
                }
            }
        }

        if (names.isEmpty()) { E("p", "mut", "margin:0") { T("No projects yet.") }; return@E }

        E("div", "ov-tbl-wrap") {
            E("table", "ov-tbl") {
                E("thead") {
                    E("tr") {
                        E("th", "ov-th-proj") { T("Project") }
                        E("th", "ov-th-prio") { T("Priority") }
                        if (showStatus) E("th", "ov-th-st") { T("Status") }
                        E("th", "ov-th-num") { T("In progress") }
                        E("th", "ov-th-num") { T("Blocked") }
                        if (showOpen) E("th", "ov-th-num") { T("Open") }
                        if (showCoord) E("th", "ov-th-coord hide-c") { T("Coordinator") }
                        visibleCustomCols.forEach { ck ->
                            E("th", "ov-th-cf") { T(ck) }
                        }
                        E("th", "ov-th-act") {}
                    }
                }
                E("tbody") {
                    val colSpan = 4 + (if (showStatus) 1 else 0) + (if (showOpen) 1 else 0) + (if (showCoord) 1 else 0) + visibleCustomCols.size + 1
                    names.forEach { pid ->
                        val info = infoOf(pid)
                        val name = nameOf(pid)
                        val stMap = stateByProj[pid].orEmpty()
                        val inProg = stMap["in_progress"] ?: 0
                        val blocked = stMap["blocked"] ?: 0
                        val openCnt = counts[pid] ?: 0
                        val topItems = prioByProj[pid].orEmpty()
                        val isExp = pid in expanded
                        val cs = byProjectCoords[pid].orEmpty()
                        val lead = cs.firstOrNull { it.status != "idle" } ?: cs.firstOrNull()

                        E("tr", if (isExp) "ov-tr exp" else "ov-tr") {
                            // 1. Project name + expand button
                            E("td", "ov-td-proj") {
                                E("div", "row", "gap:6px") {
                                    E(
                                        "button",
                                        if (isExp) "ib s ov-exp-btn open" else "ib s ov-exp-btn",
                                        title = if (isExp) "Collapse top priority items" else "Show top 5 priority items",
                                        attrs = mapOf("type" to "button", "aria-expanded" to isExp.toString(), "aria-label" to "Expand $name priority items"),
                                        onClick = { expanded = if (isExp) expanded - pid else expanded + pid },
                                    ) { Icon("chevron_right", "s") }
                                    E("a", "row ov-proj-link", href = "/p/$pid/items") {
                                        ProjectMark(name, "xs", pid)
                                        ProjectWordmark(name, "15.5px")
                                    }
                                }
                            }

                            // 2. Priority column (right after project name — click to expand 5 high-priority items)
                            E("td", "ov-td-prio") {
                                val top = topItems.firstOrNull()
                                E(
                                    "button",
                                    "ov-prio-btn",
                                    title = if (topItems.isEmpty()) "No open priority items" else "Click to show top ${topItems.size} priority items",
                                    attrs = mapOf("type" to "button", "aria-expanded" to isExp.toString()),
                                    onClick = { expanded = if (isExp) expanded - pid else expanded + pid },
                                ) {
                                    if (top == null) {
                                        E("span", "small mut") { T("—") }
                                    } else {
                                        val urgentDue = top.deadline.isNotBlank() && (top.daysUntil ?: deadlineDaysUntil(top.deadline) ?: 99) <= 1
                                        if (urgentDue) {
                                            val (dLbl, dTone) = deadlineDisplay(top.deadline, top.daysUntil)
                                            E("span", "pill due-chip $dTone") { Icon("schedule", "s"); T(dLbl) }
                                        } else {
                                            Prio(top.priority)
                                        }
                                        E("span", "ov-prio-title ell") { T(top.title) }
                                        if (topItems.size > 1) {
                                            E("span", "small mut num") { T("+${topItems.size - 1}") }
                                        }
                                    }
                                }
                            }

                            // 3. Status column (presets + custom values)
                            if (showStatus) {
                                E("td", "ov-td-st") {
                                    val stRaw = info?.status ?: "active"
                                    val stTone = projectStatusTone(stRaw)
                                    val stLbl = projectStatusLabel(stRaw)
                                    if (owner && info != null) {
                                        Button({
                                            classes("pill")
                                            if (stTone.isNotEmpty()) classes(stTone)
                                            attr("type", "button")
                                            attr("title", "Change project status")
                                            attr("aria-haspopup", "menu")
                                            onClick { e ->
                                                e.stopPropagation()
                                                openProjectStatusMenu(e.nativeEvent, info) { onReload() }
                                            }
                                        }) { T(stLbl) }
                                    } else {
                                        E("span", "pill ${stTone}".trim()) { T(stLbl) }
                                    }
                                }
                            }

                            // 4. In progress count -> filtered backlog
                            E("td", "ov-td-num") {
                                E(
                                    "a",
                                    if (inProg > 0) "ov-cnt pri num" else "ov-cnt zero num",
                                    href = "/p/$pid/items?state=in_progress",
                                    title = "View $inProg in-progress items in $name",
                                ) { T(inProg.toString()) }
                            }

                            // 5. Blocked count -> filtered backlog
                            E("td", "ov-td-num") {
                                E(
                                    "a",
                                    if (blocked > 0) "ov-cnt err num" else "ov-cnt zero num",
                                    href = "/p/$pid/items?state=blocked",
                                    title = "View $blocked blocked items in $name",
                                ) { T(blocked.toString()) }
                            }

                            // 6. Open count -> project backlog
                            if (showOpen) {
                                E("td", "ov-td-num") {
                                    E(
                                        "a",
                                        if (openCnt > 0) "ov-cnt num" else "ov-cnt zero num",
                                        href = "/p/$pid/items",
                                        title = "View all $openCnt open items in $name",
                                    ) { T(openCnt.toString()) }
                                }
                            }

                            // 7. Coordinator
                            if (showCoord) {
                                E("td", "ov-td-coord hide-c") {
                                    E("div", "row", "gap:6px;justify-content:flex-end") {
                                        if (lead != null) {
                                            E("span", "who bot", title = cs.joinToString { it.id }) {
                                                Avatars(cs.map { it.id }.take(3))
                                                E("span", "ovln") { T(lead.id) }
                                            }
                                            val (tone, label) = lead.statusShown()
                                            E("span", "pill $tone") { T(label) }
                                        } else {
                                            E("span", "small mut") { T(if (info?.shared == true) "Shared" else "—") }
                                        }
                                    }
                                }
                            }

                            // 8. User-preferenced custom columns (e.g. Azure DevOps board link)
                            visibleCustomCols.forEach { ck ->
                                E("td", "ov-td-cf") {
                                    val v = info?.customFields?.get(ck).orEmpty()
                                    if (v.isEmpty()) {
                                        E("span", "small mut") { T("—") }
                                    } else {
                                        val safeHref = if ("://" in v) Sanitize.safeUrl(v, allowRelative = false, allowFragment = false) else null
                                        if (safeHref != null) {
                                            E("a", "pill line", href = safeHref, attrs = mapOf("target" to "_blank", "rel" to "noopener noreferrer"), title = safeHref) {
                                                Icon("open_in_new", "s")
                                                T(ck)
                                            }
                                        } else {
                                            E("span", "small ell", title = v) { T(v) }
                                        }
                                    }
                                }
                            }

                            // Action chevron / edit custom fields
                            E("td", "ov-td-act") {
                                E("div", "row", "gap:2px;justify-content:flex-end") {
                                    if (owner && info != null) {
                                        E(
                                            "button",
                                            "ib s",
                                            title = "Edit custom columns for $name",
                                            attrs = mapOf("type" to "button", "aria-label" to "Edit custom columns for $name"),
                                            onClick = { editProjectCustomFieldsDialog(info) { onReload() } },
                                        ) { Icon("edit", "s") }
                                    }
                                    E("a", "ib s", href = "/p/$pid/items", title = "Open $name backlog") { Icon("chevron_right", "s") }
                                }
                            }
                        }

                        // Expandable 5 high-priority items sub-row
                        if (isExp) {
                            E("tr", "ov-exp-row") {
                                E("td", attrs = mapOf("colspan" to colSpan.toString())) {
                                    E("div", "ov-exp-box") {
                                        E("div", "row sp wrap", "margin-bottom:8px") {
                                            E("span", "lab") { T("Top priority items · $name") }
                                            E("a", "small", href = "/p/$pid/items") { T("Open full backlog →") }
                                        }
                                        if (topItems.isEmpty()) {
                                            E("p", "small mut", "margin:0") { T("No open items in $name.") }
                                        } else {
                                            E("div", "ov-exp-list") {
                                                topItems.take(5).forEach { item ->
                                                    OverviewPriorityItemRow(item, showProject = false)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val total = o.byState.filterKeys { it in STATE_COLOR }.values.sum()
        if (total > 0) {
            E("div", "split", "margin:14px 0 8px") {
                STATE_COLOR.forEach { (st, c) -> val n = o.byState[st] ?: 0; if (n > 0) E("i", style = "flex:$n;background:$c", title = "${stateInfo(st).label}: $n") }
            }
            E("div", "row wrap small mut", "gap:6px 16px") {
                STATE_COLOR.forEach { (st, c) ->
                    val n = o.byState[st] ?: 0
                    if (n > 0) E("span", "row", "gap:6px") { E("i", "dot", "background:$c"); T("${stateInfo(st).label} $n") }
                }
            }
        }
    }
}

@Composable
private fun OverviewPriorityItemRow(item: OverviewItem, showProject: Boolean) {
    val href = "/p/${item.project}/items/${item.id}"
    E("a", "ov-pitem", href = href) {
        Prio(item.priority)
        E("span", "key") { T(item.id) }
        if (showProject) {
            E("span", "pill line", "height:20px;padding:0 7px;font-size:11px") { T(Projects.byId(item.project)?.name ?: item.project) }
        }
        E("span", "ov-pitem-ttl grow ell") { T(item.title) }
        if (item.deadline.isNotBlank()) {
            val (dLbl, dTone) = deadlineDisplay(item.deadline, item.daysUntil)
            E("span", "pill due-chip $dTone", title = "Deadline: ${item.deadline}") { Icon("schedule", "s"); T(dLbl) }
        }
        StatePill(item.state)
        if (item.assignees.isNotEmpty()) Avatars(item.assignees.take(2))
    }
}

@Composable
private fun LiveComingUp(items: List<OverviewItem>) {
    E("section", "card") {
        E("div", "ch") {
            E("h3") { T("Coming up") }
            if (items.isNotEmpty()) E("span", "small mut num") { T("${items.size} with deadline") }
        }
        if (items.isEmpty()) {
            E("p", "mut", "margin:0") { T("No upcoming deadlines. Add an optional deadline on any item to see it here.") }
            return@E
        }
        E("div", "rows", "margin:0 -12px -8px") {
            items.take(15).forEach { item ->
                val (dLbl, dTone) = deadlineDisplay(item.deadline, item.daysUntil)
                val projName = Projects.byId(item.project)?.name ?: item.project
                E("a", "ov-due-row", href = "/p/${item.project}/items/${item.id}") {
                    Prio(item.priority, label = false)
                    E("div", "grow", "min-width:0") {
                        E("div", "t ell") { T(item.title) }
                        E("div", "sub row wrap", "gap:6px") {
                            E("span", "key") { T(item.id) }
                            E("span") { T(projName) }
                            E("span") { T("· ${stateInfo(item.state).label}") }
                        }
                    }
                    E("span", "pill due-chip $dTone", title = "Deadline: ${item.deadline}") { Icon("schedule", "s"); T(dLbl) }
                }
            }
        }
    }
}

@Composable
private fun LiveCompleted14d(items: List<OverviewItem>, total: Int) {
    E("section", "card") {
        E("div", "ch") {
            E("h3") { T("Completed (last 14 days)") }
            if (total > 0) E("span", "pill ok num") { Icon("check_circle", "s", fill = true); T(total.toString()) }
        }
        if (items.isEmpty()) {
            E("p", "mut", "margin:0") { T("No items completed in the last 14 days.") }
            return@E
        }
        E("div", "rows", "margin:0 -12px -8px") {
            items.take(15).forEach { item ->
                val projName = Projects.byId(item.project)?.name ?: item.project
                val doneWhen = ago(item.completedAt.ifBlank { item.updatedAt })
                E("a", "ov-done-row", href = "/p/${item.project}/items/${item.id}") {
                    E("span", "ov-done-ic") { Icon("check_circle", "s", fill = true) }
                    E("div", "grow", "min-width:0") {
                        E("div", "t ell") { T(item.title) }
                        E("div", "sub row wrap", "gap:6px") {
                            E("span", "key") { T(item.id) }
                            E("span") { T(projName) }
                        }
                    }
                    if (item.assignees.isNotEmpty()) Avatars(item.assignees.take(2))
                    if (doneWhen.isNotEmpty()) E("span", "time") { T(doneWhen) }
                }
            }
        }
    }
}

@Composable
private fun LiveActivity(events: List<OpsEvent>) {
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Activity") } }
        if (events.isEmpty()) { E("p", "mut", "margin:0") { T("Nothing yet.") }; return@E }
        E("div", "rows", "margin:0 -12px -8px") {
            events.forEach { ev ->
                val bot = ev.actor.endsWith("-coord")
                Act({ if (ev.actor.isEmpty()) E("span", "av sys s") { Icon("hub", "s") } else Avatar(ev.actor, "s") }, hhmm(ev.at), href = ev.item?.let { Route.Item(it).path } ?: ev.link?.let { Sanitize.safeUrl(it) }) {
                    if (ev.actor.isNotEmpty()) { E("span", if (bot) "who bot" else "who") { T(ev.actor) }; T(" ") }
                    T(ev.title.ifEmpty { ev.type.replace('_', ' ') })
                    ev.item?.let { T(" "); ItemKey(it) }
                }
            }
        }
    }
}

@Composable
private fun LiveToday(o: Overview) {
    val wakes = o.deliveries24h.values.sum()
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Last 24 hours") } }
        E("div", "col", "gap:16px") {
            if (wakes > 0) {
                val acked = o.deliveries24h["acked"] ?: 0
                val failed = o.deliveries24h["failed"] ?: 0
                val pct = (acked * 100 / wakes).coerceIn(0, 100)
                val tone = when {
                    failed > 0 && acked == 0 -> "err"
                    failed > 0 -> "warn"
                    else -> ""
                }
                Meter("Wakes", if (acked > 0) "$acked / $wakes picked up" else "$wakes", pct, tone)
            } else {
                E("div", "row sp small") { E("span") { T("Wakes") }; E("span", "mut num") { T("0") } }
            }
            if (o.deliveries24h.isNotEmpty()) {
                E("div", "row wrap small mut", "gap:6px 16px") {
                    o.deliveries24h.forEach { (st, n) -> E("span") { T("${st.replaceFirstChar { it.uppercase() }} $n") } }
                }
            }
            val cur = o.currency ?: ""
            val budget = o.budget?.let { "${it.toInt()} $cur".trim() }
            if (budget != null) {
                val spent = o.spent
                val pct = if (spent == null) 0 else (spent * 100 / (o.budget ?: 1.0)).toInt().coerceIn(0, 100)
                val tone = when {
                    spent == null -> ""
                    spent >= (o.budget ?: 1.0) -> "err"
                    o.softStop != null && spent >= o.softStop -> "warn"
                    else -> ""
                }
                Meter("Spend this month", if (spent == null) "not reported yet / $budget" else "${formatSpend(spent)} / $budget", pct, tone)
                val guardLine = listOfNotNull(
                    o.softStop?.let { "Traffic stops at ${it.toInt()} $cur, everything stops at $budget." },
                    o.spentAt?.let { ago(it) }?.takeIf { it.isNotEmpty() }?.let { "Updated $it." },
                ).joinToString(" ")
                if (guardLine.isNotEmpty()) E("div", "small mut") { T(guardLine) }
            }
        }
    }
}

fun formatSpend(v: Double): String {
    val rounded = (v * 100.0).toInt()
    val whole = rounded / 100
    val frac = rounded % 100
    return if (frac == 0) "$whole" else "$whole.${frac.toString().padStart(2, '0')}"
}
