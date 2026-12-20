package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlin.js.Date

/** One GET against the web API, as Compose state. Demo config never calls the API. */
sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Ready<T>(val value: T) : Load<T>
    data class Failed(val message: String) : Load<Nothing>
}

/** Fetches [path] once per [key]; bump [key] to reload after a write. */
@Composable
fun <T> useApi(path: String, key: Any? = null, parse: (dynamic) -> T): Load<T> {
    var s: Load<T> by remember(path) { mutableStateOf(if (Config.demo && !Config.demoApi) Load.Failed("demo") else Load.Loading) }
    LaunchedEffect(path, key) {
        if (Config.demo && !Config.demoApi) return@LaunchedEffect
        s = try { Load.Ready(parse(api("GET", path))) } catch (e: Throwable) { Load.Failed(e.message ?: "Could not load") }
    }
    return s
}

// ---------------------------------------------------------------- shapes (backend/internal/webapi, agents-overview-api.md)

data class Budget(val wakesH: Int, val wakesD: Int, val writesH: Int, val writesD: Int)

data class Coord(
    val id: String, val project: String, val runtime: String, val runtimeKind: String, val runtimeLabel: String,
    val route: String, val where: String, val enabled: Boolean, val status: String, val pauseReason: String?,
    val pendingWake: String?, val lastWake: String?, val lastRead: String?, val wakeTaskSet: Boolean, val inboxPending: Int,
    val subscriptions: List<String>, val budget: Budget, val wakesLastHour: Int,
    val wakesLastDay: Int = -1,
    val note: String? = null,
    val useState: String? = null,
    /** Former ids (config aliases): old messages and mentions show this coordinator. */
    val aliases: List<String> = emptyList(),
    /** Claude: the trig_ id of its "dittoSPACE wake" task, when registered. */
    val wakeTrigger: String? = null,
    /** Own project, then the project channels it joined (dev 4a90af8). */
    val follows: List<String> = emptyList(),
)

data class Runtime(val id: String, val kind: String, val label: String, val device: String?, val connected: Boolean, val coords: List<String>, val wakesH: Int, val lastSeen: String? = null, val state: String? = null,
    /** Claude runtimes: a relay routine (fire URL + token) is stored, so its coordinators can be woken. Null when the server doesn't say. */
    val wakeReady: Boolean? = null)

data class OpsEvent(val id: String, val type: String, val project: String, val item: String?, val actor: String, val title: String, val link: String?, val at: String)

data class Wake(
    val id: String, val coord: String, val runtime: String, val route: String, val state: String, val attempts: Int,
    val lastError: String?, val skipReason: String?, val events: List<OpsEvent>, val created: String?, val sentAt: String?, val ackedAt: String?,
)

data class Overview(
    val coordsTotal: Int, val coordsByStatus: Map<String, Int>, val deliveries24h: Map<String, Int>, val recent: List<OpsEvent>,
    val openItems: Int?, val byProject: Map<String, Int>, val byState: Map<String, Int>,
    val currency: String?, val budget: Double?, val softStop: Double?, val spent: Double?, val spentAt: String? = null,
)

private fun s(v: dynamic): String = if (v == null || v == undefined) "" else v.toString()
private fun so(v: dynamic): String? = if (v == null || v == undefined || v == "") null else v.toString()
private fun n(v: dynamic): Int = (v as? Number)?.toInt() ?: 0
private fun d(v: dynamic): Double? = (v as? Number)?.toDouble()
private fun strs(v: dynamic): List<String> = (v as Array<dynamic>?)?.map { it.toString() } ?: emptyList()
private fun counts(v: dynamic): Map<String, Int> =
    if (v == null) emptyMap() else (js("Object").keys(v) as Array<String>).associateWith { k -> n(v[k]) }

