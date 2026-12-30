package space.ditto.web.ui

import androidx.compose.runtime.Composable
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
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.dom.Input
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import space.ditto.web.LocalData
import space.ditto.web.Ui

/** Who to assign: anchored at the clicked button, for one item, starting from its current assignees. */
class AssignReq(val left: Double, val top: Double, val bottom: Double, val right: Double, val itemId: String, val current: List<String>)

object AssignPick {
    var req: AssignReq? by mutableStateOf(null)

    fun open(e: Event, itemId: String, current: List<String>) {
        e.stopPropagation(); e.preventDefault()
        val el = (e.target as? Element)?.closest("button") ?: return
        val r = el.getBoundingClientRect()
        req = AssignReq(r.left, r.top, r.bottom, r.right, itemId, current)
    }
}

private const val W = 300.0
private const val H = 380.0

/**
 * Assignee picker (members and coordinators, avatars, search). Each tick writes at once through
 * PATCH /api/items/{project}/{id} assign_add / assign_remove; the list stays open for more picks.
 */
@Composable
fun AssignLayer() {
    val scope = rememberCoroutineScope()
    val p = AssignPick.req ?: return
    val people = LocalPeople.current
    val data = LocalData.current
    var q by remember(p) { mutableStateOf("") }
    var activeIdx by remember(p) { mutableStateOf(0) }
    var chosen by remember(p) { mutableStateOf(p.current.toSet()) }
    var busy by remember(p) { mutableStateOf<String?>(null) }
    val vw = window.innerWidth.toDouble(); val vh = window.innerHeight.toDouble()
    val left = (p.right - W).coerceIn(8.0, (vw - W - 8).coerceAtLeast(8.0))
    val below = p.bottom + 6 + H <= vh - 8
    val top = if (below) p.bottom + 6 else (p.top - 6 - H).coerceAtLeast(8.0)
    val all = people.filter { (k, v) -> k == v.id && (v.reachableIn(space.ditto.web.Config.project) || k in chosen) }.values
        .sortedWith(compareBy({ it.id !in chosen }, { it.agent }, { it.name.lowercase() }))
    val needle = q.trim().lowercase()
    val shown = all.filter { needle.isEmpty() || it.name.lowercase().contains(needle) || it.id.lowercase().contains(needle) }
    if (activeIdx > shown.lastIndex) activeIdx = shown.lastIndex.coerceAtLeast(0)
    LaunchedEffect(activeIdx) {
        document.querySelector(".assignpick .apopt.kf")?.asDynamic()?.scrollIntoView(js("({block:'nearest'})"))
    }
    fun toggle(id: String) {
        if (busy != null) return
        val on = id !in chosen
        val targetReq = p
        val personName = people[id]?.name ?: id
        busy = id
        scope.launch {
            try {
                data.assign(targetReq.itemId, if (on) listOf(id) else emptyList(), if (on) emptyList() else listOf(id))
                if (AssignPick.req == targetReq) {
                    chosen = if (on) chosen + id else chosen - id
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                Ui.toast("Couldn't ${if (on) "assign" else "unassign"} $personName: ${t.message ?: "the server refused"}")
            } finally {
                if (AssignPick.req == targetReq) busy = null
            }
        }
    }
    key(p) { MenuScrim("pickscrim") { AssignPick.req = null } }
    E("div", "pop assignpick", "left:${left}px;top:${top}px;width:${W}px;max-height:${H}px;transform-origin:${if (below) "top" else "bottom"}",
        attrs = mapOf("role" to "dialog", "aria-label" to "Assignees")) {
        E("div", "aphead") {
            Icon("search", "s")
            Input(InputType.Search) {
                classes("apsearch"); placeholder("Assign ${space.ditto.web.Features.people("or coordinators")}"); value(q)
                onInput { q = it.value; activeIdx = 0 }
                ref { el -> (el as HTMLElement).focus(); onDispose { } }
                onKeyDown { e ->
                    when (e.key) {
                        "ArrowDown" -> { e.preventDefault(); if (shown.isNotEmpty()) activeIdx = (activeIdx + 1) % shown.size }
                        "ArrowUp" -> { e.preventDefault(); if (shown.isNotEmpty()) activeIdx = (activeIdx - 1 + shown.size) % shown.size }
                        "Enter" -> { e.preventDefault(); shown.getOrNull(activeIdx)?.let { toggle(it.id) } }
                        "Escape" -> {
                            e.preventDefault(); e.stopPropagation()
                            if (q.isNotEmpty()) { q = ""; activeIdx = 0 }
                            else AssignPick.req = null
                        }
                    }
                }
            }
        }
        E("div", "aplist", attrs = mapOf("role" to "listbox", "aria-multiselectable" to "true")) {
            if (shown.isEmpty()) E("div", "apempty small mut") { T(if (all.isEmpty()) "Nobody in the directory yet" else "No one matches") }
            shown.forEachIndexed { idx, person ->
                val on = person.id in chosen
                E("div", "apopt" + (if (on) " on" else "") + (if (idx == activeIdx) " kf" else "") + (if (busy == person.id) " busy" else ""),
                    attrs = mapOf("role" to "option", "aria-selected" to on.toString(), "data-nopop" to "", "data-id" to person.id),
                    onClick = { activeIdx = idx; toggle(person.id) }) {
                    E("span", "apcheck") { if (on) Icon("check", "s") }
                    Avatar(person.id, "s")
                    E("span", "apname" + if (person.agent) " who bot" else "") { T(person.name) }
                    E("span", "apid small mut") { T(if (person.agent) "coordinator" else "@${person.id}") }
                }
            }
        }
    }
}

/** The assignee avatars as a button that opens the picker; an empty item shows a small "assign" icon. */
@Composable
fun AssignButton(itemId: String, assignees: List<String>) {
    val people = LocalPeople.current
    val label = if (assignees.isEmpty()) "Assign" else "Assignees: " + assignees.joinToString { people[it]?.name ?: it }
    org.jetbrains.compose.web.dom.Button({
        classes("asg", "asgbtn"); if (assignees.isEmpty()) classes("none")
        attr("title", label); attr("aria-label", label); attr("aria-haspopup", "dialog"); attr("data-nopop", "")
        onClick { e -> AssignPick.open(e.nativeEvent, itemId, assignees) }
    }) {
        if (assignees.isEmpty()) Icon("person_add", "s") else Avatars(assignees)
    }
}
