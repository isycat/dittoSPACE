package space.ditto.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
    /** Enum tags without priority (spec §2.12), key -> values in config order. */
    val enumTags: Map<String, List<String>> = emptyMap(),
    val tags: List<String> = emptyList(),
    /** Optional row extras for the list meta line. Absent on older board docs. */
    val comments: Int = 0,
    val approvals: Int = 0,
    val pr: Int? = null,
    val issue: Int? = null,
    /** Repo path of an item file that failed to parse, for the "Open file" link. */
    val path: String? = null,
    /** Sortable order within a priority (spec §2.12); null sorts by id. */
    val rank: String? = null,
    /** When the claim lease ends (ISO), if the server says. */
    val claimUntil: String? = null,
    val aliases: List<String> = emptyList(),
    val deadline: String = "",
    val reporter: String = "",
    val completedAt: String = "",
    val linkedProject: String = "",
    val description: String = "",
    val approved: Boolean = true,
    /** Marked for the public site. */
    val isPublic: Boolean = false,
) {
    /** Waits for approval. That says nothing about its state. */
    val waits: Boolean get() = invalid == null && !approved
}

/** [waitingRev] changes when the unapproved items may have changed. They are not in the board document. */
data class Board(val project: String, val rows: List<BoardRow>, val doneCount: Int, val waitingRev: String = "")

/** `sys/people`: members and agents in one directory (spec §2.8). */
data class Person(
    val id: String, val name: String, val agent: Boolean, val role: String, val project: String = "",
    /** Whether the signed-in person may change or remove this one, as the server says. */
    val canEdit: Boolean = false, val canRemove: Boolean = false,
    /** Somebody from outside, whom chat and robots are kept apart from, except in the projects of [trustedIn]. */
    val outside: Boolean = false, val trustedIn: Set<String> = emptySet(),
) {
    /** Whether they can be assigned, mentioned or written to in [project], or everywhere when it is empty. */
    fun reachableIn(project: String): Boolean = !outside || project.lowercase() in trustedIn
}

/** Raise [rev] when people were added, changed or removed, so that the whole page shows it. */
object PeopleChanges {
    var rev: Int by mutableStateOf(0)
}

data class Link(val type: String, val url: String, val label: String?, val id: String = "", val status: String = "")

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
    val enumTags: Map<String, List<String>> = emptyMap(),
    val tags: List<String> = emptyList(),
    val roadmap: String? = null,
    val thread: String? = null,
    val claim: String? = null,
    val claimUntil: String? = null,
    val bodyMd: String = "",
    val aliases: List<String> = emptyList(),
    val deadline: String = "",
    val linkedProject: String = "",
    val approved: Boolean = true,
    /** Marked for the public site. */
    val isPublic: Boolean = false,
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

/** `enum_tags` {key: value or [values]} -> key -> values, without priority (it has its own field). */
fun parseEnumTags(o: dynamic): Map<String, List<String>> =
    keys(o).filter { it != "priority" }.associateWith { k ->
        val v = o[k]
        val values = if (js("Array").isArray(v) as Boolean) strList(v) else str(v).trim().let { s ->
            // A list in an item's file arrives as the text `[a, b]`.
            if (s.startsWith('[') && s.endsWith(']')) s.substring(1, s.length - 1).split(',') else listOf(s)
        }
        values.map { it.trim().trim('"', '\'') }.filter { it.isNotEmpty() }
    }.filterValues { it.isNotEmpty() }

private fun intOrNull(v: dynamic): Int? = (v as? Number)?.toInt()

private fun keys(o: dynamic): List<String> = if (o == null || o == undefined) emptyList() else js("Object").keys(o).unsafeCast<Array<String>>().toList()

fun parseBoard(project: String, d: dynamic): Board {
    val rows = if (d?.rows == null) emptyList() else (d.rows as Array<dynamic>).map { r -> parseBoardRow(r) }
    // counts.done on the board doc only counts rows on the board, which are open items, so it is always 0: never shown.
    return Board(project, rows, 0, str(d?.waiting_rev))
}

