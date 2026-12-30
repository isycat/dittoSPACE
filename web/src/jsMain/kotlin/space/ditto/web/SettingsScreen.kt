package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.ProjectTagChip
import space.ditto.web.ui.ScrollHints
import space.ditto.web.ui.T
import space.ditto.web.ui.openMenu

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
    "s-people" to ("group" to "People"),
    "s-roles" to ("key" to "Roles"),
    "s-projects" to ("folder" to "Projects"),
    "s-devices" to ("computer" to "Devices"),
    "s-apps" to ("apps" to "Apps"),
    if (Config.local) "s-files" to ("folder" to "Files") else "s-github" to ("hub" to "GitHub"),
).filter { (id, _) ->
    when (id) {
        "s-devices" -> showDevices
        else -> true
    }
}

/** Pairing a PC is for waking robot apps on it. A local vault server cannot do that. */
private val showDevices get() = Features.ai && !Config.local

private val ROLE_ORDER = listOf("owner", "contributor", "visitor", "robot", "dittospace assistant", "default")
private val SYSTEM_ROLES = setOf("owner", "default")
private val AI_ROLES = setOf("robot", "dittospace assistant")

/** Permissions that only mean something with robots. */
private val ROBOT_PERMS = setOf(
    "CHAT_DM_ROBOT",
    "ROBOTS_READ",
    "ROBOTS_TALK",
    "ROBOTS_MANAGE",
    "ROBOTS_WAKE_WRITE",
    "APPS_APPROVE",
    "LAWBOOK_WRITE",
    "DELIVERIES_READ",
)

private fun rolesOf(roles: Map<String, List<String>>): List<String> =
    (ROLE_ORDER.filter { it in roles } + roles.keys.filterNot { it in ROLE_ORDER }.sorted())
        .ifEmpty { ROLE_ORDER }
        .filter { Features.ai || it.lowercase() !in AI_ROLES }

private fun rolesOf(policy: AccessPolicy): List<String> = rolesOf(policy.roles)

private fun shownPerms(perms: List<String>) = if (Features.ai) perms else perms.filter { it !in ROBOT_PERMS }

/** True for a robot's entry while the AI module is off. It is not shown, and saving keeps it as it is. */
private fun hiddenRobot(policy: AccessPolicy, id: String, roles: List<String>?): Boolean {
    fun robot(r: List<String>?) = !r.isNullOrEmpty() && r.all { it.equals("robot", ignoreCase = true) }
    return !Features.ai && (robot(roles) || robot(policy.actors[id]))
}

private val PERM_LABELS = mapOf(
    "OVERVIEW_READ" to "Overview",
    "PROJECTS_READ" to "Projects",
    "PROJECTS_WRITE" to "Create & edit projects",
    "PROJECTS_VISIBILITY" to "Project visibility",
    "PROJECTS_DELETE" to "Delete projects",
    "PROJECT_ICON_WRITE" to "Change project icon",
    "BACKLOG_READ" to "Backlog",
    "ITEMS_CREATE" to "Create items",
    "ITEMS_CREATE_APPROVED" to "Trusted: items need no approval",
    "ITEMS_APPROVE" to "Approve items",
    "ITEMS_COUNT_UNAPPROVED" to "Count unapproved items",
    "ITEMS_READ_UNAPPROVED" to "Read unapproved items",
    "ITEMS_WRITE" to "Edit items",
    "ITEMS_DELETE" to "Delete items",
    "ITEMS_PREFIX_WRITE" to "Change item prefix",
    "ROADMAP_WRITE" to "Edit roadmap",
    "WIKI_READ_PUBLIC" to "Public wiki",
    "WIKI_READ_PRIVATE" to "Private wiki",
    "WIKI_WRITE" to "Edit wiki",
    "WIKI_MOVE" to "Move wiki pages",
    "WIKI_DELETE" to "Delete wiki pages",
    "CHANNELS_READ_PUBLIC" to "Public chat",
    "CHANNELS_POST_PUBLIC" to "Post chat",
    "CHANNELS_POST_PRIVATE" to "Post in private chats",
    "CHANNELS_CREATE_PUBLIC" to "Create public channels",
    "CHANNELS_CREATE_PRIVATE" to "Private channels",
    "CHANNELS_TOPIC_WRITE" to "Change channel topic",
    "CHANNELS_PIN" to "Pin messages",
    "CHANNELS_DELETE" to "Delete channels",
    "CHANNELS_OWNERS_WRITE" to "Change any channel's owners",
    "MESSAGES_DELETE_OTHERS" to "Delete others' messages",
    "REACTIONS_WRITE" to "React with emoji",
    "ANNOUNCEMENTS_SEND" to "Send announcements",
    "SUBSCRIPTIONS_MANAGE" to "Follow releases",
    "SOURCES_WRITE" to "Manage release sources",
    "CHAT_DM_HUMAN" to "DM people",
    "CHAT_DM_ROBOT" to "DM coordinators",
    "ROBOTS_READ" to "View coordinators",
    "ROBOTS_TALK" to "Talk to coordinators",
    "ROBOTS_MANAGE" to "Manage robots",
    "ROBOTS_WAKE_WRITE" to "Set robot wake tasks",
    "LAWBOOK_WRITE" to "Edit lawbook",
    "DELIVERIES_READ" to "Deliveries",
    "APPS_APPROVE" to "Approve connected apps",
    "GITHUB_ADMIN" to "GitHub setup & resync",
    "MEMBERS_WRITE" to "Add & edit people",
    "MEMBERS_REMOVE" to "Remove people",
    "ACCESS_WRITE" to "Change roles & access",
    "ADMIN" to "Admin",
)

private fun permLabel(code: String): String =
    PERM_LABELS[code] ?: code.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }

private fun roleLabel(role: String): String = role.replaceFirstChar { it.uppercase() }

private fun isOwnerRole(policy: AccessPolicy?, role: String): Boolean =
    role.equals("owner", ignoreCase = true) ||
        (policy != null && "ADMIN" in policy.roles[role].orEmpty())

private fun stringMapToJs(map: Map<String, String>): dynamic {
    val o = js("({})")
    map.forEach { (k, v) -> o[k] = v }
    return o
}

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

private data class UndoNotice(
    val id: Int,
    val message: String,
    val onUndo: suspend () -> Unit,
)

private data class PersonRow(
    val actorId: String,
    val person: Person?,
    val displayName: String,
    val effectiveRoles: List<String>,
    val primaryRole: String,
    val isOwner: Boolean,
    val isBot: Boolean,
)

@Composable
private fun SettingsSearchField(
    query: String,
    placeholder: String,
    ariaLabel: String,
    onChange: (String) -> Unit,
) {
    E("div", "inp set-search") {
        Icon("search")
        Input(InputType.Search) {
            value(query)
            attr("placeholder", placeholder)
            attr("aria-label", ariaLabel)
            attr("autocomplete", "off")
            onInput { onChange(it.value) }
            onKeyDown { e ->
                if (e.key == "Escape" && query.isNotEmpty()) {
                    e.preventDefault()
                    e.stopPropagation()
                    onChange("")
                }
            }
        }
        if (query.isNotEmpty()) {
            E(
                "button",
                "set-search-x",
                title = "Clear search",
                attrs = mapOf("type" to "button", "aria-label" to "Clear search"),
                onClick = { onChange("") },
            ) { Icon("close") }
        }
    }
}

@Composable
private fun SettingsPick(
    value: String,
    displayText: String,
    options: List<Pair<String, String>>,
    ariaLabel: String,
    cls: String = "",
    disabled: Boolean = false,
    title: String? = null,
    onPick: (String) -> Unit,
) {
    if (disabled && title != null) {
        E("span", "set-pick-wrap" + if (cls.isNotEmpty()) " $cls" else "", title = title) {
            Button({
                classes("inp", "pick", "set-pick")
                cls.split(' ').filter { it.isNotEmpty() }.forEach { classes(it) }
                attr("type", "button")
                attr("disabled", "")
                attr("aria-disabled", "true")
                attr("aria-label", ariaLabel)
                attr("title", title)
            }) {
                E("span", "grow ell") { T(displayText) }
                E("span", "end") { Icon("expand_more", "s") }
            }
        }
    } else {
        Button({
            classes("inp", "pick", "set-pick")
            cls.split(' ').filter { it.isNotEmpty() }.forEach { classes(it) }
            attr("type", "button")
            attr("aria-haspopup", "menu")
            attr("aria-label", ariaLabel)
            title?.let { attr("title", it) }
            if (disabled) {
                attr("disabled", "")
                attr("aria-disabled", "true")
            }
            onClick { e ->
                if (disabled) return@onClick
                e.preventDefault()
                e.stopPropagation()
                openMenu(
                    e.nativeEvent,
                    options.map { (k, text) ->
                        MenuItem("", text, checked = k.equals(value, ignoreCase = true)) { onPick(k) }
                    },
                    wide = true,
                )
            }
        }) {
            E("span", "grow ell") { T(displayText) }
            E("span", "end") { Icon("expand_more", "s") }
        }
    }
}

