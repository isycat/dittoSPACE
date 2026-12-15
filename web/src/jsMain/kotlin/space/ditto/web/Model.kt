package space.ditto.web

import kotlin.js.Date

/** One row of `boards/{project}` (spec §2.5). Only open items live on the board doc. */
data class BoardRow(
    val id: String,
    val kind: String,
    val title: String,
    val state: String,
    val priority: Int,
    val assignees: List<String>,
    val area: String,
    val updated: String,
    val claim: String?,
    val invalid: String?,
)

data class Board(val project: String, val rows: List<BoardRow>, val doneCount: Int)

/** `sys/people`: members and agents in one directory (spec §2.8). */
data class Person(val id: String, val name: String, val agent: Boolean, val role: String)

data class Link(val type: String, val url: String, val label: String?)

data class LogEntry(val id: String, val at: String, val actor: String, val via: String?, val what: String, val bodyHtml: String?)

/** `items/{id}` (spec §2.5): front matter plus server-rendered, sanitized body HTML and the latest log entries. */
data class Item(
    val id: String,
    val kind: String,
    val project: String,
    val title: String,
    val state: String,
    val priority: Int,
    val area: String,
    val goal: String?,
    val doneWhen: String?,
    val assignees: List<String>,
    val reporter: String,
    val links: List<Link>,
    val created: String,
    val updated: String,
    val bodyHtml: String,
    val log: List<LogEntry>,
    /** target (`body` or a log entry id) -> emoji shortcode -> user ids */
    val reactions: Map<String, Map<String, List<String>>>,
)

private fun str(v: dynamic, default: String = ""): String = if (v == null || v == undefined) default else v.toString()
private fun strOrNull(v: dynamic): String? = if (v == null || v == undefined) null else v.toString()
private fun strList(v: dynamic): List<String> =
    if (v == null || v == undefined) emptyList() else (v as Array<dynamic>).map { it.toString() }

/** "P1" or 1 -> 1. Unknown -> 2 (medium). */
fun parsePriority(v: dynamic): Int {
    val s = str(v)
    return s.removePrefix("P").toIntOrNull()?.coerceIn(0, 4) ?: 2
}

private fun keys(o: dynamic): List<String> = if (o == null || o == undefined) emptyList() else js("Object").keys(o).unsafeCast<Array<String>>().toList()

fun parseBoard(project: String, d: dynamic): Board {
    val rows = if (d?.rows == null) emptyList() else (d.rows as Array<dynamic>).map { r ->
        BoardRow(
            id = str(r.id), kind = str(r.kind, "task"), title = str(r.title), state = str(r.state, "inbox"),
            priority = parsePriority(r.priority), assignees = strList(r.assignees), area = str(r.area),
            updated = str(r.updated), claim = strOrNull(r.claim), invalid = strOrNull(r.invalid),
        )
    }
    val done = (d?.counts?.done as? Number)?.toInt() ?: 0
    return Board(project, rows, done)
}

fun parsePeople(d: dynamic): Map<String, Person> {
    if (d?.people == null) return emptyMap()
    return (d.people as Array<dynamic>).associate { p ->
        val id = str(p.id)
        id to Person(id, str(p.name, id), str(p.kind) == "agent", str(p.role))
    }
}

fun parseItem(d: dynamic): Item {
    val links = if (d.links == null) emptyList() else (d.links as Array<dynamic>).map { Link(str(it.type), str(it.url), strOrNull(it.label)) }
    val log = if (d.log == null) emptyList() else (d.log as Array<dynamic>).map {
        LogEntry(str(it.id), str(it.at), str(it.actor), strOrNull(it.via), str(it.what), strOrNull(it.body_html))
    }
    val rx = keys(d.reactions).associateWith { target ->
        val per = d.reactions[target]
        keys(per).associateWith { emoji -> strList(per[emoji]) }
    }
    return Item(
        id = str(d.id), kind = str(d.kind, "task"), project = str(d.project), title = str(d.title), state = str(d.state, "inbox"),
        priority = parsePriority(d.priority), area = str(d.area), goal = strOrNull(d.goal), doneWhen = strOrNull(d.done_when),
        assignees = strList(d.assignees), reporter = str(d.reporter), links = links, created = str(d.created), updated = str(d.updated),
        bodyHtml = str(d.body_html), log = log, reactions = rx,
    )
}

// ---------------------------------------------------------------- presentation helpers

data class StateInfo(val label: String, val icon: String, val tone: String, val filled: Boolean)

val STATES: Map<String, StateInfo> = linkedMapOf(
    "inbox" to StateInfo("Inbox", "inbox", "line", false),
    "backlog" to StateInfo("Backlog", "radio_button_unchecked", "", false),
    "ready" to StateInfo("Ready", "adjust", "ter", false),
    "in_progress" to StateInfo("In progress", "pending", "pri", true),
    "review" to StateInfo("In review", "visibility", "warn", false),
    "blocked" to StateInfo("Blocked", "block", "err", false),
    "done" to StateInfo("Done", "check_circle", "ok", true),
    "dropped" to StateInfo("Dropped", "cancel", "line", false),
)
fun stateInfo(s: String) = STATES[s] ?: StateInfo(s, "help", "line", false)

/** Backlog list order (mockup p_items.py) and board lane order. */
val LIST_ORDER = listOf("inbox", "ready", "in_progress", "review", "blocked", "backlog")
val LANE_ORDER = listOf("inbox", "ready", "in_progress", "review", "blocked")

val PRIO_ICON = listOf("keyboard_double_arrow_up", "keyboard_arrow_up", "drag_handle", "keyboard_arrow_down", "keyboard_arrow_down")
val PRIO_NAME = listOf("Urgent", "High", "Medium", "Low", "Lowest")

val KIND_ICON = mapOf("bug" to "bug_report", "task" to "task_alt", "feature" to "star", "spec" to "description")

/** GitHub's default reaction row; 👍 from a member is approval (spec §2.7). */
val REACTIONS = listOf("+1" to "👍", "-1" to "👎", "smile" to "😄", "tada" to "🎉", "confused" to "😕", "heart" to "❤️", "rocket" to "🚀", "eyes" to "👀")

fun ago(iso: String, now: Double = Date.now()): String {
    if (iso.isEmpty()) return ""
    val t = Date.parse(iso)
    if (t.isNaN()) return iso
    val s = ((now - t) / 1000).toInt().coerceAtLeast(0)
    return when {
        s < 60 -> "just now"
        s < 3600 -> "${s / 60} min ago"
        s < 86400 -> "${s / 3600} h ago"
        s < 86400 * 30 -> "${s / 86400} d ago"
        else -> shortDate(iso)
    }
}

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
fun shortDate(iso: String): String {
    val d = Date(iso)
    return if (d.getTime().isNaN()) iso else "${d.getDate()} ${MONTHS[d.getMonth()]}"
}

fun clock(iso: String): String {
    val d = Date(iso)
    if (d.getTime().isNaN()) return iso
    val sameDay = Date().toDateString() == d.toDateString()
    val hm = "${d.getHours().toString().padStart(2, '0')}:${d.getMinutes().toString().padStart(2, '0')}"
    return if (sameDay) hm else "${shortDate(iso)} $hm"
}