/** One row of the board doc, or of GET /api/items (same field names). */
fun parseBoardRow(r: dynamic): BoardRow =
        BoardRow(
            id = str(r.id), kind = str(r.kind, "task"), title = str(r.title),
            // Boards saved by older servers can still hold the old waiting state.
            state = str(r.state, "inbox").let { if (it == "triage") "inbox" else it },
            priority = parsePriority(r.enum_tags?.priority ?: r.priority), assignees = strList(r.assignees), area = str(r.area),
            updated = str(r.updated, str(r.updated_at)), claim = parseClaim(r.claim), invalid = strOrNull(r.invalid)?.ifEmpty { null },
            enumTags = parseEnumTags(r.enum_tags), tags = strList(r.tags), comments = intOrNull(r.comments) ?: 0,
            approvals = intOrNull(r.approvals) ?: 0, pr = intOrNull(r.pr), issue = intOrNull(r.issue), path = strOrNull(r.path), rank = strOrNull(r.rank), claimUntil = parseClaimUntil(r.claim),
            aliases = strList(r.aliases),
            deadline = str(r.deadline, str(r.due)),
            reporter = str(r.reporter, str(r.created_by)),
            completedAt = str(r.completed_at, str(r.completedAt)),
            linkedProject = str(r.linked_project).trim().lowercase(),
            description = str(r.description),
            approved = r.approved != false,
            isPublic = r["public"] == true,
        )

fun parsePeople(d: dynamic): Map<String, Person> {
    if (d?.people == null) return emptyMap()
    return (d.people as Array<dynamic>).associate { p ->
        val id = str(p.id)
        id to Person(id, str(p.name, id), str(p.kind) in setOf("coordinator", "agent"), str(p.role))
    }
}

fun parseItem(d: dynamic): Item {
    val links = if (d.links == null) emptyList() else (d.links as Array<dynamic>).map { Link(str(it.type), str(it.url), strOrNull(it.label), str(it.id), str(it.status)) }
    val log = if (d.log == null) emptyList() else (d.log as Array<dynamic>).map {
        LogEntry(str(it.id), str(it.at), str(it.actor), strOrNull(it.via), str(it.what), strOrNull(it.body_html))
    }
    val rx = keys(d.reactions).associateWith { target ->
        val per = d.reactions[target]
        keys(per).associateWith { emoji -> strList(per[emoji]) }
    }
    return Item(
        id = str(d.id), kind = str(d.kind, "task"), project = str(d.project), title = str(d.title), state = str(d.state, "inbox"),
        priority = parsePriority(d.enum_tags?.priority ?: d.priority), area = str(d.area), goal = strOrNull(d.goal), doneWhen = strOrNull(d.done_when),
        assignees = strList(d.assignees), reporter = str(d.reporter), links = links, created = str(d.created), updated = str(d.updated),
        bodyHtml = str(d.body_html), log = log, reactions = rx,
        enumTags = parseEnumTags(d.enum_tags), tags = strList(d.tags), roadmap = strOrNull(d.roadmap), thread = strOrNull(d.thread),
        claim = parseClaim(d.claim), claimUntil = parseClaimUntil(d.claim),
        aliases = strList(d.aliases),
        deadline = str(d.deadline, str(d.due)),
        linkedProject = str(d.linked_project).trim().lowercase(),
    )
}

// ---------------------------------------------------------------- presentation helpers

data class StateInfo(val label: String, val icon: String, val tone: String)

val STATES: Map<String, StateInfo> = linkedMapOf(
    "inbox" to StateInfo("Inbox", "inbox", "line"),
    "backlog" to StateInfo("Backlog", "radio_button_unchecked", ""),
    "ready" to StateInfo("Ready", "adjust", "ter"),
    "in_progress" to StateInfo("In progress", "pending", "pri"),
    "review" to StateInfo("In review", "visibility", "warn"),
    "blocked" to StateInfo("Blocked", "block", "err"),
    "done" to StateInfo("Done", "check_circle", "ok"),
    "dropped" to StateInfo("Dropped", "cancel", "line"),
)
/** Where a new item can start. The first is preselected. */
val NEW_ITEM_STATES = listOf("inbox", "backlog")

fun stateInfo(s: String) = STATES[s] ?: StateInfo(s, "help", "line")

/** Backlog list order (mockup p_items.py) and board lane order. */
val LIST_ORDER = listOf("inbox", "ready", "in_progress", "review", "blocked", "backlog")
val LANE_ORDER = listOf("inbox", "ready", "in_progress", "review", "blocked")

val PRIO_ICON = listOf("keyboard_double_arrow_up", "keyboard_arrow_up", "drag_handle", "keyboard_arrow_down", "keyboard_arrow_down")
val PRIO_NAME = listOf("Urgent", "High", "Medium", "Low", "Lowest")

val KIND_ICON = mapOf("bug" to "bug_report", "task" to "assignment", "feature" to "star", "spec" to "description", "project" to "folder")

fun BoardRow.isProjectItem(): Boolean = kind == "project" && linkedProject.isNotBlank()

fun BoardRow.linkedProjectInfo(): ProjectInfo? =
    if (linkedProject.isNotBlank()) Projects.byId(linkedProject) else null

