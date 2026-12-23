package space.ditto.server.core

import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.core.ProjectDto
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.ItemRecord
import kotlin.math.roundToLong

data class PhaseTransition(
    val atMs: Long,
    val atIso: String,
    val fromState: String,
    val toState: String,
)

data class PhaseStats(
    val phase: String,
    val count: Int,
    val currentlyIn: Int,
    val avgHours: Double,
    val medianHours: Double,
    val p90Hours: Double,
    val maxHours: Double,
    val totalHours: Double,
)

data class ItemPhaseBreakdown(
    val item: ItemRecord,
    val currentPhaseHours: Double,
    val totalHours: Double,
    val phaseHours: Map<String, Double>,
)

data class FlowBucketItem(
    val id: String,
    val project: String,
    val title: String,
    val kind: String = "task",
    val state: String,
    val priority: String,
    val assignees: List<String>,
    val deadline: String = "",
)

data class FlowPeriodBucket(
    val date: String,
    val endDate: String,
    val label: String,
    val fullLabel: String,
    val createdCount: Int,
    val closedCount: Int,
    val openEndCount: Int,
    val createdItems: List<FlowBucketItem>,
    val closedItems: List<FlowBucketItem>,
    val openItems: List<FlowBucketItem>,
)

data class PhaseTimeReport(
    val range: String,
    val from: String = "",
    val to: String = "",
    val project: String,
    val assignee: String,
    val itemCount: Int,
    val phases: List<PhaseStats>,
    val items: List<ItemPhaseBreakdown>,
    val assignees: List<String>,
    val series: List<FlowPeriodBucket> = emptyList(),
)

/**
 * Global Time-in-Phase analytics endpoint (`GET /api/metrics/phase-time`), kept strictly in
 * `:server-core` with zero AI coupling. Filterable by `project`, `assignee`, and `range`.
 */
