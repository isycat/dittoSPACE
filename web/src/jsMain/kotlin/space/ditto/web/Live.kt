package space.ditto.web

import space.ditto.web.ui.formatPeriodLabel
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

data class Coord(
    val id: String, val project: String, val runtime: String, val runtimeKind: String, val runtimeLabel: String,
    val route: String, val where: String, val enabled: Boolean, val status: String, val pauseReason: String?,
    val pendingWake: String?, val lastWake: String?, val lastRead: String?, val wakeTaskSet: Boolean, val inboxPending: Int,
    val subscriptions: List<String>, val wakesLastHour: Int,
    val wakesLastDay: Int = -1,
    /** What it did in the last hour and how much it may; -1 = the server doesn't say. */
    val changesLastHour: Int = -1, val changesPerHour: Int = -1, val postsLastHour: Int = -1, val postsPerHour: Int = -1,
    /** Why and when a limit stopped it, if that was in the last hour. */
    val limitStop: String? = null, val limitStopAt: String? = null,
    val note: String? = null,
    /** connected | idle from its last recorded call; null = the server doesn't know. */
    val useState: String? = null,
    val lastSeen: String? = null,
    /** Former ids (config aliases): old messages and mentions show this coordinator. */
    val aliases: List<String> = emptyList(),
    /** Claude: the trig_ id of its "dittoSPACE wake" task, when registered. */
    val wakeTrigger: String? = null,
    /** Own project, then the project channels it joined (dev 4a90af8). */
    val follows: List<String> = emptyList(),
    /** works | failed | waiting | untested | no_token | refused | on_thread | unknown, from real wakes; null = the server doesn't say. */
    val wakeState: String? = null,
    /** Why the newest wake failed, in Claude's own words when it refused it. */
    val wakeProblem: String? = null,
    /** When it last confirmed a wake that was sent to it. */
    val wakeConfirmed: String? = null,
    /** Claude: current | old | unknown (never reported), the prompt of its wake task. */
    val wakePrompt: String? = null,
    /** main | thread | unknown: what a Claude robot's wake task is tied to, as the robot reported it. */
    val wakeTarget: String? = null,
    val wakeLook: String? = null,
    /** token | own | resend: the one step that repairs its wakes; null = nothing to do. */
    val wakeFix: String? = null,
    /** Claude's raw answer behind [wakeProblem]. */
    val wakeProblemRaw: String? = null,
    /** Its new task has no token yet, and the one before still wakes it. */
    val oldTaskWakes: Boolean = false,
    /** The hash of that prompt, and when the coordinator last reported it. */
    val wakePromptVersion: String? = null,
    val wakePromptAt: String? = null,
)

data class Runtime(val id: String, val kind: String, val label: String, val device: String?, val coords: List<String>, val lastSeen: String? = null, val state: String? = null,
    /** Claude runtimes: a relay routine (fire URL + token) is stored, so its coordinators can be woken. Null when the server doesn't say. */
    val wakeReady: Boolean? = null)

data class OpsEvent(val id: String, val type: String, val project: String, val item: String?, val actor: String, val title: String, val link: String?, val at: String)

data class Wake(
    val id: String, val coord: String, val runtime: String, val route: String, val state: String, val attempts: Int,
    val lastError: String?, val skipReason: String?, val events: List<OpsEvent>, val created: String?, val sentAt: String?, val ackedAt: String?,
    /** The robot limit stopped it, so it was never sent. */
    val stopped: Boolean,
    /** [lastError] in plain words. */
    val problem: String? = null,
    /** token | own: what has to be repaired before a wake can arrive. */
    val fix: String? = null,
    val wakeTrigger: String? = null,
    /** The session Claude started for it. */
    val runId: String? = null,
)

