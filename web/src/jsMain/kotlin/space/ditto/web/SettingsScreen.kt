package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.launch
import kotlin.js.Date
import kotlin.js.json
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Input
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LOGO_SVG
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.PickField
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.ScrollHints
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

private val sections get() = listOf(
    "s-people" to ("group" to "People"), "s-access" to ("shield" to "Access"), "s-projects" to ("folder" to "Projects"),
    "s-devices" to ("computer" to "Devices"), "s-apps" to ("apps" to "Apps"),
    if (Config.local) "s-files" to ("folder" to "Files") else "s-github" to ("hub" to "GitHub"),
).filter { (id, _) ->
    when (id) {
        "s-devices" -> showDevices
        else -> true
    }
}

/** Pairing a PC is for waking robot apps on it. A local vault server cannot do that. */
private val showDevices get() = Features.ai && !Config.local

private val ROLE_ORDER = listOf("owner", "member", "robot", "default")

/** Permissions that only mean something with robots. */
private val ROBOT_PERMS = setOf("CHAT_DM_ROBOT", "ROBOTS_READ", "ROBOTS_TALK", "DELIVERIES_READ")

private fun rolesOf(policy: AccessPolicy): List<String> =
    (ROLE_ORDER.filter { it in policy.roles } + policy.roles.keys.filterNot { it in ROLE_ORDER }.sorted())
        .ifEmpty { ROLE_ORDER }
        .filter { Features.ai || it != "robot" }

private fun shownPerms(perms: List<String>) = if (Features.ai) perms else perms.filter { it !in ROBOT_PERMS }

/** True for a robot's entry while the AI module is off. It is not shown, and saving keeps it as it is. */
private fun hiddenRobot(policy: AccessPolicy, id: String, roles: List<String>?): Boolean {
    fun robot(r: List<String>?) = !r.isNullOrEmpty() && r.all { it.equals("robot", ignoreCase = true) }
    return !Features.ai && (robot(roles) || robot(policy.actors[id]))
}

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
    "ITEMS_COUNT_UNAPPROVED" to "Count unapproved items",
    "ITEMS_READ_UNAPPROVED" to "Read unapproved items",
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

private fun effectiveActorRoles(policy: AccessPolicy?, actorId: String, person: Person?): List<String> =
    policy?.actors?.get(actorId)?.takeIf { it.isNotEmpty() }
        ?: listOf(
            when {
                person?.agent == true -> person.role.takeIf { it.isNotBlank() && !it.equals(person.project, ignoreCase = true) } ?: "robot"
                person != null && person.role.isNotBlank() -> person.role
                else -> "default"
            },
        )

private fun actorDisplayLabel(id: String, person: Person?): String = when {
    person == null -> "@$id"
    person.name.equals(id, ignoreCase = true) -> "@$id"
    else -> "${person.name} (@$id)"
}

private data class ProjectAccessEdit(
    val project: ProjectInfo,
    val policy: AccessPolicy,
    val people: List<Person>,
    val isPrivate: Boolean,
    val onReload: () -> Unit,
)