class PhaseTimeRoutes(
    private val verifier: SessionVerifier,
    private val backlog: BacklogService,
    private val accessControl: AccessControl = AccessControl(),
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    fun install(routing: Routing) {
        routing.get("/api/metrics/phase-time") {
            call.requireMember(verifier) { p ->
                val q = call.request.queryParameters
                val projectFilter = q["project"]?.trim()?.takeIf { it.isNotEmpty() && !it.equals("all", ignoreCase = true) }
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.BACKLOG_READ, project = projectFilter)) {
                    return@requireMember
                }
                val assigneeFilter = q["assignee"]?.trim()?.takeIf { it.isNotEmpty() && !it.equals("all", ignoreCase = true) }
                val rangeFilter = normalizeRange(q["range"])
                val fromDate = q["from"]?.trim()?.takeIf { parseIsoDateDays(it) != null }
                val toDate = q["to"]?.trim()?.takeIf { parseIsoDateDays(it) != null }

                val projectsById = runCatching { backlog.listProjects() }.getOrDefault(emptyList())
                    .associateBy { it.id.lowercase() }

                val allVisible = runCatching { backlog.seenBy(p.member.id, p.member.role).listItems(project = projectFilter, limit = 5000) }
                    .getOrDefault(emptyList())
                    .filter { canViewProject(p, it.project, projectsById) }

                val report = computeReport(
                    allItems = allVisible,
                    nowMs = nowMillis(),
                    projectFilter = projectFilter.orEmpty(),
                    assigneeFilter = assigneeFilter.orEmpty(),
                    range = rangeFilter,
                    fromDate = fromDate,
                    toDate = toDate,
                )

                val payload = buildJsonObject {
                    put("range", report.range)
                    if (report.from.isNotBlank()) put("from", report.from)
                    if (report.to.isNotBlank()) put("to", report.to)
                    put("project", report.project)
                    put("assignee", report.assignee)
                    put("item_count", report.itemCount)
                    put("assignees", JsonArray(report.assignees.map(::JsonPrimitive)))
                    put("phases", buildJsonArray {
                        for (ps in report.phases) {
                            add(buildJsonObject {
                                put("phase", ps.phase)
                                put("count", ps.count)
                                put("currently_in", ps.currentlyIn)
                                put("avg_hours", round1(ps.avgHours))
                                put("median_hours", round1(ps.medianHours))
                                put("p90_hours", round1(ps.p90Hours))
                                put("max_hours", round1(ps.maxHours))
                                put("total_hours", round1(ps.totalHours))
                            })
                        }
                    })
                    put("items", buildJsonArray {
                        for (row in report.items) {
                            add(buildJsonObject {
                                put("id", row.item.id)
                                put("project", row.item.project)
                                put("title", row.item.title)
                                put("kind", row.item.kind)
                                put("state", row.item.state)
                                put("priority", row.item.priority.uppercase())
                                put("assignees", JsonArray(row.item.assignees.map(::JsonPrimitive)))
                                if (row.item.deadline.isNotBlank()) put("deadline", row.item.deadline)
                                put("updated_at", row.item.updatedAt)
                                put("current_phase_hours", round1(row.currentPhaseHours))
                                put("total_hours", round1(row.totalHours))
                                put("phases", buildJsonObject {
                                    row.phaseHours.forEach { (ph, hrs) -> put(ph, round1(hrs)) }
                                })
                            })
                        }
                    })
                    put("series", buildJsonArray {
                        fun encodeBucketItem(bi: FlowBucketItem) = buildJsonObject {
                            put("id", bi.id)
                            put("project", bi.project)
                            put("title", bi.title)
                            put("kind", bi.kind)
                            put("state", bi.state)
                            put("priority", bi.priority)
                            put("assignees", JsonArray(bi.assignees.map(::JsonPrimitive)))
                            if (bi.deadline.isNotBlank()) put("deadline", bi.deadline)
                        }
                        for (b in report.series) {
                            add(buildJsonObject {
                                put("date", b.date)
                                put("end_date", b.endDate)
                                put("label", b.label)
                                put("full_label", b.fullLabel)
                                put("created", b.createdCount)
                                put("closed", b.closedCount)
                                put("open", b.openEndCount)
                                put("created_items", buildJsonArray { b.createdItems.forEach { add(encodeBucketItem(it)) } })
                                put("closed_items", buildJsonArray { b.closedItems.forEach { add(encodeBucketItem(it)) } })
                                put("open_items", buildJsonArray { b.openItems.forEach { add(encodeBucketItem(it)) } })
                            })
                        }
                    })
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(payload))
            }
        }
    }

    private suspend fun canViewProject(
        p: MemberPrincipal,
        projectId: String,
        projectsById: Map<String, ProjectDto>,
    ): Boolean {
        val norm = projectId.trim().lowercase()
        val proj = projectsById[norm]
        val resolvedId = proj?.id ?: norm
        val isPriv = accessControl.isProjectPrivate(resolvedId, proj?.private ?: false)
        return accessControl.canViewProject(p.member.id, p.member.role, resolvedId, isPriv)
    }

    companion object {
        val TRACKED_PHASES = listOf("inbox", "backlog", "ready", "in_progress", "review", "blocked")
        private val LOG_STATE_RE = Regex(
            """^\s*-\s+c\d+\s+·\s+([0-9T:\-+Z.]+)\s+·\s+.*?·\s+state\s+([a-z_]+)\s*(?:→|->)\s*([a-z_]+)\s*$""",
            RegexOption.IGNORE_CASE,
        )
        private val LOG_CREATED_RE = Regex(
            """^\s*-\s+c\d+\s+·\s+([0-9T:\-+Z.]+)\s+·\s+([^·]+?)\s+·\s+created\s*$""",
            RegexOption.IGNORE_CASE,
        )

        private fun normUser(raw: String): String =
            raw.trim().removePrefix("@").trim().lowercase()

        /** Resolves the creator handle of [item] from `createdBy`, `## Log`, or initial `phaseHistory`. */
        fun resolveCreator(item: ItemRecord): String {
            val direct = normUser(item.createdBy)
            if (direct.isNotEmpty()) return direct
            if (item.bodyMd.contains("## Log")) {
                for (line in item.bodyMd.lineSequence()) {
                    val m = LOG_CREATED_RE.matchEntire(line)
                    if (m != null) {
                        val actor = normUser(m.groupValues[2])
                        if (actor.isNotEmpty()) return actor
                    }
                }
            }
            for (raw in item.phaseHistory) {
                val parts = raw.split('|')
                if (parts.size >= 4 && parts[1].trim().isEmpty()) {
                    val actor = normUser(parts[3])
                    if (actor.isNotEmpty()) return actor
                }
            }
            return ""
        }

        /**
         * Matches a user dropdown filter:
         * - blank -> everyone
         * - "unassigned" -> items with no assignees
         * - user handle -> assigned to OR created by that user (applies to created, closed, and open)
         */
        fun matchesUserFilter(item: ItemRecord, userFilter: String): Boolean {
            if (userFilter.isBlank()) return true
            if (userFilter.equals("unassigned", ignoreCase = true)) {
                return item.assignees.isEmpty()
            }
            val target = normUser(userFilter)
            if (target.isEmpty()) return true
            return item.assignees.any { normUser(it) == target } || resolveCreator(item) == target
        }

        fun normalizeRange(raw: String?): String = when (raw?.trim()?.lowercase()) {
            "7d", "14d", "30d", "90d", "all" -> raw.trim().lowercase()
            else -> "30d"
        }

        private fun rangeDurationMs(range: String): Long? = when (range) {
            "7d" -> 7L * 86_400_000L
            "14d" -> 14L * 86_400_000L
            "30d" -> 30L * 86_400_000L
            "90d" -> 90L * 86_400_000L
            else -> null
        }

        private fun normalizePhase(raw: String): String = when (raw.trim().lowercase()) {
            "triage" -> "inbox"
            "wontfix" -> "dropped"
            else -> raw.trim().lowercase()
        }

        private fun round1(v: Double): Double = (v * 10.0).roundToLong() / 10.0

        /** Extracts chronological state transitions from `phaseHistory` and legacy `## Log` entries. */
        fun extractTransitionsFromItem(item: ItemRecord): List<PhaseTransition> {
            val out = mutableListOf<PhaseTransition>()
            for (raw in item.phaseHistory) {
                val parts = raw.split('|')
                if (parts.size >= 3) {
                    val iso = normalizeTimestamp(parts[0].trim())
                    val ms = parseIsoTimestampMillis(iso) ?: continue
                    val from = parts[1].trim().let { if (it.isEmpty()) "" else normalizePhase(it) }
                    val to = normalizePhase(parts[2])
                    if (to.isNotEmpty()) out += PhaseTransition(ms, iso, from, to)
                }
            }
            if (item.bodyMd.contains("## Log")) {
                for (line in item.bodyMd.lineSequence()) {
                    val m = LOG_STATE_RE.matchEntire(line)
                    if (m != null) {
                        val iso = normalizeTimestamp(m.groupValues[1])
                        val ms = parseIsoTimestampMillis(iso) ?: continue
                        val from = normalizePhase(m.groupValues[2])
                        val to = normalizePhase(m.groupValues[3])
                        out += PhaseTransition(ms, iso, from, to)
                    } else {
                        val cm = LOG_CREATED_RE.matchEntire(line)
                        if (cm != null) {
                            val iso = normalizeTimestamp(cm.groupValues[1])
                            val ms = parseIsoTimestampMillis(iso) ?: continue
                            out += PhaseTransition(ms, iso, "", "backlog")
                        }
                    }
                }
            }
            return out
                .distinctBy { Triple(it.atMs / 1000L, it.fromState, it.toState) }
                .sortedBy { it.atMs }
        }

        /** Computes per-phase durations (in hours) for a single item, clamped to `[windowStartMs, nowMs]`. */
        fun computeItemDurations(
            item: ItemRecord,
            nowMs: Long,
            windowStartMs: Long?,
        ): ItemPhaseBreakdown {
            val curState = normalizePhase(item.state)
            val transitions = extractTransitionsFromItem(item)
            val createdMs = parseIsoTimestampMillis(item.createdAt)
                ?: transitions.firstOrNull()?.atMs
                ?: parseIsoTimestampMillis(item.updatedAt)
                ?: nowMs
            val updatedMs = parseIsoTimestampMillis(item.updatedAt) ?: nowMs
            val completedMs = parseIsoTimestampMillis(OverviewRoutes.resolveCompletedTimestamp(item))

            val phaseMs = linkedMapOf<String, Long>()
            var currentPhaseEnteredMs = parseIsoTimestampMillis(item.stateChangedAt) ?: updatedMs

            fun addSpan(phase: String, startMs: Long, endMs: Long) {
                if (phase !in TRACKED_PHASES) return
                val clampedStart = if (windowStartMs != null) maxOf(startMs, windowStartMs) else startMs
                val clampedEnd = minOf(endMs, nowMs)
                if (clampedEnd > clampedStart) {
                    phaseMs[phase] = (phaseMs[phase] ?: 0L) + (clampedEnd - clampedStart)
                }
            }

            if (transitions.isNotEmpty()) {
                // Reconstruct timeline from transitions.
                var stateAtCursor = transitions.first().fromState.ifEmpty { transitions.first().toState }
                var cursorMs = minOf(createdMs, transitions.first().atMs)
                for (tr in transitions) {
                    if (tr.fromState.isNotEmpty() && tr.atMs > cursorMs) {
                        addSpan(tr.fromState, cursorMs, tr.atMs)
                    } else if (stateAtCursor.isNotEmpty() && tr.atMs > cursorMs && tr.fromState.isEmpty()) {
                        addSpan(stateAtCursor, cursorMs, tr.atMs)
                    }
                    stateAtCursor = tr.toState
                    cursorMs = tr.atMs
                }
                currentPhaseEnteredMs = cursorMs
                val tailEnd = if (curState == "done" || curState == "dropped") {
                    completedMs ?: updatedMs
                } else {
                    nowMs
                }
                val finalState = if (stateAtCursor.isNotEmpty()) stateAtCursor else curState
                addSpan(finalState, cursorMs, tailEnd)
            } else {
                // Legacy / board-stub item without explicit transitions: attribute its span to its current/recorded state.
                val entered = parseIsoTimestampMillis(item.stateChangedAt)
                    ?: parseIsoTimestampMillis(item.createdAt)
                    ?: updatedMs
                currentPhaseEnteredMs = entered
                val endMs = if (curState == "done" || curState == "dropped") {
                    completedMs ?: updatedMs
                } else {
                    nowMs
                }
                addSpan(curState, entered, endMs)
            }

            val phaseHours = phaseMs.mapValues { (_, ms) -> ms.toDouble() / 3_600_000.0 }
            val currentHours = if (curState in TRACKED_PHASES) {
                ((nowMs - currentPhaseEnteredMs).coerceAtLeast(0L)).toDouble() / 3_600_000.0
            } else {
                0.0
            }
            val totalHours = phaseHours.values.sum()
            return ItemPhaseBreakdown(
                item = item,
                currentPhaseHours = currentHours,
                totalHours = totalHours,
                phaseHours = phaseHours,
            )
        }

        private fun percentile(sorted: List<Double>, p: Double): Double {
            if (sorted.isEmpty()) return 0.0
            if (sorted.size == 1) return sorted[0]
            val idx = ((sorted.size - 1) * p).coerceIn(0.0, (sorted.size - 1).toDouble())
            val lo = idx.toInt()
            val hi = minOf(lo + 1, sorted.lastIndex)
            val frac = idx - lo
            return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
        }

        fun computeReport(
            allItems: List<ItemRecord>,
            nowMs: Long,
            projectFilter: String = "",
            assigneeFilter: String = "",
            range: String = "30d",
            fromDate: String? = null,
            toDate: String? = null,
        ): PhaseTimeReport {
            val assigneesList = buildSet {
                for (item in allItems) {
                    item.assignees.map(::normUser).filter { it.isNotEmpty() }.forEach(::add)
                    resolveCreator(item).takeIf { it.isNotEmpty() }?.let(::add)
                }
            }.sorted()
            val dayMs = 86_400_000L
            val parsedFrom = fromDate?.let(::parseIsoDateDays)
            val parsedTo = toDate?.let(::parseIsoDateDays)
            val customStartMs = parsedFrom?.let { it * dayMs }
            val customEndMs = parsedTo?.let { (it + 1L) * dayMs }
            val windowDur = rangeDurationMs(range)
            val windowStartMs = customStartMs ?: windowDur?.let { nowMs - it }
            val effectiveNowMs = if (customEndMs != null) minOf(nowMs, customEndMs) else nowMs

            val filtered = allItems.filter { item ->
                if (projectFilter.isNotBlank() && !item.project.equals(projectFilter, ignoreCase = true)) {
                    return@filter false
                }
                if (!matchesUserFilter(item, assigneeFilter)) {
                    return@filter false
                }
                if (windowStartMs != null) {
                    val isClosed = OverviewRoutes.isClosedState(item.state)
                    if (isClosed) {
                        val closedAt = parseIsoTimestampMillis(OverviewRoutes.resolveCompletedTimestamp(item))
                            ?: parseIsoTimestampMillis(item.updatedAt)
                            ?: return@filter false
                        if (closedAt < windowStartMs) return@filter false
                    }
                }
                true
            }

            val breakdowns = filtered.map { computeItemDurations(it, effectiveNowMs, windowStartMs) }
            val byPhase = TRACKED_PHASES.associateWith { mutableListOf<Double>() }
            val currentCounts = TRACKED_PHASES.associateWith { 0 }.toMutableMap()

            for (b in breakdowns) {
                val st = normalizePhase(b.item.state)
                if (st in currentCounts) {
                    currentCounts[st] = (currentCounts[st] ?: 0) + 1
                }
                for ((ph, hrs) in b.phaseHours) {
                    if (hrs > 0.0) byPhase[ph]?.add(hrs)
                }
            }

            val phaseStats = TRACKED_PHASES.map { ph ->
                val samples = byPhase[ph].orEmpty().sorted()
                val total = samples.sum()
                PhaseStats(
                    phase = ph,
                    count = samples.size,
                    currentlyIn = currentCounts[ph] ?: 0,
                    avgHours = if (samples.isEmpty()) 0.0 else total / samples.size,
                    medianHours = percentile(samples, 0.5),
                    p90Hours = percentile(samples, 0.9),
                    maxHours = samples.lastOrNull() ?: 0.0,
                    totalHours = total,
                )
            }

            val topItems = breakdowns
                .filter { it.currentPhaseHours > 0.0 || it.totalHours > 0.0 }
                .sortedWith(
                    compareByDescending<ItemPhaseBreakdown> { it.currentPhaseHours }
                        .thenByDescending { it.totalHours },
                )
                .take(60)

            val series = computeSeries(
                allItems = allItems,
                nowMs = nowMs,
                projectFilter = projectFilter,
                assigneeFilter = assigneeFilter,
                range = range,
                fromDate = fromDate,
                toDate = toDate,
            )

            return PhaseTimeReport(
                range = range,
                from = series.firstOrNull()?.date.orEmpty(),
                to = series.lastOrNull()?.endDate.orEmpty(),
                project = projectFilter,
                assignee = assigneeFilter,
                itemCount = filtered.size,
                phases = phaseStats,
                items = topItems,
                assignees = assigneesList,
                series = series,
            )
        }

        private val WEEKDAYS_SHORT = listOf("Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed")
        private val WEEKDAYS_FULL = listOf("Thursday", "Friday", "Saturday", "Sunday", "Monday", "Tuesday", "Wednesday")
        private val MONTHS_SHORT = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

        private fun priorityRank(raw: String): Int =
            raw.trim().uppercase().removePrefix("P").toIntOrNull()?.coerceIn(0, 4) ?: 2

        private fun formatShortDay(epochDay: Long): String {
            val iso = formatEpochMillisDate(epochDay * 86_400_000L)
            val m = iso.substring(5, 7).toIntOrNull()?.coerceIn(1, 12) ?: 1
            val d = iso.substring(8, 10).toIntOrNull() ?: 1
            return "$d ${MONTHS_SHORT[m - 1]}"
        }

        private fun weekdayIndex(epochDay: Long): Int = (((epochDay % 7L) + 7L) % 7L).toInt()

        private fun toBucketItem(item: ItemRecord): FlowBucketItem = FlowBucketItem(
            id = item.id,
            project = item.project,
            title = item.title,
            kind = item.kind.ifBlank { "task" },
            state = item.state,
            priority = item.priority.uppercase().ifBlank { "P2" },
            assignees = item.assignees,
            deadline = item.deadline,
        )

        /**
         * Computes daily (for 7d/14d/30d) or period-bucketed (for 90d/all) time-series counts and
         * priority-sorted item lists for:
         * - created items in the period,
         * - closed (done/dropped) items in the period,
         * - items open at end of period (UTC midnight).
         */
        fun computeSeries(
            allItems: List<ItemRecord>,
            nowMs: Long,
            projectFilter: String = "",
            assigneeFilter: String = "",
            range: String = "30d",
            fromDate: String? = null,
            toDate: String? = null,
        ): List<FlowPeriodBucket> {
            val matched = allItems.filter { item ->
                if (projectFilter.isNotBlank() && !item.project.equals(projectFilter, ignoreCase = true)) {
                    return@filter false
                }
                if (!matchesUserFilter(item, assigneeFilter)) {
                    return@filter false
                }
                true
            }

            data class TimedItem(
                val item: ItemRecord,
                val createdMs: Long,
                val closedMs: Long?,
                val prio: Int,
            )

            val timed = matched.map { item ->
                val transitions = extractTransitionsFromItem(item)
                val createdMs = parseIsoTimestampMillis(item.createdAt)
                    ?: transitions.firstOrNull()?.atMs
                    ?: parseIsoTimestampMillis(item.updatedAt)
                    ?: nowMs
                val closedMs = if (OverviewRoutes.isClosedState(item.state)) {
                    parseIsoTimestampMillis(OverviewRoutes.resolveCompletedTimestamp(item))
                        ?: transitions.lastOrNull { it.toState == "done" || it.toState == "dropped" }?.atMs
                        ?: parseIsoTimestampMillis(item.updatedAt)
                } else {
                    null
                }
                TimedItem(
                    item = item,
                    createdMs = createdMs,
                    closedMs = closedMs,
                    prio = priorityRank(item.priority),
                )
            }

            val dayMs = 86_400_000L
            val todayDay = nowMs / dayMs
            val customFrom = fromDate?.let(::parseIsoDateDays)
            val customTo = toDate?.let(::parseIsoDateDays)
            val (startDay, endDay, stepDays) = if (customFrom != null && customTo != null) {
                val s = minOf(customFrom, customTo)
                val e = maxOf(customFrom, customTo)
                val span = (e - s + 1L).coerceAtLeast(1L)
                val step = when {
                    span <= 35L -> 1L
                    span <= 180L -> 7L
                    span <= 420L -> 14L
                    else -> 30L
                }
                Triple(s, e, step)
            } else {
                when (range) {
                    "7d" -> Triple(todayDay - 6L, todayDay, 1L)
                    "14d" -> Triple(todayDay - 13L, todayDay, 1L)
                    "30d" -> Triple(todayDay - 29L, todayDay, 1L)
                    "90d" -> Triple(todayDay - 89L, todayDay, 7L)
                    else -> {
                        val earliestDay = timed.minOfOrNull { it.createdMs / dayMs }?.coerceAtMost(todayDay - 6L)
                            ?: (todayDay - 29L)
                        val span = (todayDay - earliestDay + 1L).coerceAtLeast(7L)
                        val step = when {
                            span <= 35L -> 1L
                            span <= 210L -> 7L
                            span <= 420L -> 14L
                            else -> 30L
                        }
                        Triple(earliestDay, todayDay, step)
                    }
                }
            }

            val buckets = mutableListOf<FlowPeriodBucket>()
            var cur = startDay
            val itemComparator = compareBy<TimedItem> { it.prio }
                .thenByDescending { it.item.updatedAt }
                .thenBy { it.item.id }

            while (cur <= endDay) {
                val endInclusiveDay = minOf(cur + stepDays - 1L, endDay)
                val startMs = cur * dayMs
                val endExclusiveMs = (endInclusiveDay + 1L) * dayMs

                val createdList = timed.filter { it.createdMs in startMs until endExclusiveMs }
                    .sortedWith(itemComparator)
                val closedList = timed.filter { it.closedMs != null && it.closedMs in startMs until endExclusiveMs }
                    .sortedWith(itemComparator)
                val openList = timed.filter { t ->
                    t.createdMs < endExclusiveMs && (t.closedMs == null || t.closedMs >= endExclusiveMs)
                }.sortedWith(itemComparator)

                val dateIso = formatEpochMillisDate(startMs)
                val endIso = formatEpochMillisDate(endInclusiveDay * dayMs)
                val isSingleDay = cur == endInclusiveDay
                val totalSpan = endDay - startDay + 1L
                val label = when {
                    isSingleDay && totalSpan <= 7L -> WEEKDAYS_SHORT[weekdayIndex(cur)]
                    else -> formatShortDay(cur)
                }
                val fullLabel = if (isSingleDay) {
                    "${WEEKDAYS_FULL[weekdayIndex(cur)]} · ${formatShortDay(cur)}"
                } else {
                    "${formatShortDay(cur)} – ${formatShortDay(endInclusiveDay)}"
                }

                buckets += FlowPeriodBucket(
                    date = dateIso,
                    endDate = endIso,
                    label = label,
                    fullLabel = fullLabel,
                    createdCount = createdList.size,
                    closedCount = closedList.size,
                    openEndCount = openList.size,
                    createdItems = createdList.take(40).map { toBucketItem(it.item) },
                    closedItems = closedList.take(40).map { toBucketItem(it.item) },
                    openItems = openList.take(40).map { toBucketItem(it.item) },
                )
                cur = endInclusiveDay + 1L
            }
            return buckets
        }
    }
}