/** Settings: people, roles, projects, devices, apps, and GitHub (or local files). */
@Composable
fun SettingsScreen() {
    var current by remember { mutableStateOf("s-people") }
    var compactSection by remember { mutableStateOf<String?>(null) }
    var accessTick by remember { mutableStateOf(0) }
    var undoNotice by remember { mutableStateOf<UndoNotice?>(null) }
    var undoSeq by remember { mutableStateOf(0) }
    var undoing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val clickLockUntil = remember { doubleArrayOf(0.0) }
    val access = useApi("/api/access", accessTick, ::parseAccessPolicy)

    fun showUndo(message: String, onUndo: suspend () -> Unit) {
        undoSeq++
        undoNotice = UndoNotice(undoSeq, message, onUndo)
    }

    DisposableEffect(undoNotice?.id) {
        val id = undoNotice?.id ?: return@DisposableEffect onDispose { }
        val timer = window.setTimeout({
            if (undoNotice?.id == id && !undoing) undoNotice = null
        }, 6000)
        onDispose { window.clearTimeout(timer) }
    }

    DisposableEffect(showDevices, Config.local, compactSection) {
        val pageEl = document.querySelector(".page") as? HTMLElement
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
                        pageScrollable -> pageEl.scrollTop > 0 && pageEl.scrollTop + pageEl.clientHeight >= pageEl.scrollHeight - 8
                        winScrollable -> window.scrollY > 0 && window.scrollY + window.innerHeight >= docEl.scrollHeight - 8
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
        val onScroll: (Event) -> Unit = {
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
            "s-people" -> People(access, onReload = { accessTick++; Permissions.invalidate() }, onUndo = { msg, undo -> showUndo(msg, undo) })
            "s-roles" -> Roles(access, onReload = { accessTick++; Permissions.invalidate() }, onUndo = { msg, undo -> showUndo(msg, undo) })
            "s-projects" -> Projects(access, onReload = { accessTick++; Permissions.invalidate() }, onUndo = { msg, undo -> showUndo(msg, undo) })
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
            E("div", "col snav-compact-body", "gap:16px;min-width:0") {
                renderSection(openSec.first)
            }
        }
    } else {
        E("div", "settings") {
            E("div", "snav-dock") {
                E("nav", "snav", attrs = mapOf("aria-label" to "Settings sections")) {
                    sections.forEach { (id, v) ->
                        E("a", href = "/settings", attrs = buildMap {
                            put("role", "tab")
                            put("aria-selected", (id == current).toString())
                            if (id == current) put("aria-current", "page")
                        }, onClick = {
                            current = id
                            clickLockUntil[0] = Date.now() + 600.0
                            document.getElementById(id)?.asDynamic()?.scrollIntoView(js("({behavior:'smooth', block:'start'})"))
                        }) {
                            Icon(v.first)
                            E("span", "ell") { T(v.second) }
                        }
                    }
                }
            }
            E("div", "set-main") {
                E("div", "set-col") {
                    sections.forEach { (id, _) -> renderSection(id) }
                }
            }
        }
    }

    val notice = undoNotice
    if (notice != null) {
        E("div", "snack on undo-snack", attrs = mapOf("role" to "status", "aria-live" to "polite")) {
            E("span", "undo-msg") { T(notice.message) }
            E(
                "button",
                "undo-btn",
                attrs = buildMap {
                    put("type", "button")
                    if (undoing) put("disabled", "")
                },
                onClick = {
                    if (undoing) return@E
                    undoing = true
                    scope.launch {
                        try {
                            notice.onUndo()
                            if (undoNotice?.id == notice.id) undoNotice = null
                        } catch (e: Throwable) {
                            Ui.toast("Could not undo: ${e.message}")
                        } finally {
                            undoing = false
                        }
                    }
                },
            ) { T(if (undoing) "Undoing…" else "Undo") }
        }
    }
}

@Composable
private fun Sec(id: String, title: String, actions: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    E("section", "set-sec", attrs = mapOf("id" to id)) {
        E("div", "set-sh") {
            E("h2") { T(title) }
            actions()
        }
        E("div", "card") {
            content()
        }
    }
}

