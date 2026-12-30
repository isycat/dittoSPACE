package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlin.js.Date
import kotlin.js.json
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.dom.Button
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.T
import space.ditto.web.ui.tip
import space.ditto.web.ui.tipAttrs

/** Editing, removing and restoring people, and deleting and restoring projects, in Settings. */

private fun enc(id: String): String = js("encodeURIComponent")(id) as String

private const val GOOGLE_HINT = "The Google account they sign in with."
private const val GITHUB_HINT = "Only to sign in with GitHub instead: the number api.github.com/users/<login> shows."

/** POST /api/members: adds a person who can sign in at once. [roles] are the ones to choose from, with their names, and [permissions] what each allows. */
internal fun addMember(roles: List<Pair<String, String>>, permissions: Map<String, List<String>>, onDone: () -> Unit) = Dlg.form("Add member", listOf(
    Dlg.Field("id", "Handle", placeholder = "e.g. corin", hint = "Their @handle in chat and on items. Lowercase letters, digits and dashes.", mono = true),
    Dlg.Field("name", "Name", placeholder = "Corin"),
    Dlg.Field("google", "Google email", placeholder = "name@gmail.com", hint = GOOGLE_HINT, required = false),
    Dlg.Field("github_id", "GitHub user id (optional)", placeholder = "e.g. 1234567", hint = GITHUB_HINT, required = false, mono = true),
    Dlg.Field("role", "Role", value = (roles.firstOrNull { it.first == "contributor" } ?: roles.firstOrNull())?.first.orEmpty(), options = roles, hintFor = { role -> permissions[role]?.let(::roleHint) }),
), "Add member", okIcon = "person_add") { v ->
    requireSignIn(v)
    api("POST", "/api/members", json("id" to v["id"], "name" to v["name"], "google" to v["google"], "github_id" to v["github_id"], "role" to v["role"]))
    val handle = v["id"]!!.trim().removePrefix("@").lowercase()
    onDone()
    Ui.toast("Added @$handle. They can sign in right away.")
}

/** What to know before giving somebody a role with [permissions]. Null when it is an ordinary one. */
private fun roleHint(permissions: List<String>): String? = when {
    "ADMIN" in permissions -> "Can do everything."
    "ITEMS_CREATE_APPROVED" in permissions -> null
    else -> (if ("PROJECTS_READ" in permissions) "From outside: can see projects that aren't private. " else "") + "What they send in waits for approval."
}

/** Lets anyone sign in, or only the people who were added. Only for who may change it, which the server says. */
@Composable
internal fun OpenSignIn(policy: AccessPolicy, onReload: () -> Unit) {
    val saved = policy.openSignIn ?: return
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val problem = policy.openSignInProblem?.let { "Nobody new can get in: the Visitor role is $it." }
    val stuck = !saved && problem != null
    suspend fun save(open: Boolean) {
        api("PUT", "/api/access/sign-in", json("open" to open))
        onReload()
    }
    E("div", "set-list set-open") {
        E("div", "set-piece") {
            Button({
                classes("set-row", "set-switch")
                attr("type", "button"); attr("role", "switch"); attr("aria-checked", saved.toString())
                if (stuck) { attr("aria-disabled", "true"); tip(problem!!) }
                onClick {
                    if (busy || stuck) return@onClick
                    if (!saved) {
                        Dlg.confirm("Let anyone sign in?", openSignInText(policy), "Let anyone in", danger = false) { save(true) }
                        return@onClick
                    }
                    busy = true
                    scope.launch {
                        try {
                            save(false)
                            Ui.toast("Only people you add can sign in now. Those who already joined keep their account.")
                        } catch (e: Throwable) {
                            Ui.toast("Could not turn it off: ${e.message}")
                        } finally {
                            busy = false
                        }
                    }
                }
            }) {
                E("span", "set-name") { E("span", "set-name-main") { T("Anyone can sign in") } }
                E("span", "switch")
            }
        }
        if (saved && problem != null) E("p", "set-role-note row", "gap:6px", attrs = mapOf("role" to "status")) { Icon("warning", "s"); T(problem) }
    }
}

