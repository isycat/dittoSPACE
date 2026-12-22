package space.ditto.server.core.local

import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.fileExists
import space.ditto.server.core.formatEpochMillisDate
import space.ditto.server.core.parseIsoDateDays
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes
import kotlin.math.roundToLong

const val DEFAULT_ACTIVITY_PLUGIN_PORT = 18475

data class ActivitySeriesSummary(
    val key: String,
    val label: String,
    val isTaskId: Boolean,
    val totalSeconds: Long,
)

data class ActivityPeriodBucket(
    val date: String,
    val endDate: String,
    val label: String,
    val fullLabel: String,
    val secondsBySeries: Map<String, Long>,
)

data class LocalActivityAggregate(
    val from: String,
    val to: String,
    val project: String,
    val mode: String, // "projects" | "subtasks"
    val totalSeconds: Long,
    val series: List<ActivitySeriesSummary>,
    val buckets: List<ActivityPeriodBucket>,
)

/**
 * Private store in one markdown file, `~/.dittospace/activity/activity.md`. Never writes inside a project
 * data vault. The file is read on every operation, so edits made to it by hand are kept.
 */
class LocalActivityStore(
    rawStorageDir: String,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    val activityFile: String = "${rawStorageDir.trimEnd('/', '\\')}/activity.md"

    private val mutex = Mutex()

    private fun loadLocked(): List<LocalActivityEntry> {
        if (!fileExists(activityFile)) return emptyList()
        val bytes = readFileBytes(activityFile) ?: throw LocalActivityException("activity file cannot be read")
        return ActivityMarkdown.parse(bytes.decodeToString())
    }

    /** Adds [incoming], replacing entries with the same ID. Returns the total number of stored entries. */
    suspend fun upsert(incoming: List<LocalActivityEntry>): Int = mutex.withLock {
        val byId = loadLocked().associateByTo(linkedMapOf()) { it.id }
        incoming.forEachIndexed { index, raw ->
            val entry = validateActivityEntry(raw, "entries[$index]")
            byId[entry.id] = entry
        }
        val sorted = byId.values.sortedWith(compareBy({ it.date }, { it.start }, { it.id }))
        if (!writeFileBytes(activityFile, ActivityMarkdown.render(sorted).encodeToByteArray())) {
            throw LocalActivityException("activity file cannot be written")
        }
        sorted.size
    }

    suspend fun aggregate(
        rawFrom: String?,
        rawTo: String?,
        rawProject: String? = null,
    ): LocalActivityAggregate = mutex.withLock {
        val entries = loadLocked()
        val dayMs = 86_400_000L
        val todayDay = nowMillis() / dayMs
        val parsedTo = rawTo?.let(::parseIsoDateDays) ?: todayDay
        val parsedFrom = rawFrom?.let(::parseIsoDateDays) ?: (parsedTo - 29L)
        val startDay = minOf(parsedFrom, parsedTo)
        val endDay = maxOf(parsedFrom, parsedTo)
        val fromIso = formatEpochMillisDate(startDay * dayMs)
        val toIso = formatEpochMillisDate(endDay * dayMs)
        val projectFilter = rawProject?.trim()?.takeIf { it.isNotEmpty() && !it.equals("all", ignoreCase = true) }.orEmpty()
        val isProjectView = projectFilter.isNotEmpty()

        val matched = entries.filter { e ->
            val d = parseIsoDateDays(e.date) ?: return@filter false
            if (d < startDay || d > endDay) return@filter false
            if (isProjectView) {
                e.project.equals(projectFilter, ignoreCase = true)
            } else {
                true
            }
        }

        val spanDays = (endDay - startDay + 1L).coerceAtLeast(1L)
        val stepDays = when {
            spanDays <= 35L -> 1L
            spanDays <= 180L -> 7L
            spanDays <= 420L -> 14L
            else -> 30L
        }

        val seriesTotals = linkedMapOf<String, Long>()
        val seriesIsTaskId = mutableMapOf<String, Boolean>()
        val bucketRanges = mutableListOf<Pair<Long, Long>>()
        var cur = startDay
        while (cur <= endDay) {
            val bEnd = minOf(cur + stepDays - 1L, endDay)
            bucketRanges += cur to bEnd
            cur = bEnd + 1L
        }

        val bucketMaps = bucketRanges.map { linkedMapOf<String, Long>() }

        for (e in matched) {
            val d = parseIsoDateDays(e.date) ?: continue
            val bIdx = ((d - startDay) / stepDays).toInt().coerceIn(0, bucketMaps.lastIndex)
            val (key, isTask) = if (isProjectView) {
                when {
                    e.taskId.isNotBlank() -> e.taskId.trim() to true
                    e.taskName.isNotBlank() -> e.taskName.trim() to false
                    else -> "unknown" to false
                }
            } else {
                val p = e.project.trim().ifEmpty { "unknown" }
                p to false
            }
            val map = bucketMaps[bIdx]
            map[key] = (map[key] ?: 0L) + e.durationSeconds
            seriesTotals[key] = (seriesTotals[key] ?: 0L) + e.durationSeconds
            if (isTask) seriesIsTaskId[key] = true
        }

        val orderedSeries = seriesTotals.entries
            .sortedWith(
                compareBy<Map.Entry<String, Long>> { it.key.equals("unknown", ignoreCase = true) }
                    .thenByDescending { it.value }
                    .thenBy { it.key.lowercase() },
            )
            .map { (k, secs) ->
                ActivitySeriesSummary(
                    key = k,
                    label = k,
                    isTaskId = seriesIsTaskId[k] == true,
                    totalSeconds = secs,
                )
            }

        val months = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        val weekdays = listOf("Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed")
        val weekdaysFull = listOf("Thursday", "Friday", "Saturday", "Sunday", "Monday", "Tuesday", "Wednesday")
        fun shortDate(day: Long): String {
            val iso = formatEpochMillisDate(day * dayMs)
            val m = iso.substring(5, 7).toIntOrNull()?.coerceIn(1, 12) ?: 1
            val d = iso.substring(8, 10).toIntOrNull() ?: 1
            return "$d ${months[m - 1]}"
        }
        fun wdIdx(day: Long): Int = (((day % 7L) + 7L) % 7L).toInt()

        val buckets = bucketRanges.mapIndexed { idx, (bStart, bEnd) ->
            val single = bStart == bEnd
            val lbl = if (single && spanDays <= 7L) weekdays[wdIdx(bStart)] else shortDate(bStart)
            val full = if (single) {
                "${weekdaysFull[wdIdx(bStart)]} · ${shortDate(bStart)}"
            } else {
                "${shortDate(bStart)} – ${shortDate(bEnd)}"
            }
            ActivityPeriodBucket(
                date = formatEpochMillisDate(bStart * dayMs),
                endDate = formatEpochMillisDate(bEnd * dayMs),
                label = lbl,
                fullLabel = full,
                secondsBySeries = bucketMaps[idx],
            )
        }

        LocalActivityAggregate(
            from = fromIso,
            to = toIso,
            project = projectFilter,
            mode = if (isProjectView) "subtasks" else "projects",
            totalSeconds = seriesTotals.values.sum(),
            series = orderedSeries,
            buckets = buckets,
        )
    }
}

