package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.launch
import kotlin.js.json
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Input
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LOGO_SVG
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.T

/**
 * Hands pairing to the companion: opens `dittospace://pair?backend=<origin>`. The tray asks yes or no, then runs
 * PKCE pairing through /pair on that backend and ends at dittospace://paired?code=. The origin comes from config.
 */
fun connectThisPc() {
    val url = "dittospace://pair?backend=" + js("encodeURIComponent")(Config.backendOrigin) as String
    window.location.href = url
    Ui.toast("Asking the dittoSPACE companion on this PC. If nothing happens, install or start it first.")
}

private val SECTIONS = listOf(
    "s-people" to ("group" to "People"), "s-access" to ("shield" to "Access"), "s-projects" to ("folder" to "Projects"),
    "s-devices" to ("computer" to "Devices"), "s-apps" to ("apps" to "Apps"),
    "s-github" to ("hub" to "GitHub"), "s-limits" to ("tune" to "Limits"), "s-billing" to ("bolt" to "Spend guard"),
)

private val ROLE_ORDER = listOf("owner", "member", "robot", "default")

private val PERM_LABELS = mapOf(
    "PROJECTS_READ" to "Projects",
    "BACKLOG_READ" to "Backlog",
    "CHANNELS_READ_PUBLIC" to "Public chat",
    "CHANNELS_POST_PUBLIC" to "Post chat",
    "CHANNELS_CREATE_PRIVATE" to "Private channels",
    "CHAT_DM_HUMAN" to "DM people",
    "CHAT_DM_ROBOT" to "DM coordinators",
    "ROBOTS_READ" to "View coordinators",
    "ROBOTS_TALK" to "Talk to coordinators",
    "DELIVERIES_READ" to "Deliveries",
    "OVERVIEW_READ" to "Overview",
    "ITEMS_CREATE" to "Create items",
    "ITEMS_CREATE_APPROVED" to "Pre-approved items",
    "ITEMS_APPROVE" to "Approve items",
    "ITEMS_WRITE" to "Edit items",
    "WIKI_READ_PUBLIC" to "Public wiki",
    "WIKI_READ_PRIVATE" to "Private wiki",
    "WIKI_WRITE" to "Edit wiki",
    "ROADMAP_WRITE" to "Edit roadmap",
    "ADMIN" to "Admin",
)

private fun permLabel(code: String): String =
    PERM_LABELS[code] ?: code.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }

private fun roleTone(role: String): String = when (role.lowercase()) {
    "owner" -> "pri"
    "robot" -> "ter"
    "default" -> "line"
    else -> ""
}

private fun roleLabel(role: String): String = role.replaceFirstChar { it.uppercase() }

private fun stringListMapToJs(map: Map<String, List<String>>): dynamic {
    val o = js("({})")
    map.forEach { (k, v) -> o[k] = v.toTypedArray() }
    return o
}

private fun projectAccessMapToJs(map: Map<String, Map<String, List<String>>>): dynamic {
    val o = js("({})")
    map.forEach { (proj, actors) -> o[proj] = stringListMapToJs(actors) }
    return o
}

/** Settings (mockup "settings"): people, access, projects, devices, GitHub, limits, spend guard. */
@Composable
fun SettingsScreen() {
    var current by remember { mutableStateOf("s-people") }
    var accessTick by remember { mutableStateOf(0) }
    val access = useApi("/api/access", accessTick, ::parseAccessPolicy)
    PageHead("Settings")
    E("div", "settings") {
        E("nav", "snav") {
            SECTIONS.forEach { (id, v) ->
                E("a", href = "/settings", attrs = buildMap {
                    put("role", "tab"); put("aria-selected", (id == current).toString()); if (id == current) put("aria-current", "page")
                }, onClick = {
                    current = id
                    document.getElementById(id)?.asDynamic()?.scrollIntoView(js("({behavior:'smooth', block:'start'})"))
                }) { Icon(v.first); T(v.second) }
            }
        }
        E("div", "col", "gap:16px;min-width:0") {
            People()
            Access(access) { accessTick++ }
            Projects(access) { accessTick++ }
            Devices(); Apps(); GitHub(); Limits(); Billing()
        }
    }
}

@Composable
private fun Sec(id: String, title: String, actions: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    E("section", "card", attrs = mapOf("id" to id)) {
        E("div", "ch") { E("h3") { T(title) }; actions() }
        content()
    }
}