/** What anyone gets by signing in, by what the visitor role allows today. */
private fun openSignInText(policy: AccessPolicy): String {
    val may = policy.roles["visitor"].orEmpty()
    val accounts = listOfNotNull("Google".takeIf { "google" in Config.providers }, "GitHub".takeIf { "github" in Config.providers }).joinToString(" or ")
    val all = Projects.list.size
    val public = Projects.list.count { !it.private && it.id.lowercase() !in policy.privateProjects }
    val read = listOfNotNull(
        ("$public of your $all project" + (if (all == 1) "" else "s") + (if ("BACKLOG_READ" in may) ", with items, comments and roadmaps" else "")).takeIf { "PROJECTS_READ" in may },
        "the public wiki pages".takeIf { "WIKI_READ_PUBLIC" in may },
        "the names and pictures of your team",
    )
    val list = if (read.size == 1) read[0] else read.dropLast(1).joinToString(", ") + ", and " + read.last()
    return "Anyone with a $accounts account can then sign in as a visitor. They can read $list." +
        (if ("ITEMS_CREATE" in may) " What they send in waits for approval." else "") +
        (if (Config.privacy) "" else "\nThe sign-in page has no Privacy link yet.")
}

private fun requireSignIn(v: Map<String, String>) {
    if (v["google"].isNullOrBlank() && v["github_id"].isNullOrBlank()) throw Exception("Give the Google email or the GitHub user id they sign in with.")
}

/** Asks the server how [id] signs in, which the people list does not hold, and then opens the form. */
internal suspend fun editMember(id: String, onDone: () -> Unit) {
    val m = api("GET", "/api/members/${enc(id)}")
    val google = (m.google as? String).orEmpty()
    val githubId = (m.github_id as? String).orEmpty()
    Dlg.form("Edit @$id", listOf(
        Dlg.Field("name", "Name", value = (m.name as? String).orEmpty()),
        Dlg.Field("google", "Google email", value = google, placeholder = "name@gmail.com", hint = GOOGLE_HINT, required = false),
        Dlg.Field("github_id", "GitHub user id (optional)", value = githubId, placeholder = "e.g. 1234567", hint = GITHUB_HINT, required = false, mono = true),
    ), "Save", body = "If you change how they sign in, the old account stops working at once.") { v ->
        requireSignIn(v)
        api("PATCH", "/api/members/${enc(id)}", json("name" to v["name"], "google" to v["google"], "github_id" to v["github_id"]))
        onDone()
        Ui.toast("Saved @$id")
    }
}

internal fun removeMember(id: String, name: String, onDone: () -> Unit, onUndo: (String, suspend () -> Unit) -> Unit) = Dlg.confirm(
    title = "Remove $name?",
    body = "@$id is signed out and can't sign in any more. Their items, comments, messages and wiki pages stay, " +
        "and items assigned to them stay assigned. For 30 days you can restore them under Removed people, with the same roles. Then their account and profile are deleted for good.",
    ok = "Remove",
    danger = true,
) {
    api("POST", "/api/members/${enc(id)}/remove", json())
    onDone()
    onUndo("Removed @$id") { restoreMember(id, onDone) }
}

private suspend fun restoreMember(id: String, onDone: () -> Unit) {
    api("POST", "/api/members/${enc(id)}/restore", json())
    onDone()
    Ui.toast("Restored @$id")
}

private class Gone(val id: String, val name: String, val at: String, val by: String)

private fun parseGone(list: dynamic, at: String, by: String): List<Gone> =
    (list as? Array<dynamic>).orEmpty().map { r ->
        val id = (r.id as? String).orEmpty()
        Gone(id, (r.name as? String)?.ifBlank { null } ?: id, (r[at] as? String).orEmpty(), (r[by] as? String).orEmpty())
    }.filter { it.id.isNotEmpty() }

