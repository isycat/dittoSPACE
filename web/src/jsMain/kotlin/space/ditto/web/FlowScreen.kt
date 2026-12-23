package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.await
import org.jetbrains.compose.web.attributes.AttrsScope
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.ElementBuilder
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.TagElement
import org.jetbrains.compose.web.dom.Text
import org.w3c.dom.Element
import org.w3c.dom.events.Event
import org.w3c.dom.events.MouseEvent
import org.w3c.fetch.RequestInit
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
import kotlin.js.Date
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private external fun encodeURIComponent(s: String): String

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

// ---------------------------------------------------------------- Date helpers (ISO YYYY-MM-DD)

private val MONTH_SHORT = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
private val MONTH_FULL = listOf(
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
)
private val WEEKDAY_SHORT = listOf("M", "T", "W", "T", "F", "S", "S")

private fun pad2(v: Int): String = if (v < 10) "0$v" else v.toString()

private fun isoFromParts(year: Int, month1: Int, day: Int): String =
    "$year-${pad2(month1)}-${pad2(day)}"

private fun todayIso(): String {
    val d = Date()
    return isoFromParts(d.getFullYear(), d.getMonth() + 1, d.getDate())
}

private fun parseIsoParts(iso: String): Triple<Int, Int, Int>? {
    val p = iso.trim().split('-')
    if (p.size != 3) return null
    val y = p[0].toIntOrNull() ?: return null
    val m = p[1].toIntOrNull()?.takeIf { it in 1..12 } ?: return null
    val d = p[2].toIntOrNull()?.takeIf { it in 1..31 } ?: return null
    return Triple(y, m, d)
}

private fun addDaysIso(iso: String, deltaDays: Int): String {
    val (y, m, d) = parseIsoParts(iso) ?: return iso
    val dt = Date(Date.UTC(y, m - 1, d + deltaDays))
    return isoFromParts(dt.getUTCFullYear(), dt.getUTCMonth() + 1, dt.getUTCDate())
}

private fun monthDaysCount(year: Int, month1: Int): Int {
    val dt = Date(Date.UTC(year, month1, 0))
    return dt.getUTCDate()
}

/** 0 = Monday .. 6 = Sunday for the 1st of [year]-[month1]. */
private fun firstWeekdayMon0(year: Int, month1: Int): Int {
    val dt = Date(Date.UTC(year, month1 - 1, 1))
    return (dt.getUTCDay() + 6) % 7
}

private fun formatPeriodLabel(fromIso: String, toIso: String): String {
    val a = parseIsoParts(fromIso) ?: return "$fromIso – $toIso"
    val b = parseIsoParts(toIso) ?: return "$fromIso – $toIso"
    val nowYear = Date().getFullYear()
    val showYear = a.first != b.first || b.first != nowYear
    if (fromIso == toIso) {
        return if (showYear) "${a.third} ${MONTH_SHORT[a.second - 1]} ${a.first}" else "${a.third} ${MONTH_SHORT[a.second - 1]}"
    }
    val left = if (showYear && a.first != b.first) "${a.third} ${MONTH_SHORT[a.second - 1]} ${a.first}" else "${a.third} ${MONTH_SHORT[a.second - 1]}"
    val right = if (showYear) "${b.third} ${MONTH_SHORT[b.second - 1]} ${b.first}" else "${b.third} ${MONTH_SHORT[b.second - 1]}"
    return "$left – $right"
}

private fun normalizeDateRange(a: String, b: String): Pair<String, String> =
    if (a <= b) a to b else b to a

// ---------------------------------------------------------------- Local ActivityWatch plugin client

private data class LocalActSeries(
    val key: String,
    val label: String,
    val isTaskId: Boolean,
    val totalSeconds: Long,
    val totalHours: Double,
)

private data class LocalActBucket(
    val date: String,
    val endDate: String,
    val label: String,
    val fullLabel: String,
    val hoursBySeries: Map<String, Double>,
)

private data class LocalActData(
    val from: String,
    val to: String,
    val project: String,
    val mode: String, // "projects" | "subtasks"
    val totalHours: Double,
    val series: List<LocalActSeries>,
    val buckets: List<LocalActBucket>,
)

private fun parseLocalActivity(d: dynamic): LocalActData? {
    if (d == null || d == undefined || d.enabled != true) return null
    val seriesArr = (d.series as? Array<dynamic>).orEmpty()
    val series = seriesArr.map { s ->
        LocalActSeries(
            key = (s.key ?: "").toString(),
            label = (s.label ?: s.key ?: "").toString(),
            isTaskId = s.is_task_id == true,
            totalSeconds = ((s.total_seconds as? Number)?.toLong() ?: 0L),
            totalHours = ((s.total_hours as? Number)?.toDouble() ?: 0.0),
        )
    }
    val bucketsArr = (d.buckets as? Array<dynamic>).orEmpty()
    val buckets = bucketsArr.map { b ->
        val rawMap = b.hours
        val map = if (rawMap != null && rawMap != undefined) {
            (js("Object").keys(rawMap) as Array<String>).associateWith { k ->
                (rawMap[k] as? Number)?.toDouble() ?: 0.0
            }
        } else {
            emptyMap()
        }
        LocalActBucket(
            date = (b.date ?: "").toString(),
            endDate = (b.end_date ?: b.date ?: "").toString(),
            label = (b.label ?: "").toString(),
            fullLabel = (b.full_label ?: b.label ?: "").toString(),
            hoursBySeries = map,
        )
    }
    return LocalActData(
        from = (d.from ?: "").toString(),
        to = (d.to ?: "").toString(),
        project = (d.project ?: "").toString(),
        mode = (d.mode ?: "projects").toString(),
        totalHours = (d.total_hours as? Number)?.toDouble() ?: 0.0,
        series = series,
        buckets = buckets,
    )
}

private suspend fun fetchLocalActivity(fromIso: String, toIso: String, project: String): LocalActData? {
    // Only the local vault server has this route. The hosted site must not call the user's PC.
    if (!Config.local) return null
    val url = buildString {
        append("/api/local/activity?from=${encodeURIComponent(fromIso)}&to=${encodeURIComponent(toIso)}")
        if (project.isNotBlank()) append("&project=${encodeURIComponent(project)}")
    }
    return try {
        val resp = window.fetch(url, RequestInit(method = "GET")).await()
        if (!resp.ok) return null
        val json = resp.json().await()
        parseLocalActivity(json)
    } catch (_: Throwable) {
        null
    }
}

// ---------------------------------------------------------------- Formatting & curve math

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