data class OverviewItem(
    val id: String,
    val project: String,
    val title: String,
    val kind: String,
    val state: String,
    val priority: Int,
    val deadline: String = "",
    val daysUntil: Int? = null,
    val assignees: List<String> = emptyList(),
    val updatedAt: String = "",
    val completedAt: String = "",
    val createdBy: String = "",
    val approved: Boolean = true,
)

data class Overview(
    val coordsTotal: Int, val coordsByStatus: Map<String, Int>, /** Null when the server could not count them. */ val deliveries24h: Map<String, Int>?,
    val openItems: Int?, val byProject: Map<String, Int>, val byState: Map<String, Int>,
    val byProjectState: Map<String, Map<String, Int>> = emptyMap(),
    val projectPriorityItems: Map<String, List<OverviewItem>> = emptyMap(),
    val highPriorityFeed: List<OverviewItem> = emptyList(),
    val comingUp: List<OverviewItem> = emptyList(),
    val completed14d: List<OverviewItem> = emptyList(),
    val completed14dTotal: Int = 0,
    val today: String = "",
    val waitingApproval: List<OverviewItem> = emptyList(),
    val waitingApprovalTotal: Int = 0,
    /** Null when the server does not know them, or does not show them to this person. */
    val buttons: SavedButtons? = null,
)

data class PhaseStat(
    val phase: String,
    val count: Int,
    val currentlyIn: Int,
    val avgHours: Double,
    val medianHours: Double,
    val p90Hours: Double,
    val maxHours: Double,
    val totalHours: Double,
)

data class PhaseTimeItem(
    val id: String,
    val project: String,
    val title: String,
    val kind: String = "task",
    val state: String,
    val priority: Int,
    val assignees: List<String>,
    val deadline: String,
    val updatedAt: String,
    val currentPhaseHours: Double,
    val totalHours: Double,
    val phases: Map<String, Double>,
)

data class FlowBucketItem(
    val id: String,
    val project: String,
    val title: String,
    val kind: String = "task",
    val state: String,
    val priority: Int,
    val assignees: List<String>,
    val deadline: String = "",
)

data class FlowPeriodBucket(
    val date: String,
    val endDate: String,
    val label: String,
    val created: Int,
    val closed: Int,
    val open: Int,
    val createdItems: List<FlowBucketItem>,
    val closedItems: List<FlowBucketItem>,
    val openItems: List<FlowBucketItem>,
) {
    val period: String get() = formatPeriodLabel(date, endDate.ifEmpty { date })
}

data class PhaseTimeData(
    val range: String,
    val project: String,
    val assignee: String,
    val itemCount: Int,
    val assignees: List<String>,
    val phases: List<PhaseStat>,
    val items: List<PhaseTimeItem>,
    val series: List<FlowPeriodBucket> = emptyList(),
)

private fun s(v: dynamic): String = if (v == null || v == undefined) "" else v.toString()
private fun so(v: dynamic): String? = if (v == null || v == undefined || v == "") null else v.toString()
private fun n(v: dynamic): Int = (v as? Number)?.toInt() ?: 0
private fun d(v: dynamic): Double? = (v as? Number)?.toDouble()
private fun strs(v: dynamic): List<String> = (v as Array<dynamic>?)?.map { it.toString() } ?: emptyList()
private fun counts(v: dynamic): Map<String, Int> =
    if (v == null) emptyMap() else (js("Object").keys(v) as Array<String>).associateWith { k -> n(v[k]) }