/** People who were removed. [tick] changes when the list may have. */
@Composable
internal fun RemovedPeople(tick: Int, onDone: () -> Unit) {
    val removed = useApi("/api/removed-members", tick) { parseGone(it.members, "removed_at", "removed_by") }
    GoneList("Removed people", "person_remove", removed, "Removed", handles = true, onRestore = { restoreMember(it.id, onDone) }) { m ->
        E(
            "button", "set-ib", title = "Delete ${m.name} for good",
            attrs = mapOf("type" to "button", "aria-label" to "Delete ${m.name} for good", "aria-haspopup" to "dialog", "data-opens-dialog" to ""),
            onClick = {
                Dlg.confirm(
                    title = "Delete ${m.name} for good?",
                    body = "This can't be undone. It erases @${m.id}'s account, profile, picture and what they have read. " +
                        "Their items, comments, messages and wiki pages stay under @${m.id}, and nobody else can get that handle.",
                    ok = "Delete for good",
                    danger = true,
                ) {
                    api("DELETE", "/api/members/${enc(m.id)}")
                    onDone()
                    Ui.toast("Deleted @${m.id} for good")
                }
            },
        ) { Icon("delete") }
    }
}

internal fun deleteProject(p: ProjectInfo, name: String, onDone: suspend () -> Unit, onUndo: (String, suspend () -> Unit) -> Unit) = Dlg.confirm(
    title = "Delete $name?",
    body = "Its items, chat, wiki pages and roadmap disappear for everyone" + (if (Features.ai) ", robots too" else "") +
        ". Nothing is erased: you can restore all of it under Deleted projects. " +
        "Until then its name and item prefix stay taken. Repositories on GitHub are not touched.",
    ok = "Delete project",
    danger = true,
) {
    api("DELETE", "/api/projects/${enc(p.id)}")
    onDone()
    onUndo("Deleted $name") { restoreProject(p.id, name, onDone) }
}

private suspend fun restoreProject(id: String, name: String, onDone: suspend () -> Unit) {
    api("POST", "/api/projects/${enc(id)}/restore", json())
    onDone()
    Ui.toast("Restored $name")
}

@Composable
internal fun DeletedProjects(tick: Int, onDone: suspend () -> Unit) {
    val deleted = useApi("/api/deleted-projects", tick) { parseGone(it.projects, "deleted_at", "deleted_by") }
    GoneList("Deleted projects", "delete", deleted, "Deleted", handles = false, onRestore = { restoreProject(it.id, it.name, onDone) })
}

/** A closed list of what was removed and can come back. Not there when nothing was. */
@Composable
private fun GoneList(
    title: String,
    icon: String,
    list: Load<List<Gone>>,
    verb: String,
    handles: Boolean,
    onRestore: suspend (Gone) -> Unit,
    more: @Composable (Gone) -> Unit = {},
) {
    val gone = (list as? Load.Ready)?.value.orEmpty()
    if (gone.isEmpty()) return
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(emptySet<String>()) }
    E("div", "set-list set-gone") {
        E("div", "set-piece") {
            Button({
                classes("set-row", "set-proj-head")
                attr("type", "button")
                attr("aria-expanded", open.toString())
                onClick { open = !open }
            }) {
                Icon(icon, "s")
                E("span", "set-name") { E("span", "set-name-main") { T(title) } }
                E("span", "set-val") { T(gone.size.toString()) }
            }
            if (open) gone.forEach { g ->
                E("div", "set-row set-gone-row") {
                    E("div", "set-gone-who") {
                        E("span", "set-name") {
                            E("span", "set-name-main") { T(g.name) }
                            if (handles && !g.name.equals(g.id, ignoreCase = true)) E("span", "set-handle") { T("@${g.id}") }
                        }
                        val day = if (g.at.isBlank()) "" else " ${shortDate(g.at)}"
                        E("span", "set-val") { T(verb + day + if (g.by.isBlank()) "" else " by @${g.by}") }
                    }
                    E(
                        "button", "btn tonal",
                        attrs = buildMap {
                            put("type", "button")
                            put("aria-label", "Restore ${g.name}")
                            if (g.id in busy) put("disabled", "")
                        },
                        onClick = {
                            if (g.id in busy) return@E
                            busy = busy + g.id
                            scope.launch {
                                try {
                                    onRestore(g)
                                } catch (e: Throwable) {
                                    Ui.toast("Could not restore ${g.name}: ${e.message}")
                                } finally {
                                    busy = busy - g.id
                                }
                            }
                        },
                    ) { T("Restore") }
                    more(g)
                }
            }
        }
    }
}

