package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import kotlin.js.json
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.Bold
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LOGO_SVG
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.T

/**
 * Overview (mockup "overview"): what needs the owner, projects with their state split and coordinator, activity,
 * today's budget use and devices. The backend does not serve these yet (events, agents, sys/usage, presence),
 * so the screen shows sample values and says so; buttons that would write explain that instead of pretending.
 */
@Composable
fun OverviewScreen() {
    var reload by remember { mutableStateOf(0) }
    val load = useApi("/api/overview", reload) { parseOverview(it) }
    val coords = useApi("/api/coordinators", reload) { (it.coordinators as Array<dynamic>).map(::parseCoord) }
    val canSeeOverview = load is Load.Ready || Config.demo
    HomeProjectsGrid(canSeeBacklog = canSeeOverview)
    if (load is Load.Ready) { LiveOverview(load.value, (coords as? Load.Ready)?.value.orEmpty()) { reload++ }; return }
    val isForbidden = load is Load.Failed && (load.message.contains("forbidden", ignoreCase = true) || load.message.contains("403"))
    if (isForbidden) return
    if (load is Load.Loading) { E("div", "card empty") { E("span", "mut") { T("Loading…") } }; return }
    if (load is Load.Failed && load.message != "demo") E("div", "banner warn", "margin-bottom:16px") { Icon("cloud_off"); E("div", "grow") { T("Could not load the overview (${load.message}).") } }
    if (load is Load.Failed && load.message != "demo") return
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
    E("div", "wspaces", "margin-bottom:24px") {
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
            NeedRow("adjust", "spec", { T("STEP import drops colours on assemblies") }, null, subMono = "dittoCAD#322", subRest = " by jmk-dev, not a collaborator · triage") {
                E("button", "btn sm tonal", onClick = { notYet("Approve") }) { T("Approve") }
                E("button", "btn sm txt", onClick = { notYet("Dismiss") }) { T("Dismiss") }
            }
            NeedRow("merge", "spec", { T("Bump three-mesh-bvh to 0.8.3") }, null, subMono = "ditto3D#88", subRest = " by dependabot · triage") {
                E("button", "btn sm tonal", onClick = { notYet("Approve") }) { T("Approve") }
                E("button", "btn sm txt", onClick = { notYet("Dismiss") }) { T("Dismiss") }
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
    Proj("c", "compost", "var(--ter)", 17, listOf(2, 1, 1, 1, 12), "cmp-coord", "Not picked up", "warn"),
    Proj("3", "ditto3D", null, 41, listOf(7, 6, 4, 3, 21), "d3d-coord", "Paused", "err"),
    Proj("h", "host", "var(--mut)", 12, listOf(2, 1, 0, 0, 9), "host-coord", "Stale", "warn"),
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
                            E("span", "wordmark", "font-size:17px") {
                                if (p.name.startsWith("ditto")) E("span", "nw") { T("ditto"); Bold(p.name.removePrefix("ditto"), "color:${p.accent ?: "var(--pri)"}") }
                                else E("span", "nw", "font-weight:600") { T(p.name) }
                            }
                            E("span", "small mut num") { T("${p.open} open") }
                        }
                        E("div", "split") {
                            p.split.forEachIndexed { i, n -> if (n > 0) E("i", style = "flex:$n;background:${SPLIT[i].first}") }
                        }
                    }
                    E("div", "row hide-c", "width:230px;justify-content:flex-end") {
                        E("span", "who bot") { Avatar(p.agent, "s"); T(p.agent) }
                        E("span", "pill ${p.tone}") { T(p.status) }
                    }
                    Icon("chevron_right")
                }
            }
        }
        E("div", "row wrap small mut", "gap:6px 16px;padding:4px 12px 0") {
            SPLIT.forEach { (c, l) -> E("span", "row", "gap:6px") { E("i", "dot", "background:$c"); T(l) } }
        }
    }
}