fun BoardRow.displayTitle(): String =
    title.ifBlank { linkedProjectInfo()?.name ?: linkedProject.ifBlank { id } }

fun BoardRow.displayDescription(): String =
    description.ifBlank { linkedProjectInfo()?.description.orEmpty() }

fun BoardRow.effectiveTags(): List<String> {
    if (kind != "project" || linkedProject.isBlank()) return tags
    val extra = linkedProjectInfo()?.tags.orEmpty()
    if (extra.isEmpty()) return tags
    val seen = mutableSetOf<String>()
    return buildList {
        tags.forEach { t -> if (seen.add(t.lowercase())) add(t) }
        extra.forEach { t -> if (seen.add(t.lowercase())) add(t) }
    }
}

fun Item.isProjectItem(): Boolean = kind == "project" && linkedProject.isNotBlank()

fun Item.linkedProjectInfo(): ProjectInfo? =
    if (linkedProject.isNotBlank()) Projects.byId(linkedProject) else null

fun Item.displayTitle(): String =
    title.ifBlank { linkedProjectInfo()?.name ?: linkedProject.ifBlank { id } }

fun Item.inheritedProjectTags(): List<String> {
    if (kind != "project" || linkedProject.isBlank()) return emptyList()
    val own = tags.map { it.lowercase() }.toSet()
    return linkedProjectInfo()?.tags.orEmpty().filter { it.lowercase() !in own }
}

/** GitHub's default reaction row; 👍 from a member is approval (spec §2.7). */
val REACTIONS = listOf("+1" to "👍", "-1" to "👎", "laugh" to "😄", "hooray" to "🎉", "confused" to "😕", "heart" to "❤️", "rocket" to "🚀", "eyes" to "👀")

private val ISO_LIKE_RE = Regex(
    """^(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2})(?::(\d{2})(\.\d+)?)?(Z|[+-]\d{2}:?\d{2})?$""",
)
private val DATE_ONLY_RE = Regex("""^\d{4}-\d{2}-\d{2}$""")

/**
 * Parses an ISO-8601 timestamp (including space-separated or minute-precision UTC strings safe on
 * Android Chrome / Safari) or a raw numeric epoch string (12-15 digits = ms, 9-11 digits = sec)
 * into epoch milliseconds, or [Double.NaN] when empty or unparseable.
 */
fun parseTimestampMillis(raw: String?): Double {
    val s = raw?.trim().orEmpty()
    if (s.isEmpty()) return Double.NaN
    if (s.length in 9..15 && s.all { it in '0'..'9' }) {
        val n = s.toDoubleOrNull() ?: return Double.NaN
        return if (s.length >= 12) n else n * 1000.0
    }
    ISO_LIKE_RE.matchEntire(s)?.let { m ->
        val date = m.groupValues[1]
        val hm = m.groupValues[2]
        val sec = m.groupValues[3].ifEmpty { "00" }
        val frac = m.groupValues[4]
        val rawTz = m.groupValues[5]
        val tz = when {
            rawTz.isEmpty() -> "Z"
            rawTz == "Z" -> "Z"
            rawTz.length == 5 && (rawTz[0] == '+' || rawTz[0] == '-') -> "${rawTz.substring(0, 3)}:${rawTz.substring(3)}"
            else -> rawTz
        }
        return Date.parse("${date}T$hm:$sec$frac$tz")
    }
    if (DATE_ONLY_RE.matches(s)) {
        return Date.parse("${s}T00:00:00Z")
    }
    return Date.parse(s)
}

fun ago(iso: String, now: Double = Date.now()): String {
    val t = parseTimestampMillis(iso)
    if (t.isNaN()) return ""
    val s = ((now - t) / 1000.0).toInt().coerceAtLeast(0)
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
    val t = parseTimestampMillis(iso)
    if (t.isNaN()) return ""
    val d = Date(t)
    return "${d.getDate()} ${MONTHS[d.getMonth()]}"
}

/** Days from local today until an ISO `YYYY-MM-DD` deadline (`< 0` overdue, `0` today, `1` tomorrow). */
fun deadlineDaysUntil(deadline: String): Int? {
    val clean = deadline.trim()
    if (!DATE_ONLY_RE.matches(clean)) return null
    val parts = clean.split('-')
    val y = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull() ?: return null
    val d = parts[2].toIntOrNull() ?: return null
    val now = Date()
    val todayUtc = Date.UTC(now.getFullYear(), now.getMonth(), now.getDate())
    val targetUtc = Date.UTC(y, m - 1, d)
    return ((targetUtc - todayUtc) / 86_400_000.0).toInt()
}

