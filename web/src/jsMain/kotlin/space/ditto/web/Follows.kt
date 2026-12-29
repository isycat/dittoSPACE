package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Span
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.events.MouseEvent
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.ScrollHints
import space.ditto.web.ui.T
import space.ditto.web.ui.focusMenuRowOnHover
import space.ditto.web.ui.handleMenuKeyDown
import space.ditto.web.ui.openMenu
import kotlin.js.json

/**
 * Project subscriptions ("follows"): a coordinator always follows its own project and can opt in to
 * others. PUT /api/coordinators/{id}/subscriptions {project, on}; the server answers with the coordinator.
 */
object Follows {
    /** The coordinator list, shared by the Coordinators page, the popover and project pages. */
    var coords: List<Coord> by mutableStateOf(emptyList())
    var loaded by mutableStateOf(false)

    suspend fun refresh() {
        coords = CoordDir.load(); loaded = true
    }

    private var channels: Map<String, String> = emptyMap()

    /** Clears the cached project-channel map after channels are created or deleted. */
    fun invalidateChannels() {
        channels = emptyMap()
    }

    /** The project channel that membership lives on (GET /api/chat/channels, read once). */
    private suspend fun channelOf(project: String): String {
        if (channels.isEmpty()) channels = (api("GET", "/api/chat/channels").channels as Array<dynamic>)
            .filter { (it.project as String?)?.isNotEmpty() == true && (it.kind as String?) == "channel" }
            .associate { (it.project as String).lowercase() to (it.id as String) }
        return channels[project.lowercase()] ?: error("project ${projectName(project)} has no channel yet")
    }

    /** Join or leave a project channel for a coordinator: POST / DELETE /api/chat/channels/{c}/agents. */
    suspend fun set(coord: String, project: String, on: Boolean) {
        val c = channelOf(project)
        if (on) api("POST", "/api/chat/channels/$c/agents", json("agent" to coord))
        else api("DELETE", "/api/chat/channels/$c/agents/$coord")
        refresh()
    }

    fun projectName(id: String) = Projects.list.firstOrNull { it.id.equals(id, true) }?.name ?: id
    fun followers(project: String) = coords.filter { !it.project.equals(project, true) && it.follows.any { s -> s.equals(project, true) } }
    fun owners(project: String) = coords.filter { it.project.equals(project, true) }
}

/** Editable list of what one coordinator follows: main project fixed, others removable, plus "Follow a project". */
@Composable
fun FollowsEditor(coordId: String, mainProject: String, subs: List<String>, onChanged: () -> Unit = {}) {
    val scope = rememberCoroutineScope()
    val canManage = Permissions.can("ROBOTS_MANAGE")
    var busy by remember { mutableStateOf(false) }
    fun change(p: String, on: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try { Follows.set(coordId, p, on); Ui.toast(if (on) "$coordId joined ${Follows.projectName(p)}" else "$coordId left ${Follows.projectName(p)}"); onChanged() }
            catch (e: Throwable) { Ui.toast("Couldn't change what $coordId joined: ${e.message}") }
            finally { busy = false }
        }
    }
    E("div", "follows row wrap") {
        E("span", "chip fixed", title = "Its own project. Always a member.") { Icon("lock", "s"); T(Follows.projectName(mainProject)) }
        subs.filter { !it.equals(mainProject, true) }.forEach { p ->
            E("span", "chip") {
                T(Follows.projectName(p))
                if (canManage) Button({ classes("x"); attr("title", "Leave ${Follows.projectName(p)}"); attr("aria-label", "Leave ${Follows.projectName(p)}"); onClick { change(p, false) } }) { Icon("close", "s") }
            }
        }
        val others = Projects.list.filter { pi -> !pi.hidden && !pi.id.equals(mainProject, true) && subs.none { it.equals(pi.id, true) } }
        if (canManage && others.isNotEmpty()) Button({
            classes("chip", "add"); attr("aria-haspopup", "menu")
            onClick { e -> openMenu(e.nativeEvent, others.map { pi -> MenuItem("add", pi.name) { change(pi.id, true) } }) }
        }) { Icon("add", "s"); T("Join a project") }
    }
}

