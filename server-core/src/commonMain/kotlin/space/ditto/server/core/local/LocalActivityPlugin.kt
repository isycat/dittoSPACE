package space.ditto.server.core.local

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.post
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.ensureDir
import space.ditto.server.core.formatEpochMillisDate
import space.ditto.server.core.parseIsoDateDays
import space.ditto.server.core.parseIsoTimestampMillis
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.receiveBoundedText
import space.ditto.server.core.writeFileBytes
import kotlin.math.roundToLong

const val DEFAULT_ACTIVITY_PLUGIN_PORT = 18475

/**
 * One processed local activity entry pushed by ActivityWatch (or an alternative external processor)
 * via the local MCP endpoint. Stored strictly in `~/.dittospace/activity/entries.jsonl` — private
 * to the user's machine and never committed to any project data vault.
 */
@Serializable
data class LocalActivityEntry(
    val id: String,
    /** Calendar date (`YYYY-MM-DD`) in UTC/local bucket date. */
    val date: String,
    val start: String = "",
    val end: String = "",
    @SerialName("duration_seconds") val durationSeconds: Long,
    /** Project ID (e.g. `examplecad`) or custom project/category name (e.g. `talking to robot`). */
    val project: String = "",
    /** Optional sub-project dittoSPACE task ID (e.g. `CAD-42`). */
    @SerialName("task_id") val taskId: String = "",
    /** Optional custom subtask/activity name. */
    @SerialName("task_name") val taskName: String = "",
    val source: String = "activitywatch",
    val notes: String = "",
)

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
 * Private local JSONL store under `~/.dittospace/activity/entries.jsonl`.
 * Never writes inside any project data vault.
 */
