package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.browser.localStorage
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import kotlin.js.json
import space.ditto.web.core.LocalWebPlugins
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.Avatars
import space.ditto.web.ui.Bold
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.LOGO_SVG
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.Prio
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.StatePill
import space.ditto.web.ui.T
import space.ditto.web.ui.openMenu
import space.ditto.web.ui.sortByDragging
import space.ditto.web.ui.tagHue

/**
 * Per-user Overview column visibility and ordering preferences persisted in localStorage.
 */
private object OverviewPrefs {
    private const val K_HIDDEN_COLS = "ds-ov-hidden-cols"
    private const val K_SHOWN_COLS = "ds-ov-shown-cols"
    private const val K_COL_ORDER = "ds-ov-col-order"

    var hiddenCols: Set<String> by mutableStateOf(
        localStorage.getItem(K_HIDDEN_COLS)?.split('\u001F')?.filter { it.isNotBlank() }?.toSet() ?: emptySet(),
    )
        private set

    var shownCols: Set<String> by mutableStateOf(
        localStorage.getItem(K_SHOWN_COLS)?.split('\u001F')?.filter { it.isNotBlank() }?.toSet() ?: emptySet(),
    )
        private set

    var colOrder: List<String> by mutableStateOf(
        localStorage.getItem(K_COL_ORDER)?.split('\u001F')?.filter { it.isNotBlank() } ?: emptyList(),
    )
        private set

    fun isColVisible(key: String, defaultVisible: Boolean = true): Boolean =
        if (defaultVisible) key !in hiddenCols else key in shownCols

    fun toggleCol(key: String, defaultVisible: Boolean = true) {
        if (defaultVisible) {
            hiddenCols = if (key in hiddenCols) hiddenCols - key else hiddenCols + key
            localStorage.setItem(K_HIDDEN_COLS, hiddenCols.joinToString("\u001F"))
        } else {
            shownCols = if (key in shownCols) shownCols - key else shownCols + key
            localStorage.setItem(K_SHOWN_COLS, shownCols.joinToString("\u001F"))
        }
    }

    fun orderedKeys(defaultKeys: List<String>): List<String> {
        val avail = defaultKeys.toSet()
        val kept = colOrder.filter { it in avail }
        val missing = defaultKeys.filter { it !in kept }
        return kept + missing
    }

    fun moveCol(fromKey: String, toKey: String, defaultKeys: List<String>, insertAfter: Boolean = false) {
        if (fromKey == toKey) return
        val list = orderedKeys(defaultKeys).toMutableList()
        val fromIdx = list.indexOf(fromKey)
        if (fromIdx < 0) return
        list.removeAt(fromIdx)
        val rawTo = list.indexOf(toKey)
        if (rawTo < 0) return
        val dest = if (insertAfter) rawTo + 1 else rawTo
        list.add(dest.coerceIn(0, list.size), fromKey)
        colOrder = list
        localStorage.setItem(K_COL_ORDER, colOrder.joinToString("\u001F"))
    }
}

private val OVERVIEW_STATE_ORDER = listOf("in_progress", "blocked", "review", "ready", "backlog", "inbox")
private val OVERVIEW_STATE_DEFAULT_VISIBLE = setOf("in_progress", "blocked")

private fun stateIconColor(st: String): String = when (st) {
    "in_progress" -> "var(--pri)"
    "blocked" -> "var(--err)"
    "review" -> "var(--warn)"
    "ready" -> "var(--ter)"
    else -> "var(--mut)"
}

private fun stateCountTone(st: String): String = when (st) {
    "in_progress" -> "pri"
    "blocked" -> "err"
    "review" -> "warn"
    "ready" -> "ter"
    else -> ""
}

private val PROP_MD_LINK_RE = Regex("^\\[([^\\]]+)\\]\\(([^)\\s]+)\\)$")

/**
 * Parses a project property value into `(label, safeHref)` when it is a Markdown link
 * (`[label](https://...)` / `[label](www....)`) or a bare URL (`https://...` / `www....`).
 */
private fun parseProjectPropertyLink(rawValue: String, fallbackLabel: String): Pair<String, String>? {
    val trimmed = rawValue.trim()
    if (trimmed.isEmpty()) return null
    val md = PROP_MD_LINK_RE.matchEntire(trimmed)
    if (md != null) {
        val label = md.groupValues[1].trim().ifEmpty { fallbackLabel }
        val rawUrl = md.groupValues[2].trim()
        val candidate = if (rawUrl.startsWith("www.", ignoreCase = true)) "https://$rawUrl" else rawUrl
        val safe = Sanitize.safeUrl(candidate, allowRelative = false, allowFragment = false) ?: return null
        return label to safe
    }
    if ("://" in trimmed || trimmed.startsWith("mailto:", ignoreCase = true) || trimmed.startsWith("www.", ignoreCase = true)) {
        val candidate = if (trimmed.startsWith("www.", ignoreCase = true)) "https://$trimmed" else trimmed
        val safe = Sanitize.safeUrl(candidate, allowRelative = false, allowFragment = false) ?: return null
        return fallbackLabel to safe
    }
    return null
}

private data class OverviewColumnDef(
    val key: String,
    val label: String,
    val icon: String,
    val iconColor: String? = null,
    val defaultVisible: Boolean = true,
    val centered: Boolean = true,
    val descNatural: Boolean = false,
    val track: String,
    val tooltip: String? = null,
)