@Composable
private fun People(
    access: Load<AccessPolicy>,
    onReload: () -> Unit,
    onUndo: (String, suspend () -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val people = LocalPeople.current.filter { (k, p) -> k == p.id }.values.toList()
    val canAddMember = !Config.local && Permissions.can("MEMBERS_WRITE")
    val peopleChanged = { PeopleChanges.rev++; onReload() }
    var opening by remember { mutableStateOf<String?>(null) }
    val policy = (access as? Load.Ready)?.value
    val canEditAccess = policy != null && policy.canEdit
    var query by remember { mutableStateOf("") }
    var savingActors by remember { mutableStateOf(emptySet<String>()) }
    var optimisticRoles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(policy) { optimisticRoles = optimisticRoles.filterKeys { it in savingActors } }

    val knownIds = people.map { it.id }.toSet()
    val extraActors = if (canEditAccess) {
        policy.actors.keys.filterNot { it in knownIds || hiddenRobot(policy, it, null) }
    } else emptyList()

    val combined: List<Pair<String, Person?>> = people.map { it.id to it } + extraActors.map { it to null }
    val allRows = combined
        .filterNot { (id, p) -> policy != null && hiddenRobot(policy, id, p?.let { listOf(it.role) }) }
        .map { (actorId, person) ->
            val effRoles = optimisticRoles[actorId]?.let { listOf(it) } ?: effectiveActorRoles(policy, actorId, person)
            val primary = effRoles.firstOrNull() ?: "default"
            val isOwn = effRoles.any { isOwnerRole(policy, it) }
            val isBot = person?.agent == true || (person == null && effRoles.all { it.equals("robot", ignoreCase = true) })
            val displayName = person?.name?.ifBlank { null } ?: actorId
            PersonRow(actorId, person, displayName, effRoles, primary, isOwn, isBot)
        }
        .sortedWith(
            compareBy<PersonRow>(
                { if (it.isOwner) 0 else if (!it.isBot) 1 else 2 },
                { it.displayName.lowercase() },
                { it.actorId.lowercase() },
            ),
        )

    val ownerCount = allRows.count { it.isOwner }
    val q = query.trim().lowercase()
    val filtered = if (q.isEmpty()) allRows else allRows.filter { row ->
        row.displayName.lowercase().contains(q) ||
            row.actorId.lowercase().contains(q) ||
            row.effectiveRoles.any { r -> r.lowercase().contains(q) || roleLabel(r).lowercase().contains(q) }
    }
    val orderedRoles = if (policy != null) rolesOf(policy) else ROLE_ORDER.filter { Features.ai || it != "robot" }
    val roleOptions = orderedRoles.map { it to roleLabel(it) }

    E("section", "set-sec", attrs = mapOf("id" to "s-people")) {
        E("div", "set-sh") {
            E("h2") { T("People") }
            SettingsSearchField(query, "Find by name or role", "Find people by name or role") { query = it }
        }
        when {
            allRows.isEmpty() -> E("p", "mut small") { T("The people directory is empty.") }
            filtered.isEmpty() -> E("div", "set-empty") {
                E("span") { T("No one matches") }
                E("button", "btn tonal", attrs = mapOf("type" to "button"), onClick = { query = "" }) { T("Clear") }
            }
            else -> ScrollHints("set-people-scroll", nav = false) {
                E("div", "set-list") {
                    filtered.forEach { row ->
                        val busy = row.actorId in savingActors
                        val lastOwner = row.isOwner && ownerCount <= 1
                        val person = row.person
                        E("div", "set-piece") {
                            E("div", "set-row") {
                                Avatar(row.actorId, "xs")
                                E("span", "set-name") {
                                    E("span", "set-name-main") { T(row.displayName) }
                                    if (!row.displayName.equals(row.actorId, ignoreCase = true)) {
                                        E("span", "set-handle") { T("@${row.actorId}") }
                                    }
                                }
                                if (person?.canEdit == true) {
                                    E(
                                        "button",
                                        "set-ib",
                                        title = "Edit ${row.displayName}",
                                        attrs = buildMap {
                                            put("type", "button")
                                            put("aria-label", "Edit ${row.displayName}")
                                            put("aria-haspopup", "dialog")
                                            put("data-opens-dialog", "")
                                            if (opening == row.actorId) put("disabled", "")
                                        },
                                        onClick = {
                                            if (opening != null) return@E
                                            opening = row.actorId
                                            scope.launch {
                                                try {
                                                    editMember(row.actorId, peopleChanged)
                                                } catch (e: Throwable) {
                                                    Ui.toast("Could not open ${row.displayName}: ${e.message}")
                                                } finally {
                                                    opening = null
                                                }
                                            }
                                        },
                                    ) { Icon("edit") }
                                }
                                if (person?.canRemove == true) {
                                    E(
                                        "button",
                                        "set-ib",
                                        title = "Remove ${row.displayName}",
                                        attrs = mapOf(
                                            "type" to "button", "aria-label" to "Remove ${row.displayName}",
                                            "aria-haspopup" to "dialog", "data-opens-dialog" to "",
                                        ),
                                        onClick = { removeMember(row.actorId, row.displayName, peopleChanged, onUndo) },
                                    ) { Icon("person_remove") }
                                }
                                if (canEditAccess) {
                                    SettingsPick(
                                        value = row.primaryRole,
                                        displayText = roleLabel(row.primaryRole),
                                        options = roleOptions,
                                        ariaLabel = "Role for ${row.displayName}",
                                        cls = "role",
                                        disabled = busy || lastOwner,
                                        title = if (lastOwner) "The last owner can't be changed. Make someone else an owner first." else null,
                                    ) { nextRole ->
                                        if (busy || nextRole.equals(row.primaryRole, ignoreCase = true)) return@SettingsPick
                                        if (lastOwner && !isOwnerRole(policy, nextRole)) return@SettingsPick
                                        savingActors = savingActors + row.actorId
                                        optimisticRoles = optimisticRoles + (row.actorId to nextRole)
                                        scope.launch {
                                            try {
                                                // Only this person's: the others may have changed since the page read them.
                                                api("PUT", "/api/access", json("set_actors" to stringListMapToJs(mapOf(row.actorId to listOf(nextRole)))))
                                                onReload()
                                                Ui.toast("${row.displayName} role set to ${roleLabel(nextRole)}")
                                            } catch (e: Throwable) {
                                                optimisticRoles = optimisticRoles - row.actorId
                                                Ui.toast("Could not update role: ${e.message}")
                                            } finally {
                                                savingActors = savingActors - row.actorId
                                            }
                                        }
                                    }
                                } else {
                                    E("span", "set-val") { T(row.effectiveRoles.joinToString(", ") { roleLabel(it) }) }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (!Config.local && Permissions.can("MEMBERS_REMOVE")) RemovedPeople(PeopleChanges.rev, peopleChanged)
        if (canAddMember) {
            E("p", "small mut", "margin:8px 0 0") {
                T("Members and personal sign-in details are kept in runtime storage, never committed to the workspace repo.")
            }
            E("div", "set-act") {
                E("button", "btn tonal", attrs = mapOf("type" to "button"), onClick = { addMember(peopleChanged) }) {
                    Icon("person_add")
                    T("Add member")
                }
            }
        }
    }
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
private fun Roles(
    access: Load<AccessPolicy>,
    onReload: () -> Unit,
    onUndo: (String, suspend () -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val policy = (access as? Load.Ready)?.value
    var expandedRole by remember { mutableStateOf<String?>(null) }
    var optimisticRoles by remember { mutableStateOf<Map<String, List<String>>?>(null) }
    var saving by remember { mutableStateOf(false) }
    val latestRoles = remember { arrayOf<Map<String, List<String>>>(emptyMap()) }
    LaunchedEffect(policy) { optimisticRoles = null }

    E("section", "set-sec", attrs = mapOf("id" to "s-roles")) {
        E("div", "set-sh") {
            E("h2") { T("Roles") }
        }
        Loaded(access, "roles") { pol ->
            val rolesMap = optimisticRoles ?: pol.roles
            latestRoles[0] = rolesMap
            val orderedRoles = rolesOf(rolesMap)
            val knownOrder = PERM_LABELS.keys.toList()
            val rawPerms = pol.allPermissions.ifEmpty { knownOrder }
            val allPerms = shownPerms(
                knownOrder.filter { it in rawPerms } + rawPerms.filterNot { it in knownOrder }.sorted(),
            )

            fun saveRoles(
                nextRoles: Map<String, List<String>>,
                onSuccess: () -> Unit = {},
                errorPrefix: String = "Could not update roles",
            ) {
                val prevOpt = optimisticRoles
                saving = true
                optimisticRoles = nextRoles
                scope.launch {
                    try {
                        api("PUT", "/api/access", json("roles" to stringListMapToJs(nextRoles)))
                        onReload()
                        onSuccess()
                    } catch (e: Throwable) {
                        optimisticRoles = prevOpt
                        Ui.toast("$errorPrefix: ${e.message}")
                    } finally {
                        saving = false
                    }
                }
            }

            E("div", "set-list") {
                orderedRoles.forEach { roleName ->
                    val rawRolePerms = rolesMap[roleName].orEmpty()
                    val perms = shownPerms(rawRolePerms)
                    val isOwnerRole = roleName.equals("owner", ignoreCase = true)
                    val isAdmin = "ADMIN" in rawRolePerms || isOwnerRole
                    val summary = when {
                        isAdmin -> "Everything"
                        perms.size == 1 -> "1 permission"
                        else -> "${perms.size} permissions"
                    }
                    val canEditThisRole = pol.canEdit && !isOwnerRole
                    val expanded = canEditThisRole && expandedRole == roleName
                    E("div", "set-piece") {
                        if (canEditThisRole && !expanded) {
                            Button({
                                classes("set-role-card")
                                attr("type", "button")
                                attr("aria-expanded", "false")
                                onClick { expandedRole = roleName }
                            }) {
                                E("div", "set-row") {
                                    E("span", "set-name") {
                                        E("span", "set-name-main") { T(roleLabel(roleName)) }
                                    }
                                    E("span", "set-val") { T(summary) }
                                }
                                E("div", "set-role-perms") {
                                    T(
                                        when {
                                            isAdmin -> "Workspace admin"
                                            perms.isEmpty() -> "No permissions"
                                            else -> perms.joinToString(" · ") { permLabel(it) }
                                        },
                                    )
                                }
                            }
                        } else if (canEditThisRole && expanded) {
                            Button({
                                classes("set-row", "set-proj-head")
                                attr("type", "button")
                                attr("aria-expanded", "true")
                                onClick { expandedRole = null }
                            }) {
                                E("span", "set-name") {
                                    E("span", "set-name-main") { T(roleLabel(roleName)) }
                                }
                                E("span", "set-val") { T(summary) }
                            }
                            E("div", "set-role-body") {
                                E("div", "set-perm-grid") {
                                    allPerms.forEach { perm ->
                                        val has = perm in rawRolePerms
                                        Button({
                                            classes("chip", "set-perm-chip")
                                            attr("type", "button")
                                            attr("aria-pressed", has.toString())
                                            if (saving) attr("disabled", "")
                                            onClick {
                                                if (saving) return@onClick
                                                val cur = latestRoles[0][roleName].orEmpty()
                                                val nextPerms = if (perm in cur) cur - perm else (cur + perm).distinct()
                                                val nextRoles = latestRoles[0].toMutableMap().apply { put(roleName, nextPerms) }
                                                saveRoles(nextRoles, errorPrefix = "Could not update ${roleLabel(roleName)}")
                                            }
                                        }) {
                                            if (has) Icon("check")
                                            T(permLabel(perm))
                                        }
                                    }
                                }
                                if (roleName.lowercase() !in SYSTEM_ROLES) {
                                    E("div", "set-role-foot") {
                                        Button({
                                            classes("btn", "dng")
                                            attr("type", "button")
                                            if (saving) attr("disabled", "")
                                            onClick {
                                                if (saving) return@onClick
                                                val removedPerms = latestRoles[0][roleName].orEmpty()
                                                Dlg.confirm(
                                                    title = "Delete ${roleLabel(roleName)}?",
                                                    body = "Removes this role from workspace access rules. Anyone still assigned only to it falls back to Default permissions.",
                                                    ok = "Delete role",
                                                    danger = true,
                                                ) {
                                                    val nextRoles = latestRoles[0] - roleName
                                                    api("PUT", "/api/access", json("roles" to stringListMapToJs(nextRoles)))
                                                    optimisticRoles = nextRoles
                                                    if (expandedRole == roleName) expandedRole = null
                                                    onReload()
                                                    onUndo("Deleted role ${roleLabel(roleName)}") {
                                                        val restored = latestRoles[0] + (roleName to removedPerms)
                                                        api("PUT", "/api/access", json("roles" to stringListMapToJs(restored)))
                                                        optimisticRoles = restored
                                                        onReload()
                                                        Ui.toast("Restored role ${roleLabel(roleName)}")
                                                    }
                                                }
                                            }
                                        }) {
                                            Icon("delete")
                                            T("Delete role")
                                        }
                                    }
                                }
                            }
                        } else {
                            E("div", "set-row") {
                                E("span", "set-name") {
                                    E("span", "set-name-main") { T(roleLabel(roleName)) }
                                }
                                E("span", "set-val") { T(summary) }
                            }
                            E("div", "set-role-perms") {
                                T(
                                    when {
                                        isAdmin -> "Workspace admin"
                                        perms.isEmpty() -> "No permissions"
                                        else -> perms.joinToString(" · ") { permLabel(it) }
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (pol.canEdit) {
                E("div", "set-act") {
                    E(
                        "button",
                        "btn tonal",
                        attrs = mapOf("type" to "button"),
                        onClick = {
                            Dlg.form(
                                title = "New role",
                                fields = listOf(
                                    Dlg.Field("name", "Role name", placeholder = "e.g. triage or dittospace assistant"),
                                ),
                                ok = "Create",
                                okIcon = "add",
                            ) { vals ->
                                val rawName = vals["name"].orEmpty().trim()
                                val cleanName = rawName.replace(Regex("[:\\[\\],#]"), "").trim()
                                if (cleanName.isEmpty()) throw Exception("Enter a valid role name.")
                                val cur = latestRoles[0]
                                if (cur.keys.any { it.equals(cleanName, ignoreCase = true) }) {
                                    throw Exception("A role named \"$cleanName\" already exists.")
                                }
                                val nextRoles = cur + (cleanName to emptyList())
                                api("PUT", "/api/access", json("roles" to stringListMapToJs(nextRoles)))
                                optimisticRoles = nextRoles
                                expandedRole = cleanName
                                onReload()
                                Ui.toast("Created role ${roleLabel(cleanName)}")
                            }
                        },
                    ) {
                        Icon("add")
                        T("New role")
                    }
                }
            } else {
                val mine = shownPerms(pol.permissions)
                val countTxt = if (mine.size == 1) "1 permission" else "${mine.size} permissions"
                E("div", "set-role-note") {
                    T("Your role: ${roleLabel(pol.role)} ($countTxt)")
                }
            }
        }
    }
}

@Composable
private fun ProjectNameRow(
    projectId: String,
    savedValue: String,
    editable: Boolean,
    busy: Boolean,
    onSave: (String, () -> Unit) -> Unit,
) {
    var draft by remember(projectId, savedValue) { mutableStateOf(savedValue) }
    var err by remember(projectId, savedValue) { mutableStateOf<String?>(null) }
    val cancelled = remember(projectId) { booleanArrayOf(false) }

    fun commit(): Boolean {
        val trimmed = draft.trim()
        if (trimmed.isEmpty()) {
            err = "Project name cannot be empty."
            return false
        }
        err = null
        if (trimmed == savedValue) {
            if (draft != savedValue) draft = savedValue
            return true
        }
        onSave(trimmed) { draft = savedValue }
        return true
    }

    E("div", "set-prow") {
        E("span", "set-plab") { T("Name") }
        E("div", "set-pval col") {
            if (editable) {
                Input(InputType.Text) {
                    classes("inp", "set-inp", "prop")
                    if (err != null) {
                        classes("bad")
                        attr("aria-invalid", "true")
                    }
                    value(draft)
                    attr("placeholder", "Project name")
                    attr("aria-label", "Name for $savedValue")
                    attr("autocomplete", "off")
                    if (busy) {
                        attr("disabled", "")
                        attr("title", "Saving…")
                    }
                    onInput { draft = it.value; err = null }
                    onBlur {
                        if (cancelled[0]) {
                            cancelled[0] = false
                            return@onBlur
                        }
                        commit()
                    }
                    onKeyDown { e ->
                        when (e.key) {
                            "Enter" -> {
                                e.preventDefault()
                                if (commit()) {
                                    cancelled[0] = true
                                    (e.currentTarget as? HTMLElement)?.blur()
                                }
                            }
                            "Escape" -> {
                                e.preventDefault()
                                e.stopPropagation()
                                if (draft != savedValue || err != null) {
                                    draft = savedValue
                                    err = null
                                } else {
                                    cancelled[0] = true
                                    (e.currentTarget as? HTMLElement)?.blur()
                                }
                            }
                        }
                    }
                }
                err?.let { E("span", "field-err", attrs = mapOf("role" to "alert")) { T(it) } }
            } else {
                E("span", "set-ptext") { T(savedValue) }
            }
        }
    }
}

@Composable
private fun ProjectDescriptionRow(
    projectId: String,
    projectName: String,
    savedValue: String,
    editable: Boolean,
    busy: Boolean,
    onSave: (String, () -> Unit) -> Unit,
) {
    var draft by remember(projectId, savedValue) { mutableStateOf(savedValue) }
    val cancelled = remember(projectId) { booleanArrayOf(false) }

    fun commit() {
        val trimmed = draft.trim()
        if (trimmed == savedValue) {
            if (draft != savedValue) draft = savedValue
            return
        }
        onSave(trimmed) { draft = savedValue }
    }

    E("div", "set-prow") {
        E("span", "set-plab") { T("Description") }
        E("div", "set-pval") {
            if (editable) {
                Input(InputType.Text) {
                    classes("inp", "set-inp", "prop")
                    value(draft)
                    attr("placeholder", "Short description of this project")
                    attr("aria-label", "Description for $projectName")
                    attr("autocomplete", "off")
                    if (busy) {
                        attr("disabled", "")
                        attr("title", "Saving…")
                    }
                    onInput { draft = it.value }
                    onBlur {
                        if (cancelled[0]) {
                            cancelled[0] = false
                            return@onBlur
                        }
                        commit()
                    }
                    onKeyDown { e ->
                        when (e.key) {
                            "Enter" -> {
                                e.preventDefault()
                                (e.currentTarget as? HTMLElement)?.blur()
                            }
                            "Escape" -> {
                                e.preventDefault()
                                e.stopPropagation()
                                if (draft != savedValue) {
                                    draft = savedValue
                                } else {
                                    cancelled[0] = true
                                    (e.currentTarget as? HTMLElement)?.blur()
                                }
                            }
                        }
                    }
                }
            } else {
                E("span", "set-ptext" + if (savedValue.isEmpty()) " mut" else "") {
                    T(savedValue.ifEmpty { "None" })
                }
            }
        }
    }
}

@Composable
private fun ProjectTagsRow(
    label: String,
    /** What one of them is called, as in "Add tag". */
    noun: String,
    projectId: String,
    projectName: String,
    tags: List<String>,
    editable: Boolean,
    busy: Boolean,
    onAdd: (List<String>, () -> Unit) -> Unit,
    onRemove: (String) -> Unit,
    /** One that is always there and can't be removed. */
    fixed: String? = null,
) {
    var draft by remember(projectId) { mutableStateOf("") }
    val inputEl = remember(projectId) { arrayOf<HTMLElement?>(null) }

    fun submit(raw: String) {
        val parsed = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
        if (parsed.isEmpty()) {
            draft = ""
            return
        }
        val existing = tags.map { it.lowercase() }.toSet()
        val toAdd = parsed.filter { it.lowercase() !in existing }
        if (toAdd.isEmpty()) {
            draft = ""
            return
        }
        val prevDraft = draft
        draft = ""
        onAdd(toAdd) { draft = prevDraft }
    }

    E("div", "set-prow set-prow-top") {
        E("span", "set-plab") { T(label) }
        E("div", "set-pval set-tags-val") {
            if (fixed != null) ProjectTagChip(fixed, noun)
            if (editable) {
                tags.forEach { tag ->
                    key(tag) {
                        ProjectTagChip(tag, noun) { if (!busy) onRemove(tag) }
                    }
                }
                E("div", "set-tag-add") {
                    Input(InputType.Text) {
                        classes("inp", "set-inp", "set-tag-inp")
                        value(draft)
                        attr("placeholder", if (noun == "repository") "owner/repo" else "Add $noun")
                        attr("aria-label", "Add $noun for $projectName")
                        attr("autocomplete", "off")
                        if (busy) attr("disabled", "")
                        ref { el ->
                            inputEl[0] = el
                            onDispose { if (inputEl[0] === el) inputEl[0] = null }
                        }
                        onInput { ev ->
                            val v = ev.value
                            if (',' in v) submit(v) else draft = v
                        }
                        onKeyDown { e ->
                            when (e.key) {
                                "Enter" -> {
                                    e.preventDefault()
                                    submit(draft)
                                }
                                "Escape" -> {
                                    e.preventDefault()
                                    e.stopPropagation()
                                    if (draft.isNotEmpty()) draft = ""
                                    else (e.currentTarget as? HTMLElement)?.blur()
                                }
                            }
                        }
                    }
                    E(
                        "button",
                        "set-ib",
                        title = "Add $noun",
                        attrs = buildMap {
                            put("type", "button")
                            put("aria-label", "Add $noun")
                            if (busy) put("disabled", "")
                        },
                        onClick = {
                            if (busy) return@E
                            if (draft.trim().isEmpty()) {
                                inputEl[0]?.focus()
                            } else {
                                submit(draft)
                            }
                        },
                    ) { Icon("add") }
                }
            } else if (tags.isEmpty()) {
                if (fixed == null) E("span", "set-ptext mut") { T("None") }
            } else {
                E("div", "set-tags-ro") {
                    tags.forEach { tag ->
                        key(tag) { ProjectTagChip(tag, noun) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProjectPropertyRow(
    projectId: String,
    keyName: String,
    savedValue: String,
    busy: Boolean,
    onSave: (String, () -> Unit) -> Unit,
    onRemove: () -> Unit,
) {
    var draft by remember(projectId, keyName, savedValue) { mutableStateOf(savedValue) }
    var err by remember(projectId, keyName, savedValue) { mutableStateOf<String?>(null) }
    val cancelled = remember(projectId, keyName) { booleanArrayOf(false) }

    fun commit(): Boolean {
        val trimmed = draft.trim()
        if (trimmed.isEmpty()) {
            err = "Value cannot be empty."
            return false
        }
        err = null
        if (trimmed == savedValue) {
            if (draft != savedValue) draft = savedValue
            return true
        }
        onSave(trimmed) { draft = savedValue }
        return true
    }

    E("div", "set-prow") {
        E("span", "set-plab", title = keyName) { T(keyName) }
        E("div", "set-pval col") {
            E("div", "row", "gap:6px;align-items:center") {
                Input(InputType.Text) {
                    classes("inp", "set-inp", "prop")
                    if (err != null) {
                        classes("bad")
                        attr("aria-invalid", "true")
                    }
                    value(draft)
                    attr("aria-label", keyName)
                    attr("autocomplete", "off")
                    if (busy) {
                        attr("disabled", "")
                        attr("title", "Saving…")
                    }
                    onInput { draft = it.value; err = null }
                    onBlur {
                        if (cancelled[0]) {
                            cancelled[0] = false
                            return@onBlur
                        }
                        commit()
                    }
                    onKeyDown { e ->
                        when (e.key) {
                            "Enter" -> {
                                e.preventDefault()
                                if (commit()) {
                                    cancelled[0] = true
                                    (e.currentTarget as? HTMLElement)?.blur()
                                }
                            }
                            "Escape" -> {
                                e.preventDefault()
                                e.stopPropagation()
                                if (draft != savedValue || err != null) {
                                    draft = savedValue
                                    err = null
                                } else {
                                    cancelled[0] = true
                                    (e.currentTarget as? HTMLElement)?.blur()
                                }
                            }
                        }
                    }
                }
                E(
                    "button",
                    "set-ib rm",
                    title = if (busy) "Saving…" else "Remove $keyName",
                    attrs = buildMap {
                        put("type", "button")
                        put("aria-label", "Remove $keyName")
                        if (busy) put("disabled", "")
                    },
                    onClick = { if (!busy) onRemove() },
                ) { Icon("close") }
            }
            err?.let { E("span", "field-err", attrs = mapOf("role" to "alert")) { T(it) } }
        }
    }
}

@Composable
private fun Projects(
    access: Load<AccessPolicy>,
    onReload: () -> Unit,
    onUndo: (String, suspend () -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val canCreateProject = Permissions.can("PROJECTS_WRITE")
    val peopleById = LocalPeople.current
    val people = peopleById.filter { (k, p) -> k == p.id }.values.toList()
    val policy = (access as? Load.Ready)?.value
    val latestPolicy = remember { arrayOf<AccessPolicy?>(null) }
    latestPolicy[0] = policy

    var query by remember { mutableStateOf("") }
    var expandedProject by remember { mutableStateOf<String?>(null) }
    var optimisticStatus by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var optimisticPrivate by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var optimisticName by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var optimisticRoadmap by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var optimisticDesc by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var optimisticTags by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    var optimisticFields by remember { mutableStateOf<Map<String, Map<String, String>>>(emptyMap()) }
    var optimisticProjAccess by remember { mutableStateOf<Map<String, Map<String, List<String>>>>(emptyMap()) }
    var savingName by remember { mutableStateOf(emptySet<String>()) }
    var savingStatus by remember { mutableStateOf(emptySet<String>()) }
    var savingVisibility by remember { mutableStateOf(emptySet<String>()) }
    var savingRoadmap by remember { mutableStateOf(emptySet<String>()) }
    var savingDesc by remember { mutableStateOf(emptySet<String>()) }
    var savingTags by remember { mutableStateOf(emptySet<String>()) }
    var savingFields by remember { mutableStateOf(emptySet<String>()) }
    var savingRepos by remember { mutableStateOf(emptySet<String>()) }
    var savingGitHub by remember { mutableStateOf(emptySet<String>()) }
    var deletedTick by remember { mutableStateOf(0) }
    var savingAccess by remember { mutableStateOf(emptySet<String>()) }
    var visibilityConfirmSpec by remember { mutableStateOf<Dlg.Spec?>(null) }

    LaunchedEffect(Projects.list, policy) {
        optimisticName = optimisticName.filter { (id, v) -> Projects.byId(id)?.name != v }
        optimisticStatus = optimisticStatus.filter { (id, v) -> Projects.byId(id)?.status != v }
        optimisticRoadmap = optimisticRoadmap.filter { (id, v) -> Projects.byId(id)?.roadmapEnabled != v }
        optimisticDesc = optimisticDesc.filter { (id, v) -> Projects.byId(id)?.description != v }
        optimisticTags = optimisticTags.filter { (id, v) -> Projects.byId(id)?.tags != v }
        optimisticFields = optimisticFields.filter { (id, v) -> Projects.byId(id)?.customFields != v }
        optimisticPrivate = optimisticPrivate.filter { (id, v) ->
            val proj = Projects.byId(id)
            val serverPriv = (proj?.private == true) || (policy != null && id.lowercase() in policy.privateProjects)
            serverPriv != v
        }
    }
    LaunchedEffect(policy) {
        optimisticProjAccess = optimisticProjAccess.filterKeys { it in savingAccess }
    }
    LaunchedEffect(Dlg.cur) {
        if (Dlg.cur !== visibilityConfirmSpec) visibilityConfirmSpec = null
    }
    DisposableEffect(visibilityConfirmSpec) {
        val spec = visibilityConfirmSpec ?: return@DisposableEffect onDispose { }
        val onKey: (Event) -> Unit = { ev ->
            val ke = ev as? KeyboardEvent
            if (ke != null && ke.key == "Enter" && Dlg.cur === spec) {
                val active = document.activeElement as? HTMLElement
                val isCancel = active != null && active.classList.contains("out")
                if (!isCancel) {
                    ke.preventDefault()
                    (document.querySelector(".itemmodal.dsdlg .dlgfoot .btn:not(.out)") as? HTMLElement)?.click()
                }
            }
        }
        window.addEventListener("keydown", onKey)
        onDispose { window.removeEventListener("keydown", onKey) }
    }

    val allProjects = Projects.list.filter { !it.hidden }
    val orderedRoles = if (policy != null) rolesOf(policy) else ROLE_ORDER.filter { Features.ai || it != "robot" }
    val roleOptions = orderedRoles.map { it to roleLabel(it) }

    fun savedRawAccess(pol: AccessPolicy?, projectId: String): Map<String, List<String>> =
        pol?.projects?.get(projectId)
            ?: pol?.projects?.entries?.firstOrNull { it.key.equals(projectId, ignoreCase = true) }?.value
            ?: emptyMap()

    suspend fun putProjectAccess(pol: AccessPolicy, projectId: String, nextVisible: Map<String, List<String>>) {
        val raw = savedRawAccess(pol, projectId)
        val hidden = raw.filter { (id, roles) -> hiddenRobot(pol, id, roles) }
        val merged = nextVisible + hidden
        // Only this project's: the others may have changed since the page read them.
        api("PUT", "/api/access", json("set_projects" to projectAccessMapToJs(mapOf(projectId to merged))))
    }

    fun updateProjectAccess(
        p: ProjectInfo,
        pol: AccessPolicy,
        nextVisible: Map<String, List<String>>,
        onSuccess: () -> Unit,
        errorPrefix: String,
    ) {
        val prevOpt = optimisticProjAccess[p.id]
        savingAccess = savingAccess + p.id
        optimisticProjAccess = optimisticProjAccess + (p.id to nextVisible)
        scope.launch {
            try {
                putProjectAccess(pol, p.id, nextVisible)
                onReload()
                onSuccess()
            } catch (e: Throwable) {
                optimisticProjAccess = if (prevOpt == null) optimisticProjAccess - p.id else optimisticProjAccess + (p.id to prevOpt)
                Ui.toast("$errorPrefix: ${e.message}")
            } finally {
                savingAccess = savingAccess - p.id
            }
        }
    }

    fun updateCustomFields(
        p: ProjectInfo,
        nextFields: Map<String, String>,
        onSuccess: () -> Unit,
        onError: () -> Unit = {},
        errorPrefix: String,
    ) {
        val prevOpt = optimisticFields[p.id]
        savingFields = savingFields + p.id
        optimisticFields = optimisticFields + (p.id to nextFields)
        scope.launch {
            try {
                api("PATCH", "/api/projects/${p.id}", json("custom_fields" to stringMapToJs(nextFields)))
                Projects.reload()
                onReload()
                onSuccess()
            } catch (e: Throwable) {
                optimisticFields = if (prevOpt == null) optimisticFields - p.id else optimisticFields + (p.id to prevOpt)
                onError()
                Ui.toast("$errorPrefix: ${e.message}")
            } finally {
                savingFields = savingFields - p.id
            }
        }
    }

    fun updateProjectTags(
        p: ProjectInfo,
        nextTags: List<String>,
        onSuccess: () -> Unit,
        onError: () -> Unit = {},
        errorPrefix: String,
    ) {
        val prevOpt = optimisticTags[p.id]
        savingTags = savingTags + p.id
        optimisticTags = optimisticTags + (p.id to nextTags)
        scope.launch {
            try {
                api("PATCH", "/api/projects/${p.id}", json("tags" to nextTags.toTypedArray()))
                Projects.reload()
                onReload()
                onSuccess()
            } catch (e: Throwable) {
                optimisticTags = if (prevOpt == null) optimisticTags - p.id else optimisticTags + (p.id to prevOpt)
                onError()
                Ui.toast("$errorPrefix: ${e.message}")
            } finally {
                savingTags = savingTags - p.id
            }
        }
    }

    suspend fun projectsChanged() {
        Projects.reload()
        deletedTick++
        onReload()
    }

    suspend fun putRepos(p: ProjectInfo, repos: List<String>) {
        api("PATCH", "/api/projects/${p.id}", json("repos" to repos.toTypedArray()))
        Projects.reload()
    }

    fun updateRepos(p: ProjectInfo, repos: List<String>, onSuccess: () -> Unit, onError: () -> Unit = {}) {
        savingRepos = savingRepos + p.id
        scope.launch {
            try {
                putRepos(p, repos)
                onSuccess()
            } catch (e: Throwable) {
                onError()
                Ui.toast("Could not change the repositories: ${e.message}")
            } finally {
                savingRepos = savingRepos - p.id
            }
        }
    }

    suspend fun putBranches(p: ProjectInfo, branches: List<String>) {
        api("PATCH", "/api/projects/${p.id}", json("tracked_branches" to branches.toTypedArray()))
        Projects.reload()
    }

    fun updateGitHub(p: ProjectInfo, onError: () -> Unit = {}, change: suspend () -> Unit) {
        savingGitHub = savingGitHub + p.id
        scope.launch {
            try {
                change()
            } catch (e: Throwable) {
                onError()
                Ui.toast("Could not change the GitHub settings: ${e.message}")
            } finally {
                savingGitHub = savingGitHub - p.id
            }
        }
    }

    val q = query.trim().lowercase()
    val filtered = if (q.isEmpty()) allProjects else allProjects.filter { p ->
        val effStatus = optimisticStatus[p.id] ?: p.status
        val effName = optimisticName[p.id] ?: p.name
        val effPriv = optimisticPrivate[p.id] ?: (p.private || (policy != null && p.id.lowercase() in policy.privateProjects))
        val effDesc = optimisticDesc[p.id] ?: p.description
        val effTags = optimisticTags[p.id] ?: p.tags
        effName.lowercase().contains(q) ||
            p.id.lowercase().contains(q) ||
            effDesc.lowercase().contains(q) ||
            effTags.any { it.lowercase().contains(q) } ||
            effStatus.lowercase().contains(q) ||
            projectStatusLabel(effStatus).lowercase().contains(q) ||
            (effPriv && "private".contains(q))
    }

    E("section", "set-sec", attrs = mapOf("id" to "s-projects")) {
        E("div", "set-sh") {
            E("h2") { T("Projects") }
            SettingsSearchField(query, "Find a project", "Find a project") { query = it }
        }
        when {
            allProjects.isEmpty() -> E("p", "mut small") {
                T(if (canCreateProject) "No projects yet. Use New project below to create one." else "No projects yet.")
            }
            filtered.isEmpty() -> E("div", "set-empty") {
                E("span") { T("No project matches") }
                E("button", "btn tonal", attrs = mapOf("type" to "button"), onClick = { query = "" }) { T("Clear") }
            }
            else -> E("div", "set-list") {
                filtered.forEach { p ->
                    val effName = optimisticName[p.id] ?: p.name
                    val effStatus = optimisticStatus[p.id] ?: p.status
                    val statusLabel = projectStatusLabel(effStatus)
                    val isPrivate = optimisticPrivate[p.id] ?: (p.private || (policy != null && p.id.lowercase() in policy.privateProjects))
                    val expanded = expandedProject == p.id
                    val rightSummary = if (isPrivate) "$statusLabel, private" else statusLabel

                    E("div", "set-piece") {
                        Button({
                            classes("set-row", "set-proj-head")
                            attr("type", "button")
                            attr("aria-expanded", expanded.toString())
                            onClick { expandedProject = if (expanded) null else p.id }
                        }) {
                            ProjectMark(effName, "xs", p.id)
                            E("span", "set-name") {
                                E("span", "set-name-main") { T(effName) }
                            }
                            E("span", "set-val") { T(rightSummary) }
                        }

                        if (expanded) {
                            val canWriteProject = Permissions.can("PROJECTS_WRITE", p.id)
                            val canChangeVisibility = Permissions.can("PROJECTS_VISIBILITY", p.id)
                            val canEditAccess = policy != null && policy.canEdit
                            val rawAccess = savedRawAccess(policy, p.id)
                            val visibleAccess = optimisticProjAccess[p.id]
                                ?: if (policy == null) emptyMap() else rawAccess.filterNot { (id, roles) -> hiddenRobot(policy, id, roles) }
                            val sortedAccess = visibleAccess.entries.sortedWith(
                                compareBy(
                                    { peopleById[it.key]?.agent == true },
                                    { actorDisplayLabel(it.key, peopleById[it.key]).lowercase() },
                                ),
                            )
                            val effDesc = optimisticDesc[p.id] ?: p.description
                            val effTags = optimisticTags[p.id] ?: p.tags
                            val effFields = optimisticFields[p.id] ?: p.customFields

                            E("div", "set-proj-body") {
                                // 0. Name
                                ProjectNameRow(
                                    projectId = p.id,
                                    savedValue = effName,
                                    editable = canWriteProject,
                                    busy = p.id in savingName,
                                ) { nextName, revertDraft ->
                                    val prevOpt = optimisticName[p.id]
                                    val prevConfigName = Config.projectName
                                    savingName = savingName + p.id
                                    optimisticName = optimisticName + (p.id to nextName)
                                    if (Config.project.equals(p.id, ignoreCase = true)) Config.projectName = nextName
                                    scope.launch {
                                        try {
                                            api("PATCH", "/api/projects/${p.id}", json("name" to nextName))
                                            Projects.reload()
                                            onReload()
                                            Ui.toast("Renamed project to $nextName")
                                        } catch (e: Throwable) {
                                            optimisticName = if (prevOpt == null) optimisticName - p.id else optimisticName + (p.id to prevOpt)
                                            if (Config.project.equals(p.id, ignoreCase = true)) Config.projectName = prevConfigName
                                            revertDraft()
                                            Ui.toast("Could not rename project: ${e.message}")
                                        } finally {
                                            savingName = savingName - p.id
                                        }
                                    }
                                }

                                // 1. Status
                                E("div", "set-prow") {
                                    E("span", "set-plab") { T("Status") }
                                    E("div", "set-pval") {
                                        if (canWriteProject) {
                                            val busy = p.id in savingStatus
                                            SettingsPick(
                                                value = effStatus,
                                                displayText = statusLabel,
                                                options = PROJECT_STATUS_PRESETS,
                                                ariaLabel = "Status for ${p.name}",
                                                cls = "prop",
                                                disabled = busy,
                                            ) { nextCode ->
                                                if (busy || nextCode.equals(effStatus, ignoreCase = true)) return@SettingsPick
                                                val prevOpt = optimisticStatus[p.id]
                                                savingStatus = savingStatus + p.id
                                                optimisticStatus = optimisticStatus + (p.id to nextCode)
                                                scope.launch {
                                                    try {
                                                        api("PATCH", "/api/projects/${p.id}", json("status" to nextCode))
                                                        Projects.reload()
                                                        onReload()
                                                        Ui.toast("${p.name} status set to ${projectStatusLabel(nextCode)}")
                                                    } catch (e: Throwable) {
                                                        optimisticStatus = if (prevOpt == null) optimisticStatus - p.id else optimisticStatus + (p.id to prevOpt)
                                                        Ui.toast("Could not update status: ${e.message}")
                                                    } finally {
                                                        savingStatus = savingStatus - p.id
                                                    }
                                                }
                                            }
                                        } else {
                                            E("span", "set-ptext") { T(statusLabel) }
                                        }
                                    }
                                }

                                // 2. Visibility
                                E("div", "set-prow") {
                                    E("span", "set-plab") { T("Visibility") }
                                    E("div", "set-pval") {
                                        if (canChangeVisibility) {
                                            val busy = p.id in savingVisibility
                                            SettingsPick(
                                                value = if (isPrivate) "private" else "public",
                                                displayText = if (isPrivate) "Private" else "Public",
                                                options = listOf("public" to "Public", "private" to "Private"),
                                                ariaLabel = "Visibility for ${p.name}",
                                                cls = "prop",
                                                disabled = busy,
                                            ) { nextVis ->
                                                val targetPrivate = nextVis == "private"
                                                if (busy || targetPrivate == isPrivate) return@SettingsPick
                                                Dlg.confirm(
                                                    title = if (targetPrivate) "Make ${p.name} private?" else "Make ${p.name} public?",
                                                    body = if (targetPrivate) {
                                                        "Only owners, its robots and the people you add can open it, its items, chat and wiki."
                                                    } else {
                                                        "Everyone who signs in here can open it, its items, chat and wiki, as far as their role allows."
                                                    },
                                                    ok = if (targetPrivate) "Make private" else "Make public",
                                                    danger = false,
                                                ) {
                                                    savingVisibility = savingVisibility + p.id
                                                    try {
                                                        api("PATCH", "/api/projects/${p.id}", json("private" to targetPrivate))
                                                        optimisticPrivate = optimisticPrivate + (p.id to targetPrivate)
                                                        Projects.reload()
                                                        onReload()
                                                        Ui.toast(if (targetPrivate) "${p.name} is now private" else "${p.name} is now public")
                                                    } finally {
                                                        savingVisibility = savingVisibility - p.id
                                                    }
                                                }
                                                visibilityConfirmSpec = Dlg.cur
                                            }
                                        } else {
                                            E("span", "set-ptext") { T(if (isPrivate) "Private" else "Public") }
                                        }
                                    }
                                }

                                // 2b. Roadmap
                                val effRoadmap = optimisticRoadmap[p.id] ?: p.roadmapEnabled
                                E("div", "set-prow") {
                                    E("span", "set-plab") { T("Roadmap") }
                                    E("div", "set-pval") {
                                        if (canWriteProject) {
                                            val busy = p.id in savingRoadmap
                                            SettingsPick(
                                                value = if (effRoadmap) "enabled" else "disabled",
                                                displayText = if (effRoadmap) "Enabled" else "Disabled",
                                                options = listOf("enabled" to "Enabled", "disabled" to "Disabled"),
                                                ariaLabel = "Roadmap for ${p.name}",
                                                cls = "prop",
                                                disabled = busy,
                                            ) { nextVal ->
                                                val targetEnabled = nextVal == "enabled"
                                                if (busy || targetEnabled == effRoadmap) return@SettingsPick
                                                val prevOpt = optimisticRoadmap[p.id]
                                                savingRoadmap = savingRoadmap + p.id
                                                optimisticRoadmap = optimisticRoadmap + (p.id to targetEnabled)
                                                scope.launch {
                                                    try {
                                                        api("PATCH", "/api/projects/${p.id}", json("roadmap_enabled" to targetEnabled))
                                                        Projects.reload()
                                                        onReload()
                                                        Ui.toast(if (targetEnabled) "Roadmap enabled for ${p.name}" else "Roadmap disabled for ${p.name}")
                                                    } catch (e: Throwable) {
                                                        optimisticRoadmap = if (prevOpt == null) optimisticRoadmap - p.id else optimisticRoadmap + (p.id to prevOpt)
                                                        Ui.toast("Could not update roadmap setting: ${e.message}")
                                                    } finally {
                                                        savingRoadmap = savingRoadmap - p.id
                                                    }
                                                }
                                            }
                                        } else {
                                            E("span", "set-ptext") { T(if (effRoadmap) "Enabled" else "Disabled") }
                                        }
                                    }
                                }

                                // 3. Description
                                ProjectDescriptionRow(
                                    projectId = p.id,
                                    projectName = p.name,
                                    savedValue = effDesc,
                                    editable = canWriteProject,
                                    busy = p.id in savingDesc,
                                ) { nextDesc, revertDraft ->
                                    val prevOpt = optimisticDesc[p.id]
                                    savingDesc = savingDesc + p.id
                                    optimisticDesc = optimisticDesc + (p.id to nextDesc)
                                    scope.launch {
                                        try {
                                            api("PATCH", "/api/projects/${p.id}", json("description" to nextDesc))
                                            Projects.reload()
                                            onReload()
                                            Ui.toast(if (nextDesc.isEmpty()) "Cleared description for ${p.name}" else "Saved description for ${p.name}")
                                        } catch (e: Throwable) {
                                            optimisticDesc = if (prevOpt == null) optimisticDesc - p.id else optimisticDesc + (p.id to prevOpt)
                                            revertDraft()
                                            Ui.toast("Could not save description: ${e.message}")
                                        } finally {
                                            savingDesc = savingDesc - p.id
                                        }
                                    }
                                }

                                // 4. Tags
                                ProjectTagsRow(
                                    label = "Tags",
                                    noun = "tag",
                                    projectId = p.id,
                                    projectName = p.name,
                                    tags = effTags,
                                    editable = canWriteProject,
                                    busy = p.id in savingTags,
                                    onAdd = { added, revertDraft ->
                                        val base = optimisticTags[p.id] ?: Projects.byId(p.id)?.tags ?: p.tags
                                        val existing = base.map { it.lowercase() }.toSet()
                                        val nextTags = base + added.filter { it.lowercase() !in existing }
                                        if (nextTags == base) return@ProjectTagsRow
                                        updateProjectTags(
                                            p = p,
                                            nextTags = nextTags,
                                            onSuccess = {
                                                val msg = if (added.size == 1) "Added tag \"${added.first()}\" to ${p.name}" else "Added ${added.size} tags to ${p.name}"
                                                Ui.toast(msg)
                                            },
                                            onError = revertDraft,
                                            errorPrefix = "Could not add tag",
                                        )
                                    },
                                    onRemove = { tag ->
                                        val base = optimisticTags[p.id] ?: Projects.byId(p.id)?.tags ?: p.tags
                                        val nextTags = base.filterNot { it.equals(tag, ignoreCase = true) }
                                        updateProjectTags(
                                            p = p,
                                            nextTags = nextTags,
                                            onSuccess = {
                                                onUndo("Removed tag \"$tag\" from ${p.name}") {
                                                    val curBase = optimisticTags[p.id] ?: Projects.byId(p.id)?.tags ?: emptyList()
                                                    val restored = if (curBase.any { it.equals(tag, ignoreCase = true) }) curBase else curBase + tag
                                                    api("PATCH", "/api/projects/${p.id}", json("tags" to restored.toTypedArray()))
                                                    optimisticTags = optimisticTags + (p.id to restored)
                                                    Projects.reload()
                                                    onReload()
                                                    Ui.toast("Restored tag \"$tag\" on ${p.name}")
                                                }
                                            },
                                            errorPrefix = "Could not remove tag",
                                        )
                                    },
                                )

                                // 4b. Repositories
                                ProjectTagsRow(
                                    label = "Repositories",
                                    noun = "repository",
                                    projectId = "${p.id}/repos",
                                    projectName = p.name,
                                    tags = p.repos,
                                    editable = canWriteProject,
                                    busy = p.id in savingRepos,
                                    onAdd = { added, revertDraft ->
                                        updateRepos(p, p.repos + added, {
                                            Ui.toast(if (added.size == 1) "Added a repository to ${p.name}" else "Added ${added.size} repositories to ${p.name}")
                                        }, revertDraft)
                                    },
                                    onRemove = { repo ->
                                        updateRepos(p, p.repos - repo, {
                                            onUndo("Removed $repo from ${p.name}") {
                                                val now = Projects.byId(p.id)?.repos.orEmpty()
                                                if (repo !in now) putRepos(p, now + repo)
                                                Ui.toast("Restored $repo on ${p.name}")
                                            }
                                        })
                                    },
                                )

                                // 4c. What its repositories do here
                                if (p.repos.isNotEmpty()) {
                                    ProjectTagsRow(
                                        label = "Failed build alerts",
                                        noun = "branch",
                                        projectId = "${p.id}/branches",
                                        projectName = p.name,
                                        tags = p.trackedBranches,
                                        editable = canWriteProject,
                                        busy = p.id in savingGitHub,
                                        fixed = "Default branch",
                                        onAdd = { added, revertDraft ->
                                            updateGitHub(p, revertDraft) {
                                                putBranches(p, p.trackedBranches + added)
                                                Ui.toast("Failed builds on ${added.joinToString(", ")} are posted in #${p.id}")
                                            }
                                        },
                                        onRemove = { branch ->
                                            updateGitHub(p) {
                                                putBranches(p, p.trackedBranches - branch)
                                                onUndo("Removed $branch from ${p.name}") {
                                                    val now = Projects.byId(p.id)?.trackedBranches.orEmpty()
                                                    if (branch !in now) putBranches(p, now + branch)
                                                    Ui.toast("Restored $branch on ${p.name}")
                                                }
                                            }
                                        },
                                    )
                                    E("div", "set-prow") {
                                        E("span", "set-plab") { T("Merged pull request") }
                                        E("div", "set-pval") {
                                            val now = if (p.prMergeCloses) "Marks its items done" else "Leaves its items open"
                                            if (canWriteProject) {
                                                SettingsPick(
                                                    value = if (p.prMergeCloses) "done" else "open",
                                                    displayText = now,
                                                    options = listOf("open" to "Leaves its items open", "done" to "Marks its items done"),
                                                    ariaLabel = "Merged pull request for ${p.name}",
                                                    cls = "prop",
                                                    disabled = p.id in savingGitHub,
                                                ) { next ->
                                                    val closes = next == "done"
                                                    if (closes == p.prMergeCloses) return@SettingsPick
                                                    updateGitHub(p) {
                                                        api("PATCH", "/api/projects/${p.id}", json("pr_merge_closes" to closes))
                                                        Projects.reload()
                                                        Ui.toast(if (closes) "Merged pull requests mark items of ${p.name} done" else "Merged pull requests leave items of ${p.name} open")
                                                    }
                                                }
                                            } else {
                                                E("span", "set-ptext") { T(now) }
                                            }
                                        }
                                    }
                                }

                                // 5. Robots
                                if (Features.ai) {
                                    val projRobots = people
                                        .filter { it.agent && (it.project.equals(p.id, ignoreCase = true) || it.project.equals(p.name, ignoreCase = true)) }
                                        .map { it.name.ifBlank { it.id } }
                                        .distinct()
                                        .sortedBy { it.lowercase() }
                                    E("div", "set-prow") {
                                        E("span", "set-plab") { T("Robots") }
                                        E("div", "set-pval") {
                                            E("span", "set-ptext" + if (projRobots.isEmpty()) " mut" else "") {
                                                T(if (projRobots.isEmpty()) "None" else projRobots.joinToString(", "))
                                            }
                                        }
                                    }
                                }

                                // 4. Who has access
                                E("div", "set-subcap") {
                                    E("span") {
                                        T(if (isPrivate) "Who can open it, besides owners" else "More access in this project")
                                    }
                                    if (canEditAccess) {
                                        val pol = policy
                                        val busyAccess = p.id in savingAccess
                                        val allIds = (people.map { it.id } + pol.actors.keys).distinct()
                                        val eligible = allIds
                                            .filter { id ->
                                                val person = peopleById[id]
                                                id !in visibleAccess &&
                                                    !hiddenRobot(pol, id, person?.let { listOf(it.role) }) &&
                                                    effectiveActorRoles(pol, id, person).none { isOwnerRole(pol, it) }
                                            }
                                            .sortedWith(
                                                compareBy(
                                                    { peopleById[it]?.agent == true },
                                                    { actorDisplayLabel(it, peopleById[it]).lowercase() },
                                                ),
                                            )
                                        Button({
                                            classes("set-ib")
                                            attr("type", "button")
                                            attr("title", "Add someone")
                                            attr("aria-label", "Add someone")
                                            attr("aria-haspopup", "menu")
                                            if (busyAccess) attr("disabled", "")
                                            onClick { e ->
                                                if (busyAccess) return@onClick
                                                e.preventDefault()
                                                e.stopPropagation()
                                                if (eligible.isEmpty()) {
                                                    Ui.toast("Everyone else already has access")
                                                } else {
                                                    openMenu(
                                                        e.nativeEvent,
                                                        eligible.map { id ->
                                                            val label = actorDisplayLabel(id, peopleById[id])
                                                            MenuItem(
                                                                icon = "",
                                                                label = label,
                                                                lead = { Avatar(id, "xs") },
                                                            ) {
                                                                val nextVisible = visibleAccess + (id to listOf("contributor"))
                                                                updateProjectAccess(
                                                                    p = p,
                                                                    pol = pol,
                                                                    nextVisible = nextVisible,
                                                                    onSuccess = { Ui.toast("Added $label to ${p.name}") },
                                                                    errorPrefix = "Could not add $label",
                                                                )
                                                            }
                                                        },
                                                    )
                                                }
                                            }
                                        }) { Icon("add") }
                                    }
                                }
                                if (sortedAccess.isNotEmpty()) {
                                    val busyAccess = p.id in savingAccess
                                    sortedAccess.forEach { (actorId, actorRoles) ->
                                        val label = actorDisplayLabel(actorId, peopleById[actorId])
                                        val activeRole = actorRoles.firstOrNull() ?: "contributor"
                                        E("div", "set-prow") {
                                            E("span", "set-plab", title = label) { T(label) }
                                            E("div", "set-pval") {
                                                if (canEditAccess) {
                                                    val pol = policy
                                                    SettingsPick(
                                                        value = activeRole,
                                                        displayText = roleLabel(activeRole),
                                                        options = roleOptions,
                                                        ariaLabel = "Role for $label in ${p.name}",
                                                        cls = "prop",
                                                        disabled = busyAccess,
                                                    ) { nextRole ->
                                                        if (busyAccess || nextRole.equals(activeRole, ignoreCase = true)) return@SettingsPick
                                                        val nextVisible = visibleAccess + (actorId to listOf(nextRole))
                                                        updateProjectAccess(
                                                            p = p,
                                                            pol = pol,
                                                            nextVisible = nextVisible,
                                                            onSuccess = { Ui.toast("$label role in ${p.name} set to ${roleLabel(nextRole)}") },
                                                            errorPrefix = "Could not update role",
                                                        )
                                                    }
                                                    E(
                                                        "button",
                                                        "set-ib rm",
                                                        title = "Remove $label",
                                                        attrs = buildMap {
                                                            put("type", "button")
                                                            put("aria-label", "Remove $label")
                                                            if (busyAccess) put("disabled", "")
                                                        },
                                                        onClick = {
                                                            if (busyAccess) return@E
                                                            val prevRoles = actorRoles
                                                            val nextVisible = visibleAccess - actorId
                                                            updateProjectAccess(
                                                                p = p,
                                                                pol = pol,
                                                                nextVisible = nextVisible,
                                                                onSuccess = {
                                                                    onUndo("Removed $label from ${p.name}") {
                                                                        val curPol = latestPolicy[0] ?: pol
                                                                        val curRaw = savedRawAccess(curPol, p.id)
                                                                        val curVis = curRaw.filterNot { (id, roles) -> hiddenRobot(curPol, id, roles) }
                                                                        val restored = curVis + (actorId to prevRoles)
                                                                        putProjectAccess(curPol, p.id, restored)
                                                                        optimisticProjAccess = optimisticProjAccess + (p.id to restored)
                                                                        onReload()
                                                                        Ui.toast("Restored $label on ${p.name}")
                                                                    }
                                                                },
                                                                errorPrefix = "Could not remove $label",
                                                            )
                                                        },
                                                    ) { Icon("close") }
                                                } else {
                                                    E("span", "set-ptext") { T(actorRoles.joinToString(", ") { roleLabel(it) }) }
                                                }
                                            }
                                        }
                                    }
                                }

                                // 5. Properties
                                E("div", "set-subcap") {
                                    E("span") { T("Properties") }
                                    if (canWriteProject) {
                                        val busyFields = p.id in savingFields
                                        E(
                                            "button",
                                            "set-ib",
                                            title = "Add a property",
                                            attrs = buildMap {
                                                put("type", "button")
                                                put("aria-label", "Add a property")
                                                if (busyFields) put("disabled", "")
                                            },
                                            onClick = {
                                                if (busyFields) return@E
                                                Dlg.form(
                                                    title = "Add property · ${p.name}",
                                                    fields = listOf(
                                                        Dlg.Field("key", "Name", placeholder = "e.g. Website"),
                                                        Dlg.Field("value", "Value", placeholder = "e.g. https://example.com"),
                                                    ),
                                                    ok = "Add",
                                                ) { vals ->
                                                    val k = vals["key"].orEmpty().trim()
                                                    val v = vals["value"].orEmpty().trim()
                                                    if (k.isEmpty() || v.isEmpty()) throw Exception("Give both a name and a value.")
                                                    val base = optimisticFields[p.id] ?: Projects.byId(p.id)?.customFields ?: p.customFields
                                                    val nextFields = base + (k to v)
                                                    api("PATCH", "/api/projects/${p.id}", json("custom_fields" to stringMapToJs(nextFields)))
                                                    optimisticFields = optimisticFields + (p.id to nextFields)
                                                    Projects.reload()
                                                    onReload()
                                                    Ui.toast("Added $k to ${p.name}")
                                                }
                                            },
                                        ) { Icon("add") }
                                    }
                                }
                                if (effFields.isEmpty()) {
                                    E("div", "set-subempty") { T("None") }
                                } else {
                                    val busyFields = p.id in savingFields
                                    effFields.entries.forEach { (ck, cv) ->
                                        key(ck) {
                                            if (canWriteProject) {
                                                ProjectPropertyRow(
                                                    projectId = p.id,
                                                    keyName = ck,
                                                    savedValue = cv,
                                                    busy = busyFields,
                                                    onSave = { nextVal, revertDraft ->
                                                        val base = optimisticFields[p.id] ?: Projects.byId(p.id)?.customFields ?: p.customFields
                                                        val nextFields = base.toMutableMap().apply { put(ck, nextVal) }
                                                        updateCustomFields(
                                                            p = p,
                                                            nextFields = nextFields,
                                                            onSuccess = { Ui.toast("Saved $ck") },
                                                            onError = revertDraft,
                                                            errorPrefix = "Could not save $ck",
                                                        )
                                                    },
                                                    onRemove = {
                                                        val prevVal = cv
                                                        val base = optimisticFields[p.id] ?: Projects.byId(p.id)?.customFields ?: p.customFields
                                                        val nextFields = base - ck
                                                        updateCustomFields(
                                                            p = p,
                                                            nextFields = nextFields,
                                                            onSuccess = {
                                                                onUndo("Removed $ck from ${p.name}") {
                                                                    val curBase = optimisticFields[p.id] ?: Projects.byId(p.id)?.customFields ?: emptyMap()
                                                                    val restored = curBase + (ck to prevVal)
                                                                    api("PATCH", "/api/projects/${p.id}", json("custom_fields" to stringMapToJs(restored)))
                                                                    optimisticFields = optimisticFields + (p.id to restored)
                                                                    Projects.reload()
                                                                    onReload()
                                                                    Ui.toast("Restored $ck on ${p.name}")
                                                                }
                                                            },
                                                            errorPrefix = "Could not remove $ck",
                                                        )
                                                    },
                                                )
                                            } else {
                                                E("div", "set-prow") {
                                                    E("span", "set-plab", title = ck) { T(ck) }
                                                    E("div", "set-pval") {
                                                        E("span", "set-ptext") { T(cv) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                if (Permissions.can("PROJECTS_DELETE", p.id)) {
                                    E("div", "set-role-foot") {
                                        E(
                                            "button",
                                            "btn dng",
                                            attrs = mapOf("type" to "button", "aria-haspopup" to "dialog", "data-opens-dialog" to ""),
                                            onClick = { deleteProject(p, effName, { projectsChanged() }, onUndo) },
                                        ) {
                                            Icon("delete")
                                            T("Delete project")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (Permissions.can("PROJECTS_DELETE")) DeletedProjects(deletedTick) { projectsChanged() }
        if (canCreateProject) {
            E("div", "set-act") {
                E("button", "btn tonal", attrs = mapOf("type" to "button"), onClick = { newProjectDialog() }) {
                    Icon("add")
                    T("New project")
                }
            }
        }
    }
}

@Composable
private fun Devices() {
    var reload by remember { mutableStateOf(0) }
    val canManageRobots = Permissions.can("ROBOTS_MANAGE")
    val devs = useApi("/api/devices", reload) { (it.devices as Array<dynamic>).map { d -> (d.id as String) to ((d.name as String?) ?: (d.id as String)) } }
    Sec("s-devices", "Devices", {
        if (canManageRobots) E("button", "btn", title = "Pair the dittoSPACE companion on this computer", onClick = { connectThisPc() }) { Icon("computer"); T("Connect this PC") }
    }) {
        Loaded(devs, "devices") { list ->
            if (list.isEmpty()) E("p", "mut small") { T(if (canManageRobots) "No PC is paired yet. Use Connect this PC on the computer that runs your apps." else "No PC is paired yet.") }
            list.forEach { (id, name) ->
                E("div", "set") {
                    E("span", "av sys") { Icon("computer") }
                    E("div", "l") { E("b") { T(name) }; E("div", "mono") { T(id) } }
                    if (canManageRobots) {
                        E("button", "btn sm txt", title = "Coordinators keep working but skip heavy local builds", onClick = { control(id, "quiet_on", "Quiet mode on for $name") }) { Icon("bedtime"); T("Quiet") }
                        E("button", "btn sm txt", onClick = { control(id, "quiet_off", "Quiet mode off for $name") }) { T("Not quiet") }
                        E("button", "btn sm txt", title = "Cloud coordinators are not affected", onClick = { control(id, "pause", "Local wakes paused on $name") }) { Icon("pause"); T("Pause") }
                        E("button", "btn sm txt", onClick = { control(id, "resume", "Local wakes resumed on $name") }) { Icon("play_arrow"); T("Resume") }
                    }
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
    "owner_only" -> "You don't have permission to do that."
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
    val canResync = Permissions.can("GITHUB_ADMIN")
    Sec("s-files", "Files", {
        if (canResync) E("button", "btn sm tonal", onClick = {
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
    // The server tells this only to somebody whose items need no approval.
    if (Permissions.lacks("ITEMS_CREATE_APPROVED")) return
    var reload by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    val canGithubAdmin = Permissions.can("GITHUB_ADMIN")
    val st = useApi("/api/github/status", reload, ::parseGhStatus)
    Sec("s-github", "GitHub", {
        if (canGithubAdmin) E("button", "btn sm tonal", title = "Reload data repo and scan mapped project repos for missed commits, PRs, and issues", onClick = {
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
            E("div", "set-list") {
                E("div", "set-piece") {
                    E("div", "set-app-head") {
                        E("span", "av sys") { Icon("hub"); E("i", "st " + if (g.dataApp) "ok" else "err") }
                        E("div", "set-app-info") {
                            E("div", "set-app-title") { T("dittospace-data") }
                            E("div", "set-app-sub mono") {
                                T(g.dataRepo.ifBlank { "No data repo configured" } + if (g.dataRepo.isNotBlank()) " (${g.dataBranch})" else "")
                                g.lastDataPushAt?.let { ago(it) }?.takeIf { it.isNotEmpty() }?.let { T(" · last push $it") }
                            }
                        }
                        E("div", "set-app-end") {
                            E("span", "pill " + if (g.dataApp) "ok" else "err") { T(if (g.dataApp) "App connected" else "Not configured") }
                            E("span", "pill " + if (g.dataHook) "ok" else "warn") { T(if (g.dataHook) "Webhook active" else "Webhook secret unset") }
                        }
                    }
                }
                E("div", "set-piece") {
                    E("div", "set-app-head") {
                        E("span", "av sys") { Icon("commit"); E("i", "st " + if (g.eventsApp || g.eventsHook) "ok" else "warn") }
                        E("div", "set-app-info") {
                            E("div", "set-app-title") { T("dittospace-events") }
                            E("div", "set-app-sub") {
                                T("Project repos: auto-link commits, branches & PRs, alerts for failed builds")
                                g.lastEventAt?.let { ago(it) }?.takeIf { it.isNotEmpty() }?.let { T(" · last event $it") }
                                g.lastResyncAt?.let { ago(it) }?.takeIf { it.isNotEmpty() }?.let { T(" · resynced $it") }
                            }
                        }
                        E("div", "set-app-end") {
                            if (g.eventsApp) E("span", "pill ok") { T("App connected") }
                            E("span", "pill " + if (g.eventsHook) "ok" else "warn") { T(if (g.eventsHook) "Webhook active" else "Webhook secret unset") }
                        }
                    }
                    if (!g.eventsApp && canGithubAdmin) {
                        E("div", "set-app-foot") {
                            E("button", "btn sm tonal", attrs = mapOf("type" to "button"), onClick = {
                                kotlinx.browser.window.location.assign(withBasePath("/github/app-manifest/start"))
                            }) { Icon("add_link"); T("Connect GitHub App") }
                        }
                    }
                }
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

/** Settings › Apps: segmented pieces straight on the window ground (DS-ALIGN-51). */
@Composable
private fun Apps() {
    E("section", "set-sec", attrs = mapOf("id" to "s-apps")) {
        E("div", "set-sh") {
            E("h2") { T("Apps") }
        }
        SourcesSettings()
        if (Features.ai || (Config.local && Features.mcp)) ConnectedApps()
    }
    WakeSetupDialog { RuntimeRefresh.now() }
    NewSecretDialog()
}

@Composable
private fun ConnectedApps() {
    val canManageRobots = Permissions.can("ROBOTS_MANAGE")
    val showRuntimes = Features.ai
    val rts = if (showRuntimes) useApi("/api/runtimes", RuntimeRefresh.tick) { (it.runtimes as Array<dynamic>).map(::parseRuntime) } else null
    E("div", "sechead", "margin-top:20px") {
        E("div", "lab") { T("Connected apps") }
        if (!Config.local && showRuntimes && canManageRobots) E("button", "btn sm txt", title = "Connect every app on your paired PCs", onClick = { connectApps() }) { Icon("link"); T("Connect all") }
    }
    if (Config.local && Features.mcp) {
        E("div", "set-list", "margin-bottom:8px") {
            E("div", "set-piece") {
                E("div", "set-app-head") {
                    E("div", "set-app-info") {
                        E("div", "set-app-title") { T("Add an app") }
                        E("div", "set-app-sub") { T("Add this MCP server to the app, then sign in from there.") }
                    }
                    E("div", "set-app-end") { CopyLine(Config.backendOrigin.trimEnd('/') + "/mcp") }
                }
            }
        }
    }
    if (!showRuntimes) return
    val list = (rts as? Load.Ready)?.value
    if (list == null) { E("div", "set-empty") { T(if (rts is Load.Loading) "Loading apps…" else "Apps show here once the backend is reachable.") }; return }
    if (list.isEmpty()) { E("div", "set-empty") { T("No apps yet.") }; return }
    E("div", "set-list") {
        list.forEach { r ->
            val (tone, label) = useShown(r.state, r.lastSeen)
            val cloud = r.kind == "claude"
            E("div", "set-piece") {
                E("div", "set-app-head") {
                    E("span", "av sys") { Icon(if (cloud) "cloud" else "computer"); E("i", "st $tone") }
                    E("div", "set-app-info") {
                        E("div", "set-app-title") { T(r.label) }
                        E("div", "set-app-sub") { T(if (cloud) "Cloud · signs in with MCP" else "On ${r.device ?: "your PC"}") }
                    }
                    E("div", "set-app-end") {
                        E("span", "pill $tone") { T(label) }
                    }
                }
                val showActions = !Config.local && canManageRobots && r.state != "connected"
                if (showActions) {
                    E("div", "set-app-foot") {
                        if (cloud) {
                            E("button", "btn sm tonal", attrs = mapOf("type" to "button"), title = "Add dittoSPACE to claude.ai for ${r.label}", onClick = { connectClaudeCloud(r.id) }) {
                                Icon("cloud"); T("Connect Claude (cloud)")
                            }
                        }
                        E("button", "btn sm tonal", attrs = mapOf("type" to "button"), title = "Connect ${r.label} to dittoSPACE", onClick = { connectApps(label = r.label) }) {
                            T(if (cloud) "Connect Claude Code" else "Connect")
                        }
                    }
                }
                if (!Config.local) {
                    E("div", "set-app-how") { SignInHow(r) }
                }
            }
        }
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