/** Human-friendly label + M3 semantic tone (`"err"`, `"warn"`, `"pri"`, or `""`) for a deadline. */
fun deadlineDisplay(deadline: String, daysOverride: Int? = null): Pair<String, String> {
    val days = daysOverride ?: deadlineDaysUntil(deadline) ?: return deadline to ""
    return when {
        days < -1 -> "Overdue ${-days}d" to "err"
        days == -1 -> "Yesterday" to "err"
        days == 0 -> "Due today" to "err"
        days == 1 -> "Tomorrow" to "warn"
        days <= 7 -> "In ${days}d · ${shortDate(deadline)}" to "pri"
        else -> shortDate(deadline).ifEmpty { deadline } to ""
    }
}

/** Relative-only countdown for places where the date itself is already shown beside it. */
fun deadlineRelative(deadline: String, daysOverride: Int? = null): Pair<String, String>? {
    val days = daysOverride ?: deadlineDaysUntil(deadline) ?: return null
    return when {
        days < -1 -> "Overdue ${-days}d" to "err"
        days == -1 -> "Yesterday" to "err"
        days == 0 -> "Due today" to "err"
        days == 1 -> "Tomorrow" to "warn"
        days <= 7 -> "In ${days}d" to "pri"
        else -> "In ${days}d" to ""
    }
}

fun clock(iso: String): String {
    val t = parseTimestampMillis(iso)
    if (t.isNaN()) return ""
    val d = Date(t)
    val sameDay = Date().toDateString() == d.toDateString()
    val hm = "${d.getHours().toString().padStart(2, '0')}:${d.getMinutes().toString().padStart(2, '0')}"
    return if (sameDay) hm else "${d.getDate()} ${MONTHS[d.getMonth()]} $hm"
}

/** `claim` on a board row is a string or {coordinator, until}. */
fun parseClaim(v: dynamic): String? = when {
    v == null || v == undefined -> null
    jsTypeOf(v) == "string" -> (v as String).ifEmpty { null }
    else -> (v.held_by as String?) ?: (v.coordinator as String?) ?: (v.agent as String?)
}

fun parseClaimUntil(v: dynamic): String? =
    if (v == null || v == undefined || jsTypeOf(v) == "string") null else strOrNull(v.until)?.ifEmpty { null }

/** "Claimed by X until 14:30" (or without the time when the lease end is unknown). */
fun claimText(by: String, until: String?): String {
    val untilTxt = until?.let { clock(it) }?.takeIf { it.isNotEmpty() }
    return "Claimed by $by" + (untilTxt?.let { " until $it" } ?: "")
}

/** Runs one part of a parse; a part that fails is logged and left at its default, so one bad field never hides the item. */
private inline fun <T> part(name: String, default: T, block: () -> T): T =
    try { block() } catch (e: Throwable) { console.error("item field '$name' could not be read", e); default }

/** Markdown to safe HTML; falls back to escaped plain text if the renderer fails. */
private fun mdHtml(text: String): String =
    try { Markdown.toHtml(text) } catch (e: Throwable) {
        console.error("markdown render failed", e)
        "<p>" + space.ditto.web.ui.escapeHtml(text).replace("\n", "<br>") + "</p>"
    }