/** Provides loaded robot/coordinator records to the optional :web-ai "Robots" Overview column. */
private val LocalOverviewCoords = compositionLocalOf<Map<String, List<Coord>>> { emptyMap() }

/**
 * Compact icon-only Robots cell contributed exclusively by :web-ai (`AiWebPlugin`).
 * Renders only robot brand icons with subtle status indicator dots and full hover tooltips.
 */
@Composable
fun OverviewRobotsCell(projectId: String) {
    val cs = LocalOverviewCoords.current[projectId.lowercase()].orEmpty()
    if (cs.isEmpty()) {
        E("span", "small mut") { T("—") }
        return
    }
    E("div", "ov-robots") {
        cs.take(4).forEach { c ->
            val (tone, label) = c.statusShown()
            val dotCls = when (tone) {
                "pri" -> "st pri"
                "ok" -> "st ok"
                "warn" -> "st warn"
                "err" -> "st err"
                else -> "st"
            }
            E("a", "ov-rob-ic", href = "/coordinators?c=${c.id}", title = "${c.id} · $label") {
                Avatar(c.id, "s")
                E("i", dotCls)
            }
        }
        if (cs.size > 4) {
            E("span", "small mut num", title = cs.drop(4).joinToString { it.id }) { T("+${cs.size - 4}") }
        }
    }
}

/**
 * Global Overview screen:
 * - The workspace's own buttons, when there are any
 * - Projects M3 expandable grid (Project · Priority · Status · In progress · Blocked · Open · plugin/custom columns)
 * - Needs you / Last 24 hours
 * - Bottom left: "Coming up" (deadlines) · Bottom right: "Completed (last 14 days)"
 */
