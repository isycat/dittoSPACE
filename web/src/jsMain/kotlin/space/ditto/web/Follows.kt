package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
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

    suspend fun set(coord: String, project: String, on: Boolean) {
        val d = api("PUT", "/api/coordinators/$coord/subscriptions", json("project" to project, "on" to on))
        val c = parseCoord(if (d.coordinator != null) d.coordinator else d)
        if (c.id.isEmpty()) { refresh(); return }
        coords = if (coords.any { it.id == c.id }) coords.map { if (it.id == c.id) c else it } else coords + c
    }

    fun projectName(id: String) = Projects.list.firstOrNull { it.id.equals(id, true) }?.name ?: id
    fun followers(project: String) = coords.filter { !it.project.equals(project, true) && it.subscriptions.any { s -> s.equals(project, true) } }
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
            try { Follows.set(coordId, p, on); Ui.toast(if (on) "$coordId now follows ${Follows.projectName(p)}" else "$coordId no longer follows ${Follows.projectName(p)}"); onChanged() }
            catch (e: Throwable) { Ui.toast("Couldn't change what $coordId follows: ${e.message}") }
            finally { busy = false }
        }
    }
    E("div", "follows row wrap") {
        E("span", "chip fixed", title = "Its own project. Always followed.") { Icon("lock", "s"); T(Follows.projectName(mainProject)) }
        subs.filter { !it.equals(mainProject, true) }.forEach { p ->
            E("span", "chip") {
                T(Follows.projectName(p))
                Button({ classes("x"); attr("title", "Stop following ${Follows.projectName(p)}"); attr("aria-label", "Stop following ${Follows.projectName(p)}"); onClick { change(p, false) } }) { Icon("close", "s") }
            }
        }
        val others = Projects.list.filter { pi -> !pi.hidden && !pi.id.equals(mainProject, true) && subs.none { it.equals(pi.id, true) } }
        if (others.isNotEmpty()) Button({
            classes("chip", "add"); attr("aria-haspopup", "menu")
            onClick { e -> openMenu(e.nativeEvent, others.map { pi -> MenuItem("add", pi.name) { change(pi.id, true) } }) }
        }) { Icon("add", "s"); T("Follow a project") }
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
    fun change(c: String, on: Boolean) = scope.launch {
        try { Follows.set(c, project, on); Ui.toast(if (on) "$c now follows ${Follows.projectName(project)}" else "$c no longer follows ${Follows.projectName(project)}") }
        catch (e: Throwable) { Ui.toast("Couldn't change followers: ${e.message}") }
    }
    E("div", "projfollow row wrap", attrs = mapOf("aria-label" to "Coordinators and followers")) {
        owners.forEach { c -> E("span", "chip fixed", title = "${c.id} coordinates this project") { Avatar(c.id, "xs"); T(c.id) } }
        fans.forEach { c ->
            E("span", "chip", title = "${c.id} follows this project") {
                Avatar(c.id, "xs"); T(c.id)
                Button({ classes("x"); attr("title", "Stop ${c.id} following"); attr("aria-label", "Stop ${c.id} following"); onClick { change(c.id, false) } }) { Icon("close", "s") }
            }
        }
        val add = Follows.coords.filter { c -> c !in owners && c !in fans }
        if (add.isNotEmpty()) Button({
            classes("chip", "add"); attr("aria-haspopup", "menu"); attr("title", "Make another coordinator follow this project")
            onClick { e -> openMenu(e.nativeEvent, add.map { c -> MenuItem("smart_toy", "${c.id} · ${Follows.projectName(c.project)}") { change(c.id, true) } }) }
        }) { Icon("add", "s"); T("Add coordinator") }
    }
}