/**
 * `GET /api/local/activity?from=YYYY-MM-DD&to=YYYY-MM-DD&project=<optional>`: the totals behind the graph on
 * the Activity page. Installed only on the local vault server, which serves that page itself, so it is
 * same-origin and sends no CORS header.
 */
class LocalActivityReadRoutes(private val store: LocalActivityStore) {
    fun install(routing: Routing) {
        routing.get("/api/local/activity") {
            val q = call.request.queryParameters
            try {
                val aggregate = store.aggregate(q["from"], q["to"], q["project"])
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(encodeAggregate(aggregate)))
            } catch (e: LocalActivityException) {
                val body = buildJsonObject { put("error", e.message) }
                call.respondJson(HttpStatusCode.InternalServerError, CoreJson.encodeToString(body))
            }
        }
    }

    private fun round2(hours: Double): Double = (hours * 100.0).roundToLong() / 100.0

    private fun encodeAggregate(agg: LocalActivityAggregate): JsonObject = buildJsonObject {
        put("enabled", true)
        put("plugin", "activitywatch")
        put("from", agg.from)
        put("to", agg.to)
        put("project", agg.project)
        put("mode", agg.mode)
        put("total_hours", round2(agg.totalSeconds.toDouble() / 3600.0))
        put("series", buildJsonArray {
            for (s in agg.series) {
                add(buildJsonObject {
                    put("key", s.key)
                    put("label", s.label)
                    put("is_task_id", s.isTaskId)
                    put("total_seconds", s.totalSeconds)
                    put("total_hours", round2(s.totalSeconds.toDouble() / 3600.0))
                })
            }
        })
        put("buckets", buildJsonArray {
            for (b in agg.buckets) {
                add(buildJsonObject {
                    put("date", b.date)
                    put("end_date", b.endDate)
                    put("label", b.label)
                    put("full_label", b.fullLabel)
                    put("hours", buildJsonObject {
                        for ((k, secs) in b.secondsBySeries) {
                            put(k, round2(secs.toDouble() / 3600.0))
                        }
                    })
                })
            }
        })
    }
}