fun parseCoord(a: dynamic): Coord {
    fun known(v: dynamic): Int = (v as? Number)?.toInt() ?: -1
    return Coord(
        id = s(a.id), project = s(a.project), runtime = s(a.runtime), runtimeKind = s(a.runtime_kind), runtimeLabel = s(a.runtime_label).ifEmpty { s(a.runtime) },
        route = s(a.route), where = s(a.where), enabled = a.enabled != false, status = s(a.status).ifEmpty { "idle" }, pauseReason = so(a.pause_reason),
        pendingWake = so(a.pending_wake), lastWake = so(a.last_wake), lastRead = so(a.last_read), wakeTaskSet = a.wake_task_set == true,
        inboxPending = n(a.inbox_pending), subscriptions = strs(a.subscriptions),
        changesLastHour = known(a.changes_last_hour), changesPerHour = known(a.changes_per_hour),
        postsLastHour = known(a.posts_last_hour), postsPerHour = known(a.posts_per_hour),
        limitStop = so(a.limit_stop), limitStopAt = so(a.limit_stop_at),
        wakesLastHour = (a.wakes_last_hour as? Number)?.toInt() ?: -1,
        wakesLastDay = (a.wakes_last_day as? Number)?.toInt() ?: -1, note = so(a.note), useState = so(a.use_state), lastSeen = so(a.last_seen), aliases = strs(a.aliases), wakeTrigger = so(a.wake_trigger), follows = strs(a.follows).ifEmpty { listOf(s(a.project)) + strs(a.subscriptions) },
        wakeState = so(a.wake_state), wakeProblem = so(a.wake_problem), wakeConfirmed = so(a.wake_confirmed), wakePrompt = so(a.wake_prompt), wakeTarget = so(a.wake_target), wakeLook = so(a.wake_look), wakeFix = so(a.wake_fix)?.ifEmpty { null }, wakeProblemRaw = so(a.wake_problem_raw), oldTaskWakes = a.old_task_wakes == true,
        wakePromptVersion = so(a.wake_prompt_version), wakePromptAt = so(a.wake_prompt_at),
    )
}

fun parseRuntime(r: dynamic) = Runtime(s(r.id), s(r.kind), s(r.label).ifEmpty { s(r.id) }, so(r.device), strs(r.coordinators), so(r.last_seen), so(r.state),
    firstBool(r.wake_ready, r.wake_task_set)).also { rt -> WakeFallback.ready = if (rt.wakeReady == true) WakeFallback.ready + rt.id else WakeFallback.ready - rt.id }

private fun firstBool(vararg vs: dynamic): Boolean? { for (v in vs) if (v != null && v != undefined) return v == true; return null }

fun parseEvent(e: dynamic) = OpsEvent(s(e.id), s(e.type), s(e.project), so(e.item), s(e.actor), s(e.title), so(e.link), s(e.at))

fun parseWake(w: dynamic) = Wake(
    s(w.wake_id), s(w.coordinator), s(w.runtime), s(w.route), s(w.state), n(w.attempts), so(w.last_error), so(w.skip_reason),
    (w.events as Array<dynamic>?)?.map { parseEvent(it) } ?: emptyList(), so(w.created), so(w.sent_at), so(w.acked_at),
    w.stopped == true, so(w.problem)?.ifEmpty { null }, so(w.fix)?.ifEmpty { null }, so(w.wake_trigger), so(w.run_id)?.ifEmpty { null },
)

private fun parseOverviewItem(x: dynamic) = OverviewItem(
    id = s(x.id),
    project = s(x.project),
    title = s(x.title),
    kind = s(x.kind).ifEmpty { "task" },
    state = s(x.state).ifEmpty { "backlog" },
    priority = parsePriority(x.priority),
    deadline = s(x.deadline),
    daysUntil = (x.days_until as? Number)?.toInt(),
    assignees = strs(x.assignees),
    updatedAt = s(x.updated_at),
    completedAt = s(x.completed_at),
    createdBy = s(x.created_by),
    approved = x.approved != false,
)

private fun parseNestedCounts(v: dynamic): Map<String, Map<String, Int>> =
    if (v == null || v == undefined) emptyMap()
    else (js("Object").keys(v) as Array<String>).associateWith { k -> counts(v[k]) }

private fun parseOverviewItemMap(v: dynamic): Map<String, List<OverviewItem>> =
    if (v == null || v == undefined) emptyMap()
    else (js("Object").keys(v) as Array<String>).associateWith { k ->
        (v[k] as Array<dynamic>?)?.map(::parseOverviewItem) ?: emptyList()
    }

