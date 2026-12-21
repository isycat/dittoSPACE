package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import org.jetbrains.compose.web.attributes.AttrsScope
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.ElementBuilder
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.TagElement
import org.jetbrains.compose.web.dom.Text
import org.w3c.dom.Element
import space.ditto.web.core.LocalWebPlugins
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.Avatars
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.Prio
import space.ditto.web.ui.RowKind
import space.ditto.web.ui.StatePill
import space.ditto.web.ui.T
import space.ditto.web.ui.openMenu
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

private val FLOW_RANGES = listOf(
    "7d" to "7d",
    "14d" to "14d",
    "30d" to "30d",
    "90d" to "90d",
    "all" to "All",
)

private enum class FlowSeries(val id: String, val label: String, val colorVar: String) {
    CREATED("created", "Created", "var(--ok)"),
    CLOSED("closed", "Closed", "var(--err)"),
    OPEN("open", "Open", "var(--pri)"),
}

private const val SVG_NS = "http://www.w3.org/2000/svg"

@Composable
private fun SvgEl(
    tag: String,
    attrs: (AttrsScope<Element>.() -> Unit)? = null,
    content: (@Composable () -> Unit)? = null,
) {
    val builder = remember(tag) {
        object : ElementBuilder<Element> {
            override fun create(): Element = document.createElementNS(SVG_NS, tag)
        }
    }
    TagElement(
        elementBuilder = builder,
        applyAttrs = attrs,
        content = if (content != null) {
            { content() }
        } else {
            null
        },
    )
}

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

private fun formatStatNum(v: Double): String {
    val r = (v * 10.0).roundToInt() / 10.0
    return if (r == r.toInt().toDouble()) r.toInt().toString() else r.toString()
}

private fun niceAxisMax(rawMax: Int): Int {
    if (rawMax <= 4) return max(4, rawMax)
    val mag = when {
        rawMax <= 10 -> 2
        rawMax <= 25 -> 5
        rawMax <= 100 -> 10
        rawMax <= 250 -> 25
        rawMax <= 500 -> 50
        rawMax <= 1000 -> 100
        else -> 250
    }
    return ceil(rawMax.toDouble() / mag).toInt() * mag
}

/**
 * Builds a smooth monotonic-clamped SVG path through [pts] so curves never overshoot below [baselineY]
 * or above [topY].
 */
private fun smoothLinePath(pts: List<Pair<Double, Double>>, topY: Double, baselineY: Double): String {
    if (pts.isEmpty()) return ""
    if (pts.size == 1) return "M ${r1(pts[0].first)} ${r1(pts[0].second)}"
    val sb = StringBuilder()
    sb.append("M ${r1(pts[0].first)} ${r1(pts[0].second)}")
    for (i in 0 until pts.lastIndex) {
        val p0 = pts[max(0, i - 1)]
        val p1 = pts[i]
        val p2 = pts[i + 1]
        val p3 = pts[minOf(pts.lastIndex, i + 2)]
        val dx = (p2.first - p1.first) / 3.0
        val cp1x = p1.first + dx
        val cp2x = p2.first - dx
        val dy1 = (p2.second - p0.second) / 6.0
        val dy2 = (p3.second - p1.second) / 6.0
        // Clamp control points between neighboring values and plot bounds to avoid spline dip artifacts
        val segMin = minOf(p1.second, p2.second)
        val segMax = maxOf(p1.second, p2.second)
        val cp1y = (p1.second + dy1).coerceIn(segMin, segMax).coerceIn(topY, baselineY)
        val cp2y = (p2.second - dy2).coerceIn(segMin, segMax).coerceIn(topY, baselineY)
        sb.append(" C ${r1(cp1x)} ${r1(cp1y)}, ${r1(cp2x)} ${r1(cp2y)}, ${r1(p2.first)} ${r1(p2.second)}")
    }
    return sb.toString()
}

private fun r1(v: Double): String = ((v * 10.0).roundToInt() / 10.0).toString()