fun parseCoord(a: dynamic): Coord {
    val b = a.budget
    return Coord(
        id = s(a.id), project = s(a.project), runtime = s(a.runtime), runtimeKind = s(a.runtime_kind), runtimeLabel = s(a.runtime_label).ifEmpty { s(a.runtime) },
        route = s(a.route), where = s(a.where), enabled = a.enabled != false, status = s(a.status).ifEmpty { "idle" }, pauseReason = so(a.pause_reason),
        pendingWake = so(a.pending_wake), lastWake = so(a.last_wake), lastRead = so(a.last_read), wakeTaskSet = a.wake_task_set == true,
        inboxPending = n(a.inbox_pending), subscriptions = strs(a.subscriptions),
        budget = Budget(n(b?.wakes_per_hour), n(b?.wakes_per_day), n(b?.writes_per_hour), n(b?.writes_per_day)), wakesLastHour = n(a.wakes_last_hour),
        wakesLastDay = (a.wakes_last_day as? Number)?.toInt() ?: -1, note = so(a.note), useState = so(a.use_state), aliases = strs(a.aliases), wakeTrigger = so(a.wake_trigger), follows = strs(a.follows).ifEmpty { listOf(s(a.project)) + strs(a.subscriptions) },
    )
}

fun parseRuntime(r: dynamic) = Runtime(s(r.id), s(r.kind), s(r.label).ifEmpty { s(r.id) }, so(r.device), (r.signed_in ?: r.connected) == true, strs(r.coordinators), n(r.budget?.wakes_per_hour), so(r.last_seen), so(r.state),
    firstBool(r.wake_ready, r.wake_task_set)).also { rt -> WakeFallback.ready = if (rt.wakeReady == true) WakeFallback.ready + rt.id else WakeFallback.ready - rt.id }

private fun firstBool(vararg vs: dynamic): Boolean? { for (v in vs) if (v != null && v != undefined) return v == true; return null }

fun parseEvent(e: dynamic) = OpsEvent(s(e.id), s(e.type), s(e.project), so(e.item), s(e.actor), s(e.title), so(e.link), s(e.at))

fun parseWake(w: dynamic) = Wake(
    s(w.wake_id), s(w.coordinator), s(w.runtime), s(w.route), s(w.state), n(w.attempts), so(w.last_error), so(w.skip_reason),
    (w.events as Array<dynamic>?)?.map { parseEvent(it) } ?: emptyList(), so(w.created), so(w.sent_at), so(w.acked_at),
)

fun parseOverview(o: dynamic) = Overview(
    n(o.coordinators?.total), counts(o.coordinators?.by_status), counts(o.deliveries_last_24h),
    (o.recent as Array<dynamic>?)?.map { parseEvent(it) } ?: emptyList(),
    if (o.items == null) null else n(o.items.open), counts(o.items?.by_project), counts(o.items?.by_state),
    so(o.guard?.currency), d(o.guard?.budget), d(o.guard?.soft_stop), d(o.guard?.spent), so(o.guard?.spent_at),
)

/** Status pill tone and label for a coordinator status. */
fun statusTone(st: String): Pair<String, String> = when (st) {
    "working", "woken" -> "pri" to if (st == "woken") "Woken" else "Working"
    "paused" -> "err" to "Paused"
    "disabled" -> "line" to "Disabled"
    "stale" -> "warn" to "Stale"
    "not_picked_up" -> "warn" to "Not picked up"
    else -> "" to st.replaceFirstChar { it.uppercase() }.replace('_', ' ')
}

/** "10:47" today, "3 Dec 10:47" otherwise; "" for null or invalid. */
fun hhmm(iso: String?): String = if (iso.isNullOrBlank()) "" else clock(iso)

/** Minutes since [iso], or null. */
fun minsAgo(iso: String?): Int? = iso?.let {
    val t = parseTimestampMillis(it)
    if (t.isNaN()) null else ((Date.now() - t) / 60_000.0).toInt()
}

/** A Claude coordinator is woken through its claude.ai routine; without one it can't be woken at all. */
val Coord.needsWakeTask: Boolean get() = runtimeKind == "claude" && !wakeTaskSet && enabled && runtime !in WakeFallback.ready

/** Claude runtimes with a fallback relay routine (Settings › Apps), from the last /api/runtimes read. */
object WakeFallback { var ready: Set<String> by androidx.compose.runtime.mutableStateOf(emptySet()) }

/** Status for display: a coordinator that can't be woken never shows as "Woken" (owner 17:08). */
fun Coord.statusShown(): Pair<String, String> =
    if (needsWakeTask && status in setOf("woken", "idle", "working", "not_picked_up", "stale")) "warn" to "Can't be woken yet" else statusTone(status)
