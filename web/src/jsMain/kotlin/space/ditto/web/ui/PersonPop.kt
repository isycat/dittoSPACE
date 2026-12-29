package space.ditto.web.ui

import space.ditto.web.statusShown
import space.ditto.web.wakeBroken
import space.ditto.web.wakeCause
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import org.w3c.dom.Element
import space.ditto.web.ApiChat
import space.ditto.web.Config
import space.ditto.web.Load
import space.ditto.web.Permissions
import space.ditto.web.Ui
import space.ditto.web.parseCoord
import space.ditto.web.statusTone
import space.ditto.web.useApi

/**
 * Slack-style profile popover: any element with data-pid (avatars, names, @mention chips) opens it on click
 * One delegated listener, so every screen gets it. Elements inside [data-nopop] keep their own click.
 */
object PersonPop {
    class At(val id: String, val left: Double, val top: Double, val bottom: Double)
    var at: At? by mutableStateOf(null)
    private var installed = false

    fun install() {
        if (installed) return
        installed = true
        document.addEventListener("click", { e ->
            val t = e.target as? Element ?: return@addEventListener
            val el = t.closest("[data-pid]") ?: return@addEventListener
            if (el.closest("[data-nopop]") != null || el.closest(".pop") != null) return@addEventListener
            val me: dynamic = e
            if (me.ctrlKey == true || me.metaKey == true) return@addEventListener
            e.preventDefault(); e.stopPropagation()
            val r: dynamic = el.asDynamic().getBoundingClientRect()
            at = At(el.getAttribute("data-pid") ?: return@addEventListener, (r.left as Number).toDouble(), (r.top as Number).toDouble(), (r.bottom as Number).toDouble())
        }, js("({capture:true})"))
    }
}

private const val POP_W = 300

@Composable
fun PersonPopLayer() {
    val a = PersonPop.at ?: return
    val p = LocalPeople.current[a.id]
    val agent = isCoordinator(a.id, LocalPeople.current)
    val name = p?.name ?: a.id
    val coords = if (agent) useApi("/api/coordinators") { (it.coordinators as Array<dynamic>).map(::parseCoord) } else null
    val c = (coords as? Load.Ready)?.value?.firstOrNull { it.id == a.id }
    val vw = window.innerWidth.toDouble(); val vh = window.innerHeight.toDouble()
    val left = a.left.coerceIn(8.0, (vw - POP_W - 8).coerceAtLeast(8.0))
    val below = a.bottom + 8 + 220 <= vh
    val pos = if (below) "top:${a.bottom + 6}px" else "bottom:${vh - a.top + 6}px"
    key(a) { MenuScrim("pickscrim") { PersonPop.at = null } }
    E("div", "pop personpop", "left:${left}px;$pos;width:${POP_W}px;transform-origin:${if (below) "top" else "bottom"} left", attrs = mapOf("role" to "dialog", "aria-label" to name)) {
        E("div", "row", "gap:12px") {
            Avatar(a.id, "l")
            E("div", "grow", "min-width:0") {
                E("div", "ell" + if (agent) " who bot" else "", "font-weight:600;font-size:16px") { T(name) }
                E("div", "small mut mono") { T("@${a.id}") }
            }
        }
        E("div", "row wrap small", "gap:6px;margin-top:10px") {
            if (agent) E("span", "pill ter") { T("Coordinator") } else E("span", "pill" + if (p?.role == "owner") " pri" else "") { T(if (p?.role == "owner") "Owner" else "Member") }
            if (c != null) { val (tone, label) = c.statusShown(); E("span", "pill $tone") { T(label) } }
        }
        if (agent) E("dl", "pp-dl small") {
            val project = c?.project ?: p?.role
            if (!project.isNullOrEmpty()) { E("dt") { T("Project") }; E("dd") { T(project) } }
            if (c != null) { E("dt") { T("Runtime") }; E("dd") { T(c.runtimeLabel) } }
            if (c != null && c.follows.any { !it.equals(c.project, true) }) { E("dt") { T("Joined") }; E("dd") { T(c.follows.filter { !it.equals(c.project, true) }.joinToString { space.ditto.web.Follows.projectName(it) }) } }
            if (c?.pauseReason != null) { E("dt") { T("Paused") }; E("dd") { T(c.pauseReason) } }
            if (c != null && c.wakeBroken) { E("dt") { T("Wake") }; E("dd", style = "color:var(--warn)") { T(wakeCause(c.wakeState, c.wakeFix, c.wakeProblem, c.wakeTrigger, c.oldTaskWakes) ?: "Its wakes need a repair") } }
        }
        val canDm = if (agent) Permissions.can("CHAT_DM_ROBOT") else Permissions.can("CHAT_DM_HUMAN")
        val canDetails = agent && Permissions.can("ROBOTS_READ")
        if (canDm || canDetails) E("div", "row", "gap:8px;margin-top:12px") {
            if (canDm) E("button", "btn sm tonal grow", onClick = { PersonPop.at = null; message(a.id, name) }) { Icon("forum"); E("span") { T("Message") } }
            if (canDetails) E("button", "btn sm out", onClick = { PersonPop.at = null; Ui.navigate("/coordinators?c=${a.id}") }) { Icon("smart_toy"); E("span") { T("Details") } }
        }
    }
}

/** Opens (or creates) the DM with [id] through POST /api/chat/dms, then goes there. */
private fun message(id: String, name: String) {
    if (Config.demo && !Config.demoApi) { Ui.navigate("/chat"); return }
    MainScope().launch {
        try { Ui.navigate("/chat/" + ApiChat.openDm(id)) }
        catch (e: Throwable) { Ui.toast("Could not open a message to $name: ${e.message}") }
    }
}