class LocalActivityStore(
    rawStorageDir: String,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    val storageDir: String = rawStorageDir.trimEnd('/', '\\')
    val entriesFile: String = "$storageDir/entries.jsonl"

    private val mutex = Mutex()
    private val entries = linkedMapOf<String, LocalActivityEntry>()
    private var loaded = false

    private fun sanitizeScalar(raw: String, maxLen: Int): String =
        raw.replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F]+"), " ").trim().take(maxLen)

    private fun ensureLoadedLocked() {
        if (loaded) return
        ensureDir(storageDir)
        entries.clear()
        val raw = readFileBytes(entriesFile)?.decodeToString()
        if (!raw.isNullOrBlank()) {
            for (line in raw.lineSequence()) {
                val t = line.trim()
                if (t.isEmpty()) continue
                val parsed = runCatching { CoreJson.decodeFromString<LocalActivityEntry>(t) }.getOrNull() ?: continue
                if (parsed.id.isNotBlank() && parsed.durationSeconds > 0L) {
                    entries[parsed.id] = parsed
                }
            }
        }
        loaded = true
    }

    private fun persistLocked() {
        ensureDir(storageDir)
        val content = buildString {
            for (e in entries.values) {
                appendLine(CoreJson.encodeToString(e))
            }
        }
        writeFileBytes(entriesFile, content.encodeToByteArray())
    }

    suspend fun count(): Int = mutex.withLock {
        ensureLoadedLocked()
        entries.size
    }

    suspend fun upsert(incoming: List<LocalActivityEntry>): Int = mutex.withLock {
        ensureLoadedLocked()
        var accepted = 0
        val now = nowMillis()
        for ((idx, raw) in incoming.withIndex()) {
            val startMs = parseIsoTimestampMillis(raw.start)
            val endMs = parseIsoTimestampMillis(raw.end)
            val duration = when {
                raw.durationSeconds > 0L -> raw.durationSeconds
                startMs != null && endMs != null && endMs > startMs -> (endMs - startMs) / 1000L
                else -> 0L
            }
            if (duration <= 0L) continue
            val cleanDate = when {
                parseIsoDateDays(raw.date) != null -> raw.date.trim()
                startMs != null -> formatEpochMillisDate(startMs)
                else -> formatEpochMillisDate(now)
            }
            val cleanId = sanitizeScalar(raw.id, 120).ifEmpty {
                "act-${now}-${entries.size + idx + 1}"
            }
            val clean = LocalActivityEntry(
                id = cleanId,
                date = cleanDate,
                start = sanitizeScalar(raw.start, 48),
                end = sanitizeScalar(raw.end, 48),
                durationSeconds = duration.coerceAtMost(86_400L * 365L),
                project = sanitizeScalar(raw.project, 96),
                taskId = sanitizeScalar(raw.taskId, 48),
                taskName = sanitizeScalar(raw.taskName, 120),
                source = sanitizeScalar(raw.source, 48).ifEmpty { "activitywatch" },
                notes = sanitizeScalar(raw.notes, 240),
            )
            entries[clean.id] = clean
            accepted++
        }
        if (accepted > 0) persistLocked()
        accepted
    }

    suspend fun delete(
        ids: List<String> = emptyList(),
        source: String? = null,
        fromDate: String? = null,
        toDate: String? = null,
    ): Int = mutex.withLock {
        ensureLoadedLocked()
        val idSet = ids.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val fromDays = fromDate?.let(::parseIsoDateDays)
        val toDays = toDate?.let(::parseIsoDateDays)
        val src = source?.trim()?.takeIf { it.isNotEmpty() }
        if (idSet.isEmpty() && src == null && fromDays == null && toDays == null) return@withLock 0

        val toRemove = entries.values.filter { e ->
            val idMatch = idSet.isNotEmpty() && e.id in idSet
            val filterMatch = idSet.isEmpty() && run {
                val srcOk = src == null || e.source.equals(src, ignoreCase = true)
                val d = parseIsoDateDays(e.date)
                val fromOk = fromDays == null || (d != null && d >= fromDays)
                val toOk = toDays == null || (d != null && d <= toDays)
                srcOk && fromOk && toOk
            }
            idMatch || filterMatch
        }.map { it.id }

        for (id in toRemove) entries.remove(id)
        if (toRemove.isNotEmpty()) persistLocked()
        toRemove.size
    }

    suspend fun aggregate(
        rawFrom: String?,
        rawTo: String?,
        rawProject: String? = null,
    ): LocalActivityAggregate = mutex.withLock {
        ensureLoadedLocked()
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

        val matched = entries.values.filter { e ->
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
 * Localhost-only (`127.0.0.1`) ActivityWatch plugin routes:
 * - `GET /api/local/activity/status`
 * - `GET /api/local/activity?from=YYYY-MM-DD&to=YYYY-MM-DD&project=<optional>`
 * - `POST /mcp` & `POST /mcp/activity` (JSON-RPC 2.0 MCP server for external ActivityWatch processors)
 */
class LocalActivityRoutes(
    private val store: LocalActivityStore,
    private val port: Int = DEFAULT_ACTIVITY_PLUGIN_PORT,
) {
    private fun applyLocalCors(call: ApplicationCall) {
        val origin = call.request.headers[HttpHeaders.Origin]?.trim().orEmpty()
        if (isAllowedLocalPluginOrigin(origin)) {
            call.response.header(HttpHeaders.AccessControlAllowOrigin, origin)
            call.response.header(HttpHeaders.Vary, "Origin")
            call.response.header(HttpHeaders.AccessControlAllowMethods, "GET, POST, OPTIONS")
            call.response.header(HttpHeaders.AccessControlAllowHeaders, "Content-Type, Accept")
            call.response.header("Access-Control-Allow-Private-Network", "true")
        }
    }

    fun install(routing: Routing) {
        routing.options("/api/local/activity") {
            applyLocalCors(call)
            call.respondJson(HttpStatusCode.OK, "{}")
        }
        routing.options("/api/local/activity/status") {
            applyLocalCors(call)
            call.respondJson(HttpStatusCode.OK, "{}")
        }

        routing.get("/api/local/activity/status") {
            applyLocalCors(call)
            val n = store.count()
            val obj = buildJsonObject {
                put("enabled", true)
                put("plugin", "activitywatch")
                put("entries", n)
                put("storage", store.entriesFile)
                put("mcp_url", "http://127.0.0.1:$port/mcp")
            }
            call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(obj))
        }

        routing.get("/api/local/activity") {
            applyLocalCors(call)
            val q = call.request.queryParameters
            val agg = store.aggregate(
                rawFrom = q["from"],
                rawTo = q["to"],
                rawProject = q["project"],
            )
            call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(encodeAggregate(agg)))
        }

        val handleMcp: suspend (ApplicationCall) -> Unit = { call ->
            applyLocalCors(call)
            val raw = call.receiveBoundedText(4 * 1024 * 1024)
            if (raw == null) {
                call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
            } else {
                val resp = handleJsonRpc(raw)
                if (resp == null) {
                    call.respondJson(HttpStatusCode.Accepted, "{}")
                } else {
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(resp))
                }
            }
        }
        routing.post("/mcp") { handleMcp(call) }
        routing.post("/mcp/activity") { handleMcp(call) }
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

    suspend fun handleJsonRpc(rawBody: String): JsonObject? {
        val req = runCatching { CoreJson.parseToJsonElement(rawBody).jsonObject }.getOrNull()
            ?: return rpcError(null, -32700, "Parse error")
        val id = req["id"]
        val method = req["method"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val params = req["params"] as? JsonObject ?: JsonObject(emptyMap())

        if (method.startsWith("notifications/")) return null

        return when (method) {
            "initialize" -> rpcResult(
                id,
                buildJsonObject {
                    put("protocolVersion", "2025-03-26")
                    put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                    put("serverInfo", buildJsonObject {
                        put("name", "dittospace-activitywatch")
                        put("version", "0.2.0")
                    })
                },
            )
            "ping" -> rpcResult(id, buildJsonObject {})
            "tools/list" -> rpcResult(id, buildJsonObject { put("tools", toolSchemas()) })
            "tools/call" -> {
                val toolName = params["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                val (isError, resultObj) = executeTool(toolName, args)
                rpcResult(
                    id,
                    buildJsonObject {
                        put("isError", isError)
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", CoreJson.encodeToString(resultObj))
                            })
                        })
                    },
                )
            }
            else -> rpcError(id, -32601, "Method not found: $method")
        }
    }

    private suspend fun executeTool(name: String, args: JsonObject): Pair<Boolean, JsonObject> = when (name) {
        "activity_status" -> false to buildJsonObject {
            put("enabled", true)
            put("entries", store.count())
            put("storage", store.entriesFile)
            put("mcp_url", "http://127.0.0.1:$port/mcp")
        }
        "activity_push" -> {
            val list = mutableListOf<LocalActivityEntry>()
            val arr = args["entries"] as? JsonArray
            if (arr != null) {
                for (el in arr) {
                    (el as? JsonObject)?.let { parseEntryArg(it) }?.let { list += it }
                }
            } else {
                parseEntryArg(args)?.let { list += it }
            }
            if (list.isEmpty()) {
                true to buildJsonObject { put("error", "provide at least one entry with positive duration_seconds (or start+end)") }
            } else {
                val saved = store.upsert(list)
                false to buildJsonObject {
                    put("saved", saved)
                    put("total_entries", store.count())
                    put("storage", store.entriesFile)
                }
            }
        }
        "activity_query" -> {
            val agg = store.aggregate(
                rawFrom = args["from"]?.jsonPrimitive?.contentOrNull,
                rawTo = args["to"]?.jsonPrimitive?.contentOrNull,
                rawProject = args["project"]?.jsonPrimitive?.contentOrNull,
            )
            false to encodeAggregate(agg)
        }
        "activity_delete" -> {
            val ids = (args["ids"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            val deleted = store.delete(
                ids = ids,
                source = args["source"]?.jsonPrimitive?.contentOrNull,
                fromDate = args["from"]?.jsonPrimitive?.contentOrNull,
                toDate = args["to"]?.jsonPrimitive?.contentOrNull,
            )
            false to buildJsonObject {
                put("deleted", deleted)
                put("remaining", store.count())
            }
        }
        else -> true to buildJsonObject { put("error", "unknown tool: $name") }
    }

    private fun parseEntryArg(obj: JsonObject): LocalActivityEntry? {
        val durSecs = obj["duration_seconds"]?.jsonPrimitive?.longOrNull
            ?: obj["duration_minutes"]?.jsonPrimitive?.doubleOrNull?.let { (it * 60.0).roundToLong() }
            ?: obj["duration_hours"]?.jsonPrimitive?.doubleOrNull?.let { (it * 3600.0).roundToLong() }
            ?: 0L
        val start = obj["start"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val end = obj["end"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val date = obj["date"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (durSecs <= 0L && (start.isBlank() || end.isBlank())) return null
        return LocalActivityEntry(
            id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            date = date,
            start = start,
            end = end,
            durationSeconds = durSecs,
            project = obj["project"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            taskId = obj["task_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            taskName = obj["task_name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            source = obj["source"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "activitywatch" },
            notes = obj["notes"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    private fun toolSchemas(): JsonArray = buildJsonArray {
        add(buildJsonObject {
            put("name", "activity_push")
            put("description", "Push processed ActivityWatch (or custom) time expenditure entries into private local storage (~/.dittospace/activity/entries.jsonl). Supports project IDs, custom project names, sub-project task IDs, or custom task names.")
            put("inputSchema", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("entries", buildJsonObject {
                        put("type", "array")
                        put("description", "Batch of activity entries to upsert")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("id", buildJsonObject { put("type", "string") })
                                put("date", buildJsonObject { put("type", "string"); put("description", "YYYY-MM-DD") })
                                put("start", buildJsonObject { put("type", "string"); put("description", "ISO-8601 timestamp") })
                                put("end", buildJsonObject { put("type", "string"); put("description", "ISO-8601 timestamp") })
                                put("duration_seconds", buildJsonObject { put("type", "integer") })
                                put("duration_minutes", buildJsonObject { put("type", "number") })
                                put("duration_hours", buildJsonObject { put("type", "number") })
                                put("project", buildJsonObject { put("type", "string"); put("description", "Project ID or custom category name") })
                                put("task_id", buildJsonObject { put("type", "string"); put("description", "Optional dittoSPACE task ID") })
                                put("task_name", buildJsonObject { put("type", "string"); put("description", "Optional custom subtask name") })
                                put("source", buildJsonObject { put("type", "string") })
                                put("notes", buildJsonObject { put("type", "string") })
                            })
                        })
                    })
                    put("date", buildJsonObject { put("type", "string") })
                    put("duration_seconds", buildJsonObject { put("type", "integer") })
                    put("project", buildJsonObject { put("type", "string") })
                    put("task_id", buildJsonObject { put("type", "string") })
                    put("task_name", buildJsonObject { put("type", "string") })
                })
            })
        })
        add(buildJsonObject {
            put("name", "activity_query")
            put("description", "Query aggregated time expenditure by project (or by subtask within a project) over a date range.")
            put("inputSchema", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("from", buildJsonObject { put("type", "string"); put("description", "YYYY-MM-DD") })
                    put("to", buildJsonObject { put("type", "string"); put("description", "YYYY-MM-DD") })
                    put("project", buildJsonObject { put("type", "string"); put("description", "Optional project ID or custom name") })
                })
            })
        })
        add(buildJsonObject {
            put("name", "activity_delete")
            put("description", "Delete local activity entries by IDs or by source/date range.")
            put("inputSchema", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("ids", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }) })
                    put("source", buildJsonObject { put("type", "string") })
                    put("from", buildJsonObject { put("type", "string") })
                    put("to", buildJsonObject { put("type", "string") })
                })
            })
        })
        add(buildJsonObject {
            put("name", "activity_status")
            put("description", "Return local ActivityWatch plugin status and storage location.")
            put("inputSchema", buildJsonObject { put("type", "object"); put("properties", buildJsonObject {}) })
        })
    }

    private fun rpcResult(id: JsonElement?, result: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        if (id != null) put("id", id)
        put("result", result)
    }

    private fun rpcError(id: JsonElement?, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        if (id != null) put("id", id)
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
        })
    }

    companion object {
        fun isAllowedLocalPluginOrigin(origin: String): Boolean {
            if (origin.isBlank()) return false
            val lc = origin.lowercase()
            return lc.startsWith("http://127.0.0.1:") ||
                lc == "http://127.0.0.1" ||
                lc.startsWith("http://localhost:") ||
                lc == "http://localhost" ||
                lc.startsWith("https://")
        }
    }
}