/** Compact M3 chip + popover for a project's coordinators and followers (replaces the full-width chip row). */
@Composable
fun ProjectFollowers(project: String) {
    if (!Features.ai || (Config.demo && !Config.demoApi)) return
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (!Follows.loaded) try { Follows.refresh() } catch (_: Throwable) { } }
    if (!Follows.loaded) return
    val owners = Follows.owners(project)
    val fans = Follows.followers(project)
    val total = owners.size + fans.size
    val canManage = Permissions.can("ROBOTS_MANAGE")
    fun change(c: String, on: Boolean) = scope.launch {
        try { Follows.set(c, project, on); Ui.toast(if (on) "$c joined ${Follows.projectName(project)}" else "$c left ${Follows.projectName(project)}") }
        catch (e: Throwable) { Ui.toast("Couldn't change who joined: ${e.message}") }
    }
    fun removeOwner(c: String) {
        open = false
        Dlg.form(
            "Deregister $c?",
            listOf(
                Dlg.Field(
                    "confirm",
                    "Type $c to confirm",
                    placeholder = c,
                    mono = true,
                    hint = "Stops wakes for $c, releases its active claims, leaves joined channels, and removes it from coordinators.yaml.",
                ),
            ),
            "Deregister",
            danger = true,
        ) { v ->
            if (v["confirm"].orEmpty().trim() != c) error("Type $c exactly to confirm")
            api("DELETE", "/api/coordinators/$c")
            Ui.toast("Deregistered $c")
            RuntimeRefresh.now()
            Follows.refresh()
        }
    }
    val add = Follows.coords.filter { c -> c !in owners && c !in fans }
    val tip = if (total == 0) "No robots on this project" else (owners + fans).joinToString(", ") { it.id }
    E("div", "anchor") {
        Button({
            if (total == 1) classes("onerobot") else classes("chip", "robotsbtn"); attr("aria-haspopup", "menu"); attr("aria-expanded", open.toString())
            attr("title", tip); attr("aria-label", "Project robots ($total)")
            onClick { open = !open }
        }) {
            if (total == 1) {
                val only = (owners + fans).first().id
                Avatar(only, "s"); Span({ classes("hide-c") }) { T(space.ditto.web.ui.LocalPeople.current[only]?.name ?: only) }
            } else {
                Icon("smart_toy")
                Span({ classes("hide-c") }) { T("Robots") }
                E("b", "num") { T(total.toString()) }
                Icon("expand_more")
            }
        }
        if (open) {
            E("div", "scrim-clear", onClick = { open = false })
            Div({
                classes("pop", "sheet", "keymenu", "has-hints", "align-end", "robotsmenu")
                style { property("top", "36px") }
                attr("role", "menu"); attr("aria-label", "Project robots"); attr("tabindex", "-1")
                onKeyDown { e ->
                    // Its rows have buttons of their own, which Tab reaches.
                    if (e.key == "Tab") { e.stopPropagation(); return@onKeyDown }
                    val menu = e.currentTarget as? HTMLElement ?: return@onKeyDown
                    handleMenuKeyDown(e.nativeEvent as KeyboardEvent, menu, onClose = { open = false })
                }
                onMouseMove { e ->
                    val menu = e.currentTarget as? HTMLElement ?: return@onMouseMove
                    focusMenuRowOnHover(e.nativeEvent as MouseEvent, menu)
                }
                ref { el ->
                    val before = document.activeElement as? HTMLElement
                    el.focus()
                    onDispose { if (document.activeElement == null || document.activeElement === document.body) before?.focus() }
                }
            }) {
                ScrollHints("keymenu-scroll", nav = false) {
                    E("div", "mh") { T("Project robots") }
                    if (owners.isEmpty() && fans.isEmpty()) {
                        E("div", "small mut", "padding:6px 12px 10px") {
                            T(if (Projects.list.firstOrNull { it.id.equals(project, true) }?.shared == true) "Shared project, no owner" else "No coordinator yet")
                        }
                    }
                    owners.forEach { c ->
                        E("div", "mi", attrs = mapOf("role" to "menuitem", "tabindex" to "-1")) {
                            Avatar(c.id, "xs")
                            E("span", "grow ell who bot") { T(c.id) }
                            E("span", "small mut") { T("owner") }
                            if (canManage) Button({
                                classes("ib", "s"); attr("title", "Deregister ${c.id}"); attr("aria-label", "Deregister ${c.id}")
                                onClick { e -> e.stopPropagation(); removeOwner(c.id) }
                            }) { Icon("close", "s") }
                        }
                    }
                    fans.forEach { c ->
                        E("div", "mi", attrs = mapOf("role" to "menuitem", "tabindex" to "-1")) {
                            Avatar(c.id, "xs")
                            E("span", "grow ell who bot") { T(c.id) }
                            if (canManage) Button({
                                classes("ib", "s"); attr("title", "Remove ${c.id} from this project"); attr("aria-label", "Remove ${c.id} from this project")
                                onClick { e -> e.stopPropagation(); change(c.id, false) }
                            }) { Icon("close", "s") }
                        }
                    }
                    if (canManage && add.isNotEmpty()) {
                        E("div", "mdiv", attrs = mapOf("role" to "separator"))
                        E("div", "mh") { T("Add robot") }
                        add.forEach { c ->
                            E("div", "mi", attrs = mapOf("role" to "menuitem", "tabindex" to "-1"), onClick = { change(c.id, true) }) {
                                Icon("add", "s")
                                E("span", "grow ell who bot") { T(c.id) }
                                E("span", "small mut ell", "max-width:96px;flex:none") { T(Follows.projectName(c.project)) }
                            }
                        }
                    }
                }
            }
        }
    }
}