/** Settings (mockup "settings"): people, access, projects, devices, GitHub, limits, spend guard. */
@Composable
fun SettingsScreen() {
    var current by remember { mutableStateOf("s-people") }
    var compactSection by remember { mutableStateOf<String?>(null) }
    var accessTick by remember { mutableStateOf(0) }
    var editingProjectAccess by remember { mutableStateOf<ProjectAccessEdit?>(null) }
    val clickLockUntil = remember { doubleArrayOf(0.0) }
    val access = useApi("/api/access", accessTick, ::parseAccessPolicy)

    DisposableEffect(showDevices, Config.local, compactSection) {
        val pageEl = document.querySelector(".page") as? org.w3c.dom.HTMLElement
        var raf = 0
        val updateActive = {
            if (Date.now() >= clickLockUntil[0]) {
                val ids = sections.map { it.first }
                val present = ids.mapNotNull { id -> document.getElementById(id)?.let { id to it } }
                if (present.isNotEmpty()) {
                    val containerTop = pageEl?.getBoundingClientRect()?.top ?: 0.0
                    val pageScrollable = pageEl != null && pageEl.scrollHeight > pageEl.clientHeight + 2
                    val docEl = document.documentElement
                    val winScrollable = !pageScrollable && docEl != null && docEl.scrollHeight > window.innerHeight + 2
                    val atBottom = when {
                        pageScrollable -> pageEl!!.scrollTop > 0 && pageEl.scrollTop + pageEl.clientHeight >= pageEl.scrollHeight - 8
                        winScrollable -> window.scrollY > 0 && window.scrollY + window.innerHeight >= docEl!!.scrollHeight - 8
                        else -> false
                    }
                    val active = if (atBottom) {
                        present.last().first
                    } else {
                        present.lastOrNull { (_, el) -> el.getBoundingClientRect().top <= containerTop + 96.0 }?.first
                            ?: present.first().first
                    }
                    if (active != current) current = active
                }
            }
        }
        val onScroll: (org.w3c.dom.events.Event) -> Unit = {
            if (raf == 0) {
                raf = window.requestAnimationFrame {
                    raf = 0
                    updateActive()
                }
            }
        }
        pageEl?.addEventListener("scroll", onScroll)
        window.addEventListener("scroll", onScroll)
        window.addEventListener("resize", onScroll)
        updateActive()
        onDispose {
            if (raf != 0) window.cancelAnimationFrame(raf)
            pageEl?.removeEventListener("scroll", onScroll)
            window.removeEventListener("scroll", onScroll)
            window.removeEventListener("resize", onScroll)
        }
    }

    @Composable
    fun renderSection(id: String) {
        when (id) {
            "s-people" -> People(access) { accessTick++ }
            "s-access" -> Access(access)
            "s-projects" -> Projects(access, onEditAccess = { editingProjectAccess = it }) { accessTick++ }
            "s-devices" -> if (showDevices) Devices()
            "s-apps" -> Apps()
            "s-files" -> if (Config.local) VaultFiles()
            "s-github" -> if (!Config.local) GitHub()
        }
    }

    if (Ui.compact()) {
        val openSec = compactSection?.let { cid -> sections.firstOrNull { it.first == cid } }
        if (openSec == null) {
            PageHead("Settings")
            E("nav", "snav-mobile", attrs = mapOf("aria-label" to "Settings pages")) {
                sections.forEach { (id, v) ->
                    E("button", "snav-row", attrs = mapOf("type" to "button"), onClick = { compactSection = id }) {
                        Icon(v.first)
                        E("span", "grow") { T(v.second) }
                        Icon("chevron_right")
                    }
                }
            }
        } else {
            E("div", "snav-head") {
                E("button", "ib", title = "Back to settings", attrs = mapOf("type" to "button", "aria-label" to "Back to settings"), onClick = { compactSection = null }) {
                    Icon("arrow_back")
                }
                E("h2") { T(openSec.second.second) }
            }
            E("div", "col", "gap:16px;min-width:0") {
                renderSection(openSec.first)
            }
        }
    } else {
        PageHead("Settings")
        E("div", "settings") {
            E("nav", "snav") {
                sections.forEach { (id, v) ->
                    E("a", href = "/settings", attrs = buildMap {
                        put("role", "tab"); put("aria-selected", (id == current).toString()); if (id == current) put("aria-current", "page")
                    }, onClick = {
                        current = id
                        clickLockUntil[0] = Date.now() + 600.0
                        document.getElementById(id)?.asDynamic()?.scrollIntoView(js("({behavior:'smooth', block:'start'})"))
                    }) { Icon(v.first); T(v.second) }
                }
            }
            E("div", "col", "gap:16px;min-width:0") {
                sections.forEach { (id, _) -> renderSection(id) }
            }
        }
    }
    editingProjectAccess?.let { req ->
        ProjectAccessDialog(req, onClose = { editingProjectAccess = null })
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
private fun People(access: Load<AccessPolicy>, onReload: () -> Unit) {
    val people = LocalPeople.current.filter { (k, p) -> k == p.id }.values.sortedWith(compareBy({ it.agent }, { it.role != "owner" }, { it.name }))
    val owner = (Session.state as? SessionState.Member)?.role == "owner"
    val policy = (access as? Load.Ready)?.value
    var savingActor by remember { mutableStateOf<String?>(null) }
    val knownIds = people.map { it.id }.toSet()
    val extraActors = if (policy != null && policy.canEdit) {
        policy.actors.keys.filterNot { it in knownIds || hiddenRobot(policy, it, null) }.sorted()
    } else emptyList()
    val rows: List<Pair<String, Person?>> = people.map { it.id to it } + extraActors.map { it to null }
    val orderedRoles = if (policy != null) rolesOf(policy) else ROLE_ORDER.filter { Features.ai || it != "robot" }

    Sec("s-people", "People", { if (owner && !Config.local) E("button", "btn", onClick = { addMember() }) { Icon("person_add"); T("Add member") } }) {
        if (rows.isEmpty()) {
            E("p", "mut small") { T("The people directory is empty.") }
        } else {
            E("div", "col", "gap:4px") {
                rows.forEach { (actorId, person) ->
                    val displayName = person?.name ?: actorId
                    val currentRoles = effectiveActorRoles(policy, actorId, person)
                    val busy = savingActor == actorId
                    E("div", "set") {
                        Avatar(actorId)
                        E("div", "l") {
                            E("b", if (person?.agent == true) "who bot" else "") { T(displayName) }
                            if (!displayName.equals(actorId, ignoreCase = true)) {
                                E("div", "sub") { T("@$actorId") }
                            }
                        }
                        if (policy != null && policy.canEdit) {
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
                        } else {
                            E("div", "row wrap", "gap:6px") {
                                currentRoles.forEach { r ->
                                    E("span", "pill ${roleTone(r)}".trim()) { T(roleLabel(r)) }
                                }
                            }
                        }
                    }
                }
            }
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

/** Shown wherever the backend can't answer: says so plainly, never fills in sample values. */
@Composable
private fun <T> Loaded(l: Load<T>, what: String, body: @Composable (T) -> Unit) {
    when (l) {
        is Load.Ready -> body(l.value)
        is Load.Loading -> E("p", "mut small") { T("Loading $what…") }
        is Load.Failed -> E("p", "mut small") { T(if (l.message == "demo") "Not available in the local preview." else "Couldn't load $what (${l.message}).") }
    }
}

@Composable
private fun Access(access: Load<AccessPolicy>) {
    Sec("s-access", "Access") {
        Loaded(access, "access policy") { policy ->
            val orderedRoles = rolesOf(policy)

            E("div", "lab") { T("Roles") }
            E("div", "grid", "grid-template-columns:repeat(auto-fit,minmax(min(200px,100%),1fr));gap:10px;margin-top:6px") {
                orderedRoles.forEach { roleName ->
                    val perms = shownPerms(policy.roles[roleName].orEmpty())
                    val isAdmin = "ADMIN" in perms
                    E("div", "card flat col", "gap:8px;padding:12px;border-radius:14px;background:var(--sc)") {
                        E("div", "row sp") {
                            E("span", "pill ${roleTone(roleName)}".trim()) { T(roleLabel(roleName)) }
                            E("span", "small mut") { T(if (isAdmin) "Full access" else "${perms.size} permissions") }
                        }
                        E("div", "row wrap", "gap:5px") {
                            if (isAdmin) {
                                E("span", "pill") { T("Workspace admin") }
                            } else if (perms.isEmpty()) {
                                E("span", "small mut") { T("No permissions") }
                            } else {
                                perms.forEach { code ->
                                    E("span", "pill") { T(permLabel(code)) }
                                }
                            }
                        }
                    }
                }
            }

            if (!policy.canEdit) {
                E("div", "set", "margin-top:12px") {
                    E("span", "av sys") { Icon("shield") }
                    E("div", "l") {
                        E("b") { T("Your access") }
                        E("div", "small mut") { T("${shownPerms(policy.permissions).size} permissions") }
                    }
                    E("span", "pill ${roleTone(policy.role)}".trim()) { T(roleLabel(policy.role)) }
                }
            }
        }
    }
}

@Composable
private fun ProjectAccessDialog(req: ProjectAccessEdit, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val project = req.project
    val policy = req.policy
    val people = req.people
    val saved = remember(req) {
        policy.projects[project.id] ?: policy.projects.entries
            .firstOrNull { it.key.equals(project.id, ignoreCase = true) }?.value.orEmpty()
    }
    val hidden = remember(req) { saved.filter { (id, roles) -> hiddenRobot(policy, id, roles) } }
    val existing = remember(req) { saved - hidden.keys }
    val roleKeys = remember(req) { rolesOf(policy) }
    val roleOptions = remember(req) { listOf("" to "No extra role") + roleKeys.map { it to roleLabel(it) } }
    val candidateIds = remember(req) {
        (people.filter { effectiveActorRoles(policy, it.id, it).none { r -> r.equals("owner", ignoreCase = true) } }.map { it.id } + existing.keys)
            .distinct()
            .sortedWith(compareBy({ id -> people.firstOrNull { it.id == id }?.agent == true }, { it.lowercase() }))
    }
    // Track per-member selected role ("") = no project-scoped role; untouched entries keep exact existing role list on save.
    var pickedRoles by remember(req) {
        mutableStateOf(
            candidateIds.associateWith { id -> existing[id]?.firstOrNull().orEmpty() },
        )
    }
    var touched by remember(req) { mutableStateOf(emptySet<String>()) }
    var busy by remember(req) { mutableStateOf(false) }
    var err by remember(req) { mutableStateOf<String?>(null) }

    fun save() {
        if (busy) return
        busy = true; err = null
        scope.launch {
            try {
                val nextEntry = linkedMapOf<String, List<String>>()
                for (id in candidateIds) {
                    val chosen = pickedRoles[id].orEmpty()
                    if (chosen.isNotEmpty()) {
                        val preserved = existing[id]
                        nextEntry[id] = if (id !in touched && preserved != null && preserved.isNotEmpty()) preserved else listOf(chosen)
                    }
                }
                val merged = nextEntry + hidden
                val nextProjects = policy.projects.toMutableMap()
                val existingKey = nextProjects.keys.firstOrNull { it.equals(project.id, ignoreCase = true) }
                if (existingKey != null && existingKey != project.id) nextProjects.remove(existingKey)
                if (merged.isEmpty()) nextProjects.remove(project.id) else nextProjects[project.id] = merged
                api("PUT", "/api/access", json("projects" to projectAccessMapToJs(nextProjects)))
                req.onReload()
                Ui.toast("Updated access for ${project.name}")
                onClose()
            } catch (e: Throwable) {
                err = e.message ?: "The server refused"
            } finally {
                busy = false
            }
        }
    }

    DisposableEffect(req) {
        val onKey: (org.w3c.dom.events.Event) -> Unit = { ev ->
            if ((ev as? org.w3c.dom.events.KeyboardEvent)?.key == "Escape" && !busy) {
                ev.preventDefault(); onClose()
            }
        }
        window.addEventListener("keydown", onKey)
        onDispose { window.removeEventListener("keydown", onKey) }
    }

    E("div", "itemscrim", onClick = { if (!busy) onClose() })
    E("div", "itemmodal dsdlg wakesetup", attrs = mapOf("role" to "dialog", "aria-modal" to "true", "aria-label" to "Access · ${project.name}")) {
        E("div", "imbar") {
            E("h3") { T("Access · ${project.name}") }
            E("button", "ib end", title = "Close", attrs = mapOf("aria-label" to "Close"), onClick = { if (!busy) onClose() }) { Icon("close") }
        }
        E("div", "imbody col") {
            E("p", "mut") {
                T(
                    if (req.isPrivate) {
                        "${project.name} is private. Only owners and the people or robots below given a role with project access can see it."
                    } else {
                        "${project.name} is public. Everyone whose workspace role can see public projects can already see it. Pick a role below only to give someone extra permissions on ${project.name}."
                    },
                )
            }
            if (candidateIds.isEmpty()) {
                E("p", "small mut") { T("No other members or robots yet.") }
            } else {
                ScrollHints("dlgchips", nav = false) {
                    E("div", "pa-list") {
                        candidateIds.forEach { id ->
                            val person = people.firstOrNull { it.id == id }
                            val label = actorDisplayLabel(id, person)
                            val role = pickedRoles[id].orEmpty()
                            E("div", "pa-row") {
                                Avatar(id, "xs")
                                E("span", "pa-who" + if (person?.agent == true) " who bot" else "", title = label) { T(label) }
                                PickField(role, roleOptions, "Role for $label") { nextRole ->
                                    pickedRoles = pickedRoles + (id to nextRole)
                                    touched = touched + id
                                }
                            }
                        }
                    }
                }
            }
            err?.let { E("div", "banner err", attrs = mapOf("role" to "alert")) { Icon("error"); E("span") { T(it) } } }
        }
        E("div", "dlgfoot") {
            E("button", "btn out", onClick = { if (!busy) onClose() }) { T("Cancel") }
            E("button", "btn" + if (busy) " dis" else "", attrs = if (busy) mapOf("disabled" to "") else emptyMap(), onClick = { save() }) {
                T(if (busy) "Working…" else "Save access")
            }
        }
    }
}

@Composable
private fun Projects(access: Load<AccessPolicy>, onEditAccess: (ProjectAccessEdit) -> Unit, onReload: () -> Unit) {
    val owner = (Session.state as? SessionState.Member)?.role == "owner"
    val people = LocalPeople.current.filter { (k, p) -> k == p.id }.values.sortedBy { it.name }
    val coords = if (Features.ai) useApi("/api/coordinators") { (it.coordinators as Array<dynamic>).map(::parseCoord) } else null
    var togglingProject by remember { mutableStateOf<String?>(null) }
    val policy = (access as? Load.Ready)?.value

    Sec("s-projects", "Projects", { if (owner) E("button", "btn", onClick = { newProjectDialog() }) { Icon("add"); T("New project") } }) {
        val list = Projects.list.filter { !it.hidden }
        if (list.isEmpty()) { E("p", "mut small") { T(if (owner) "No projects yet. Use New project above to create one." else "No projects yet.") }; return@Sec }
        E("div", "grid", "grid-template-columns:repeat(auto-fit,minmax(min(280px,100%),1fr));gap:12px") {
            list.forEach { p ->
                val isPrivate = p.private || (policy != null && p.id.lowercase() in policy.privateProjects)
                val projAccess = if (policy == null) emptyMap() else policy.projects.entries
                    .firstOrNull { it.key.equals(p.id, ignoreCase = true) }?.value.orEmpty()
                    .filterNot { (id, roles) -> hiddenRobot(policy, id, roles) }
                val busy = togglingProject == p.id
                val projCoords = (coords as? Load.Ready)?.value
                    ?.filter { it.project.equals(p.name, true) || it.project.equals(p.id, true) }
                    .orEmpty()
                E("div", "card flat r20 col", "gap:10px") {
                    E("div", "row") {
                        E("div", "grow") {
                            ProjectWordmark(p.name)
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
                        } else {
                            E("span", "pill") { Icon("visibility"); T("Public") }
                        }
                    }
                    if (owner) {
                        E("div", "row wrap", "gap:8px") {
                            E(
                                "button",
                                if (isPrivate) "btn sm tonal" else "btn sm out",
                                title = if (isPrivate) "Make ${p.name} visible to everyone whose role can read public projects" else "Restrict ${p.name} to owners and allowed members",
                                attrs = if (busy) mapOf("disabled" to "") else emptyMap(),
                                onClick = {
                                    if (busy) return@E
                                    val targetPrivate = !isPrivate
                                    val title = if (targetPrivate) "Make ${p.name} private?" else "Make ${p.name} public?"
                                    val body = if (targetPrivate) {
                                        val ownerNames = people
                                            .filter { effectiveActorRoles(policy, it.id, it).any { r -> r.equals("owner", ignoreCase = true) } }
                                            .map { actorDisplayLabel(it.id, it) }
                                        val grantedNames = projAccess.entries
                                            .filter { (_, roles) ->
                                                roles.any { r ->
                                                    val perms = policy?.roles?.get(r).orEmpty()
                                                    "PROJECTS_READ" in perms || "ADMIN" in perms
                                                }
                                            }
                                            .map { (id, _) -> actorDisplayLabel(id, people.firstOrNull { it.id == id }) }
                                        val robotNames = projCoords.map { "@${it.id}" }
                                        val keepers = (ownerNames + grantedNames + robotNames).distinct()
                                        if (keepers.isEmpty()) {
                                            "Only owners and people explicitly granted access will be able to see ${p.name}."
                                        } else {
                                            "Only owners, granted members, and ${p.name}'s own robots will see ${p.name}. Keeping access: ${keepers.joinToString(", ")}."
                                        }
                                    } else {
                                        "Everyone in the workspace whose role can see public projects will be able to see ${p.name}."
                                    }
                                    Dlg.confirm(
                                        title = title,
                                        body = body,
                                        ok = if (targetPrivate) "Make private" else "Make public",
                                        danger = false,
                                    ) {
                                        togglingProject = p.id
                                        try {
                                            api("PATCH", "/api/projects/${p.id}", json("private" to targetPrivate))
                                            Projects.reload()
                                            onReload()
                                            Ui.toast(if (targetPrivate) "${p.name} is now private" else "${p.name} is now public")
                                        } finally {
                                            togglingProject = null
                                        }
                                    }
                                },
                            ) {
                                Icon(if (isPrivate) "visibility" else "lock")
                                T(if (isPrivate) "Make public" else "Make private")
                            }
                            if (policy != null && policy.canEdit) {
                                E(
                                    "button",
                                    "btn sm tonal",
                                    title = "Manage per-project access",
                                    onClick = { onEditAccess(ProjectAccessEdit(p, policy, people, isPrivate, onReload)) },
                                ) {
                                    Icon("group")
                                    T("Access")
                                }
                            }
                            E(
                                "button",
                                "btn sm out",
                                title = "Edit custom project properties",
                                onClick = { editProjectCustomFieldsDialog(p) { onReload() } },
                            ) {
                                Icon("link")
                                T("Properties")
                            }
                        }
                    }
                    if (p.customFields.isNotEmpty()) {
                        E("div", "lab") { T("Custom properties") }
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
                    if (coords != null) E("div", "lab") { T("Coordinators") }
                    if (coords != null) Loaded(coords, "coordinators") { cs ->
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
        E("button", "btn", title = "Pair the dittoSPACE companion on this computer", onClick = { connectThisPc() }) { Icon("computer"); T("Connect this PC") }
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

/** A local vault has no GitHub apps or webhooks. Its files can be changed by other programs, though. */
@Composable
private fun VaultFiles() {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    Sec("s-files", "Files", {
        E("button", "btn sm tonal", onClick = {
            if (busy) return@E
            busy = true
            scope.launch {
                try {
                    api("POST", "/api/github/resync", json())
                    Projects.reload()
                    Ui.toast("Projects and items reloaded")
                } catch (e: Throwable) {
                    Ui.toast("Not reloaded: ${e.message}")
                } finally {
                    busy = false
                }
            }
        }) { Icon("sync"); T(if (busy) "Reloading…" else "Reload") }
    }) {
        E("p", "small mut") { T("Your projects and items are files in your vault. Reload after you change them in another program.") }
    }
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

/** Settings › Apps: each app a coordinator runs in, with its real state and a one-click Connect. */
@Composable
private fun Apps() {
    Sec("s-apps", "Apps") {
        SourcesSettings()
        if (Features.ai) ConnectedApps()
    }
    WakeSetupDialog { RuntimeRefresh.now() }
    NewSecretDialog()
}

@Composable
private fun ConnectedApps() {
    val rts = useApi("/api/runtimes", RuntimeRefresh.tick) { (it.runtimes as Array<dynamic>).map(::parseRuntime) }
    E("div", "sechead", "margin-top:20px") {
        E("div", "lab") { T("Connected apps") }
        if (!Config.local) E("button", "btn sm txt", title = "Connect every app on your paired PCs", onClick = { connectApps() }) { Icon("link"); T("Connect all") }
    }
    if (Config.local) E("div", "set") {
        E("div", "l") { E("b") { T("Add an app") }; E("div") { T("Add this MCP server to the app, then sign in from there.") } }
        CopyLine(Config.backendOrigin.trimEnd('/') + "/mcp")
    }
    val list = (rts as? Load.Ready)?.value
    if (list == null) { E("p", "mut") { T(if (rts is Load.Loading) "Loading apps…" else "Apps show here once the backend is reachable.") }; return }
    if (list.isEmpty()) { E("p", "mut") { T("No apps yet.") }; return }
    list.forEach { r ->
        val (tone, label) = useShown(r.state, r.lastSeen)
        val cloud = r.kind == "claude"
        E("div", "set") {
            E("span", "av sys") { Icon(if (cloud) "cloud" else "computer"); E("i", "st $tone") }
            E("div", "l") { E("b") { T(r.label) }; E("div") { T(if (cloud) "Cloud · signs in with MCP" else "On ${r.device ?: "your PC"}") } }
            E("span", "pill $tone") { T(label) }
            if (cloud && !Config.local && r.state != "connected") E("button", "btn sm", title = "Add dittoSPACE to claude.ai for ${r.label}", onClick = { connectClaudeCloud(r.id) }) { Icon("cloud"); T("Connect Claude (cloud)") }
            if (!Config.local && r.state != "connected") E("button", "btn sm tonal", title = "Connect ${r.label} to dittoSPACE", onClick = { connectApps(label = r.label) }) { T(if (cloud) "Connect Claude Code" else "Connect") }
        }
        if (!Config.local) SignInHow(r)
    }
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
 * The owner confirms there, claude.ai opens dittoSPACE's Approve page, and the card turns Connected on its own.
 */
fun connectClaudeCloud(runtimeId: String) {
    val enc = js("encodeURIComponent")
    val mcp = Config.backendOrigin.trimEnd('/') + "/mcp/" + runtimeId
    val url = "https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=" + enc("dittospace") + "&connectorUrl=" + enc(mcp)
    window.open(url, "_blank", "noopener,noreferrer")
    RuntimeRefresh.burst()
    Ui.toast("Opened claude.ai with dittoSPACE filled in: press Add, then Approve.")
}