private fun formatExpenditureHours(hours: Double): String {
    if (hours <= 0.0) return "0 hours"
    if (hours < 1.0) {
        val mins = (hours * 60.0).roundToInt().coerceAtLeast(1)
        return if (mins == 1) "1 min" else "$mins mins"
    }
    if (hours >= 100.0) {
        val h = hours.roundToInt()
        return if (h == 1) "1 hour" else "$h hours"
    }
    val r = (hours * 10.0).roundToInt() / 10.0
    val text = if (r == r.toInt().toDouble()) r.toInt().toString() else r.toString()
    return if (r == 1.0) "1 hour" else "$text hours"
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

private fun niceDoubleAxisMax(rawMax: Double): Double {
    if (rawMax <= 0.0) return 4.0
    val step = when {
        rawMax <= 2.0 -> 0.5
        rawMax <= 5.0 -> 1.0
        rawMax <= 12.0 -> 2.0
        rawMax <= 30.0 -> 5.0
        rawMax <= 60.0 -> 10.0
        rawMax <= 150.0 -> 25.0
        else -> 50.0
    }
    return ceil(rawMax / step) * step
}

private fun r1(v: Double): String = ((v * 10.0).roundToInt() / 10.0).toString()

/**
 * Computes Fritsch-Carlson monotone cubic Hermite slopes for [pts] (assumed strictly increasing X).
 * Guarantees smooth curves with zero overshoot and allows exact forward/reverse traversal so
 * adjacent stacked area bands share an identical boundary with zero gap or overlap.
 */
private fun monotoneSlopes(pts: List<Pair<Double, Double>>): DoubleArray {
    val n = pts.size
    val m = DoubleArray(n)
    if (n < 2) return m
    val dx = DoubleArray(n - 1)
    val sec = DoubleArray(n - 1)
    for (i in 0 until n - 1) {
        dx[i] = (pts[i + 1].first - pts[i].first).coerceAtLeast(1e-6)
        sec[i] = (pts[i + 1].second - pts[i].second) / dx[i]
    }
    m[0] = sec[0]
    m[n - 1] = sec[n - 2]
    for (i in 1 until n - 1) {
        m[i] = if (sec[i - 1] * sec[i] <= 0.0) 0.0 else (sec[i - 1] + sec[i]) * 0.5
    }
    for (i in 0 until n - 1) {
        if (abs(sec[i]) < 1e-9) {
            m[i] = 0.0
            m[i + 1] = 0.0
        } else {
            val a = m[i] / sec[i]
            val b = m[i + 1] / sec[i]
            val h = a * a + b * b
            if (h > 9.0) {
                val t = 3.0 / kotlin.math.sqrt(h)
                m[i] = t * a * sec[i]
                m[i + 1] = t * b * sec[i]
            }
        }
    }
    return m
}

private fun smoothLinePath(pts: List<Pair<Double, Double>>, topY: Double, baselineY: Double): String {
    if (pts.isEmpty()) return ""
    if (pts.size == 1) return "M ${r1(pts[0].first)} ${r1(pts[0].second)}"
    val slopes = monotoneSlopes(pts)
    val sb = StringBuilder()
    sb.append("M ${r1(pts[0].first)} ${r1(pts[0].second)}")
    for (i in 0 until pts.lastIndex) {
        val p1 = pts[i]
        val p2 = pts[i + 1]
        val h = p2.first - p1.first
        val cp1x = p1.first + h / 3.0
        val cp1y = (p1.second + slopes[i] * h / 3.0).coerceIn(topY, baselineY)
        val cp2x = p2.first - h / 3.0
        val cp2y = (p2.second - slopes[i + 1] * h / 3.0).coerceIn(topY, baselineY)
        sb.append(" C ${r1(cp1x)} ${r1(cp1y)}, ${r1(cp2x)} ${r1(cp2y)}, ${r1(p2.first)} ${r1(p2.second)}")
    }
    return sb.toString()
}

/**
 * Builds a closed SVG path for a stacked area band between [topPts] (left-to-right) and
 * [botPts] (left-to-right). The bottom boundary traces the exact reverse of the lower series'
 * monotone cubic Bezier segments so stacked bands kiss seamlessly.
 */
private fun stackedBandPath(
    topPts: List<Pair<Double, Double>>,
    botPts: List<Pair<Double, Double>>,
    topY: Double,
    baselineY: Double,
): String {
    if (topPts.isEmpty() || botPts.isEmpty()) return ""
    if (topPts.size == 1) {
        val x0 = topPts[0].first - 14.0
        val x1 = topPts[0].first + 14.0
        return "M ${r1(x0)} ${r1(topPts[0].second)} L ${r1(x1)} ${r1(topPts[0].second)} L ${r1(x1)} ${r1(botPts[0].second)} L ${r1(x0)} ${r1(botPts[0].second)} Z"
    }
    val topM = monotoneSlopes(topPts)
    val botM = monotoneSlopes(botPts)
    val sb = StringBuilder()
    sb.append("M ${r1(topPts[0].first)} ${r1(topPts[0].second)}")
    for (i in 0 until topPts.lastIndex) {
        val p1 = topPts[i]
        val p2 = topPts[i + 1]
        val h = p2.first - p1.first
        val cp1x = p1.first + h / 3.0
        val cp1y = (p1.second + topM[i] * h / 3.0).coerceIn(topY, baselineY)
        val cp2x = p2.first - h / 3.0
        val cp2y = (p2.second - topM[i + 1] * h / 3.0).coerceIn(topY, baselineY)
        sb.append(" C ${r1(cp1x)} ${r1(cp1y)}, ${r1(cp2x)} ${r1(cp2y)}, ${r1(p2.first)} ${r1(p2.second)}")
    }
    sb.append(" L ${r1(botPts.last().first)} ${r1(botPts.last().second)}")
    for (i in botPts.lastIndex - 1 downTo 0) {
        val p1 = botPts[i]
        val p2 = botPts[i + 1]
        val h = p2.first - p1.first
        val cp1x = p1.first + h / 3.0
        val cp1y = (p1.second + botM[i] * h / 3.0).coerceIn(topY, baselineY)
        val cp2x = p2.first - h / 3.0
        val cp2y = (p2.second - botM[i + 1] * h / 3.0).coerceIn(topY, baselineY)
        // Exact reverse cubic Bezier from p2 -> p1 uses control points (cp2, cp1)
        sb.append(" C ${r1(cp2x)} ${r1(cp2y)}, ${r1(cp1x)} ${r1(cp1y)}, ${r1(p1.first)} ${r1(p1.second)}")
    }
    sb.append(" Z")
    return sb.toString()
}

/** A series is drawn as an outline in its strong colour around a fill in the matching container colour. */
private class SeriesColor(line: String, fill: String) {
    /** Read by the `.act-band`, `.act-leg-row` and `.act-tip` styles. */
    val css = "--c:$line;--cc:$fill"
}

private const val SERIES_COLORS = 10

private fun seriesColor(key: String, idx: Int): SeriesColor {
    if (key.equals("unknown", ignoreCase = true)) return SeriesColor("var(--outline)", "var(--sc-hh)")
    val token = "--md-sys-color-series-${idx % SERIES_COLORS + 1}"
    return SeriesColor("var($token)", "var($token-container)")
}

/**
 * Global Activity screen (`/activity`, aliased from `/flow`).
 * - Frameless Material 3 filter chips directly on the page surface (no labels, no card wrapper)
 * - Proper interactive Date Period Selector popover (calendar range grid + From/To date inputs)
 * - Local-only ActivityWatch Time Expenditure stacked area graph (ONLY rendered when local plugin responds)
 * - Interactive 3-line Task Flow graph + fixed-height M3 right detail panel
 * - Canonical M3 Expressive segmented task list for Longest-sitting tasks
 */
@Composable
fun FlowScreen() {
    val defaultTo = remember { todayIso() }
    val defaultFrom = remember(defaultTo) { addDaysIso(defaultTo, -29) }

    var projectFilter by remember { mutableStateOf("") }
    var assigneeFilter by remember { mutableStateOf("") }
    var fromDate by remember { mutableStateOf(defaultFrom) }
    var toDate by remember { mutableStateOf(defaultTo) }
    var dateAnchor by remember { mutableStateOf<Pair<Double, Double>?>(null) }

    // Local ActivityWatch plugin state (null when this server does not have it on)
    var localActivity by remember { mutableStateOf<LocalActData?>(null) }
    var knownCustomProjects by remember { mutableStateOf<List<String>>(emptyList()) }

    val query = buildString {
        append("/api/metrics/phase-time?from=${encodeURIComponent(fromDate)}&to=${encodeURIComponent(toDate)}")
        if (projectFilter.isNotBlank()) append("&project=${encodeURIComponent(projectFilter)}")
        if (assigneeFilter.isNotBlank()) append("&assignee=${encodeURIComponent(assigneeFilter)}")
    }
    val load = useApi(query, "$projectFilter|$assigneeFilter|$fromDate|$toDate", ::parsePhaseTime)
    val people = LocalPeople.current
    val visibleProjects = Projects.list.filter { !it.hidden }

    LaunchedEffect(fromDate, toDate, projectFilter) {
        val fetched = if (Features.activityWatch) fetchLocalActivity(fromDate, toDate, projectFilter) else null
        localActivity = fetched
        if (fetched != null && projectFilter.isBlank()) {
            val knownIds = Projects.list.map { it.id.lowercase() }.toSet()
            val knownNames = Projects.list.map { it.name.lowercase() }.toSet()
            val extras = fetched.series
                .map { it.key }
                .filter { k ->
                    k.isNotBlank() &&
                        !k.equals("unknown", ignoreCase = true) &&
                        k.lowercase() !in knownIds &&
                        k.lowercase() !in knownNames
                }
                .distinct()
            if (extras.isNotEmpty()) {
                knownCustomProjects = (knownCustomProjects + extras).distinct().sorted()
            }
        }
    }

    fun resolveProjectFilter(rawKey: String): String {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty() || trimmed.equals("unknown", ignoreCase = true)) return ""
        return Projects.list.firstOrNull {
            it.id.equals(trimmed, ignoreCase = true) || it.name.equals(trimmed, ignoreCase = true)
        }?.id ?: trimmed
    }

    PageHead("Activity")

    // Material 3 Filter Chip Strip — directly on the page surface (no wrapping card, no field labels)
    Div({ classes("act-chips", "row", "wrap") }) {
        // 1. Project filter chip
        val selectedProject = visibleProjects.firstOrNull { it.id.equals(projectFilter, ignoreCase = true) }
        Button({
            classes("act-chip", "row")
            if (projectFilter.isNotEmpty()) classes("on")
            attr("type", "button")
            attr("aria-haspopup", "menu")
            attr("aria-label", "Filter by project")
            onClick { e ->
                e.stopPropagation()
                val items = buildList {
                    add(MenuItem("hub", "All projects", checked = projectFilter.isEmpty()) { projectFilter = "" })
                    visibleProjects.forEach { p ->
                        add(
                            MenuItem(
                                icon = "hub",
                                label = p.name,
                                lead = { ProjectMark(p.name, "xs", p.id) },
                                checked = projectFilter.equals(p.id, ignoreCase = true),
                            ) { projectFilter = p.id },
                        )
                    }
                    if (knownCustomProjects.isNotEmpty()) {
                        knownCustomProjects.forEachIndexed { idx, custom ->
                            add(
                                MenuItem(
                                    icon = "schedule",
                                    label = custom,
                                    checked = projectFilter.equals(custom, ignoreCase = true),
                                    dividerBefore = idx == 0,
                                ) { projectFilter = custom },
                            )
                        }
                    }
                }
                openMenu(e.nativeEvent, items)
            }
        }) {
            when {
                selectedProject != null -> {
                    ProjectMark(selectedProject.name, "xs", selectedProject.id)
                    E("span", "ell") { T(selectedProject.name) }
                }
                projectFilter.isNotEmpty() -> {
                    Icon("schedule", "s")
                    E("span", "ell") { T(projectFilter) }
                }
                else -> {
                    Icon("hub", "s")
                    E("span", "ell") { T("All projects") }
                }
            }
            Icon("expand_more", "s")
        }

        // 2. Assignee filter chip
        val knownAssignees = buildList {
            val fromData = (load as? Load.Ready)?.value?.assignees.orEmpty()
            addAll(fromData)
            addAll(people.values.map { it.id })
        }.distinct().sorted()
        fun personLabel(id: String): String =
            people[id]?.name?.takeIf { it.isNotBlank() && it != id }?.let { "$it (@$id)" } ?: "@$id"

        Button({
            classes("act-chip", "row")
            if (assigneeFilter.isNotEmpty()) classes("on")
            attr("type", "button")
            attr("aria-haspopup", "menu")
            attr("aria-label", "Filter by assignee")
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

        // 3. Date period selector chip + viewport-clamped Material 3 Date Range Picker (bottom sheet on mobile)
        val isCustomPeriod = fromDate != defaultFrom || toDate != defaultTo
        val datePickerOpen = dateAnchor != null
        Div({ classes("anchor") }) {
            Button({
                classes("act-chip", "row")
                if (isCustomPeriod || datePickerOpen) classes("on")
                attr("type", "button")
                attr("aria-haspopup", "dialog")
                attr("aria-expanded", datePickerOpen.toString())
                attr("aria-label", "Select date period")
                onClick { e ->
                    e.stopPropagation()
                    if (dateAnchor != null) {
                        dateAnchor = null
                    } else {
                        val el = (e.nativeEvent.target as? Element)?.closest("button")
                        val r = el?.getBoundingClientRect()
                        dateAnchor = if (r != null) r.left to r.bottom else 16.0 to 120.0
                    }
                }
            }) {
                Icon("schedule", "s")
                E("span", "ell") { T(formatPeriodLabel(fromDate, toDate)) }
                Icon("expand_more", "s")
            }

            dateAnchor?.let { (anchorLeft, anchorBottom) ->
                DatePeriodPickerPopover(
                    anchorLeft = anchorLeft,
                    anchorBottom = anchorBottom,
                    fromDate = fromDate,
                    toDate = toDate,
                    onApply = { newFrom, newTo ->
                        val (a, b) = normalizeDateRange(newFrom, newTo)
                        fromDate = a
                        toDate = b
                        dateAnchor = null
                    },
                    onDismiss = { dateAnchor = null },
                )
            }
        }

        if (projectFilter.isNotEmpty() || assigneeFilter.isNotEmpty()) {
            Button({
                classes("btn", "sm", "txt")
                attr("type", "button")
                onClick {
                    projectFilter = ""
                    assigneeFilter = ""
                }
            }) {
                Icon("close", "s")
                Text("Clear")
            }
        }
    }

    // Local-only ActivityWatch Time Expenditure stacked area graph (ONLY rendered when local plugin is active)
    localActivity?.let { actData ->
        TimeExpenditureCard(
            data = actData,
            projectFilter = projectFilter,
            onSelectProject = { key ->
                val resolved = resolveProjectFilter(key)
                if (resolved.isNotEmpty()) projectFilter = resolved
            },
            onOpenTask = { taskId ->
                val projId = Projects.list.firstOrNull {
                    it.id.equals(projectFilter, ignoreCase = true) || it.name.equals(projectFilter, ignoreCase = true)
                }?.id
                if (projId != null) Ui.navigate("/p/$projId/items/$taskId")
            },
        )
    }

    when (load) {
        is Load.Loading -> {
            E("div", "card empty") { E("span", "mut") { T("Loading activity…") } }
            return
        }
        is Load.Failed -> {
            E("div", "banner warn") {
                Icon("cloud_off")
                E("div", "grow") {
                    T(
                        if (load.message == "demo") "Activity metrics require the live backend."
                        else "Could not load activity metrics (${load.message}).",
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
            FlowChartAndPanel(data.series, "$fromDate|$toDate")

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

// ---------------------------------------------------------------- Material 3 Date Period Picker

@Composable
private fun DatePeriodPickerPopover(
    anchorLeft: Double,
    anchorBottom: Double,
    fromDate: String,
    toDate: String,
    onApply: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val today = remember { todayIso() }
    val initParts = parseIsoParts(toDate) ?: parseIsoParts(today) ?: Triple(2026, 12, 21)
    var viewYear by remember { mutableStateOf(initParts.first) }
    var viewMonth by remember { mutableStateOf(initParts.second) }

    var draftStart by remember(fromDate, toDate) { mutableStateOf(fromDate) }
    var draftEnd by remember(fromDate, toDate) { mutableStateOf<String?>(toDate) }
    var hoverDay by remember { mutableStateOf<String?>(null) }

    fun shiftMonth(delta: Int) {
        var m = viewMonth + delta
        var y = viewYear
        while (m < 1) { m += 12; y-- }
        while (m > 12) { m -= 12; y++ }
        viewYear = y
        viewMonth = m
    }

    val previewPair: Pair<String, String> = when {
        draftEnd != null -> normalizeDateRange(draftStart, draftEnd!!)
        hoverDay != null -> normalizeDateRange(draftStart, hoverDay!!)
        else -> draftStart to draftStart
    }

    val daysCount = monthDaysCount(viewYear, viewMonth)
    val leadBlanks = firstWeekdayMon0(viewYear, viewMonth)

    val vw = window.innerWidth.toDouble()
    val vh = window.innerHeight.toDouble()
    val popW = 316.0
    val popH = 420.0
    val clampedLeft = anchorLeft.coerceIn(8.0, (vw - popW - 8.0).coerceAtLeast(8.0))
    val clampedTop = if (anchorBottom + 6.0 + popH <= vh - 8.0) {
        anchorBottom + 6.0
    } else {
        (vh - popH - 8.0).coerceAtLeast(8.0)
    }

    Div({ classes("pickscrim", "act-date-scrim"); onClick { onDismiss() } })
    Div({
        classes("pop", "act-date-pop")
        attr("role", "dialog")
        attr("aria-label", "Choose date period")
        style {
            property("--date-left", "${clampedLeft}px")
            property("--date-top", "${clampedTop}px")
        }
        onClick { it.stopPropagation() }
    }) {
        // Month navigation header
        Div({ classes("act-cal-head", "row", "sp") }) {
            Button({
                classes("ib", "s")
                attr("type", "button")
                attr("title", "Previous month")
                attr("aria-label", "Previous month")
                onClick { shiftMonth(-1) }
            }) { Icon("chevron_left", "s") }
            Span({ classes("act-cal-month") }) {
                Text("${MONTH_FULL[viewMonth - 1]} $viewYear")
            }
            Button({
                classes("ib", "s")
                attr("type", "button")
                attr("title", "Next month")
                attr("aria-label", "Next month")
                onClick { shiftMonth(1) }
            }) { Icon("chevron_right", "s") }
        }

        // Weekday labels
        Div({ classes("act-cal-grid", "act-cal-dow") }) {
            WEEKDAY_SHORT.forEach { dow ->
                Span({ classes("act-cal-w") }) { Text(dow) }
            }
        }

        // Calendar day cells
        Div({
            classes("act-cal-grid")
            onMouseLeave { hoverDay = null }
        }) {
            repeat(leadBlanks) {
                Span({ classes("act-cal-pad") })
            }
            for (day in 1..daysCount) {
                val iso = isoFromParts(viewYear, viewMonth, day)
                val isStart = iso == previewPair.first
                val isEnd = iso == previewPair.second
                val inRange = iso > previewPair.first && iso < previewPair.second
                val isToday = iso == today
                Button({
                    classes("act-cal-day")
                    if (isStart && isEnd) classes("sel-single")
                    else if (isStart) classes("sel-start")
                    else if (isEnd) classes("sel-end")
                    else if (inRange) classes("in-range")
                    if (isToday) classes("today")
                    attr("type", "button")
                    attr("aria-label", iso)
                    onMouseEnter { if (draftEnd == null) hoverDay = iso }
                    onClick {
                        if (draftEnd != null) {
                            draftStart = iso
                            draftEnd = null
                            hoverDay = iso
                        } else {
                            val (a, b) = normalizeDateRange(draftStart, iso)
                            draftStart = a
                            draftEnd = b
                            onApply(a, b)
                        }
                    }
                }) {
                    Text(day.toString())
                }
            }
        }

        // Explicit start / end date inputs (supports jumping to any year/date)
        Div({ classes("act-cal-inputs") }) {
            Div({ classes("act-cal-in-wrap") }) {
                Span({ classes("act-cal-in-lbl") }) { Text("Start") }
                Input(InputType.Date) {
                    classes("due-date-in")
                    attr("aria-label", "Start date")
                    value(draftStart)
                    onInput {
                        val v = it.value.trim()
                        if (parseIsoParts(v) != null) {
                            draftStart = v
                            if (draftEnd == null) draftEnd = toDate
                            val p = parseIsoParts(v)!!
                            viewYear = p.first; viewMonth = p.second
                        }
                    }
                }
            }
            Div({ classes("act-cal-in-wrap") }) {
                Span({ classes("act-cal-in-lbl") }) { Text("End") }
                Input(InputType.Date) {
                    classes("due-date-in")
                    attr("aria-label", "End date")
                    value(draftEnd ?: draftStart)
                    onInput {
                        val v = it.value.trim()
                        if (parseIsoParts(v) != null) {
                            draftEnd = v
                            val p = parseIsoParts(v)!!
                            viewYear = p.first; viewMonth = p.second
                        }
                    }
                }
            }
        }

        // Quick-jump helpers inside the popover + Apply action
        val todayParts = parseIsoParts(today) ?: Triple(2026, 12, 21)
        val monthStart = isoFromParts(todayParts.first, todayParts.second, 1)
        val yearStart = isoFromParts(todayParts.first, 1, 1)
        Div({ classes("act-cal-foot", "row", "sp", "wrap") }) {
            Div({ classes("row", "wrap"); style { property("gap", "4px") } }) {
                @Composable
                fun quickJump(label: String, f: String, t: String) {
                    Button({
                        classes("act-cal-qj")
                        attr("type", "button")
                        onClick { onApply(f, t) }
                    }) { Text(label) }
                }
                quickJump("7d", addDaysIso(today, -6), today)
                quickJump("30d", addDaysIso(today, -29), today)
                quickJump("This month", monthStart, today)
                quickJump("90d", addDaysIso(today, -89), today)
                quickJump("YTD", yearStart, today)
            }
            Button({
                classes("btn", "sm", "pri")
                attr("type", "button")
                onClick { onApply(draftStart, draftEnd ?: draftStart) }
            }) { Text("Apply") }
        }
    }
}

// ---------------------------------------------------------------- Local ActivityWatch Stacked Area Graph

@Composable
private fun TimeExpenditureCard(
    data: LocalActData,
    projectFilter: String,
    onSelectProject: (String) -> Unit,
    onOpenTask: (String) -> Unit,
) {
    val buckets = data.buckets
    val series = data.series

    var hoveredKey by remember(data.from, data.to, data.project) { mutableStateOf<String?>(null) }
    // A finger has no hover: the first tap on a band shows its times, the second one opens it.
    var tappedKey by remember(data.from, data.to, data.project) { mutableStateOf<String?>(null) }
    var pointerIsTouch by remember { mutableStateOf(false) }
    var hoveredBucketIdx by remember(data.from, data.to, data.project) { mutableStateOf<Int?>(null) }
    var selectedSubRange by remember(data.from, data.to, data.project) { mutableStateOf<IntRange?>(null) }

    // Drag selection state across the stacked area graph (unified Pointer Events for mouse + mobile touch)
    var pointerDownIdx by remember(data.from, data.to, data.project) { mutableStateOf<Int?>(null) }
    var pointerDownClientX by remember(data.from, data.to, data.project) { mutableStateOf(0.0) }
    var activePointerId by remember(data.from, data.to, data.project) { mutableStateOf<Int?>(null) }
    var dragCurrentIdx by remember(data.from, data.to, data.project) { mutableStateOf<Int?>(null) }
    var isDragging by remember(data.from, data.to, data.project) { mutableStateOf(false) }
    var suppressClickUntil by remember(data.from, data.to, data.project) { mutableStateOf(0.0) }

    val activeRange: IntRange? = when {
        isDragging && pointerDownIdx != null && dragCurrentIdx != null -> {
            val a = pointerDownIdx!!; val b = dragCurrentIdx!!
            min(a, b)..max(a, b)
        }
        else -> selectedSubRange
    }

    // Recompute legend totals over the dragged sub-range when active (otherwise full period)
    val visibleTotals: Map<String, Double> = remember(data, activeRange) {
        if (activeRange == null || buckets.isEmpty()) {
            series.associate { it.key to it.totalHours }
        } else {
            val lo = activeRange.first.coerceIn(0, buckets.lastIndex)
            val hi = activeRange.last.coerceIn(0, buckets.lastIndex)
            series.associate { s ->
                var sum = 0.0
                for (i in lo..hi) {
                    sum += buckets[i].hoursBySeries[s.key] ?: 0.0
                }
                s.key to sum
            }
        }
    }

    val totalShownHours = visibleTotals.values.sum()
    val seriesColorMap = remember(series) {
        series.mapIndexed { idx, s -> s.key to seriesColor(s.key, idx) }.toMap()
    }
    val legendOrdered = remember(series, visibleTotals) {
        series.sortedWith(
            compareBy<LocalActSeries> { it.key.equals("unknown", ignoreCase = true) }
                .thenByDescending { visibleTotals[it.key] ?: 0.0 }
                .thenBy { it.label.lowercase() },
        )
    }

    fun displaySeriesName(s: LocalActSeries): String {
        if (s.key.equals("unknown", ignoreCase = true)) return "unknown"
        if (data.mode == "projects") {
            val known = Projects.list.firstOrNull { it.id.equals(s.key, ignoreCase = true) || it.name.equals(s.key, ignoreCase = true) }
            return known?.name ?: s.label
        }
        return s.label
    }

    fun handleSeriesClick(s: LocalActSeries) {
        if (data.mode == "projects") {
            if (!s.key.equals("unknown", ignoreCase = true)) {
                onSelectProject(s.key)
            }
        } else if (s.isTaskId) {
            onOpenTask(s.key)
        }
    }

    val scopeName = if (projectFilter.isNotBlank()) {
        Projects.list.firstOrNull { it.id.equals(projectFilter, ignoreCase = true) || it.name.equals(projectFilter, ignoreCase = true) }?.name
            ?: projectFilter
    } else ""

    E("section", "card act-exp-card", "margin-bottom:16px") {
        // Header row
        E("div", "row sp wrap", "gap:8px;margin-bottom:12px") {
            E("div", "row wrap", "gap:10px;align-items:center") {
                E("h3", style = "margin:0;font-size:15px;font-weight:600") { T("Time expenditure") }
                if (scopeName.isNotEmpty()) {
                    E("span", "pill pri") { T(scopeName) }
                }
                if (activeRange != null && buckets.isNotEmpty()) {
                    val bStart = buckets[activeRange.first.coerceIn(0, buckets.lastIndex)]
                    val bEnd = buckets[activeRange.last.coerceIn(0, buckets.lastIndex)]
                    val spanLbl = if (bStart.date == bEnd.endDate) bStart.fullLabel else formatPeriodLabel(bStart.date, bEnd.endDate)
                    E("span", "pill line") {
                        T("$spanLbl · ${formatExpenditureHours(totalShownHours)}")
                    }
                    if (!isDragging && selectedSubRange != null) {
                        Button({
                            classes("btn", "sm", "txt")
                            attr("type", "button")
                            onClick { selectedSubRange = null }
                        }) {
                            Icon("close", "s")
                            Text("Reset")
                        }
                    }
                }
            }
            E("span", "pill line") { Icon("computer", "s"); T("Local only") }
        }

        if (series.isEmpty() || buckets.isEmpty()) {
            E("div", "act-exp-empty") {
                E("span", "mut") {
                    T(
                        if (projectFilter.isNotBlank()) "No local ActivityWatch time recorded for $scopeName in this period."
                        else "No local ActivityWatch data recorded in this period yet.",
                    )
                }
            }
            return@E
        }

        // Chart geometry
        val svgW = 680.0
        val svgH = 300.0
        val padL = 42.0
        val padR = 16.0
        val padT = 16.0
        val padB = 34.0
        val plotW = svgW - padL - padR
        val plotH = svgH - padT - padB
        val baseY = padT + plotH

        val n = buckets.size
        val stepX = if (n > 1) plotW / (n - 1).toDouble() else 0.0
        fun xOf(i: Int): Double = if (n > 1) padL + i * stepX else padL + plotW * 0.5

        // Stack order: largest non-unknown at bottom, "unknown" on top
        val stackOrder = series // already ordered non-unknown desc, unknown last
        val maxStackRaw = buckets.maxOfOrNull { b ->
            stackOrder.sumOf { s -> (b.hoursBySeries[s.key] ?: 0.0).coerceAtLeast(0.0) }
        } ?: 0.0
        val yMax = niceDoubleAxisMax(maxStackRaw)
        fun yOf(h: Double): Double = baseY - (h.coerceAtLeast(0.0) / yMax).coerceIn(0.0, 1.0) * plotH

        // Precompute cumulative stacked curves
        val cumBottoms = ArrayList<List<Pair<Double, Double>>>(stackOrder.size)
        val cumTops = ArrayList<List<Pair<Double, Double>>>(stackOrder.size)
        val running = DoubleArray(n) { 0.0 }
        for (s in stackOrder) {
            val bot = List(n) { i -> xOf(i) to yOf(running[i]) }
            for (i in 0 until n) {
                running[i] += (buckets[i].hoursBySeries[s.key] ?: 0.0).coerceAtLeast(0.0)
            }
            val top = List(n) { i -> xOf(i) to yOf(running[i]) }
            cumBottoms += bot
            cumTops += top
        }

        fun bucketIndexFromClientX(svg: Element, clientX: Double): Int {
            val rect = svg.getBoundingClientRect()
            if (rect.width <= 0.0) return 0
            val svgX = ((clientX - rect.left) / rect.width) * svgW
            if (n <= 1) return 0
            val frac = ((svgX - padL) / plotW).coerceIn(0.0, 1.0)
            return (frac * (n - 1)).roundToInt().coerceIn(0, n - 1)
        }

        fun finishDrag() {
            if (isDragging && pointerDownIdx != null && dragCurrentIdx != null) {
                val a = pointerDownIdx!!
                val b = dragCurrentIdx!!
                selectedSubRange = min(a, b)..max(a, b)
                suppressClickUntil = Date.now() + 250.0
            }
            activePointerId = null
            pointerDownIdx = null
            dragCurrentIdx = null
            isDragging = false
        }

        // Mutable callback bridge so native PointerEvent listeners always invoke fresh state/geometry
        val ptrBridge = remember {
            object {
                var onDown: (Element, dynamic) -> Unit = { _, _ -> }
                var onMove: (Element, dynamic) -> Unit = { _, _ -> }
                var onUp: (Element, dynamic) -> Unit = { _, _ -> }
            }
        }
        ptrBridge.onDown = { svg, pe ->
            val pType = (pe.pointerType ?: "mouse").toString()
            val btn = (pe.button as? Number)?.toInt() ?: 0
            pointerIsTouch = pType == "touch"
            if (pType != "mouse" || btn == 0) {
                val pid = (pe.pointerId as? Number)?.toInt() ?: 0
                val cx = (pe.clientX as? Number)?.toDouble() ?: 0.0
                val idx = bucketIndexFromClientX(svg, cx)
                activePointerId = pid
                pointerDownIdx = idx
                dragCurrentIdx = idx
                pointerDownClientX = cx
                isDragging = false
                hoveredBucketIdx = idx
            }
        }
        ptrBridge.onMove = { svg, pe ->
            val cx = (pe.clientX as? Number)?.toDouble() ?: 0.0
            val idx = bucketIndexFromClientX(svg, cx)
            hoveredBucketIdx = idx
            val pid = (pe.pointerId as? Number)?.toInt() ?: 0
            if (activePointerId == pid && pointerDownIdx != null) {
                if (!isDragging && abs(cx - pointerDownClientX) >= 6.0) {
                    isDragging = true
                    hoveredKey = null
                    // Capturing earlier would send the click to the graph instead of the band under it.
                    runCatching { svg.asDynamic().setPointerCapture(pid) }
                }
                if (isDragging) {
                    dragCurrentIdx = idx
                    runCatching { pe.preventDefault() }
                }
            }
        }
        ptrBridge.onUp = { svg, pe ->
            val pid = (pe.pointerId as? Number)?.toInt() ?: 0
            if (activePointerId == pid) {
                runCatching { svg.asDynamic().releasePointerCapture(pid) }
                if (isDragging) {
                    finishDrag()
                } else {
                    activePointerId = null
                    pointerDownIdx = null
                    dragCurrentIdx = null
                }
            }
        }

        val tickStep = when {
            n <= 8 -> 1
            n <= 16 -> 2
            n <= 32 -> 5
            else -> max(1, n / 7)
        }

        E("div", "act-exp-split") {
            // Left: Stacked Area SVG (Pointer Events work seamlessly on desktop mouse & mobile touch)
            E("div", "act-exp-chart") {
                SvgEl(
                    "svg",
                    attrs = {
                        classes("flow-svg", "act-stack-svg")
                        if (isDragging) classes("dragging")
                        attr("viewBox", "0 0 ${svgW.toInt()} ${svgH.toInt()}")
                        attr("preserveAspectRatio", "xMidYMid meet")
                        attr("role", "img")
                        attr("aria-label", "Stacked area graph of time expenditure")
                        ref { svg ->
                            val downL: (Event) -> Unit = { ev -> ptrBridge.onDown(svg, ev.asDynamic()) }
                            val moveL: (Event) -> Unit = { ev -> ptrBridge.onMove(svg, ev.asDynamic()) }
                            val upL: (Event) -> Unit = { ev -> ptrBridge.onUp(svg, ev.asDynamic()) }
                            svg.addEventListener("pointerdown", downL)
                            svg.addEventListener("pointermove", moveL)
                            svg.addEventListener("pointerup", upL)
                            svg.addEventListener("pointercancel", upL)
                            onDispose {
                                svg.removeEventListener("pointerdown", downL)
                                svg.removeEventListener("pointermove", moveL)
                                svg.removeEventListener("pointerup", upL)
                                svg.removeEventListener("pointercancel", upL)
                            }
                        }
                        onMouseLeave {
                            if (!isDragging) {
                                hoveredBucketIdx = null
                                hoveredKey = null
                                tappedKey = null
                            }
                        }
                    },
                ) {
                    // Horizontal gridlines + Y-axis hour ticks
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
                        val v = yMax * frac
                        SvgEl(
                            "text",
                            attrs = {
                                attr("x", r1(padL - 8.0)); attr("y", r1(y + 3.5))
                                attr("text-anchor", "end")
                                attr("class", "flow-axis-txt")
                            },
                        ) { Text("${formatStatNum(v)}h") }
                    }

                    // Stacked area bands (with linked hover + click to filter project / open task)
                    stackOrder.forEachIndexed { idx, s ->
                        val bandD = stackedBandPath(cumTops[idx], cumBottoms[idx], padT, baseY)
                        val clickable = (data.mode == "projects" && !s.key.equals("unknown", ignoreCase = true)) ||
                            (data.mode == "subtasks" && s.isTaskId)
                        SvgEl(
                            "path",
                            attrs = {
                                classes("act-band")
                                if (hoveredKey == s.key) classes("on") else if (hoveredKey != null) classes("dim")
                                if (clickable) classes("clickable")
                                attr("d", bandD)
                                attr("style", seriesColorMap.getValue(s.key).css)
                                onMouseEnter { if (!isDragging) hoveredKey = s.key }
                                onMouseLeave { if (!isDragging && hoveredKey == s.key) hoveredKey = null }
                                onClick {
                                    if (isDragging || Date.now() < suppressClickUntil) return@onClick
                                    if (pointerIsTouch && tappedKey != s.key) {
                                        tappedKey = s.key
                                        hoveredKey = s.key
                                    } else if (clickable) {
                                        handleSeriesClick(s)
                                    }
                                }
                            },
                        )
                    }

                    // The highlighted outline goes on top, because the next band covers half of it.
                    stackOrder.indexOfFirst { it.key == hoveredKey }.takeIf { it >= 0 }?.let { idx ->
                        SvgEl("path", attrs = {
                            classes("act-band-line")
                            attr("d", stackedBandPath(cumTops[idx], cumBottoms[idx], padT, baseY))
                            attr("style", seriesColorMap.getValue(stackOrder[idx].key).css)
                        })
                        hoveredBucketIdx?.takeIf { it in 0 until n }?.let { b ->
                            SvgEl("circle", attrs = {
                                classes("act-band-dot")
                                attr("cx", r1(cumTops[idx][b].first)); attr("cy", r1(cumTops[idx][b].second)); attr("r", "4.5")
                                attr("style", seriesColorMap.getValue(stackOrder[idx].key).css)
                            })
                        }
                    }

                    // Dragged / selected sub-time-period highlight overlay
                    activeRange?.let { rng ->
                        val lo = rng.first.coerceIn(0, n - 1)
                        val hi = rng.last.coerceIn(0, n - 1)
                        val x1 = if (n > 1) (xOf(lo) - stepX * 0.35).coerceAtLeast(padL) else padL
                        val x2 = if (n > 1) (xOf(hi) + stepX * 0.35).coerceAtMost(padL + plotW) else padL + plotW
                        val w = max(6.0, x2 - x1)
                        // Dim regions outside the dragged sub-period
                        if (x1 > padL) {
                            SvgEl("rect", attrs = {
                                attr("x", r1(padL)); attr("y", r1(padT))
                                attr("width", r1(x1 - padL)); attr("height", r1(plotH))
                                attr("class", "act-range-dim")
                            })
                        }
                        if (x2 < padL + plotW) {
                            SvgEl("rect", attrs = {
                                attr("x", r1(x2)); attr("y", r1(padT))
                                attr("width", r1((padL + plotW) - x2)); attr("height", r1(plotH))
                                attr("class", "act-range-dim")
                            })
                        }
                        SvgEl("rect", attrs = {
                            attr("x", r1(x1)); attr("y", r1(padT))
                            attr("width", r1(w)); attr("height", r1(plotH))
                            attr("rx", "4")
                            attr("class", "act-range-sel")
                        })
                        SvgEl("line", attrs = {
                            attr("x1", r1(x1)); attr("y1", r1(padT))
                            attr("x2", r1(x1)); attr("y2", r1(baseY))
                            attr("class", "act-range-edge")
                        })
                        SvgEl("line", attrs = {
                            attr("x1", r1(x2)); attr("y1", r1(padT))
                            attr("x2", r1(x2)); attr("y2", r1(baseY))
                            attr("class", "act-range-edge")
                        })
                    }

                    // Hover vertical hairline
                    if (!isDragging && hoveredBucketIdx != null && hoveredBucketIdx in 0 until n) {
                        val hx = xOf(hoveredBucketIdx!!)
                        SvgEl("line", attrs = {
                            attr("x1", r1(hx)); attr("y1", r1(padT))
                            attr("x2", r1(hx)); attr("y2", r1(baseY))
                            attr("class", "act-hover-line")
                        })
                    }

                    // X-axis labels
                    buckets.forEachIndexed { idx, bucket ->
                        val showTick = idx == 0 || idx == buckets.lastIndex ||
                            (idx % tickStep == 0 && (buckets.lastIndex - idx) >= tickStep / 2)
                        if (showTick) {
                            val inSel = activeRange != null && idx in activeRange
                            SvgEl(
                                "text",
                                attrs = {
                                    attr("x", r1(xOf(idx)))
                                    attr("y", r1(baseY + 20.0))
                                    attr("text-anchor", "middle")
                                    attr("class", if (inSel) "flow-axis-txt sel" else "flow-axis-txt")
                                    attr("style", "pointer-events:none")
                                },
                            ) { Text(bucket.label) }
                        }
                    }
                }
                if (!isDragging) {
                    hoveredBucketIdx?.takeIf { it in 0 until n }?.let { b ->
                        ActivityTooltip(buckets[b], stackOrder, seriesColorMap, hoveredKey, xOf(b) / svgW, ::displaySeriesName)
                    }
                }
            }

            // Right: Color-matched interactive legend
            E("div", "act-exp-legend") {
                E("div", "act-leg-scroll") {
                    legendOrdered.forEach { s ->
                        val hrs = visibleTotals[s.key] ?: 0.0
                        if (activeRange != null && hrs <= 0.0001) return@forEach
                        val isHov = hoveredKey == s.key
                        val dimmed = hoveredKey != null && !isHov
                        val clickable = (data.mode == "projects" && !s.key.equals("unknown", ignoreCase = true)) ||
                            (data.mode == "subtasks" && s.isTaskId)
                        Button({
                            classes("act-leg-row")
                            if (isHov) classes("active")
                            if (dimmed) classes("dim")
                            if (clickable) classes("clickable")
                            attr("type", "button")
                            attr("style", seriesColorMap.getValue(s.key).css)
                            attr(
                                "title",
                                when {
                                    data.mode == "projects" && clickable -> "Click to filter by ${displaySeriesName(s)}"
                                    data.mode == "subtasks" && clickable -> "Open ${s.key}"
                                    else -> displaySeriesName(s)
                                },
                            )
                            onMouseEnter { hoveredKey = s.key }
                            onMouseLeave { if (hoveredKey == s.key) hoveredKey = null }
                            onFocus { hoveredKey = s.key }
                            onBlur { if (hoveredKey == s.key) hoveredKey = null }
                            onClick { if (clickable) handleSeriesClick(s) }
                        }) {
                            E("span", "act-leg-dot")
                            E(
                                "span",
                                "act-leg-name ell",
                                style = if (s.key.equals("unknown", ignoreCase = true)) "color:var(--mut);font-style:italic" else "",
                            ) { T(displaySeriesName(s)) }
                            E("span", "act-leg-hrs num") { T(formatExpenditureHours(hrs)) }
                        }
                    }
                }
                E("div", "act-leg-foot row sp") {
                    E("span", "small mut") {
                        T(
                            if (data.mode == "projects") "Drag to zoom · Click to filter"
                            else "Drag graph to slice period",
                        )
                    }
                    E("span", "small num", style = "font-weight:600") { T(formatExpenditureHours(totalShownHours)) }
                }
            }
        }
    }
}

/** The times at the pointer, largest first. The highlighted series is always in the list. */
@Composable
private fun ActivityTooltip(
    bucket: LocalActBucket,
    series: List<LocalActSeries>,
    colors: Map<String, SeriesColor>,
    highlighted: String?,
    /** Where the pointer is, from 0 (left edge of the graph) to 1. */
    at: Double,
    name: (LocalActSeries) -> String,
) {
    val rows = series.map { it to (bucket.hoursBySeries[it.key] ?: 0.0) }
        .filter { it.second > 0.0 || it.first.key == highlighted }
        .sortedByDescending { it.second }
    val shown = rows.take(TOOLTIP_ROWS).let { top ->
        val extra = rows.firstOrNull { it.first.key == highlighted }
        if (extra == null || extra in top) top else top.dropLast(1) + extra
    }
    E("div", if (at > 0.5) "act-tip left" else "act-tip", "--at:${r1(at * 100)}%") {
        E("div", "act-tip-head row sp") {
            E("span") { T(bucket.fullLabel) }
            E("span", "num") { T(formatExpenditureHours(rows.sumOf { it.second })) }
        }
        shown.forEach { (s, hours) ->
            E("div", if (s.key == highlighted) "act-tip-row on" else "act-tip-row", colors.getValue(s.key).css) {
                E("span", "act-leg-dot")
                E("span", "act-leg-name ell") { T(name(s)) }
                E("span", "num") { T(formatExpenditureHours(hours)) }
            }
        }
        if (rows.size > shown.size) E("div", "small mut") { T("${rows.size - shown.size} more") }
    }
}

private const val TOOLTIP_ROWS = 6

// ---------------------------------------------------------------- Task Flow 3-Line Graph & Right Panel

@Composable
private fun FlowChartAndPanel(series: List<FlowPeriodBucket>, periodKey: String) {
    if (series.isEmpty()) {
        E("section", "card", "margin-bottom:16px") {
            E("p", "mut", "margin:0") { T("No task flow data for this selection.") }
        }
        return
    }

    var selectedIdx by remember(series.size, periodKey, series.firstOrNull()?.date, series.lastOrNull()?.date) {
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

            // Touch/pointer horizontal scrub on Task Flow chart so dragging a finger across columns selects each day on mobile
            val flowPtr = remember {
                object {
                    var activeId: Int? = null
                    var onDown: (Element, dynamic) -> Unit = { _, _ -> }
                    var onMove: (Element, dynamic) -> Unit = { _, _ -> }
                    var onUp: (Element, dynamic) -> Unit = { _, _ -> }
                }
            }
            fun flowIdxFromClientX(svg: Element, clientX: Double): Int {
                val rect = svg.getBoundingClientRect()
                if (rect.width <= 0.0 || n <= 1) return 0
                val svgX = ((clientX - rect.left) / rect.width) * svgW
                val idx = ((svgX - padL) / colW).toInt()
                return idx.coerceIn(0, n - 1)
            }
            flowPtr.onDown = { svg, pe ->
                val pType = (pe.pointerType ?: "mouse").toString()
                val btn = (pe.button as? Number)?.toInt() ?: 0
                if (pType != "mouse" || btn == 0) {
                    val pid = (pe.pointerId as? Number)?.toInt() ?: 0
                    val cx = (pe.clientX as? Number)?.toDouble() ?: 0.0
                    val idx = flowIdxFromClientX(svg, cx)
                    flowPtr.activeId = pid
                    selectedIdx = idx
                    hoveredIdx = idx
                    runCatching { svg.asDynamic().setPointerCapture(pid) }
                }
            }
            flowPtr.onMove = { svg, pe ->
                val pid = (pe.pointerId as? Number)?.toInt() ?: 0
                if (flowPtr.activeId == pid) {
                    val cx = (pe.clientX as? Number)?.toDouble() ?: 0.0
                    val idx = flowIdxFromClientX(svg, cx)
                    selectedIdx = idx
                    hoveredIdx = idx
                    runCatching { pe.preventDefault() }
                }
            }
            flowPtr.onUp = { svg, pe ->
                val pid = (pe.pointerId as? Number)?.toInt() ?: 0
                if (flowPtr.activeId == pid) {
                    runCatching { svg.asDynamic().releasePointerCapture(pid) }
                    flowPtr.activeId = null
                    hoveredIdx = null
                }
            }

            E("div", "flow-svg-wrap") {
                SvgEl(
                    "svg",
                    attrs = {
                        classes("flow-svg", "flow-touch-svg")
                        attr("viewBox", "0 0 ${svgW.toInt()} ${svgH.toInt()}")
                        attr("preserveAspectRatio", "xMidYMid meet")
                        attr("role", "img")
                        attr("aria-label", "Created, closed, and end-of-day open tasks over time")
                        ref { svg ->
                            val downL: (Event) -> Unit = { ev -> flowPtr.onDown(svg, ev.asDynamic()) }
                            val moveL: (Event) -> Unit = { ev -> flowPtr.onMove(svg, ev.asDynamic()) }
                            val upL: (Event) -> Unit = { ev -> flowPtr.onUp(svg, ev.asDynamic()) }
                            svg.addEventListener("pointerdown", downL)
                            svg.addEventListener("pointermove", moveL)
                            svg.addEventListener("pointerup", upL)
                            svg.addEventListener("pointercancel", upL)
                            onDispose {
                                svg.removeEventListener("pointerdown", downL)
                                svg.removeEventListener("pointermove", moveL)
                                svg.removeEventListener("pointerup", upL)
                                svg.removeEventListener("pointercancel", upL)
                            }
                        }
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

                    series.forEachIndexed { idx, _ ->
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