@Composable
private fun Activity() {
    E("section", "card") {
        E("div", "ch") { E("h3") { T("Activity") } }
        E("div", "rows", "margin:0 -12px -8px") {
            Act({ Avatar("cad-coord", "s") }, "10:58") { E("span", "who bot") { T("cad-coord") }; T(" moved "); ItemKey("CAD-142"); T(" to "); Bold("In progress", "color:var(--ink)") }
            Act({ Avatar("ella", "s") }, "10:55") { E("span", "who") { T("ella") }; T(" approved comment on "); ItemKey("CAD-142"); T(" 👍") }
            Act({ Avatar("code-coord", "s") }, "10:41") { E("span", "who bot") { T("code-coord") }; T(" opened "); E("span", "mono") { T("dittoCODE#204") }; T(" for "); ItemKey("CODE-57") }
            Act({ E("span", "av sys s") { Icon("shield", "s") } }, "10:37") { E("span", "who bot") { T("sys") }; T(" paused d3d-coord: write budget reached") }
            Act({ Avatar("ella", "s") }, "10:20") { E("span", "who") { T("ella") }; T(" created "); ItemKey("CMP-33") }
            Act({ E("span", "av sys s") { Icon("hub", "s") } }, "10:02") { E("span", "who bot") { T("github") }; T(" "); E("span", "mono") { T("dittoCAD#318") }; T(" merged, linked to "); ItemKey("CAD-139") }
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
            Meter("Database writes", "2,140 / 15,000", 14)
            Meter("Database reads", "3,910 / 40,000", 10)
            Meter("Wakes", "47 / 400", 12)
            Meter("Spend this month", "0 / 500 SEK", 2)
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
            E("div", "grow") { E("div", style = "font-weight:600") { T("DESKTOP-ELLA") }; E("div", "small mut") { T("Online · last ack 10:58") } }
            E("span", "pill ter") { Icon("bedtime", fill = true); T("Quiet") }
        }
        E("div", "row wrap", "gap:6px;margin-top:12px") {
            listOf("Codex", "Antigravity", "Claude 1").forEach { E("span", "pill ok") { E("i", "dot ok"); T(it) } }
            E("span", "pill line") { E("i", "dot"); T("Claude 2") }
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
    E("div", "grid cols-2") {
        E("div", "col", "gap:16px") {
            LiveAttention(coords, o, onReload)
            LiveProjects(o, coords, onReload)
        }
        E("div", "col", "gap:16px") {
            LiveActivity(o.recent)
            LiveToday(o)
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
    // Item counts come keyed by project id, coordinators by project name: fold both onto the project id.
    fun pidOf(x: String) = Projects.list.firstOrNull { it.id.equals(x, true) || it.name.equals(x, true) }?.id ?: x.lowercase()
    fun nameOf(id: String) = Projects.list.firstOrNull { it.id == id }?.name ?: id
    val byProject = coords.groupBy { pidOf(it.project) }
    val counts = o.byProject.entries.groupBy({ pidOf(it.key) }, { it.value }).mapValues { it.value.sum() }
    // Projects marked hidden/test in projects.yaml stay off the overview.
    val hidden = Projects.list.filter { it.hidden }.map { it.id }.toSet()
    val known = Projects.list.filter { !it.hidden }.map { it.id }
    val names = (known + counts.keys + byProject.keys).distinct().filter { it !in hidden }.sortedByDescending { counts[it] ?: 0 }
    E("section", "card") {
        E("div", "ch") {
            E("h3") { T("Projects") }
            E("span", "small mut num") { T("${names.size} project${if (names.size == 1) "" else "s"}" + (o.openItems?.let { " · $it open items" } ?: "")) }
            if (owner) E("button", "btn sm txt", onClick = { newProjectDialog { onReload() } }) { Icon("add"); T("New") }
        }
        if (names.isEmpty()) { E("p", "mut", "margin:0") { T("No projects yet.") }; return@E }
        E("div", "rows", "margin:0 -12px") {
            names.forEach { pid ->
                val name = nameOf(pid)
                val cs = byProject[pid].orEmpty()
                val lead = cs.firstOrNull { it.status != "idle" } ?: cs.firstOrNull()
                E("a", "ovprow", href = "/p/$pid/items") {
                    E("span", "ovname", title = name) { ProjectWordmark(name, "17px") }
                    E("span", "small mut num ovcount") { T("${counts[pid] ?: 0} open") }
                    E("div", "row ovlead") {
                        if (lead != null) {
                            // All of the project's coordinators as one avatar stack, the lead's full name beside it (no "+1" chip, owner 16:51).
                            E("span", "who bot", title = cs.joinToString { it.id }) { space.ditto.web.ui.Avatars(cs.map { it.id }.take(3)); E("span", "ovln") { T(lead.id) } }
                            val (tone, label) = lead.statusShown()
                            E("span", "pill $tone") { T(label) }
                        } else E("span", "small mut") { T(if (Projects.list.firstOrNull { it.id.equals(pid, true) }?.shared == true) "Shared, no owner" else "No coordinator") }
                    }
                    Icon("chevron_right")
                }
            }
        }
        val total = o.byState.filterKeys { it in STATE_COLOR }.values.sum()
        if (total > 0) {
            E("div", "split", "margin:12px 0 8px") {
                STATE_COLOR.forEach { (st, c) -> val n = o.byState[st] ?: 0; if (n > 0) E("i", style = "flex:$n;background:$c", title = "$n") }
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
