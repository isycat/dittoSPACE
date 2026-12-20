package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Button
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.T
import space.ditto.web.ui.openMenu
import kotlin.js.json

/**
 * Project subscriptions ("follows", owner 16:06/16:53): a coordinator always follows its own project and can opt in to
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
                Button({ classes("x"); attr("title", "Leave ${Follows.projectName(p)}"); attr("aria-label", "Leave ${Follows.projectName(p)}"); onClick { change(p, false) } }) { Icon("close", "s") }
            }
        }
        val others = Projects.list.filter { pi -> !pi.hidden && !pi.id.equals(mainProject, true) && subs.none { it.equals(pi.id, true) } }
        if (others.isNotEmpty()) Button({
            classes("chip", "add"); attr("aria-haspopup", "menu")
            onClick { e -> openMenu(e.nativeEvent, others.map { pi -> MenuItem("add", pi.name) { change(pi.id, true) } }) }
        }) { Icon("add", "s"); T("Join a project") }
    }
}

/** On a project page: who coordinates it, who follows it, and "Add coordinator" to make another one follow. */
@Composable
fun ProjectFollowers(project: String) {
    if (Config.demo && !Config.demoApi) return
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { if (!Follows.loaded) try { Follows.refresh() } catch (_: Throwable) { } }
    if (!Follows.loaded) return
    val owners = Follows.owners(project)
    val fans = Follows.followers(project)
    val isOwner = (Session.state as? SessionState.Member)?.role == "owner"
    fun change(c: String, on: Boolean) = scope.launch {
        try { Follows.set(c, project, on); Ui.toast(if (on) "$c joined ${Follows.projectName(project)}" else "$c left ${Follows.projectName(project)}") }
        catch (e: Throwable) { Ui.toast("Couldn't change who joined: ${e.message}") }
    }
    fun removeOwner(c: String) {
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
    E("div", "projfollow row wrap", attrs = mapOf("aria-label" to "Coordinators and followers")) {
        if (owners.isEmpty()) E("span", "chip fixed", title = "No coordinator owns this project") { T(if (Projects.list.firstOrNull { it.id.equals(project, true) }?.shared == true) "Shared, no owner" else "No coordinator") }
        owners.forEach { c ->
            E("span", "chip fixed", title = "${c.id} coordinates this project") {
                Avatar(c.id, "xs"); T(c.id)
                if (isOwner) Button({ classes("x"); attr("title", "Deregister ${c.id}"); attr("aria-label", "Deregister ${c.id}"); onClick { removeOwner(c.id) } }) { Icon("close", "s") }
            }
        }
        fans.forEach { c ->
            E("span", "chip", title = "${c.id} joined this project") {
                Avatar(c.id, "xs"); T(c.id)
                Button({ classes("x"); attr("title", "Remove ${c.id} from this project"); attr("aria-label", "Remove ${c.id} from this project"); onClick { change(c.id, false) } }) { Icon("close", "s") }
            }
        }
        val add = Follows.coords.filter { c -> c !in owners && c !in fans }
        if (add.isNotEmpty()) Button({
            classes("chip", "add"); attr("aria-haspopup", "menu"); attr("title", "Add coordinator"); attr("aria-label", "Add coordinator")
            onClick { e -> openMenu(e.nativeEvent, add.map { c -> MenuItem("smart_toy", "${c.id} · ${Follows.projectName(c.project)}") { change(c.id, true) } }) }
        }) { Span({ classes("addbot"); attr("aria-hidden", "true") }) { T("🤖"); Span({ classes("plus") }) { T("+") } } }
    }
}