@Composable
fun OverviewScreen() {
    var reload by remember { mutableStateOf(0) }
    val load = useApi("/api/overview", Triple(reload, Ui.itemsCreated, Projects.list.size)) { parseOverview(it) }
    val hasAiPlugin = LocalWebPlugins.current.plugins.any { it.name == "ai" } && !Permissions.lacks("ROBOTS_READ")
    val coords = if (hasAiPlugin) {
        useApi("/api/coordinators", reload) { (it.coordinators as Array<dynamic>).map(::parseCoord) }
    } else {
        Load.Ready(emptyList())
    }

    if (load is Load.Ready) {
        LiveOverview(load.value, (coords as? Load.Ready)?.value.orEmpty(), hasAiPlugin) { reload++ }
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

/** Page title; the "Sample data" badge only ever shows in the local demo preview (no sample data on the live site). */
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
        E("div", "rows", "margin:0 -12px") {
            E("div", "hov", "align-items:flex-start;flex-wrap:wrap") {
                Avatar("cmp-coord", "s")
                E("div", "grow", "flex-basis:240px") {
                    E("div", "t") { T("Reconnect timeout of 30 s for the bin sensor?") }
                    E("div", "sub") {
                        E("span", "who bot") { T("cmp-coord") }; T(" asked for approval on ")
                        E("a", "key", href = Route.Item("CMP-33").path) { T("CMP-33") }; T(" · 10:49 ")
                        if (approved != null) E("span", "verdict" + if (approved == "-1") " no" else "") {
                            Icon(if (approved == "-1") "cancel" else "check_circle")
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
        E("span", "kind $kind", "margin-top:2px") { Icon(icon) }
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
    Proj("C", "Example CAD", null, 38, listOf(6, 5, 3, 2, 22), "cad-coord", "Working", "pri"),
    Proj("C", "Example IDE", "var(--tile-violet)", 24, listOf(4, 3, 2, 0, 15), "code-coord", "Idle", ""),
    Proj("[]", "Example Web", null, 29, listOf(5, 4, 2, 1, 17), "dsp-coord", "Idle", ""),
)
private val SPLIT = listOf("var(--ter)" to "Ready", "var(--pri)" to "In progress", "var(--warn)" to "In review", "var(--err)" to "Blocked", "var(--track)" to "Backlog")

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
                            ProjectWordmark(p.name)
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
        E("div", "rows", "margin:0 -12px") {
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
            E("div", "grow") { E("div", style = "font-weight:600") { T("DESKTOP-ALEX") }; E("div", "small mut") { T("Online") } }
        }
    }
}

// ---------------------------------------------------------------- live (GET /api/overview)

private val STATE_COLOR = mapOf(
    "inbox" to "var(--mut)", "backlog" to "var(--track)", "ready" to "var(--ter)", "in_progress" to "var(--pri)",
    "review" to "var(--warn)", "blocked" to "var(--err)",
)

@Composable
private fun FirstRunWelcome(onCreated: () -> Unit) {
    val canCreate = Permissions.can("PROJECTS_WRITE")
    E("section", "card empty first-run") {
        E("span", "kind spec big-kind") { Icon("folder", "l") }
        E("h2") { T("Welcome to dittoSPACE") }
        E("p", "mut first-run-copy") {
            T(
                if (canCreate) "Create your first project to start tracking items on the backlog, board, roadmap, and wiki."
                else "There are no projects yet. Ask a workspace owner to create the first project.",
            )
        }
        if (canCreate) {
            Button({
                classes("btn", "pri")
                attr("type", "button")
                onClick { newProjectDialog("Create your first project") { onCreated() } }
            }) {
                Icon("add")
                Text("Create your first project")
            }
        }
    }
}

@Composable
private fun LiveOverview(o: Overview, coords: List<Coord>, hasAiPlugin: Boolean, onReload: () -> Unit) {
    if (!Projects.loaded && Config.project.isEmpty() && o.byProject.isEmpty()) {
        E("div", "card empty") { E("span", "mut") { T("Loading…") } }
        return
    }
    if (Projects.loaded && !Projects.hasAny && o.byProject.isEmpty()) {
        FirstRunWelcome(onCreated = onReload)
        if (hasAiPlugin) WakeSetupDialog { onReload() }
        return
    }
    fun pidOf(x: String) = Projects.list.firstOrNull { it.id.equals(x, true) || it.name.equals(x, true) }?.id ?: x.lowercase()
    val coordsByProj = coords.groupBy { pidOf(it.project) }

    CompositionLocalProvider(LocalOverviewCoords provides coordsByProj) {
        E("div", "col", "gap:16px") {
            o.buttons?.let { WorkspaceButtonsRow(it, onReload) }
            // Primary Projects card
            LiveProjects(o, coordsByProj, onReload)

            // Coming up (deadlines) | Completed (last 14 days) — capped height & scrollable
            E("div", "grid cols-2 ov-bottom") {
                LiveComingUp(o.comingUp)
                LiveCompleted14d(o.completed14d, o.completed14dTotal)
            }

            // Below: Needs you | Last 24 hours
            if (hasAiPlugin) E("div", "grid cols-2") {
                E("div", "col", "gap:16px") {
                    LiveAttention(coords, o, onReload)
                }
                E("div", "col", "gap:16px") {
                    LiveToday(o)
                }
            } else LiveAttention(coords, o, onReload)
        }
        if (hasAiPlugin) WakeSetupDialog { onReload() }
    }
}

@Composable
private fun LiveAttention(coords: List<Coord>, o: Overview, onReload: () -> Unit) {
    val scope = rememberCoroutineScope()
    val canManageRobots = Permissions.can("ROBOTS_MANAGE")
    // Only people pause robots (the server never does it by itself), so a paused one needs nothing here.
    val trouble = coords.filter { it.enabled && it.status != "paused" && (it.status in setOf("stale", "not_picked_up") || it.needsWakeTask || it.wakeBroken) }
    val dismissible = trouble.filter { !it.needsWakeTask && !it.wakeBroken }
    val failed = o.deliveries24h?.get("failed") ?: 0
    E("section", "card") {
        E("div", "ch") {
            E("div", "row", "gap:8px") {
                E("h3") { T("Needs you") }
                val count = trouble.size + (if (failed > 0) 1 else 0) + o.waitingApprovalTotal
                if (count > 0) E("span", "bdg") { T("$count") }
            }
            if (canManageRobots && dismissible.size >= 2) E("button", "btn sm txt", onClick = {
                scope.launch {
                    var ok = 0
                    for (c in dismissible) {
                        try { api("POST", "/api/coordinators/${c.id}/dismiss", json()); ok++ } catch (_: Throwable) {}
                    }
                    if (ok > 0) { Ui.toast("Dismissed $ok alert${if (ok == 1) "" else "s"}"); onReload() }
                }
            }) { Icon("close", "s"); T("Dismiss all") }
        }
        if (trouble.isEmpty() && failed == 0 && o.waitingApproval.isEmpty()) { E("p", "mut", "margin:0") { T("Nothing right now.") }; return@E }
        E("div", "rows", "margin:0 -12px") {
            o.waitingApproval.forEach {
                WaitingRow(it.project, it.id, it.kind, it.title, it.createdBy, it.updatedAt, Follows.projectName(it.project), onDone = onReload)
            }
            val more = o.waitingApprovalTotal - o.waitingApproval.size
            if (more > 0) E("div", "sub", "padding:8px 12px") { T("$more more wait in their project's Backlog.") }
            trouble.forEach { c ->
                val (tone, label) = c.statusShown()
                E("div", "hov", "align-items:center;flex-wrap:wrap;gap:10px") {
                    E("a", "row grow", "gap:12px;min-width:180px;text-decoration:none;color:inherit", href = "/coordinators?c=${c.id}") {
                        Avatar(c.id)
                        E("div", "grow") {
                            E("div", "t who bot") { T(c.id) }
                            E("div", "sub") { T(wakeCause(c.wakeState, c.wakeFix, c.wakeProblem, c.wakeTrigger, c.oldTaskWakes) ?: "${c.project} · ${c.runtimeLabel}") }
                        }
                    }
                    E("span", "pill $tone") { T(label) }
                    when {
                        c.needsWakeTask || c.wakeBroken -> WakeSteps(c.id, c.project, c.wakeTrigger, c.wakeFix)
                        canManageRobots && c.status == "not_picked_up" -> {
                            E("button", "btn sm txt", title = "Dismiss alert", onClick = {
                                scope.launch {
                                    try { api("POST", "/api/coordinators/${c.id}/dismiss", json()); Ui.toast("Dismissed ${c.id}"); onReload() }
                                    catch (e: Throwable) { Ui.toast("Dismiss failed: ${e.message}") }
                                }
                            }) { T("Dismiss") }
                            E("button", "btn sm tonal", onClick = {
                                scope.launch {
                                    try { api("POST", "/api/coordinators/${c.id}/resend", json()); Ui.toast("Wake re-sent to ${c.id}"); onReload() }
                                    catch (e: Throwable) { Ui.toast("Resend failed: ${e.message}") }
                                }
                            }) { Icon("refresh", "s"); T("Resend") }
                        }
                        canManageRobots && c.status == "stale" -> E("button", "btn sm txt", title = "Dismiss alert", onClick = {
                            scope.launch {
                                try { api("POST", "/api/coordinators/${c.id}/dismiss", json()); Ui.toast("Dismissed ${c.id}"); onReload() }
                                catch (e: Throwable) { Ui.toast("Dismiss failed: ${e.message}") }
                            }
                        }) { T("Dismiss") }
                    }
                }
            }
            if (failed > 0) E("a", href = Route.Later("deliveries").path) {
                E("span", "kind bug") { Icon("error") }
                E("div", "grow") { E("div", "t") { T("$failed failed wake${if (failed == 1) "" else "s"} in the last 24 h") } }
                Icon("chevron_right")
            }
        }
    }
}

@Composable
private fun LiveProjects(o: Overview, byProjectCoords: Map<String, List<Coord>>, onReload: () -> Unit) {
    val canWriteProjects = Permissions.can("PROJECTS_WRITE")
    val canEditAnyProject = canWriteProjects || Projects.list.any { !it.hidden && Permissions.can("PROJECTS_WRITE", it.id) }
    // Every column so far is about robots.
    val pluginCols = if (Permissions.lacks("ROBOTS_READ")) emptyList() else LocalWebPlugins.current.overviewProjectColumns
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }
    var colsOpen by remember { mutableStateOf(false) }
    var selectedTags by remember { mutableStateOf<Set<String>>(emptySet()) }

    // Default sorted by Priority (highest priority / nearest deadline first).
    // Clicking any column header cycles: natural (1) -> reversed (-1) -> neutral (null, no sort).
    var sortCol by remember { mutableStateOf<String?>("priority") }
    var sortDir by remember { mutableStateOf(1) }

    fun clickSort(col: String) {
        if (sortCol != col) {
            sortCol = col
            sortDir = 1
        } else if (sortDir == 1) {
            sortDir = -1
        } else {
            sortCol = null
            sortDir = 1
        }
    }

    fun pidOf(x: String) = Projects.list.firstOrNull { it.id.equals(x, true) || it.name.equals(x, true) }?.id ?: x.lowercase()
    fun infoOf(id: String) = Projects.list.firstOrNull { it.id.equals(id, true) }
    fun nameOf(id: String) = infoOf(id)?.name ?: id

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

    fun priorityScore(pid: String): Long {
        val top = prioByProj[pid].orEmpty().firstOrNull() ?: return 9_999_999L
        val days = if (top.deadline.isNotBlank()) (top.daysUntil ?: deadlineDaysUntil(top.deadline)) else null
        val urgentBucket = when {
            days != null && days <= 0 -> 0L
            days == 1 -> 1L
            else -> 2L
        }
        val dayTie = if (urgentBucket < 2L && days != null) (days + 10_000).coerceAtLeast(0).toLong() else 0L
        return urgentBucket * 100_000L + dayTie * 10L + top.priority.toLong()
    }

    fun statusOrder(raw: String): Int = when (raw.trim().lowercase()) {
        "active", "" -> 0
        "planning", "idea" -> 1
        "paused", "parked", "dormant", "shelved" -> 2
        "done" -> 3
        "archived", "retired" -> 4
        "cancelled", "canceled" -> 5
        else -> 6
    }

    val hidden = Projects.list.filter { it.hidden }.map { it.id }.toSet()
    val known = Projects.list.filter { !it.hidden }.map { it.id }
    val baseNames = (known + counts.keys + byProjectCoords.keys).distinct().filter { it !in hidden }

    val allProjectTags: List<Pair<String, Int>> = buildMap<String, MutableList<String>> {
        baseNames.forEach { pid ->
            infoOf(pid)?.tags.orEmpty().forEach { rawTag ->
                val key = rawTag.lowercase()
                getOrPut(key) { mutableListOf() }.add(rawTag)
            }
        }
    }.values
        .map { occurrences -> occurrences.first() to occurrences.size }
        .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase() })

    val filteredBaseNames = if (selectedTags.isEmpty()) {
        baseNames
    } else {
        baseNames.filter { pid ->
            val pTags = infoOf(pid)?.tags.orEmpty().map { it.lowercase() }.toSet()
            selectedTags.all { it in pTags }
        }
    }

    val names = if (sortCol == null) {
        filteredBaseNames
    } else {
        val activeCol = sortCol!!
        val activeDir = sortDir
        filteredBaseNames.sortedWith(Comparator { a, b ->
            val primary = when {
                activeCol == "project" -> nameOf(a).compareTo(nameOf(b), ignoreCase = true) * activeDir
                activeCol == "priority" -> {
                    val cmp = priorityScore(a).compareTo(priorityScore(b))
                    if (cmp != 0) cmp * activeDir else (counts[b] ?: 0).compareTo(counts[a] ?: 0) * activeDir
                }
                activeCol == "status" -> {
                    val sa = infoOf(a)?.status ?: "active"
                    val sb = infoOf(b)?.status ?: "active"
                    val oc = statusOrder(sa).compareTo(statusOrder(sb))
                    (if (oc != 0) oc else sa.compareTo(sb, ignoreCase = true)) * activeDir
                }
                activeCol == "open" -> {
                    val va = counts[a] ?: 0
                    val vb = counts[b] ?: 0
                    vb.compareTo(va) * activeDir
                }
                activeCol.startsWith("state:") -> {
                    val st = activeCol.removePrefix("state:")
                    val va = stateByProj[a]?.get(st) ?: 0
                    val vb = stateByProj[b]?.get(st) ?: 0
                    vb.compareTo(va) * activeDir
                }
                activeCol == "plugin:robots" -> {
                    val va = byProjectCoords[a]?.size ?: 0
                    val vb = byProjectCoords[b]?.size ?: 0
                    vb.compareTo(va) * activeDir
                }
                activeCol.startsWith("cf:") -> {
                    val key = activeCol.removePrefix("cf:")
                    val rawA = infoOf(a)?.customFields?.get(key).orEmpty()
                    val rawB = infoOf(b)?.customFields?.get(key).orEmpty()
                    val va = parseProjectPropertyLink(rawA, key)?.first ?: rawA
                    val vb = parseProjectPropertyLink(rawB, key)?.first ?: rawB
                    when {
                        va.isEmpty() && vb.isEmpty() -> 0
                        va.isEmpty() -> 1
                        vb.isEmpty() -> -1
                        else -> va.compareTo(vb, ignoreCase = true) * activeDir
                    }
                }
                else -> 0
            }
            if (primary != 0) primary
            else {
                val openCmp = (counts[b] ?: 0).compareTo(counts[a] ?: 0)
                if (openCmp != 0) openCmp else nameOf(a).compareTo(nameOf(b), ignoreCase = true)
            }
        })
    }

    val customPropKeys = baseNames
        .flatMap { pid -> infoOf(pid)?.customFields?.keys.orEmpty() }
        .distinct()

    val pluginByKey = pluginCols.associateBy { "plugin:${it.id}" }

    // Default column order: Status -> Open -> item states (In progress, Blocked, In review, Ready, Backlog, Inbox) -> plugin cols -> project properties
    val allColDefs = buildList {
        add(OverviewColumnDef("status", "Status", "flag", defaultVisible = true, centered = true, descNatural = false, track = "96px"))
        add(
            OverviewColumnDef(
                key = "open",
                label = "Open",
                icon = "list",
                defaultVisible = true,
                centered = true,
                descNatural = true,
                track = "72px",
                tooltip = "Total open items (excludes Done and Dropped)",
            ),
        )
        OVERVIEW_STATE_ORDER.forEach { st ->
            val si = stateInfo(st)
            add(
                OverviewColumnDef(
                    key = "state:$st",
                    label = si.label,
                    icon = si.icon,
                    iconColor = stateIconColor(st),
                    defaultVisible = st in OVERVIEW_STATE_DEFAULT_VISIBLE,
                    centered = true,
                    descNatural = true,
                    track = if (st == "in_progress" || st == "review") "92px" else "80px",
                ),
            )
        }
        pluginCols.forEach { pc ->
            add(
                OverviewColumnDef(
                    key = "plugin:${pc.id}",
                    label = pc.label,
                    icon = pc.icon,
                    defaultVisible = true,
                    centered = pc.alignCenter,
                    descNatural = true,
                    track = "minmax(88px, 120px)",
                ),
            )
        }
        customPropKeys.forEach { pk ->
            add(
                OverviewColumnDef(
                    key = "cf:$pk",
                    label = pk,
                    icon = "link",
                    defaultVisible = true,
                    centered = true,
                    descNatural = false,
                    track = "minmax(112px, 150px)",
                ),
            )
        }
    }
    val defByKey = allColDefs.associateBy { it.key }
    val defaultKeyOrder = allColDefs.map { it.key }
    val orderedCols = OverviewPrefs.orderedKeys(defaultKeyOrder).mapNotNull { defByKey[it] }
    val visibleCols = orderedCols.filter { OverviewPrefs.isColVisible(it.key, it.defaultVisible) }

    // Synchronized CSS Grid column tracks shared across header and every project row for exact pixel alignment.
    val gridCols = buildList {
        add("minmax(150px, 1.15fr)") // Project
        add("minmax(180px, 1.85fr)") // Priority
        visibleCols.forEach { add(it.track) }
    }.joinToString(" ")

    E("section", "card") {
        E("div", "ch") {
            E("h3") { T("Projects") }
            if (allProjectTags.isNotEmpty() || selectedTags.isNotEmpty()) {
                val activeCount = selectedTags.size
                val singleLabel = if (activeCount == 1) {
                    val key = selectedTags.first()
                    allProjectTags.firstOrNull { it.first.equals(key, ignoreCase = true) }?.first ?: key
                } else null
                val chipLabel = when {
                    activeCount == 0 -> "Tags"
                    singleLabel != null -> singleLabel
                    else -> "Tags ($activeCount)"
                }
                Button({
                    classes("chip", "ov-tag-filter")
                    attr("type", "button")
                    attr("title", if (activeCount == 0) "Filter projects by tag" else "Filtered by $activeCount tag${if (activeCount == 1) "" else "s"}")
                    attr("aria-label", "Filter projects by tag")
                    attr("aria-haspopup", "menu")
                    attr("aria-pressed", (activeCount > 0).toString())
                    onClick { e ->
                        e.stopPropagation()
                        val items = buildList {
                            add(
                                MenuItem(
                                    icon = "folder",
                                    label = "All projects",
                                    count = baseNames.size,
                                    checked = selectedTags.isEmpty(),
                                ) { selectedTags = emptySet() },
                            )
                            allProjectTags.forEachIndexed { idx, (tag, count) ->
                                val norm = tag.lowercase()
                                val on = norm in selectedTags
                                add(
                                    MenuItem(
                                        icon = "",
                                        label = tag,
                                        lead = {
                                            Span({
                                                classes("ptag-dot")
                                                style { property("--tag-h", tagHue(tag).toString()) }
                                            })
                                        },
                                        count = count,
                                        checked = on,
                                        dividerBefore = idx == 0,
                                    ) {
                                        selectedTags = if (on) selectedTags - norm else selectedTags + norm
                                    },
                                )
                            }
                        }
                        openMenu(e.nativeEvent, items)
                    }
                }) {
                    Icon("tag", "s")
                    Span({ classes("ell") }) { Text(chipLabel) }
                    Icon("expand_more", "s")
                }
            }
            Div({ classes("anchor") }) {
                Button({
                    classes("ib")
                    if (colsOpen) classes("on")
                    attr("type", "button")
                    attr("title", "Columns")
                    attr("aria-label", "Columns")
                    attr("aria-haspopup", "menu")
                    attr("aria-expanded", colsOpen.toString())
                    onClick { e ->
                        e.stopPropagation()
                        colsOpen = !colsOpen
                    }
                }) { Icon("tune") }
                if (colsOpen) {
                    space.ditto.web.ui.MenuScrim { colsOpen = false }
                    Div({
                        classes("pop", "sheet", "ov-cols-pop")
                        attr("role", "menu"); attr("tabindex", "-1")
                        onClick { it.stopPropagation() }
                        onKeyDown { e ->
                            val menu = e.currentTarget as? org.w3c.dom.HTMLElement ?: return@onKeyDown
                            space.ditto.web.ui.handleMenuKeyDown(e.nativeEvent as org.w3c.dom.events.KeyboardEvent, menu, onClose = { colsOpen = false })
                        }
                        onMouseMove { e ->
                            val menu = e.currentTarget as? org.w3c.dom.HTMLElement ?: return@onMouseMove
                            space.ditto.web.ui.focusMenuRowOnHover(e.nativeEvent as org.w3c.dom.events.MouseEvent, menu)
                        }
                        ref { el ->
                            val before = kotlinx.browser.document.activeElement as? org.w3c.dom.HTMLElement
                            el.focus()
                            onDispose { if (kotlinx.browser.document.activeElement == null || kotlinx.browser.document.activeElement === kotlinx.browser.document.body) before?.focus() }
                        }
                    }) {
                        Div({
                            ref { el ->
                                val end = sortByDragging(el) { d -> OverviewPrefs.moveCol(d.moved, d.beside, defaultKeyOrder, insertAfter = !d.before) }
                                onDispose { end() }
                            }
                        }) {
                            orderedCols.forEach { col ->
                                val isVis = OverviewPrefs.isColVisible(col.key, col.defaultVisible)
                                Div({
                                    classes("mi")
                                    if (isVis) classes("on")
                                    attr("data-drag", col.key); attr("data-group", "")
                                    attr("role", "menuitemcheckbox"); attr("aria-checked", isVis.toString()); attr("tabindex", "-1"); attr("title", "Drag to change the order")
                                    onClick { OverviewPrefs.toggleCol(col.key, col.defaultVisible) }
                                }) {
                                    E("span", "ov-col-ic", col.iconColor?.let { "color:$it" }) { Icon(col.icon, "s") }
                                    E("span", "grow ell") { T(col.label) }
                                    if (isVis) E("span", "mchk") { Icon("check", "s") }
                                }
                            }
                        }
                        if (canEditAnyProject) {
                            E("div", "mdiv", attrs = mapOf("role" to "separator"))
                            Button({
                                classes("mi")
                                attr("type", "button")
                                attr("role", "menuitem")
                                attr("tabindex", "-1")
                                onClick {
                                    colsOpen = false
                                    manageCustomColumnsDialog { onReload() }
                                }
                            }) {
                                E("span", "ov-col-ic") { Icon("edit", "s") }
                                E("span", "grow ell") { T("Custom properties…") }
                            }
                        }
                    }
                }
            }
            if (canWriteProjects) E("button", "btn sm txt", onClick = { newProjectDialog { onReload() } }) { Icon("add"); T("New") }
        }

        if (baseNames.isEmpty()) { E("p", "mut", "margin:0") { T("No projects yet.") }; return@E }
        if (names.isEmpty()) {
            E("div", "row sp", "gap:12px;padding:6px 0") {
                E("span", "mut") { T("No projects match the selected tags.") }
                E("button", "btn sm tonal", attrs = mapOf("type" to "button"), onClick = { selectedTags = emptySet() }) { T("Clear") }
            }
            return@E
        }

        E("div", "ov-tbl-wrap") {
            E("div", "ov-grid", "--ov-cols:$gridCols") {
                // Sortable header row (sorted by Priority by default; clicking cycles natural -> reversed -> neutral)
                @Composable
                fun SortHead(colKey: String, label: String, centered: Boolean, descNatural: Boolean = false, tooltip: String? = null, icon: String? = null) {
                    val isActive = sortCol == colKey
                    val isDown = if (descNatural) sortDir == 1 else sortDir == -1
                    val tip = if (!tooltip.isNullOrBlank()) "$tooltip — click to sort" else "Sort by $label"
                    E(
                        "button",
                        "ov-h ov-h-btn" + (if (centered) " ov-c" else "") + (if (isActive) " sorted explicit" else ""),
                        title = tip,
                        attrs = mapOf("type" to "button"),
                        onClick = { clickSort(colKey) },
                    ) {
                        icon?.let { Icon(it, "s") }
                        E("span") { T(label) }
                        if (isActive) {
                            Icon(if (isDown) "keyboard_arrow_down" else "keyboard_arrow_up", "s")
                        }
                    }
                }
                E("div", "ov-head") {
                    SortHead("project", "Project", centered = false, descNatural = false)
                    SortHead("priority", "Priority", centered = false, descNatural = true)
                    visibleCols.forEach { col ->
                        SortHead(col.key, col.label, centered = col.centered, descNatural = col.descNatural, tooltip = col.tooltip, icon = col.icon)
                    }
                }

                // Project entries (unified M3 expandable cards)
                names.forEach { pid ->
                    val info = infoOf(pid)
                    val name = nameOf(pid)
                    val stMap = stateByProj[pid].orEmpty()
                    val openCnt = counts[pid] ?: 0
                    val topItems = prioByProj[pid].orEmpty()
                    val isExp = pid in expanded
                    fun toggleRow() {
                        expanded = if (isExp) expanded - pid else expanded + pid
                    }

                    E("div", if (isExp) "ov-entry open" else "ov-entry") {
                        Div({
                            classes("ov-row")
                            attr("aria-expanded", isExp.toString())
                            onClick { e ->
                                val tgt = e.nativeEvent.target as? org.w3c.dom.Element
                                if (tgt?.closest("a, button") == null) toggleRow()
                            }
                        }) {
                            // 1. Expand chevron and project name
                            E("div", "ov-cell") {
                                E(
                                    "button", "ov-more",
                                    title = if (isExp) "Hide priority items" else "Show priority items",
                                    attrs = mapOf("type" to "button", "aria-expanded" to isExp.toString(), "aria-label" to "Priority items of $name"),
                                    onClick = { toggleRow() },
                                ) { Icon("chevron_right", "s") }
                                E("a", "row ov-proj-link", href = "/p/$pid/items") {
                                    ProjectMark(name, "xs", pid)
                                    ProjectWordmark(name)
                                }
                            }

                            // 2. Priority (the top item)
                            E("div", "ov-cell ov-prio-cell") {
                                val top = topItems.firstOrNull()
                                if (top == null) {
                                    E("span", "small mut") { T("—") }
                                } else {
                                    E("a", "ov-prio-link", href = "/p/$pid/items/${top.id}", title = "${top.id}: ${top.title}") {
                                        Prio(top.priority)
                                        E("span", "key") { T(top.id) }
                                        E("span", "ov-prio-title ell") { T(top.title) }
                                        if (top.deadline.isNotBlank() && (top.daysUntil ?: deadlineDaysUntil(top.deadline) ?: 99) <= 1) {
                                            val (dLbl, dTone) = deadlineDisplay(top.deadline, top.daysUntil)
                                            E("span", "pill due-chip $dTone") { Icon("schedule"); T(dLbl) }
                                        }
                                    }
                                }
                            }

                            // 3+. Ordered configurable columns (Status, Open, States, Plugin cols, Project properties)
                            visibleCols.forEach { col ->
                                when {
                                    col.key == "status" -> {
                                        E("div", "ov-cell ov-c") {
                                            val stRaw = info?.status ?: "active"
                                            val stTone = projectStatusTone(stRaw)
                                            val stLbl = projectStatusLabel(stRaw)
                                            if (info != null && Permissions.can("PROJECTS_WRITE", info.id)) {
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
                                    col.key == "open" -> {
                                        E("div", "ov-cell ov-c") {
                                            E(
                                                "a",
                                                if (openCnt > 0) "ov-cnt num" else "ov-cnt zero num",
                                                href = "/p/$pid/items",
                                                title = "View all $openCnt open items in $name (excludes Done and Dropped)",
                                            ) { T(openCnt.toString()) }
                                        }
                                    }
                                    col.key.startsWith("state:") -> {
                                        val st = col.key.removePrefix("state:")
                                        val cnt = stMap[st] ?: 0
                                        val tone = stateCountTone(st)
                                        val cls = if (cnt > 0) "ov-cnt $tone num".trim() else "ov-cnt zero num"
                                        E("div", "ov-cell ov-c") {
                                            E(
                                                "a",
                                                cls,
                                                href = "/p/$pid/items?state=$st",
                                                title = "View $cnt ${col.label.lowercase()} items in $name",
                                            ) { T(cnt.toString()) }
                                        }
                                    }
                                    col.key.startsWith("plugin:") -> {
                                        val pc = pluginByKey[col.key]
                                        if (pc != null) {
                                            E("div", if (pc.alignCenter) "ov-cell ov-c" else "ov-cell") {
                                                pc.renderCell(pid)
                                            }
                                        }
                                    }
                                    col.key.startsWith("cf:") -> {
                                        val propKey = col.key.removePrefix("cf:")
                                        E("div", "ov-cell ov-c") {
                                            val v = info?.customFields?.get(propKey).orEmpty()
                                            if (v.isEmpty()) {
                                                E("span", "small mut") { T("—") }
                                            } else {
                                                val parsedLink = parseProjectPropertyLink(v, propKey)
                                                if (parsedLink != null) {
                                                    val (linkLabel, safeHref) = parsedLink
                                                    E("a", "ov-link", href = safeHref, attrs = mapOf("target" to "_blank", "rel" to "noopener noreferrer"), title = safeHref) {
                                                        T(linkLabel)
                                                        Icon("open_in_new", "s")
                                                    }
                                                } else {
                                                    E("span", "small ell", title = v) { T(v) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Cohesive M3 Expressive expanded segmented list (no nested box-in-box, no redundant header)
                        if (isExp) {
                            E("div", "ov-exp-panel") {
                                if (topItems.isEmpty()) {
                                    E("div", "ov-exp-empty small mut") { T("No open items in $name.") }
                                } else {
                                    E("div", "ov-seg") {
                                        topItems.take(5).forEach { item ->
                                            OverviewPriorityItemRow(item)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val shownByState: Map<String, Int> = if (selectedTags.isEmpty()) {
            o.byState
        } else {
            buildMap {
                names.forEach { pid ->
                    stateByProj[pid].orEmpty().forEach { (st, n) ->
                        put(st, (get(st) ?: 0) + n)
                    }
                }
            }
        }
        val total = shownByState.filterKeys { it in STATE_COLOR }.values.sum()
        if (total > 0) {
            E("div", "split", "margin:14px 0 8px") {
                STATE_COLOR.forEach { (st, c) -> val n = shownByState[st] ?: 0; if (n > 0) E("i", style = "flex:$n;background:$c", title = "${stateInfo(st).label}: $n") }
            }
            E("div", "row wrap small mut", "gap:6px 16px") {
                STATE_COLOR.forEach { (st, c) ->
                    val n = shownByState[st] ?: 0
                    if (n > 0) E("span", "row", "gap:6px") { E("i", "dot", "background:$c"); T("${stateInfo(st).label} $n") }
                }
            }
        }
    }
}

@Composable
private fun OverviewPriorityItemRow(item: OverviewItem) {
    val href = "/p/${item.project}/items/${item.id}"
    E("a", "ov-pitem", href = href) {
        Prio(item.priority, label = false)
        E("span", "key") { T(item.id) }
        E("span", "ov-pitem-ttl grow ell") { T(item.title) }
        if (item.deadline.isNotBlank()) {
            val (dLbl, dTone) = deadlineDisplay(item.deadline, item.daysUntil)
            E("span", "pill due-chip $dTone", title = "Deadline: ${item.deadline}") { Icon("schedule", "s"); T(dLbl) }
        }
        if (!item.approved) UnapprovedPill()
        StatePill(item.state)
        if (item.assignees.isNotEmpty()) Avatars(item.assignees.take(2))
    }
}

@Composable
private fun LiveComingUp(items: List<OverviewItem>) {
    E("section", "card") {
        E("div", "ch") {
            E("h3") { T("Coming up") }
            if (items.isNotEmpty()) E("span", "small mut num end") { T("${items.size} with deadline") }
        }
        if (items.isEmpty()) {
            E("p", "mut", "margin:0") { T("No upcoming deadlines. Add an optional deadline on any item to see it here.") }
            return@E
        }
        E("div", "rows ov-scroll", "margin:0 -12px") {
            items.take(50).forEach { item ->
                val (dLbl, dTone) = deadlineDisplay(item.deadline, item.daysUntil)
                val projName = Projects.byId(item.project)?.name ?: item.project
                E("a", "ov-due-row", href = "/p/${item.project}/items/${item.id}") {
                    KindBadge(item.kind)
                    E("div", "grow", "min-width:0") {
                        E("div", "t ell") { T(item.title) }
                        E("div", "sub ell") { T("${item.id}, $projName") }
                    }
                    if (!item.approved) UnapprovedPill()
                    E("span", "pill due-chip $dTone", title = "Deadline: ${item.deadline}") { Icon("schedule"); T(dLbl) }
                }
            }
        }
    }
}

@Composable
private fun LiveCompleted14d(items: List<OverviewItem>, total: Int) {
    E("section", "card") {
        E("div", "ch") {
            E("h3") { T("Completed") }
            E("span", "pill") { T("14 days") }
            if (total > 0) E("span", "small mut num end") { T(total.toString()) }
        }
        if (items.isEmpty()) {
            E("p", "mut", "margin:0") { T("No items completed in the last 14 days.") }
            return@E
        }
        E("div", "rows ov-scroll", "margin:0 -12px") {
            items.take(50).forEach { item ->
                val projName = Projects.byId(item.project)?.name ?: item.project
                val doneWhen = ago(item.completedAt.ifBlank { item.updatedAt })
                E("a", "ov-done-row", href = "/p/${item.project}/items/${item.id}") {
                    KindBadge(item.kind)
                    E("div", "grow", "min-width:0") {
                        E("div", "t ell") { T(item.title) }
                        E("div", "sub ell") { T("${item.id}, $projName") }
                    }
                    if (item.assignees.isNotEmpty()) Avatars(item.assignees.take(2))
                    if (doneWhen.isNotEmpty()) E("span", "time") { T(doneWhen) }
                }
            }
        }
    }
}

@Composable
private fun LiveToday(o: Overview) {
    val delivered = o.deliveries24h.orEmpty()
    val wakes = delivered.values.sum()
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Last 24 hours") } }
        E("div", "col", "gap:16px") {
            if (wakes > 0) {
                val acked = delivered["acked"] ?: 0
                val failed = delivered["failed"] ?: 0
                val pct = (acked * 100 / wakes).coerceIn(0, 100)
                val tone = if (failed > 0 && acked == 0) "err" else ""
                Meter("Wakes", "$acked of $wakes picked up", pct, tone)
            } else {
                E("div", "row sp small") { E("span") { T("Wakes") }; E("span", "mut num") { T(if (o.deliveries24h == null) "Not known" else "0") } }
            }
            if (delivered.isNotEmpty()) {
                E("div", "row wrap small mut", "gap:6px 16px") {
                    delivered.forEach { (st, n) -> E("span") { T("${st.replaceFirstChar { it.uppercase() }} $n") } }
                }
            }
        }
    }
}