private class DataLogRow(val at: String, val by: String, val action: String, val person: String, val fields: List<String>)

private class DataLogPart(val month: String, val rows: List<DataLogRow>)

private suspend fun readDataLog(before: String?): DataLogPart {
    val d = api("GET", "/api/personal-data-log" + if (before == null) "" else "?before=${enc(before)}")
    return DataLogPart(
        (d.month as? String).orEmpty(),
        (d.entries as? Array<dynamic>).orEmpty().map { e ->
            DataLogRow(
                (e.at as? String).orEmpty(), (e.by as? String).orEmpty(), (e.action as? String).orEmpty(), (e.person as? String).orEmpty(),
                (e.fields as? Array<String>).orEmpty().toList(),
            )
        },
    )
}

private fun DataLogRow.says(name: (String) -> String): String {
    if (action == "expired") return "${name(person)} was deleted for good, 30 days after being removed"
    val own = by.equals(person, ignoreCase = true)
    val whose = if (own) "their own" else "${name(person)}'s"
    val done = when (action) {
        "opened" -> "opened $whose sign-in details"
        "added" -> "added ${name(person)}"
        "changed" -> "changed $whose " + fields.map {
            when (it) { "google" -> "Google email"; "github" -> "GitHub user id"; else -> it }
        }.ifEmpty { listOf("details") }.joinToString(" and ")
        "joined" -> "signed in for the first time and got an account"
        "removed" -> "removed ${name(person)}"
        "restored" -> "restored ${name(person)}"
        "erased" -> if (own) "deleted their own account" else "deleted ${name(person)} for good"
        "downloaded" -> "downloaded $whose data"
        else -> "$action ${name(person)}"
    }
    return "${name(by)} $done"
}

/** Who opened or changed people's sign-in details, for owners. Reading it costs, so nothing is loaded while it is closed. */
@Composable
internal fun PersonalDataLogList() {
    val scope = rememberCoroutineScope()
    val people = LocalPeople.current
    var open by remember { mutableStateOf(false) }
    var rows by remember { mutableStateOf(emptyList<DataLogRow>()) }
    /** The oldest month that was read, or null when there is nothing before it. */
    var oldest by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }

    fun load(before: String?) {
        if (busy) return
        busy = true
        note = ""
        scope.launch {
            try {
                val part = readDataLog(before)
                rows = if (before == null) part.rows else rows + part.rows
                oldest = part.month.ifEmpty { null }
                if (oldest == null) note = if (rows.isEmpty()) "Nothing yet." else "Nothing older."
            } catch (e: Throwable) {
                note = "The log could not be loaded: ${e.message}"
            } finally {
                busy = false
            }
        }
    }

    E("div", "set-list set-gone set-log") {
        E("div", "set-piece") {
            Button({
                classes("set-row", "set-proj-head")
                attr("type", "button")
                attr("aria-expanded", open.toString())
                onClick {
                    open = !open
                    if (open) load(null)
                }
            }) {
                Icon("history", "s")
                E("span", "set-name") { E("span", "set-name-main") { T("Personal data log") } }
            }
            if (open) {
                rows.forEach { r ->
                    E("div", "set-row") {
                        E("span", "grow") { T(r.says { id -> people[id]?.name?.ifBlank { null } ?: "@$id" }) }
                        E("span", "set-val", attrs = tipAttrs(Date(parseTimestampMillis(r.at)).toLocaleString())) { T(ago(r.at)) }
                    }
                }
                if (note.isNotEmpty() || (busy && rows.isEmpty())) E("div", "set-row mut") { T(note.ifEmpty { "Loading…" }) }
                oldest?.let { month ->
                    E("div", "set-row") {
                        E("button", "linkbtn", attrs = buildMap { put("type", "button"); if (busy) put("disabled", "") }, onClick = { load(month) }) { T("Show older") }
                    }
                }
            }
        }
    }
}