@Composable
private fun People() {
    val people = LocalPeople.current.filter { (k, p) -> k == p.id }.values.sortedWith(compareBy({ it.agent }, { it.role != "owner" }, { it.name }))
    val owner = (Session.state as? SessionState.Member)?.role == "owner"
    Sec("s-people", "People", { if (owner) E("button", "btn sm tonal", onClick = { addMember() }) { Icon("add"); T("Add member") } }) {
        E("div", "rows", "margin:0 -12px -8px") {
            people.forEach { p ->
                E("div", "hov") {
                    Avatar(p.id)
                    E("div", "grow") {
                        E("div", "t" + if (p.agent) " who bot" else "") { T(p.name) }
                        E("div", "sub") { T(if (p.agent) p.role else p.role.replaceFirstChar { it.uppercase() }) }
                    }
                    when {
                        p.agent || p.role.equals("robot", ignoreCase = true) -> E("span", "pill ter") { T("🤖 Coordinator") }
                        p.role.equals("owner", ignoreCase = true) -> E("span", "pill pri") { T("Owner") }
                        p.role.equals("default", ignoreCase = true) -> E("span", "pill line") { T("Default") }
                        p.role.equals("member", ignoreCase = true) || p.role.isBlank() -> E("span", "pill") { T("Member") }
                        else -> E("span", "pill ${roleTone(p.role)}".trim()) { T(roleLabel(p.role)) }
                    }
                }
            }
            if (people.isEmpty()) E("div") { E("span", "mut small") { T("The people directory is empty.") } }
        }
    }
}

/** POST /api/members (owner): a person who can sign in with that Google account or GitHub user. */
private fun addMember() = Dlg.form("Add member", listOf(
    Dlg.Field("id", "Handle", placeholder = "e.g. corin", hint = "Their @handle in chat and on items. Lowercase letters, digits and dashes.", mono = true),
    Dlg.Field("name", "Name", placeholder = "Corin"),
    Dlg.Field("google", "Google email", placeholder = "name@gmail.com", hint = "The Google account they sign in with.", required = false),
    Dlg.Field("github_id", "GitHub user id (optional)", placeholder = "e.g. 1234567", hint = "Only to sign in with GitHub instead: the number api.github.com/users/<login> shows.", required = false, mono = true),
), "Add and restart", body = RESTART_NOTE, okIcon = "person_add") { v ->
    if (v["google"].isNullOrBlank() && v["github_id"].isNullOrBlank()) throw Exception("Give the Google email or the GitHub user id they sign in with.")
    api("POST", "/api/members", json("id" to v["id"], "name" to v["name"], "google" to v["google"], "github_id" to v["github_id"]))
    afterConfigRestart("@${v["id"]!!.removePrefix("@").lowercase()}")
}

/** Shown wherever the backend can't answer: says so plainly, never fills in sample values (owner 15:08). */
@Composable
private fun <T> Loaded(l: Load<T>, what: String, body: @Composable (T) -> Unit) {
    when (l) {
        is Load.Ready -> body(l.value)
        is Load.Loading -> E("p", "mut small") { T("Loading $what…") }
        is Load.Failed -> E("p", "mut small") { T(if (l.message == "demo") "Not available in the local preview." else "Couldn't load $what (${l.message}).") }
    }
}

