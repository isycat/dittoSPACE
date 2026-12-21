package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.jetbrains.compose.web.dom.Option
import org.jetbrains.compose.web.dom.Select
import space.ditto.web.core.LocalWebPlugins
import space.ditto.web.ui.Avatars
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.Prio
import space.ditto.web.ui.StatePill
import space.ditto.web.ui.T
import kotlin.math.roundToInt

private val FLOW_RANGES = listOf(
    "7d" to "7d",
    "14d" to "14d",
    "30d" to "30d",
    "90d" to "90d",
    "all" to "All",
)

private val PHASE_COLORS = mapOf(
    "inbox" to "var(--mut)",
    "backlog" to "var(--sec-c)",
    "ready" to "var(--ter)",
    "in_progress" to "var(--pri)",
    "review" to "var(--warn)",
    "blocked" to "var(--err)",
)

private fun formatHours(hours: Double): String {
    if (hours <= 0.0) return "—"
    if (hours < 1.0) return "${(hours * 60.0).roundToInt().coerceAtLeast(1)}m"
    if (hours < 24.0) {
        val rounded = (hours * 10.0).roundToInt() / 10.0
        return "${rounded}h"
    }
    val days = hours / 24.0
    val roundedDays = (days * 10.0).roundToInt() / 10.0
    return "${roundedDays}d"
}

/**
 * Global Time-in-Phase screen (`/flow`, intentionally separate from Overview).
 * Shows how long tasks sit in each workflow phase, filterable by Project, Assignee, and Time range,
 * plus an extension slot for a future optional local-only ActivityWatch (or equivalent) plugin.
 */