/**
 * Global Time-in-Phase & Flow screen (`/flow`, intentionally separate from Overview).
 * - Material 3 filter bar (Project pill menu · Assignee pill menu · Time range segmented control)
 * - Interactive 3-line Flow graph (Created, Closed, Open at end of day with shaded area) + clickable period columns
 * - Material 3 right-hand detail panel (Created / Closed / Remained open, priority-sorted & capped)
 * - Canonical Material 3 Expressive segmented task list for Longest-sitting tasks
 * - Optional local-only ActivityWatch plugin slot ONLY rendered when a plugin is installed (never per-project)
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

    // Material 3 filter toolbar: Project menu pill · Assignee menu pill · Time range segmented buttons
    E("div", "card r20 flow-filters row wrap", "margin-bottom:16px;gap:12px") {
        // Project M3 menu pill (reuses ProjectMark + openMenu, never a raw HTML <select>)
        val selectedProject = visibleProjects.firstOrNull { it.id == projectFilter }
        E("div", "flow-flt") {
            E("span", "lab") { T("Project") }
            Button({
                classes("row", "flow-pick")
                if (projectFilter.isNotEmpty()) classes("on")
                attr("type", "button")
                attr("aria-haspopup", "menu")
                attr("title", "Filter by project")
                onClick { e ->
                    e.stopPropagation()
                    val items = listOf(
                        MenuItem("hub", "All projects", checked = projectFilter.isEmpty()) { projectFilter = "" },
                    ) + visibleProjects.map { p ->
                        MenuItem(
                            icon = "hub",
                            label = p.name,
                            lead = { ProjectMark(p.name, "xs", p.id) },
                            checked = projectFilter == p.id,
                        ) { projectFilter = p.id }
                    }
                    openMenu(e.nativeEvent, items)
                }
            }) {
                if (selectedProject != null) {
                    ProjectMark(selectedProject.name, "xs", selectedProject.id)
                    E("span", "ell") { T(selectedProject.name) }
                } else {
                    Icon("hub", "s")
                    E("span", "ell") { T("All projects") }
                }
                Icon("expand_more", "s")
            }
        }

        // Assignee M3 menu pill (reuses Avatar + openMenu, never a raw HTML <select>)
        val knownAssignees = buildList {
            val fromData = (load as? Load.Ready)?.value?.assignees.orEmpty()
            addAll(fromData)
            addAll(people.values.map { it.id })
        }.distinct().sorted()
        fun personLabel(id: String): String =
            people[id]?.name?.takeIf { it.isNotBlank() && it != id }?.let { "$it (@$id)" } ?: "@$id"

        E("div", "flow-flt") {
            E("span", "lab") { T("Assignee") }
            Button({
                classes("row", "flow-pick")
                if (assigneeFilter.isNotEmpty()) classes("on")
                attr("type", "button")
                attr("aria-haspopup", "menu")
                attr("title", "Filter by assignee")
                onClick { e ->
                    e.stopPropagation()
                    val items = buildList {
                        add(MenuItem("group", "Everyone", checked = assigneeFilter.isEmpty()) { assigneeFilter = "" })
                        add(MenuItem("radio_button_unchecked", "Unassigned", checked = assigneeFilter == "unassigned") { assigneeFilter = "unassigned" })
                        knownAssignees.forEachIndexed { idx, id ->
                            add(
                                MenuItem(
                                    icon = "person",
                                    label = personLabel(id),
                                    lead = { Avatar(id, "xs") },
                                    checked = assigneeFilter == id,
                                    dividerBefore = idx == 0,
                                ) { assigneeFilter = id },
                            )
                        }
                    }
                    openMenu(e.nativeEvent, items)
                }
            }) {
                when (assigneeFilter) {
                    "" -> {
                        Icon("group", "s")
                        E("span", "ell") { T("Everyone") }
                    }
                    "unassigned" -> {
                        Icon("radio_button_unchecked", "s")
                        E("span", "ell") { T("Unassigned") }
                    }
                    else -> {
                        Avatar(assigneeFilter, "xs")
                        E("span", "ell") { T(personLabel(assigneeFilter)) }
                    }
                }
                Icon("expand_more", "s")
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
            E("div", "card empty") { E("span", "mut") { T("Calculating flow metrics…") } }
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

            // Interactive 3-line Flow chart + Material 3 Right Panel (capped to consistent graph height)
            FlowChartAndPanel(data.series, rangeFilter)

            // Optional local-only ActivityWatch (or equivalent) plugin slot: ONLY rendered when a plugin is installed.
            // Never shown as a placeholder and never per-project.
            if (plugins.dailyActivityPlugins.isNotEmpty()) {
                E("section", "card", "margin-bottom:16px") {
                    E("div", "ch") {
                        E("h3") { T("Daily activity") }
                        E("span", "pill line") { Icon("computer", "s"); T("Local only") }
                    }
                    plugins.dailyActivityPlugins.forEach { plugin ->
                        plugin.RenderDailyActivitySlot(rangeFilter)
                    }
                }
            }

            // Longest-sitting tasks — canonical Material 3 Expressive segmented task list (same .ilist / .it as Backlog)
            E("div", "flow-long-head row sp wrap", "margin:20px 4px 10px") {
                E("div", "row", "gap:8px") {
                    Icon("schedule", "s")
                    E("h3", style = "margin:0;font-size:15px;font-weight:600") { T("Longest-sitting tasks") }
                    E("span", "small mut num") { T(data.items.size.toString()) }
                }
                E("span", "small mut") { T("Sorted by time in current phase") }
            }
            if (data.items.isEmpty()) {
                E("div", "card empty") { E("span", "mut") { T("No tasks match these filters.") } }
            } else {
                Div({ classes("ilist") }) {
                    data.items.forEach { item ->
                        val projName = Projects.byId(item.project)?.name ?: item.project
                        val href = "/p/${item.project}/items/${item.id}"
                        Div({
                            classes("it", "rowlink")
                            onClick { e ->
                                if (!e.ctrlKey && !e.metaKey && !e.shiftKey && !e.altKey && e.button.toInt() == 0 && (e.target as? Element)?.closest("a, button") == null) {
                                    Ui.navigate(href)
                                }
                            }
                        }) {
                            RowKind(item.kind)
                            Div({ classes("ttl") }) {
                                A(withBasePath(href), { classes("t") }) { Text(item.title) }
                            }
                            Div({ classes("meta") }) {
                                E("span", "key") { T(item.id) }
                                Prio(item.priority)
                                E("span", "mut") { T(projName) }
                                E("span", "num") { T("${formatHours(item.currentPhaseHours)} in phase") }
                                if (item.totalHours > item.currentPhaseHours + 0.2) {
                                    E("span", "mut num") { T("${formatHours(item.totalHours)} total") }
                                }
                            }
                            Div({ classes("side") }) {
                                StatePill(item.state)
                                if (item.assignees.isNotEmpty()) Avatars(item.assignees.take(3))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FlowChartAndPanel(series: List<FlowPeriodBucket>, range: String) {
    if (series.isEmpty()) {
        E("section", "card", "margin-bottom:16px") {
            E("p", "mut", "margin:0") { T("No flow data for this selection.") }
        }
        return
    }

    var selectedIdx by remember(series.size, range, series.firstOrNull()?.date, series.lastOrNull()?.date) {
        val defaultIdx = series.indexOfLast { it.created > 0 || it.closed > 0 }.takeIf { it >= 0 } ?: series.lastIndex
        mutableStateOf(defaultIdx)
    }
    var hoveredIdx by remember { mutableStateOf<Int?>(null) }
    var hoveredSeries by remember { mutableStateOf<FlowSeries?>(null) }

    val safeSelectedIdx = selectedIdx.coerceIn(0, series.lastIndex)
    val selectedBucket = series[safeSelectedIdx]
    val readoutBucket = hoveredIdx?.takeIf { it in series.indices }?.let { series[it] } ?: selectedBucket

    // Chart geometry
    val svgW = 680.0
    val svgH = 310.0
    val padL = 40.0
    val padR = 44.0
    val padT = 18.0
    val padB = 34.0
    val plotW = svgW - padL - padR
    val plotH = svgH - padT - padB
    val baseY = padT + plotH

    val maxFlowRaw = series.maxOfOrNull { max(it.created, it.closed) } ?: 0
    val maxOpenRaw = series.maxOfOrNull { it.open } ?: 0
    val useDualAxis = maxOpenRaw > max(maxFlowRaw, 4) * 2.5

    val flowAxisMax = niceAxisMax(if (useDualAxis) maxFlowRaw else max(maxFlowRaw, maxOpenRaw))
    val openAxisMax = if (useDualAxis) niceAxisMax(maxOpenRaw) else flowAxisMax

    val n = series.size
    val colW = plotW / n.toDouble()
    fun xOf(i: Int): Double = padL + (i + 0.5) * colW
    fun yFlow(v: Double): Double = baseY - (v.coerceAtLeast(0.0) / flowAxisMax.toDouble()).coerceIn(0.0, 1.0) * plotH
    fun yOpen(v: Double): Double = baseY - (v.coerceAtLeast(0.0) / openAxisMax.toDouble()).coerceIn(0.0, 1.0) * plotH

    val createdPts = series.mapIndexed { i, b -> xOf(i) to yFlow(b.created.toDouble()) }
    val closedPts = series.mapIndexed { i, b -> xOf(i) to yFlow(b.closed.toDouble()) }
    val openPts = series.mapIndexed { i, b -> xOf(i) to yOpen(b.open.toDouble()) }

    val createdPath = smoothLinePath(createdPts, padT, baseY)
    val closedPath = smoothLinePath(closedPts, padT, baseY)
    val openPath = smoothLinePath(openPts, padT, baseY)
    val openAreaPath = if (openPts.size >= 2) {
        "$openPath L ${r1(openPts.last().first)} ${r1(baseY)} L ${r1(openPts.first().first)} ${r1(baseY)} Z"
    } else if (openPts.size == 1) {
        val x0 = padL
        val x1 = padL + plotW
        val y = openPts[0].second
        "M ${r1(x0)} ${r1(y)} L ${r1(x1)} ${r1(y)} L ${r1(x1)} ${r1(baseY)} L ${r1(x0)} ${r1(baseY)} Z"
    } else ""

    // Compute Min / Avg / Max reference guides when hovering a series
    data class StatLine(val label: String, val value: Double, val rawY: Double, var textY: Double)
    val refLines: List<StatLine> = hoveredSeries?.let { hs ->
        val vals = when (hs) {
            FlowSeries.CREATED -> series.map { it.created.toDouble() }
            FlowSeries.CLOSED -> series.map { it.closed.toDouble() }
            FlowSeries.OPEN -> series.map { it.open.toDouble() }
        }
        val minV = vals.minOrNull() ?: 0.0
        val maxV = vals.maxOrNull() ?: 0.0
        val avgV = if (vals.isEmpty()) 0.0 else vals.sum() / vals.size
        fun yFor(v: Double) = if (hs == FlowSeries.OPEN) yOpen(v) else yFlow(v)
        val raw = listOf(
            StatLine("Max ${formatStatNum(maxV)}", maxV, yFor(maxV), yFor(maxV)),
            StatLine("Avg ${formatStatNum(avgV)}", avgV, yFor(avgV), yFor(avgV)),
            StatLine("Min ${formatStatNum(minV)}", minV, yFor(minV), yFor(minV)),
        ).sortedBy { it.rawY }
        // Nudge overlapping labels vertically so Max / Avg / Min never collide
        for (i in 1 until raw.size) {
            if (raw[i].textY - raw[i - 1].textY < 16.0) {
                raw[i].textY = (raw[i - 1].textY + 16.0).coerceAtMost(baseY - 4.0)
            }
        }
        raw
    }.orEmpty()

    val tickStep = when {
        n <= 8 -> 1
        n <= 16 -> 2
        n <= 32 -> 5
        else -> max(1, n / 7)
    }

    E("div", "flow-split", "margin-bottom:16px") {
        // Left: Interactive 3-line SVG chart card
        E("section", "card flow-chart-card") {
            E("div", "row sp wrap", "gap:8px;margin-bottom:10px") {
                E("div", "row wrap", "gap:10px;align-items:center") {
                    E("h3", style = "margin:0;font-size:15px;font-weight:600") { T("Task flow") }
                    E("span", "small mut") {
                        T("${readoutBucket.fullLabel}  ·  +${readoutBucket.created}  ·  −${readoutBucket.closed}  ·  ${readoutBucket.open} open")
                    }
                }
                // Interactive legend pills (hovering highlights series + shows Min/Avg/Max dotted lines)
                E("div", "flow-legend row wrap", "gap:6px") {
                    FlowSeries.entries.forEach { s ->
                        val active = hoveredSeries == s
                        val dimmed = hoveredSeries != null && !active
                        Div({
                            classes("flow-leg-pill")
                            if (active) classes("active")
                            if (dimmed) classes("dim")
                            attr("title", "Hover to inspect ${s.label} Min / Avg / Max")
                            onMouseEnter { hoveredSeries = s }
                            onMouseLeave { if (hoveredSeries == s) hoveredSeries = null }
                        }) {
                            E("i", "flow-leg-sw" + if (s == FlowSeries.OPEN) " area" else "", "background:${s.colorVar}")
                            E("span") { T(s.label) }
                        }
                    }
                }
            }

            E("div", "flow-svg-wrap") {
                SvgEl(
                    "svg",
                    attrs = {
                        classes("flow-svg")
                        attr("viewBox", "0 0 ${svgW.toInt()} ${svgH.toInt()}")
                        attr("preserveAspectRatio", "xMidYMid meet")
                        attr("role", "img")
                        attr("aria-label", "Created, closed, and end-of-day open tasks over time")
                        onMouseLeave {
                            hoveredIdx = null
                            hoveredSeries = null
                        }
                    },
                ) {
                    SvgEl("defs") {
                        SvgEl("linearGradient", attrs = { attr("id", "flow-open-grad"); attr("x1", "0"); attr("y1", "0"); attr("x2", "0"); attr("y2", "1") }) {
                            SvgEl("stop", attrs = { attr("offset", "0%"); attr("stop-color", "var(--pri)"); attr("stop-opacity", "0.22") })
                            SvgEl("stop", attrs = { attr("offset", "100%"); attr("stop-color", "var(--pri)"); attr("stop-opacity", "0.01") })
                        }
                    }

                    // Horizontal background gridlines & Y-axis labels (4 steps)
                    for (step in 0..4) {
                        val frac = step / 4.0
                        val y = baseY - frac * plotH
                        SvgEl(
                            "line",
                            attrs = {
                                attr("x1", r1(padL)); attr("y1", r1(y))
                                attr("x2", r1(padL + plotW)); attr("y2", r1(y))
                                attr("class", if (step == 0) "flow-axis-line" else "flow-grid-line")
                            },
                        )
                        val leftVal = (flowAxisMax * frac).roundToInt()
                        SvgEl(
                            "text",
                            attrs = {
                                attr("x", r1(padL - 8.0)); attr("y", r1(y + 3.5))
                                attr("text-anchor", "end")
                                attr("class", "flow-axis-txt")
                            },
                        ) { Text(leftVal.toString()) }
                        if (useDualAxis) {
                            val rightVal = (openAxisMax * frac).roundToInt()
                            SvgEl(
                                "text",
                                attrs = {
                                    attr("x", r1(padL + plotW + 8.0)); attr("y", r1(y + 3.5))
                                    attr("text-anchor", "start")
                                    attr("class", "flow-axis-txt open")
                                },
                            ) { Text(rightVal.toString()) }
                        }
                    }

                    // Highlightable clickable vertical period columns (behind curves)
                    series.forEachIndexed { idx, bucket ->
                        val colX = padL + idx * colW
                        val isSel = idx == safeSelectedIdx
                        val isHov = idx == hoveredIdx
                        if (isSel || isHov) {
                            SvgEl(
                                "rect",
                                attrs = {
                                    attr("x", r1(colX + 1.0))
                                    attr("y", r1(padT))
                                    attr("width", r1(max(2.0, colW - 2.0)))
                                    attr("height", r1(plotH))
                                    attr("rx", "6")
                                    attr("class", if (isSel) "flow-col-sel" else "flow-col-hov")
                                },
                            )
                        }
                        if (isSel) {
                            SvgEl(
                                "line",
                                attrs = {
                                    attr("x1", r1(xOf(idx))); attr("y1", r1(padT))
                                    attr("x2", r1(xOf(idx))); attr("y2", r1(baseY))
                                    attr("class", "flow-col-sel-line")
                                },
                            )
                        }
                    }

                    // Shaded area under Open (end-of-day stock curve)
                    val openOpacity = when (hoveredSeries) {
                        null -> "1"
                        FlowSeries.OPEN -> "1"
                        else -> "0.28"
                    }
                    if (openAreaPath.isNotEmpty()) {
                        SvgEl(
                            "path",
                            attrs = {
                                attr("d", openAreaPath)
                                attr("fill", "url(#flow-open-grad)")
                                attr("opacity", openOpacity)
                                attr("style", "transition:opacity .18s;pointer-events:none")
                            },
                        )
                    }

                    // 3 visible curves: Open (lavender), Created (green), Closed (coral/red)
                    fun strokeOf(s: FlowSeries): Pair<String, String> = when (hoveredSeries) {
                        null -> "2.2" to "1"
                        s -> "3" to "1"
                        else -> "1.8" to "0.3"
                    }
                    val (openW, openOp) = strokeOf(FlowSeries.OPEN)
                    val (createdW, createdOp) = strokeOf(FlowSeries.CREATED)
                    val (closedW, closedOp) = strokeOf(FlowSeries.CLOSED)

                    SvgEl("path", attrs = {
                        attr("d", openPath); attr("fill", "none"); attr("stroke", "var(--pri)")
                        attr("stroke-width", openW); attr("stroke-linecap", "round"); attr("stroke-linejoin", "round")
                        attr("opacity", openOp); attr("style", "transition:opacity .18s,stroke-width .15s;pointer-events:none")
                    })
                    SvgEl("path", attrs = {
                        attr("d", createdPath); attr("fill", "none"); attr("stroke", "var(--ok)")
                        attr("stroke-width", createdW); attr("stroke-linecap", "round"); attr("stroke-linejoin", "round")
                        attr("opacity", createdOp); attr("style", "transition:opacity .18s,stroke-width .15s;pointer-events:none")
                    })
                    SvgEl("path", attrs = {
                        attr("d", closedPath); attr("fill", "none"); attr("stroke", "var(--err)")
                        attr("stroke-width", closedW); attr("stroke-linecap", "round"); attr("stroke-linejoin", "round")
                        attr("opacity", closedOp); attr("style", "transition:opacity .18s,stroke-width .15s;pointer-events:none")
                    })

                    // Active/hovered column point markers
                    val focusIdx = hoveredIdx ?: safeSelectedIdx
                    if (focusIdx in series.indices) {
                        @Composable
                        fun dot(pt: Pair<Double, Double>, s: FlowSeries) {
                            val r = if (hoveredSeries == s) "5" else "4"
                            val op = if (hoveredSeries == null || hoveredSeries == s) "1" else "0.3"
                            SvgEl("circle", attrs = {
                                attr("cx", r1(pt.first)); attr("cy", r1(pt.second)); attr("r", r)
                                attr("fill", s.colorVar); attr("stroke", "var(--sc-l)"); attr("stroke-width", "2")
                                attr("opacity", op); attr("style", "pointer-events:none")
                            })
                        }
                        dot(openPts[focusIdx], FlowSeries.OPEN)
                        dot(createdPts[focusIdx], FlowSeries.CREATED)
                        dot(closedPts[focusIdx], FlowSeries.CLOSED)
                    }

                    // Full-width horizontal dotted Min / Avg / Max reference lines when hovering a line
                    hoveredSeries?.let { hs ->
                        refLines.forEach { rl ->
                            SvgEl("line", attrs = {
                                attr("x1", r1(padL)); attr("y1", r1(rl.rawY))
                                attr("x2", r1(padL + plotW)); attr("y2", r1(rl.rawY))
                                attr("stroke", hs.colorVar)
                                attr("stroke-width", "1.2")
                                attr("stroke-dasharray", "3 4")
                                attr("opacity", "0.85")
                                attr("style", "pointer-events:none")
                            })
                            val pillW = (rl.label.length * 6.2 + 12.0).coerceAtLeast(48.0)
                            val pillX = if (hs == FlowSeries.OPEN && useDualAxis) padL + plotW - pillW - 4.0 else padL + 6.0
                            SvgEl("rect", attrs = {
                                attr("x", r1(pillX)); attr("y", r1(rl.textY - 11.0))
                                attr("width", r1(pillW)); attr("height", "15")
                                attr("rx", "4"); attr("fill", "var(--sc-hh)"); attr("opacity", "0.94")
                                attr("style", "pointer-events:none")
                            })
                            SvgEl("text", attrs = {
                                attr("x", r1(pillX + 6.0)); attr("y", r1(rl.textY))
                                attr("fill", hs.colorVar); attr("class", "flow-stat-txt")
                                attr("style", "pointer-events:none")
                            }) { Text(rl.label) }
                        }
                    }

                    // Clickable vertical column hit targets (hover highlights column, click selects period)
                    series.forEachIndexed { idx, bucket ->
                        val colX = padL + idx * colW
                        SvgEl(
                            "rect",
                            attrs = {
                                attr("x", r1(colX))
                                attr("y", r1(padT))
                                attr("width", r1(colW))
                                attr("height", r1(plotH + padB))
                                attr("fill", "transparent")
                                attr("style", "cursor:pointer")
                                onMouseEnter { hoveredIdx = idx }
                                onClick { selectedIdx = idx }
                            },
                        ) {
                            SvgEl("title") {
                                Text("${bucket.fullLabel}: ${bucket.created} created, ${bucket.closed} closed, ${bucket.open} open at midnight")
                            }
                        }
                    }

                    // Invisible wide hit-strokes on top of columns so hovering directly over ANY line triggers Min/Avg/Max
                    @Composable
                    fun hitCurve(d: String, s: FlowSeries) {
                        SvgEl(
                            "path",
                            attrs = {
                                attr("d", d)
                                attr("fill", "none")
                                attr("stroke", "transparent")
                                attr("stroke-width", "12")
                                attr("style", "cursor:pointer")
                                onMouseEnter { hoveredSeries = s }
                                onMouseLeave { if (hoveredSeries == s) hoveredSeries = null }
                                onClick { hoveredIdx?.let { selectedIdx = it } }
                            },
                        )
                    }
                    hitCurve(openPath, FlowSeries.OPEN)
                    hitCurve(closedPath, FlowSeries.CLOSED)
                    hitCurve(createdPath, FlowSeries.CREATED)

                    // X-axis period tick labels
                    series.forEachIndexed { idx, bucket ->
                        val isSel = idx == safeSelectedIdx
                        val showTick = isSel || idx == 0 || idx == series.lastIndex || (idx % tickStep == 0 && (series.lastIndex - idx) >= tickStep / 2)
                        if (showTick) {
                            SvgEl(
                                "text",
                                attrs = {
                                    attr("x", r1(xOf(idx)))
                                    attr("y", r1(baseY + 20.0))
                                    attr("text-anchor", "middle")
                                    attr("class", if (isSel) "flow-axis-txt sel" else "flow-axis-txt")
                                    attr("style", "pointer-events:none")
                                },
                            ) { Text(bucket.label) }
                        }
                    }
                }
            }
            if (useDualAxis) {
                E("div", "row sp small mut", "margin-top:4px;font-size:11.5px") {
                    E("span") { T("Left axis: Created / Closed per period") }
                    E("span", style = "color:var(--pri)") { T("Right axis: Open at midnight") }
                }
            }
        }

        // Right: Material 3 Task Panel (locked to graph height, priority-sorted, capped per section)
        FlowDayDetailPanel(selectedBucket)
    }
}

@Composable
private fun FlowDayDetailPanel(bucket: FlowPeriodBucket) {
    var expandedSec by remember(bucket.date, bucket.endDate) { mutableStateOf<Set<String>>(emptySet()) }

    E("section", "card flow-day-panel") {
        E("div", "flow-day-head") {
            E("div", "row sp wrap", "gap:6px") {
                E("h3", style = "margin:0;font-size:15px;font-weight:600") { T(bucket.fullLabel) }
                E("div", "row", "gap:5px") {
                    E("span", "pill ok num", title = "Created in period") { T("+${bucket.created}") }
                    E("span", "pill err num", title = "Closed in period") { T("−${bucket.closed}") }
                    E("span", "pill pri num", title = "Open at midnight") { T("${bucket.open}") }
                }
            }
        }

        E("div", "flow-day-scroll") {
            FlowDaySection(
                key = "created",
                title = "Created",
                icon = "add",
                color = "var(--ok)",
                totalCount = bucket.created,
                items = bucket.createdItems,
                expanded = "created" in expandedSec,
                onToggleExpand = {
                    expandedSec = if ("created" in expandedSec) expandedSec - "created" else expandedSec + "created"
                },
            )
            FlowDaySection(
                key = "closed",
                title = "Closed",
                icon = "check_circle",
                color = "var(--err)",
                totalCount = bucket.closed,
                items = bucket.closedItems,
                expanded = "closed" in expandedSec,
                onToggleExpand = {
                    expandedSec = if ("closed" in expandedSec) expandedSec - "closed" else expandedSec + "closed"
                },
            )
            FlowDaySection(
                key = "open",
                title = "Remained open",
                icon = "pending",
                color = "var(--pri)",
                totalCount = bucket.open,
                items = bucket.openItems,
                expanded = "open" in expandedSec,
                onToggleExpand = {
                    expandedSec = if ("open" in expandedSec) expandedSec - "open" else expandedSec + "open"
                },
            )
        }
    }
}

private const val FLOW_SECTION_CAP = 5

@Composable
private fun FlowDaySection(
    key: String,
    title: String,
    icon: String,
    color: String,
    totalCount: Int,
    items: List<FlowBucketItem>,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
) {
    E("div", "flow-day-sec") {
        E("div", "flow-sec-head row sp") {
            E("div", "row", "gap:7px") {
                E("span", "flow-sec-ic", "color:$color") { Icon(icon, "s", fill = true) }
                E("span", style = "font-size:13px;font-weight:600;color:$color") { T(title) }
                E("span", "small mut num") { T(totalCount.toString()) }
            }
            if (items.size > FLOW_SECTION_CAP) {
                E(
                    "button",
                    "btn sm txt",
                    attrs = mapOf("type" to "button"),
                    onClick = onToggleExpand,
                ) { T(if (expanded) "Show less" else "Show ${items.size}") }
            }
        }
        if (items.isEmpty()) {
            E("div", "small mut", "padding:2px 4px 6px") { T("None") }
        } else {
            val shown = if (expanded) items else items.take(FLOW_SECTION_CAP)
            Div({ classes("ilist", "compact") }) {
                shown.forEach { item ->
                    val projName = Projects.byId(item.project)?.name ?: item.project
                    val href = "/p/${item.project}/items/${item.id}"
                    Div({
                        classes("it", "rowlink")
                        onClick { e ->
                            if (!e.ctrlKey && !e.metaKey && !e.shiftKey && !e.altKey && e.button.toInt() == 0 && (e.target as? Element)?.closest("a, button") == null) {
                                Ui.navigate(href)
                            }
                        }
                    }) {
                        RowKind(item.kind)
                        Div({ classes("ttl") }) {
                            A(withBasePath(href), { classes("t") }) { Text(item.title) }
                        }
                        Div({ classes("meta") }) {
                            E("span", "key") { T(item.id) }
                            Prio(item.priority)
                            E("span", "mut") { T(projName) }
                        }
                        if (item.assignees.isNotEmpty()) {
                            Div({ classes("side") }) {
                                Avatars(item.assignees.take(2))
                            }
                        }
                    }
                }
            }
            if (!expanded && totalCount > shown.size) {
                E("div", "small mut", "padding:5px 6px 2px") {
                    T("+${totalCount - shown.size} more (sorted by priority)")
                }
            }
        }
    }
}