@Composable
private fun Access(access: Load<AccessPolicy>, onReload: () -> Unit) {
    val people = LocalPeople.current.filter { (k, p) -> k == p.id }.values
        .sortedWith(compareBy({ it.agent }, { it.role != "owner" }, { it.name }))
    var savingActor by remember { mutableStateOf<String?>(null) }

    Sec("s-access", "Access") {
        Loaded(access, "access policy") { policy ->
            val orderedRoles = (ROLE_ORDER.filter { it in policy.roles } +
                policy.roles.keys.filterNot { it in ROLE_ORDER }.sorted()).ifEmpty { ROLE_ORDER }

            E("div", "lab") { T("Roles") }
            E("div", "grid", "grid-template-columns:repeat(auto-fit,minmax(min(240px,100%),1fr));gap:10px;margin-top:8px") {
                orderedRoles.forEach { roleName ->
                    val perms = policy.roles[roleName].orEmpty()
                    val isAdmin = "ADMIN" in perms
                    E("div", "card flat r20 col", "gap:8px;padding:12px 14px") {
                        E("div", "row sp") {
                            E("span", "pill ${roleTone(roleName)}".trim()) { T(roleLabel(roleName)) }
                            E("span", "small mut") { T(if (isAdmin) "Full access" else "${perms.size} permissions") }
                        }
                        E("div", "row wrap", "gap:5px") {
                            if (isAdmin) {
                                E("span", "pill", "background:var(--sc-h);color:var(--ink);font-size:11.5px;font-weight:500;height:24px;padding:0 9px") { Icon("shield"); T("Workspace admin") }
                            } else if (perms.isEmpty()) {
                                E("span", "small mut") { T("No permissions") }
                            } else {
                                perms.forEach { code ->
                                    E("span", "pill", "background:var(--sc-h);color:var(--mut);font-size:11.5px;font-weight:500;height:24px;padding:0 9px") { T(permLabel(code)) }
                                }
                            }
                        }
                    }
                }
            }

            if (policy.canEdit) {
                val knownIds = people.map { it.id }.toSet()
                val extraActors = policy.actors.keys.filterNot { it in knownIds }.sorted()
                val rows: List<Pair<String, Person?>> = people.map { it.id to it } + extraActors.map { it to null }

                E("div", "lab", "margin-top:16px") { T("Member roles") }
                if (rows.isEmpty()) {
                    E("p", "mut small") { T("No members yet.") }
                } else {
                    rows.forEach { (actorId, person) ->
                        val displayName = person?.name ?: actorId
                        val currentRoles = policy.actors[actorId]?.takeIf { it.isNotEmpty() }
                            ?: listOf(person?.role?.ifBlank { "default" } ?: "default")
                        val busy = savingActor == actorId
                        E("div", "set") {
                            Avatar(actorId)
                            E("div", "l") {
                                E("b", if (person?.agent == true) "who bot" else "") { T(displayName) }
                                E("div", "mono small") { T("@$actorId") }
                            }
                            E("div", "row wrap", "gap:6px") {
                                orderedRoles.forEach { roleName ->
                                    val selected = currentRoles.any { it.equals(roleName, ignoreCase = true) }
                                    E(
                                        "button",
                                        "chip",
                                        attrs = buildMap {
                                            put("type", "button")
                                            put("aria-pressed", selected.toString())
                                            if (busy) put("disabled", "")
                                        },
                                        onClick = {
                                            if (busy || selected) return@E
                                            savingActor = actorId
                                            kotlinx.coroutines.MainScope().launch {
                                                try {
                                                    val nextActors = policy.actors.toMutableMap()
                                                    nextActors[actorId] = listOf(roleName)
                                                    api("PUT", "/api/access", json("actors" to stringListMapToJs(nextActors)))
                                                    onReload()
                                                    Ui.toast("$displayName role set to ${roleLabel(roleName)}")
                                                } catch (e: Throwable) {
                                                    Ui.toast("Could not update role: ${e.message}")
                                                } finally {
                                                    savingActor = null
                                                }
                                            }
                                        },
                                    ) {
                                        if (selected) Icon("check", "s")
                                        T(roleLabel(roleName))
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                E("div", "set", "margin-top:12px") {
                    E("span", "av sys") { Icon("shield") }
                    E("div", "l") {
                        E("b") { T("Your access") }
                        E("div", "small mut") { T("${policy.permissions.size} permissions") }
                    }
                    E("span", "pill ${roleTone(policy.role)}".trim()) { T(roleLabel(policy.role)) }
                }
            }
        }
    }
}

private fun editProjectAccess(
    project: ProjectInfo,
    policy: AccessPolicy,
    people: List<Person>,
    onReload: () -> Unit,
) {
    val existing = policy.projects[project.id] ?: policy.projects.entries
        .firstOrNull { it.key.equals(project.id, ignoreCase = true) }?.value.orEmpty()
    val candidateIds = (people.filter { it.role != "owner" }.map { it.id } + existing.keys).distinct().sorted()
    val memberOptions = candidateIds.map { id ->
        val p = people.firstOrNull { it.id == id }
        id to (p?.let { "${it.name} (@$id)" } ?: "@$id")
    }
    val roleKeys = (ROLE_ORDER.filter { it in policy.roles } +
        policy.roles.keys.filterNot { it in ROLE_ORDER }.sorted()).ifEmpty { listOf("member", "default", "robot", "owner") }
    val roleOptions = roleKeys.map { it to roleLabel(it) }
    val defaultRole = existing.values.firstOrNull()?.firstOrNull()
        ?: roleKeys.firstOrNull { it == "member" }
        ?: roleKeys.first()

    Dlg.form(
        title = "Access · ${project.name}",
        fields = listOf(
            Dlg.Field(
                key = "members",
                label = "Allowed members",
                value = existing.keys.joinToString(","),
                options = memberOptions,
                multi = true,
                required = false,
                hint = if (project.private) "Owners always have access." else "Extra project-scoped access grants.",
            ),
            Dlg.Field(
                key = "role",
                label = "Project role",
                value = defaultRole,
                options = roleOptions,
            ),
        ),
        ok = "Save access",
        okIcon = "shield",
    ) { vals ->
        val picked = vals["members"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val chosenRole = vals["role"].orEmpty().ifBlank { "member" }
        val nextProjects = policy.projects.toMutableMap()
        val existingKey = nextProjects.keys.firstOrNull { it.equals(project.id, ignoreCase = true) }
        if (existingKey != null && existingKey != project.id) nextProjects.remove(existingKey)
        if (picked.isEmpty()) {
            nextProjects.remove(project.id)
        } else {
            nextProjects[project.id] = picked.associateWith { listOf(chosenRole) }
        }
        api("PUT", "/api/access", json("projects" to projectAccessMapToJs(nextProjects)))
        onReload()
        Ui.toast("Updated access for ${project.name}")
    }
}

@Composable
private fun Projects(access: Load<AccessPolicy>, onReload: () -> Unit) {
    val owner = (Session.state as? SessionState.Member)?.role == "owner"
    val people = LocalPeople.current.filter { (k, p) -> k == p.id }.values.sortedBy { it.name }
    val coords = useApi("/api/coordinators") { (it.coordinators as Array<dynamic>).map(::parseCoord) }
    var togglingProject by remember { mutableStateOf<String?>(null) }
    val policy = (access as? Load.Ready)?.value

    Sec("s-projects", "Projects", { if (owner) E("button", "btn sm tonal", onClick = { newProjectDialog() }) { Icon("add"); T("New project") } }) {
        val list = Projects.list.filter { !it.hidden }
        if (list.isEmpty()) { E("p", "mut small") { T(if (owner) "No projects yet. Use New project above to create one." else "No projects yet.") }; return@Sec }
        E("div", "grid", "grid-template-columns:repeat(auto-fit,minmax(min(280px,100%),1fr));gap:12px") {
            list.forEach { p ->
                val isPrivate = p.private || (policy != null && p.id.lowercase() in policy.privateProjects)
                val projAccess = policy?.projects?.entries
                    ?.firstOrNull { it.key.equals(p.id, ignoreCase = true) }?.value.orEmpty()
                val busy = togglingProject == p.id
                E("div", "card flat r20 col", "gap:10px") {
                    E("div", "row") {
                        E("div", "grow") {
                            ProjectWordmark(p.name, "17px")
                            E("div", "small mut mono") { T(if (p.key.isNotEmpty()) "${p.id} · ${p.key}" else p.id) }
                        }
                        val stTone = projectStatusTone(p.status)
                        val stLabel = projectStatusLabel(p.status)
                        if (owner) {
                            Button({
                                classes("pill")
                                if (stTone.isNotEmpty()) classes(stTone)
                                attr("type", "button")
                                attr("title", "Change project status")
                                attr("aria-haspopup", "menu")
                                onClick { e ->
                                    e.stopPropagation()
                                    openProjectStatusMenu(e.nativeEvent, p) { onReload() }
                                }
                            }) {
                                T(stLabel)
                                Icon("expand_more", "s")
                            }
                        } else {
                            E("span", "pill ${stTone}".trim()) { T(stLabel) }
                        }
                        if (isPrivate) {
                            E("span", "pill warn") { Icon("lock"); T("Private") }
                        }
                    }
                    if (owner) {
                        E("div", "row wrap", "gap:8px") {
                            E(
                                "button",
                                if (isPrivate) "btn sm tonal" else "btn sm out",
                                title = if (isPrivate) "Switch to public project" else "Restrict project to owners and allowed members",
                                attrs = if (busy) mapOf("disabled" to "") else emptyMap(),
                                onClick = {
                                    if (busy) return@E
                                    togglingProject = p.id
                                    kotlinx.coroutines.MainScope().launch {
                                        try {
                                            api("PATCH", "/api/projects/${p.id}", json("private" to !isPrivate))
                                            Projects.reload()
                                            onReload()
                                            Ui.toast(if (!isPrivate) "${p.name} is now private" else "${p.name} is now public")
                                        } catch (e: Throwable) {
                                            Ui.toast("Could not update visibility: ${e.message}")
                                        } finally {
                                            togglingProject = null
                                        }
                                    }
                                },
                            ) {
                                Icon(if (isPrivate) "lock" else "visibility")
                                T(if (isPrivate) "Private" else "Public")
                            }
                            if (policy != null && policy.canEdit) {
                                E(
                                    "button",
                                    "btn sm tonal",
                                    title = "Manage per-project access",
                                    onClick = { editProjectAccess(p, policy, people, onReload) },
                                ) {
                                    Icon("group")
                                    T("Access")
                                }
                            }
                            E(
                                "button",
                                "btn sm out",
                                title = "Edit custom Overview columns / external links",
                                onClick = { editProjectCustomFieldsDialog(p) { onReload() } },
                            ) {
                                Icon("link")
                                T("Columns")
                            }
                        }
                    }
                    if (p.customFields.isNotEmpty()) {
                        E("div", "lab") { T("Custom columns") }
                        E("div", "row wrap", "gap:6px") {
                            p.customFields.forEach { (ck, cv) ->
                                val safeHref = if ("://" in cv) Sanitize.safeUrl(cv, allowRelative = false, allowFragment = false) else null
                                if (safeHref != null) {
                                    E("a", "chip in", href = safeHref, attrs = mapOf("target" to "_blank", "rel" to "noopener noreferrer")) {
                                        Icon("open_in_new", "s")
                                        E("span") { T(ck) }
                                    }
                                } else {
                                    E("span", "chip in") {
                                        E("span", "small mut") { T("$ck:") }
                                        E("span") { T(cv) }
                                    }
                                }
                            }
                        }
                    }
                    if (isPrivate || projAccess.isNotEmpty()) {
                        E("div", "lab") { T("Access") }
                        if (projAccess.isEmpty()) {
                            E("span", "mut small") { T("Owners only") }
                        } else {
                            E("div", "row wrap", "gap:6px") {
                                projAccess.entries.sortedBy { it.key }.forEach { (actorId, roles) ->
                                    E("span", "chip in") {
                                        Avatar(actorId, "xs")
                                        E("span") { T(actorId) }
                                        E("span", "small mut") { T(roles.joinToString(", ")) }
                                    }
                                }
                            }
                        }
                    }
                    E("div", "lab") { T("Coordinators") }
                    Loaded(coords, "coordinators") { cs ->
                        val mine = cs.filter { it.project.equals(p.name, true) || it.project.equals(p.id, true) }
                        if (mine.isEmpty()) E("span", "mut small") { T("None yet") }
                        else E("div", "row wrap", "gap:6px") { mine.forEach { c -> E("span", "chip in") { Avatar(c.id, "xs"); E("span", "who bot") { T(c.id) } } } }
                    }
                }
            }
        }
    }
}

@Composable
private fun Devices() {
    var reload by remember { mutableStateOf(0) }
    val devs = useApi("/api/devices", reload) { (it.devices as Array<dynamic>).map { d -> (d.id as String) to ((d.name as String?) ?: (d.id as String)) } }
    Sec("s-devices", "Devices", {
        E("button", "btn sm tonal", title = "Pair the dittoSPACE companion on this computer", onClick = { connectThisPc() }) { Icon("computer"); T("Connect this PC") }
    }) {
        Loaded(devs, "devices") { list ->
            if (list.isEmpty()) E("p", "mut small") { T("No PC is paired yet. Use Connect this PC on the computer that runs your apps.") }
            list.forEach { (id, name) ->
                E("div", "set") {
                    E("span", "av sys") { Icon("computer") }
                    E("div", "l") { E("b") { T(name) }; E("div", "mono") { T(id) } }
                    E("button", "btn sm txt", title = "Coordinators keep working but skip heavy local builds", onClick = { control(id, "quiet_on", "Quiet mode on for $name") }) { Icon("bedtime"); T("Quiet") }
                    E("button", "btn sm txt", onClick = { control(id, "quiet_off", "Quiet mode off for $name") }) { T("Not quiet") }
                    E("button", "btn sm txt", title = "Cloud coordinators are not affected", onClick = { control(id, "pause", "Local wakes paused on $name") }) { Icon("pause"); T("Pause") }
                    E("button", "btn sm txt", onClick = { control(id, "resume", "Local wakes resumed on $name") }) { Icon("play_arrow"); T("Resume") }
                }
            }
        }
    }
}

/** Sends one control command to one PC (POST /api/devices/control). */
private fun control(device: String, cmd: String, done: String) {
    kotlinx.coroutines.MainScope().launch {
        try { api("POST", "/api/devices/control", json("cmd" to cmd, "device" to device)); Ui.toast("$done. It applies when the PC picks it up.") }
        catch (e: Throwable) { Ui.toast(controlError(e, cmd)) }
    }
}

private fun controlError(e: Throwable, what: String) = when ((e as? ApiError)?.message) {
    "no_paired_pc" -> "Pair this PC first: Settings › Devices › Connect this PC."
    "owner_only" -> "Only the owner can do that."
    "unknown_device" -> "That PC isn't paired any more. Pair it again in Settings › Devices."
    "unavailable" -> "dittoSPACE couldn't queue the request. Try again in a moment."
    else -> "Could not send $what: ${e.message}"
}

private data class GhRepoMap(val project: String, val name: String, val repos: List<String>)
private data class GhStatus(
    val dataRepo: String,
    val dataBranch: String,
    val dataApp: Boolean,
    val dataHook: Boolean,
    val eventsApp: Boolean,
    val eventsHook: Boolean,
    val webhookUrl: String,
    val repos: List<GhRepoMap>,
    val lastDataPushAt: String?,
    val lastEventAt: String?,
    val lastEventSummary: String?,
    val lastResyncAt: String?,
)

private fun parseGhStatus(d: dynamic): GhStatus {
    val rs = (d.repos as? Array<dynamic>)?.map { r ->
        GhRepoMap(
            project = (r.project as? String) ?: "",
            name = (r.name as? String)?.ifBlank { (r.project as? String) ?: "" } ?: "",
            repos = (r.repos as? Array<dynamic>)?.mapNotNull { it as? String } ?: emptyList(),
        )
    } ?: emptyList()
    return GhStatus(
        dataRepo = (d.data_repo as? String) ?: "",
        dataBranch = (d.data_branch as? String)?.ifBlank { "main" } ?: "main",
        dataApp = d.data_app_configured == true,
        dataHook = d.data_webhook_configured == true,
        eventsApp = d.events_app_configured == true,
        eventsHook = d.events_webhook_configured == true,
        webhookUrl = (d.webhook_url as? String) ?: "",
        repos = rs,
        lastDataPushAt = (d.last_data_push_at as? String)?.ifBlank { null },
        lastEventAt = (d.last_event_at as? String)?.ifBlank { null },
        lastEventSummary = (d.last_event_summary as? String)?.ifBlank { null },
        lastResyncAt = (d.last_resync_at as? String)?.ifBlank { null },
    )
}

@Composable
private fun GitHub() {
    var reload by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    val owner = (Session.state as? SessionState.Member)?.role == "owner"
    val st = useApi("/api/github/status", reload, ::parseGhStatus)
    Sec("s-github", "GitHub", {
        if (owner) E("button", "btn sm tonal", title = "Reload data repo and scan mapped project repos for missed commits, PRs, and issues", onClick = {
            if (busy) return@E
            busy = true
            kotlinx.coroutines.MainScope().launch {
                try {
                    val r = api("POST", "/api/github/resync", json())
                    val evOn = r.events_app_configured == true
                    val commits = (r.commits_linked as? Int) ?: 0
                    val prs = (r.prs_linked as? Int) ?: 0
                    val issues = (r.issues_linked as? Int) ?: 0
                    val checked = (r.repos_checked as? Int) ?: 0
                    val errs = (r.errors as? Array<dynamic>)?.mapNotNull { it as? String } ?: emptyList()
                    val msg = if (evOn) {
                        "Resynced $checked repo(s): +$commits commit, +$prs PR, +$issues issue link(s)." +
                            (errs.firstOrNull()?.let { " Note: $it" } ?: "")
                    } else {
                        "Reloaded data repo. Project repo sync runs once dittospace-events is configured."
                    }
                    Ui.toast(msg)
                    reload++
                } catch (e: Throwable) {
                    Ui.toast("Resync failed: ${e.message}")
                } finally {
                    busy = false
                }
            }
        }) { Icon("sync"); T(if (busy) "Resyncing…" else "Resync") }
    }) {
        Loaded(st, "GitHub status") { g ->
            E("div", "set") {
                E("span", "av sys") { Icon("hub"); E("i", "st " + if (g.dataApp) "ok" else "err") }
                E("div", "l") {
                    E("b") { T("dittospace-data") }
                    E("div", "mono small") {
                        T(g.dataRepo.ifBlank { "No data repo configured" } + if (g.dataRepo.isNotBlank()) " (${g.dataBranch})" else "")
                        g.lastDataPushAt?.let { ago(it) }?.takeIf { it.isNotEmpty() }?.let { T(" · last push $it") }
                    }
                }
                E("span", "pill " + if (g.dataApp) "ok" else "err") { T(if (g.dataApp) "App connected" else "Not configured") }
                E("span", "pill " + if (g.dataHook) "ok" else "warn") { T(if (g.dataHook) "Webhook active" else "Webhook secret unset") }
            }
            E("div", "set") {
                E("span", "av sys") { Icon("commit"); E("i", "st " + if (g.eventsApp || g.eventsHook) "ok" else "warn") }
                E("div", "l") {
                    E("b") { T("dittospace-events") }
                    E("div", "small mut") {
                        T("Project repos: auto-link commits, branches & PRs, default-branch CI alerts")
                        g.lastEventAt?.let { ago(it) }?.takeIf { it.isNotEmpty() }?.let { T(" · last event $it") }
                        g.lastResyncAt?.let { ago(it) }?.takeIf { it.isNotEmpty() }?.let { T(" · resynced $it") }
                    }
                }
                if (g.eventsApp) {
                    E("span", "pill ok") { T("App connected") }
                } else {
                    E("button", "b sm", onClick = {
                        kotlinx.browser.window.location.assign(withBasePath("/github/app-manifest/start"))
                    }) { Icon("add_link"); T("Connect GitHub App") }
                }
                E("span", "pill " + if (g.eventsHook) "ok" else "warn") { T(if (g.eventsHook) "Webhook active" else "Webhook secret unset") }
            }
            if (g.webhookUrl.isNotBlank()) {
                E("div", "small mut", "margin:10px 0 6px") {
                    T("Webhook URL: "); CopyLine(g.webhookUrl)
                }
            }
            if (g.repos.isNotEmpty()) {
                E("div", "lab", "margin-top:12px") { T("Mapped project repos") }
                E("div", "rows", "margin:4px -12px -4px") {
                    g.repos.forEach { r ->
                        E("div", "hov") {
                            E("div", "grow") {
                                E("div", "t") { T(r.name) }
                                if (r.repos.isEmpty()) E("div", "sub") { T("No repos mapped in config/projects.yaml") }
                                else E("div", "row wrap", "gap:6px;margin-top:4px") {
                                    r.repos.forEach { full -> E("span", "chip mono") { Icon("code"); T(full) } }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Real per-coordinator limits from /api/coordinators; they are set in coordinators.yaml. */
@Composable
private fun Limits() {
    val coords = useApi("/api/coordinators") { (it.coordinators as Array<dynamic>).map(::parseCoord) }
    Sec("s-limits", "Limits") {
        Loaded(coords, "limits") { cs ->
            if (cs.isEmpty()) { E("p", "mut small") { T("No coordinators yet.") }; return@Loaded }
            fun lim(v: Int) = if (v > 0) v.toString() else "—"
            E("div", style = "overflow-x:auto") {
                E("div", "dg", "grid-template-columns:minmax(140px,1.4fr) repeat(4,minmax(max-content,1fr))") {
                    E("div", "h") { listOf("Coordinator", "Wakes / h", "Wakes / day", "Writes / h", "Writes / day").forEach { E("span") { T(it) } } }
                    cs.forEach { c ->
                        E("div", "r") {
                            E("span", "who bot w100") { T(c.id) }
                            listOf(c.budget.wakesH, c.budget.wakesD, c.budget.writesH, c.budget.writesD).forEach { v ->
                                E("span", "num hide-c") { T(lim(v)) }
                            }
                            E("div", "only-c row wrap w100", "gap:6px") {
                                E("span", "pill num", "background:var(--sc-hh);color:var(--ink);font-weight:500") {
                                    T("Wakes: ${lim(c.budget.wakesH)}/h · ${lim(c.budget.wakesD)}/d")
                                }
                                E("span", "pill num", "background:var(--sc-hh);color:var(--ink);font-weight:500") {
                                    T("Writes: ${lim(c.budget.writesH)}/h · ${lim(c.budget.writesD)}/d")
                                }
                            }
                        }
                    }
                }
            }
        }
        E("p", "small mut", "margin-top:12px") { T("Limits are set in coordinators.yaml and config/limits.yaml in the data repo.") }
    }
}

/** Spend guard from /api/overview guard; spent stays "unknown" until the backend reports it. */
@Composable
private fun Billing() {
    val ov = useApi("/api/overview") { parseOverview(it) }
    Sec("s-billing", "Spend guard") {
        Loaded(ov, "the spend guard") { o ->
            val cur = o.currency ?: ""
            if (o.budget == null) { E("p", "mut small") { T("No spend guard is configured.") }; return@Loaded }
            val budget = o.budget
            E("div", "set") {
                E("div", "l") { E("b") { T("Monthly budget") } }
                E("div", "num") { T("${budget.toInt()} $cur") }
            }
            E("div", style = "padding:8px 0 16px") {
                E("div", "row sp wrap small", "gap:4px 12px;margin-bottom:8px") {
                    E("span") { T(o.spent?.let { "${formatSpend(it)} $cur spent" + (o.spentAt?.let { t -> ago(t) }?.takeIf { it.isNotEmpty() }?.let { t -> " · updated $t" } ?: "") } ?: "Spend not reported yet") }
                    E("span", "mut") { T(listOfNotNull(o.softStop?.let { "Traffic stops at ${it.toInt()} $cur" }, "dittoSPACE shuts down at ${budget.toInt()} $cur").joinToString(" · ")) }
                }
                if (o.spent != null) {
                    val pct = if (budget <= 0.0 || o.spent <= 0.0) 0 else (o.spent * 100 / budget).toInt().coerceIn(0, 100)
                    E("div", "bar") {
                        if (pct > 0) E("i", style = "width:$pct%")
                        if (pct < 100) E("i", "rest")
                    }
                }
            }
        }
    }
}

/**
 * Asks the companion to (re)connect its desktop apps to dittoSPACE: POST /api/devices/control {cmd: connect_apps, device?}
 * (backend 3b39b9d, companion 147ca00). The companion connects every app on that PC, so [label] is only for messages.
 * With no device and several PCs, it sends to each one in GET /api/devices.
 */
fun connectApps(device: String? = null, label: String = "your apps") {
    if (Config.demo && !Config.demoApi) { notYet("Connect $label"); return }
    kotlinx.coroutines.MainScope().launch {
        suspend fun send(d: String?) = api("POST", "/api/devices/control", if (d == null) json("cmd" to "connect_apps") else json("cmd" to "connect_apps", "device" to d))
        try {
            try { send(device) } catch (e: ApiError) {
                if (e.message != "pick_a_device") throw e
                val devs = (api("GET", "/api/devices").devices as Array<dynamic>).map { it.id as String }
                devs.forEach { send(it) }
            }
            RuntimeRefresh.burst()
            Ui.toast("Asked your PC to connect $label. It shows as Connected once the app calls dittoSPACE.")
        } catch (e: Throwable) {
            Ui.toast(controlError(e, "the connect request"))
        }
    }
}

/** Settings › Apps: each app a coordinator runs in, with its real state and a one-click Connect (owner 15:04). */
@Composable
private fun Apps() {
    val rts = useApi("/api/runtimes", RuntimeRefresh.tick) { (it.runtimes as Array<dynamic>).map(::parseRuntime) }
    Sec("s-apps", "Apps", {
        E("button", "btn sm tonal", title = "Connect every app on your paired PCs", onClick = { connectApps() }) { Icon("link"); T("Connect all") }
    }) {
        val list = (rts as? Load.Ready)?.value
        if (list == null) { E("p", "mut") { T(if (rts is Load.Loading) "Loading apps…" else "Apps show here once the backend is reachable.") }; return@Sec }
        if (list.isEmpty()) { E("p", "mut") { T("No apps yet.") }; return@Sec }
        list.forEach { r ->
            val (tone, label) = when (r.state) {
                "connected" -> "ok" to "Connected" + (r.lastSeen?.let { ago(it) }?.takeIf { it.isNotEmpty() }?.let { " · seen $it" } ?: "")
                "idle" -> "" to "Idle" + (r.lastSeen?.let { ago(it) }?.takeIf { it.isNotEmpty() }?.let { " · seen $it" } ?: "")
                "never_used" -> "warn" to "Signed in, never used"
                else -> if (r.connected) "warn" to "Signed in" else "err" to "Not signed in"
            }
            val cloud = r.kind == "claude"
            E("div", "set") {
                E("span", "av sys") { Icon(if (cloud) "cloud" else "computer"); E("i", "st $tone") }
                E("div", "l") { E("b") { T(r.label) }; E("div") { T(if (cloud) "Cloud · signs in with MCP" else "On ${r.device ?: "your PC"}") } }
                E("span", "pill $tone") { T(label) }
                if (cloud && r.state != "connected") E("button", "btn sm", title = "Add dittoSPACE to claude.ai for ${r.label}", onClick = { connectClaudeCloud(r.id) }) { Icon("cloud"); T("Connect Claude (cloud)") }
                if (r.state != "connected") E("button", "btn sm tonal", title = "Connect ${r.label} to dittoSPACE", onClick = { connectApps(label = r.label) }) { T(if (cloud) "Connect Claude Code" else "Connect") }
            }
            SignInHow(r)
        }
    }
    WakeSetupDialog { RuntimeRefresh.now() }
}

/** One copyable command or address. */
@Composable
fun CopyLine(text: String) {
    E("span", "copyline") {
        E("code") { T(text) }
        E("button", "ib s", title = "Copy", onClick = {
            window.navigator.asDynamic().clipboard?.writeText(text)
            Ui.toast("Copied")
        }) { Icon("content_copy") }
    }
}

/** "How to sign in" for one app (README "Connect your apps", a8a9d6a). Each app starts its own sign-in; dittoSPACE can't. */
@Composable
private fun SignInHow(r: Runtime) {
    val mcp = Config.backendOrigin.trimEnd('/') + "/mcp/" + r.id
    E("details", "howto") {
        E("summary") { T("How to sign in") }
        E("div", "col small", "gap:8px") {
            when (r.kind) {
                "claude" -> {
                    E("div") { E("b") { T("Claude Code: ") }; T("type /mcp, pick dittospace and sign in. Or in a terminal: "); CopyLine("claude mcp login dittospace") }
                    E("div") { E("b") { T("claude.ai: ") }; T("press Connect Claude (cloud) above, or add a custom connector with "); CopyLine(mcp) }
                }
                "codex", "codex-local" -> E("div") { T("The companion starts it when you press Connect. By hand: "); CopyLine("codex mcp login dittospace") }
                "antigravity" -> E("div") { T("In Antigravity: Settings (bottom left) › Customizations › Authenticate next to dittospace.") }
                else -> E("div") { T("Add the MCP server "); CopyLine(mcp); T(" in the app and sign in from there.") }
            }
            E("div", "mut") { T("The app opens dittoSPACE's Approve page; press Approve.") }
        }
    }
}

/**
 * One-button connect for Claude in the cloud (claude.ai and Claude cloud sessions): opens claude.ai's
 * Add custom connector dialog with name and URL prefilled (documented link, claude.com/docs/connectors/custom/add-unlisted).
 * She confirms there, claude.ai opens dittoSPACE's Approve page, and the card turns Connected on its own.
 */
fun connectClaudeCloud(runtimeId: String) {
    val enc = js("encodeURIComponent")
    val mcp = Config.backendOrigin.trimEnd('/') + "/mcp/" + runtimeId
    val url = "https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=" + enc("dittospace") + "&connectorUrl=" + enc(mcp)
    window.open(url, "_blank", "noopener,noreferrer")
    RuntimeRefresh.burst()
    Ui.toast("Opened claude.ai with dittoSPACE filled in: press Add, then Approve.")
}