fun parseOverview(o: dynamic) = Overview(
    n(o.coordinators?.total), counts(o.coordinators?.by_status), if (o.deliveries_last_24h == null) null else counts(o.deliveries_last_24h),
    if (o.items == null) null else n(o.items.open), counts(o.items?.by_project), counts(o.items?.by_state),
    byProjectState = parseNestedCounts(o.by_project_state ?: o.items?.by_project_state),
    projectPriorityItems = parseOverviewItemMap(o.project_priority_items),
    highPriorityFeed = (o.high_priority_feed as Array<dynamic>?)?.map(::parseOverviewItem) ?: emptyList(),
    comingUp = (o.coming_up as Array<dynamic>?)?.map(::parseOverviewItem) ?: emptyList(),
    completed14d = (o.completed_14d as Array<dynamic>?)?.map(::parseOverviewItem) ?: emptyList(),
    completed14dTotal = n(o.completed_14d_total),
    today = s(o.today),
    waitingApproval = (o.waiting_approval as Array<dynamic>?)?.map(::parseOverviewItem) ?: emptyList(),
    waitingApprovalTotal = n(o.waiting_approval_total),
    buttons = if (o.workspace_buttons == null) null else parseWorkspaceButtons(o.workspace_buttons),
)

fun parsePhaseTime(o: dynamic): PhaseTimeData {
    val phases = (o.phases as Array<dynamic>?)?.map { p ->
        PhaseStat(
            phase = s(p.phase),
            count = n(p.count),
            currentlyIn = n(p.currently_in),
            avgHours = d(p.avg_hours) ?: 0.0,
            medianHours = d(p.median_hours) ?: 0.0,
            p90Hours = d(p.p90_hours) ?: 0.0,
            maxHours = d(p.max_hours) ?: 0.0,
            totalHours = d(p.total_hours) ?: 0.0,
        )
    } ?: emptyList()
    val items = (o.items as Array<dynamic>?)?.map { it ->
        val phMap = if (it.phases == null || it.phases == undefined) emptyMap()
        else (js("Object").keys(it.phases) as Array<String>).associateWith { k -> d(it.phases[k]) ?: 0.0 }
        PhaseTimeItem(
            id = s(it.id),
            project = s(it.project),
            title = s(it.title),
            kind = s(it.kind).ifEmpty { "task" },
            state = s(it.state),
            priority = parsePriority(it.priority),
            assignees = strs(it.assignees),
            deadline = s(it.deadline),
            updatedAt = s(it.updated_at),
            currentPhaseHours = d(it.current_phase_hours) ?: 0.0,
            totalHours = d(it.total_hours) ?: 0.0,
            phases = phMap,
        )
    } ?: emptyList()
    fun parseBucketItem(x: dynamic) = FlowBucketItem(
        id = s(x.id),
        project = s(x.project),
        title = s(x.title),
        kind = s(x.kind).ifEmpty { "task" },
        state = s(x.state).ifEmpty { "backlog" },
        priority = parsePriority(x.priority),
        assignees = strs(x.assignees),
        deadline = s(x.deadline),
    )
    val series = (o.series as Array<dynamic>?)?.map { b ->
        FlowPeriodBucket(
            date = s(b.date),
            endDate = s(b.end_date),
            label = s(b.label),
            created = n(b.created),
            closed = n(b.closed),
            open = n(b.open),
            createdItems = (b.created_items as Array<dynamic>?)?.map(::parseBucketItem) ?: emptyList(),
            closedItems = (b.closed_items as Array<dynamic>?)?.map(::parseBucketItem) ?: emptyList(),
            openItems = (b.open_items as Array<dynamic>?)?.map(::parseBucketItem) ?: emptyList(),
        )
    } ?: emptyList()
    return PhaseTimeData(
        range = s(o.range).ifEmpty { "30d" },
        project = s(o.project),
        assignee = s(o.assignee),
        itemCount = n(o.item_count),
        assignees = strs(o.assignees),
        phases = phases,
        items = items,
        series = series,
    )
}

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
val Coord.needsWakeTask: Boolean get() = runtimeKind == "claude" && !wakeTaskSet && !oldTaskWakes && enabled && runtime !in WakeFallback.ready