/** GET /api/items/{project}/{id} (backend/internal/backlog/views.go DetailView). Bodies are markdown, rendered safely here. */
fun parseApiItem(d: dynamic): Item {
    val f = d.front ?: d
    val linksRaw = f.links ?: d.links
    val links = part("links", emptyList()) {
        if (linksRaw == null) emptyList() else (linksRaw as Array<dynamic>)
            .filter { it?.url != null || it?.id != null }
            .map { Link(str(it.type), str(it.url), strOrNull(it.label), str(it.id), str(it.status)) }
    }
    val log = part("log", emptyList()) {
        when {
            d.log != null -> (d.log as Array<dynamic>).mapNotNull { e ->
                part<LogEntry?>("log entry", null) {
                    val body = (e.untrusted?.text as? String) ?: (e.text_md as? String) ?: (e.text as? String)
                    val agent = if (e.coordinator == true) e.actor_id else e.agent
                    LogEntry(str(e.id), str(e.at), str(e.actor), if (jsTypeOf(agent) == "string") (agent as String).ifEmpty { null } else null, str(e.what), body?.let { b -> mdHtml(b) })
                }
            }
            d.comments != null -> (d.comments as Array<dynamic>).mapNotNull { c ->
                part<LogEntry?>("comment", null) {
                    val body = str(c.text_md, str(c.text))
                    LogEntry(str(c.id), str(c.at), str(c.author), null, "comment", body.takeIf { it.isNotEmpty() }?.let { mdHtml(it) })
                }
            }
            else -> emptyList()
        }
    }
    val rx = mutableMapOf<String, Map<String, List<String>>>()
    part("reactions", Unit) {
        val r = d.reactions
        keys(r).forEach { target -> rx[target] = keys(r[target]).associateWith { e -> strList(r[target][e]) } }
        (d.log as Array<dynamic>?)?.forEach { e ->
            val per = e?.reactions
            if (per != null && keys(per).isNotEmpty()) rx[str(e.id)] = keys(per).associateWith { k -> strList(per[k]) }
        }
    }
    val rawBody = if (jsTypeOf(d.body_md) == "string") d.body_md as String else str(d.body_md?.untrusted?.text)
    return Item(
        id = str(f.id), kind = str(f.kind, "task"), project = str(f.project), title = str(f.title), state = str(f.state, "inbox"),
        priority = part("priority", 2) { parsePriority(f.priority) }, area = str(f.area), goal = strOrNull(f.goal)?.ifEmpty { null }, doneWhen = strOrNull(f.done_when)?.ifEmpty { null },
        assignees = part("assignees", emptyList()) { strList(f.assignees) }, reporter = str(f.reporter, str(f.created_by)), links = links,
        created = str(f.created, str(f.created_at)), updated = str(f.updated, str(f.updated_at)),
        bodyHtml = mdHtml(rawBody), log = log, reactions = rx,
        enumTags = part("enum_tags", emptyMap()) { parseEnumTags(f.enum_tags) }, tags = part("tags", emptyList()) { strList(f.tags) }, roadmap = strOrNull(f.roadmap)?.ifEmpty { null },
        thread = strOrNull(f.thread)?.ifEmpty { null }, claim = part("claim", null) { parseClaim(d.claim) }, claimUntil = part("claim", null) { parseClaimUntil(d.claim) },
        bodyMd = rawBody,
        aliases = part("aliases", emptyList()) { strList(f.aliases ?: d.aliases) },
        deadline = str(f.deadline, str(f.due, str(d.deadline))),
        linkedProject = str(f.linked_project, str(d.linked_project)).trim().lowercase(),
        approved = (f.approved ?: d.approved) != false,
        isPublic = (f["public"] ?: d["public"]) == true,
    )
}

/** GET /api/access: current actor's effective permissions, role definitions, and (for owners) editable policy. */
data class AccessPolicy(
    val actor: String,
    val role: String,
    val permissions: List<String>,
    val roles: Map<String, List<String>>,
    val actors: Map<String, List<String>>,
    val projects: Map<String, Map<String, List<String>>>,
    val privateProjects: Set<String>,
    val allPermissions: List<String>,
    val canEdit: Boolean,
    /** The roles this person may give to somebody they add; null when the server doesn't say. */
    val grantableRoles: List<String>? = null,
    /** Whether anyone can sign in; null for people who may not change that. */
    val openSignIn: Boolean? = null,
    /** Why nobody new can become a visitor, whatever [openSignIn] says: the role is "gone" or "trusted". */
    val openSignInProblem: String? = null,
)

fun parseAccessPolicy(d: dynamic): AccessPolicy {
    val cfg = d?.config
    val rolesObj = cfg?.roles ?: d?.roles
    val actorsObj = cfg?.actors ?: d?.actors
    val projectsObj = cfg?.projects ?: d?.projects
    val privArr = cfg?.private_projects ?: d?.private_projects
    val perms = strList(d?.permissions)
    val roles = keys(rolesObj).associateWith { r -> strList(rolesObj[r]) }
    val actors = keys(actorsObj).associateWith { a -> strList(actorsObj[a]) }
    val projects = keys(projectsObj).associateWith { proj ->
        val m = projectsObj[proj]
        keys(m).associateWith { a -> strList(m[a]) }
    }
    val canEdit = "ADMIN" in perms || "ACCESS_WRITE" in perms
    return AccessPolicy(
        actor = str(d?.actor),
        role = str(d?.role, "default"),
        permissions = perms,
        roles = roles,
        actors = actors,
        projects = projects,
        privateProjects = strList(privArr).map { it.lowercase() }.toSet(),
        allPermissions = strList(d?.all_permissions),
        canEdit = canEdit,
        grantableRoles = if (d?.grantable_roles == null) null else strList(d.grantable_roles),
        openSignIn = d?.open_sign_in as? Boolean,
        openSignInProblem = d?.open_sign_in_problem as? String,
    )
}