@Composable
fun FlowScreen() {
    var projectFilter by remember { mutableStateOf("") }
    var assigneeFilter by remember { mutableStateOf("") }
    var rangeFilter by remember { mutableStateOf("30d") }

    val query = buildString {
        append("/api/metrics/phase-time?range=$rangeFilter")
        if (projectFilter.isNotBlank()) append("&project=$projectFilter")
        if (assigneeFilter.isNotBlank()) append("&assignee=$assigneeFilter")
    }
    val load = useApi(query, "$projectFilter|$assigneeFilter|$rangeFilter", ::parsePhaseTime)
    val people = LocalPeople.current
    val visibleProjects = Projects.list.filter { !it.hidden }
    val plugins = LocalWebPlugins.current

    PageHead("Time in phase")

    // Filter toolbar: Project · Assignee · Time range
    E("div", "card r20 flow-filters row wrap", "margin-bottom:16px;gap:12px") {
        E("label", "flow-flt") {
            E("span", "lab") { T("Project") }
            Select({
                classes("inp", "flow-sel")
                onChange { e -> projectFilter = e.value.orEmpty() }
            }) {
                Option("", { if (projectFilter.isEmpty()) attr("selected", "") }) { T("All projects") }
                visibleProjects.forEach { p ->
                    Option(p.id, { if (projectFilter == p.id) attr("selected", "") }) { T(p.name) }
                }
            }
        }
        val knownAssignees = buildList {
            val fromData = (load as? Load.Ready)?.value?.assignees.orEmpty()
            addAll(fromData)
            addAll(people.values.map { it.id })
        }.distinct().sorted()
        E("label", "flow-flt") {
            E("span", "lab") { T("Assignee") }
            Select({
                classes("inp", "flow-sel")
                onChange { e -> assigneeFilter = e.value.orEmpty() }
            }) {
                Option("", { if (assigneeFilter.isEmpty()) attr("selected", "") }) { T("Everyone") }
                Option("unassigned", { if (assigneeFilter == "unassigned") attr("selected", "") }) { T("Unassigned") }
                knownAssignees.forEach { id ->
                    val label = people[id]?.name?.takeIf { it != id }?.let { "$it (@$id)" } ?: "@$id"
                    Option(id, { if (assigneeFilter == id) attr("selected", "") }) { T(label) }
                }
            }
        }
        E("div", "flow-flt") {
            E("span", "lab") { T("Time range") }
            E("div", "seg sm", attrs = mapOf("role" to "group", "aria-label" to "Time range")) {
                FLOW_RANGES.forEach { (code, label) ->
                    E(
                        "button",
                        attrs = mapOf("type" to "button", "aria-pressed" to (rangeFilter == code).toString()),
                        onClick = { rangeFilter = code },
                    ) { T(label) }
                }
            }
        }
    }

    when (load) {
        is Load.Loading -> {
            E("div", "card empty") { E("span", "mut") { T("Calculating phase durations…") } }
            return
        }
        is Load.Failed -> {
            E("div", "banner warn") {
                Icon("cloud_off")
                E("div", "grow") {
                    T(
                        if (load.message == "demo") "Time in phase requires the live backend."
                        else "Could not load phase metrics (${load.message}).",
                    )
                }
            }
            return
        }
        is Load.Ready -> {
            val data = load.value
            val maxAvg = (data.phases.maxOfOrNull { maxOf(it.avgHours, it.p90Hours) } ?: 1.0).coerceAtLeast(1.0)
            val slowestPhase = data.phases.filter { it.count > 0 }.maxByOrNull { it.medianHours }
            val inProgStat = data.phases.firstOrNull { it.phase == "in_progress" }
            val blockedStat = data.phases.firstOrNull { it.phase == "blocked" }

            // Summary KPI strip
            E("div", "flow-kpis", "margin-bottom:16px") {
                E("div", "card r20 stat") {
                    E("b", "num") { T(data.itemCount.toString()) }
                    E("span") { T("Tasks in view") }
                }
                E("div", "card r20 stat") {
                    E("b", "num") { T(formatHours(inProgStat?.medianHours ?: 0.0)) }
                    E("span") { T("Median in progress") }
                }
                E("div", "card r20 stat") {
                    E("b", "num") { T(slowestPhase?.let { stateInfo(it.phase).label } ?: "—") }
                    E("span") { T(slowestPhase?.let { "Longest median (${formatHours(it.medianHours)})" } ?: "Longest phase") }
                }
                E("div", "card r20 stat") {
                    E("b", "num") { T((blockedStat?.currentlyIn ?: 0).toString()) }
                    E("span") { T("Currently blocked") }
                }
            }

            // Phase duration breakdown + Local Daily Activity plugin slot
            E("div", "grid cols-2", "margin-bottom:16px") {
                E("section", "card") {
                    E("div", "ch") {
                        E("h3") { T("Time by phase") }
                        E("span", "small mut") { T("Average · Median · P90") }
                    }
                    E("div", "col flow-bars", "gap:14px") {
                        data.phases.forEach { ps ->
                            val st = stateInfo(ps.phase)
                            val color = PHASE_COLORS[ps.phase] ?: "var(--pri)"
                            val avgPct = ((ps.avgHours / maxAvg) * 100.0).coerceIn(0.0, 100.0)
                            val medPct = ((ps.medianHours / maxAvg) * 100.0).coerceIn(0.0, 100.0)
                            E("div", "flow-phase-row") {
                                E("div", "row sp wrap", "gap:8px;margin-bottom:6px") {
                                    E("div", "row", "gap:8px") {
                                        StatePill(ps.phase)
                                        E("span", "small mut num") { T("${ps.currentlyIn} now · ${ps.count} sampled") }
                                    }
                                    E("div", "row small num", "gap:12px") {
                                        E("span") { T("Avg "); E("b") { T(formatHours(ps.avgHours)) } }
                                        E("span", "mut") { T("Med ${formatHours(ps.medianHours)}") }
                                        E("span", "mut") { T("P90 ${formatHours(ps.p90Hours)}") }
                                    }
                                }
                                E("div", "flow-track", title = "${st.label}: avg ${formatHours(ps.avgHours)}, median ${formatHours(ps.medianHours)}, p90 ${formatHours(ps.p90Hours)}") {
                                    if (ps.avgHours > 0.0) {
                                        E("i", "flow-fill", "width:${avgPct.roundToInt().coerceAtLeast(2)}%;background:$color")
                                    }
                                    if (ps.medianHours > 0.0) {
                                        E("span", "flow-med-mark", "left:${medPct.roundToInt()}%", title = "Median: ${formatHours(ps.medianHours)}")
                                    }
                                }
                            }
                        }
                    }
                }

                // Extension slot for optional local-only ActivityWatch (or equivalent) plugin
                E("section", "card flow-slot") {
                    E("div", "ch") {
                        E("h3") { T("Daily activity") }
                        E("span", "pill line") { Icon("computer", "s"); T("Local only") }
                    }
                    if (plugins.dailyActivityPlugins.isNotEmpty()) {
                        plugins.dailyActivityPlugins.forEach { plugin ->
                            plugin.RenderDailyActivitySlot(rangeFilter, assigneeFilter.ifBlank { null })
                        }
                    } else {
                        E("div", "col", "gap:10px") {
                            E("p", "mut", "margin:0") {
                                T("Optional local-only plugin slot for ActivityWatch (or equivalent) to show what you are spending your day on alongside task phase durations.")
                            }
                            E("div", "card flat r20 col", "gap:6px") {
                                E("div", "row", "gap:8px") {
                                    Icon("shield", "s")
                                    E("b", "small") { T("Private & local by design") }
                                }
                                E("p", "small mut", "margin:0") {
                                    T("Window and app activity stays on your local device via the future local app bundle — never uploaded to the cloud server.")
                                }
                            }
                        }
                    }
                }
            }

            // Longest-sitting tasks table
            E("section", "card") {
                E("div", "ch") {
                    E("h3") { T("Longest-sitting tasks") }
                    E("span", "small mut num") { T("Top ${data.items.size} by time in current phase") }
                }
                if (data.items.isEmpty()) {
                    E("p", "mut", "margin:0") { T("No tasks match these filters.") }
                } else {
                    E("div", "ov-tbl-wrap") {
                        E("table", "ov-tbl flow-tbl") {
                            E("thead") {
                                E("tr") {
                                    E("th") { T("Item") }
                                    E("th") { T("Project") }
                                    E("th") { T("Current phase") }
                                    E("th", "ov-th-num") { T("In phase") }
                                    E("th", "ov-th-num") { T("Total tracked") }
                                    E("th", "hide-c") { T("Assignees") }
                                }
                            }
                            E("tbody") {
                                data.items.forEach { item ->
                                    val projName = Projects.byId(item.project)?.name ?: item.project
                                    E("tr", "ov-tr") {
                                        E("td") {
                                            E("a", "row", "gap:8px;color:inherit;text-decoration:none", href = "/p/${item.project}/items/${item.id}") {
                                                Prio(item.priority, label = false)
                                                E("span", "key") { T(item.id) }
                                                E("span", "ell", "font-weight:500") { T(item.title) }
                                            }
                                        }
                                        E("td") { E("span", "small mut nw") { T(projName) } }
                                        E("td") { StatePill(item.state) }
                                        E("td", "ov-td-num") { E("b", "num") { T(formatHours(item.currentPhaseHours)) } }
                                        E("td", "ov-td-num") { E("span", "small mut num") { T(formatHours(item.totalHours)) } }
                                        E("td", "hide-c") {
                                            if (item.assignees.isNotEmpty()) Avatars(item.assignees.take(3))
                                            else E("span", "small mut") { T("—") }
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