/** Claude runtimes with a fallback relay routine (Settings › Apps), from the last /api/runtimes read. */
object WakeFallback { var ready: Set<String> by androidx.compose.runtime.mutableStateOf(emptySet()) }

/** Status for display: a coordinator that can't be woken never shows as "Woken". */
fun Coord.statusShown(): Pair<String, String> =
    if (wakeBroken && oldTaskWakes) "warn" to "Needs a token"
    else if (wakeBroken && wakeState != "no_token") wakeShown(wakeState)
    else if (needsWakeTask && status in setOf("woken", "idle", "working", "not_picked_up", "stale")) "warn" to "Unwakeable"
    // "idle" from the server only means nothing is wrong; what it is really doing comes from its last recorded call.
    else if (status == "idle") when (useState) {
        "connected" -> "ok" to "Active"
        "idle" -> "" to "Idle"
        else -> "" to "Last use not known"
    } else statusTone(status)

/** Its wake task itself needs a step from someone. Sending a wake again does not help. */
val Coord.wakeBroken: Boolean get() = enabled && status != "paused" && (wakeFix == "own" || wakeFix == "token") &&
    wakeState in setOf("no_token", "refused", "on_thread") && runtime !in WakeFallback.ready

/** What is wrong with a coordinator's wakes, in one sentence; null when nothing is known to be. */
fun wakeCause(state: String?, fix: String?, problem: String?, trigger: String?, oldTaskWakes: Boolean): String? = when (state) {
    "no_token" -> when {
        trigger == null -> "It has no wake task yet, so it can't be woken."
        fix != "token" -> "It has not reported yet that its wake task goes to the main chat, so its token can't be saved."
        oldTaskWakes -> "Its new wake task needs its token. Until then the old task still wakes it."
        else -> "Its wake task needs its token. Until then it can't be woken."
    }
    "on_thread" -> problem?.let { "$it." } ?: "Its wake task goes to a thread instead of the main chat. Its wakes stop when that thread is closed."
    "refused" -> problem?.let { "$it." } ?: "Claude refused its last wake."
    "failed" -> problem?.let { "Its last wake failed: $it." } ?: "It did not pick up its last wake."
    "wrapped" -> "Its last wake arrived with extra text around the line, so its link may not work."
    else -> null
}

/** Pill tone and label that say whether wakes reach this coordinator. */
fun wakeShown(state: String?): Pair<String, String> = when (state) {
    "works" -> "ok" to "Wakes work"
    "failed" -> "warn" to "Last wake failed"
    "waiting" -> "" to "Not confirmed yet"
    "untested" -> "" to "No wake confirmed yet"
    "no_token" -> "warn" to "No token"
    "refused" -> "err" to "Refused by Claude"
    "on_thread" -> "err" to "Tied to a thread"
    "wrapped" -> "warn" to "Wakes look wrong"
    else -> "" to "Not known"
}

/** Pill tone and label for an app, from its last recorded call. */
fun useShown(state: String?, lastSeen: String?): Pair<String, String> {
    val seen = lastSeen?.let { ago(it) }?.takeIf { it.isNotEmpty() }?.let { " · last used $it" } ?: ""
    return when (state) {
        "not_signed_in" -> "err" to "Not signed in"
        "connected" -> "ok" to "Connected$seen"
        "idle" -> "" to "Idle$seen"
        else -> "" to "Last use not known"
    }
}
