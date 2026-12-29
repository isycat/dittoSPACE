package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.document
import kotlinx.browser.window
import org.jetbrains.compose.web.dom.B
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.events.MouseEvent
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.EnumTag
import space.ditto.web.ui.FreeTag
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.Prio
import space.ditto.web.ui.ScrollHints
import space.ditto.web.ui.focusMenuRowOnHover
import space.ditto.web.ui.handleMenuKeyDown

/**
 * Shared Material 3 filter chips (`Priority`, `Type`, `Tags`, `Person`) used across Board, List, and Roadmap
 * (`DS-ALIGN-45`, `DS-ALIGN-49`). Reads and writes [BacklogPrefs.filter] so filters stay consistent across views.
 */
@Composable
internal fun PriorityFilterChip(ok: List<BoardRow>, filter: Filter) {
    var open by remember { mutableStateOf(false) }
    var alignRight by remember { mutableStateOf(false) }
    var clampLeft by remember { mutableStateOf<Int?>(null) }
    val on = (0..4).filter { filter.has("priority:P$it") }
    Div({ classes("anchor") }) {
        Button({
            classes("chip"); attr("title", "Priority"); attr("aria-label", "Priority"); attr("aria-pressed", on.isNotEmpty().toString()); attr("aria-haspopup", "menu"); attr("aria-expanded", open.toString())
            onClick { e ->
                if (!open) {
                    val rect = (e.nativeEvent.target as? org.w3c.dom.Element)?.closest("button")?.getBoundingClientRect()
                    val vw = window.innerWidth.toDouble()
                    if (rect != null && rect.left + 248.0 > vw) {
                        if (rect.right >= 248.0) { alignRight = true; clampLeft = null }
                        else { alignRight = false; clampLeft = (8.0 - rect.left).toInt() }
                    } else {
                        alignRight = false; clampLeft = null
                    }
                }
                open = !open
            }
        }) {
            if (on.isEmpty()) {
                Icon("keyboard_double_arrow_up")
            } else {
                on.forEachIndexed { idx, p ->
                    if (idx > 0) Span({ classes("mut") }) { Text(",") }
                    Prio(p)
                }
            }
            Icon("expand_more")
        }
        if (open) {
            Div({ classes("scrim-clear"); onClick { open = false } })
            Div({
                classes("pop", "sheet", "keymenu"); if (alignRight) classes("align-end")
                attr("role", "menu"); attr("tabindex", "-1")
                clampLeft?.let { dx -> style { property("left", "${dx}px") } }
                onKeyDown { e ->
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
                (0..4).forEach { p ->
                    val term = "priority:P$p"
                    val isOn = filter.has(term)
                    val n = ok.count { it.priority == p }
                    Div({
                        classes("mi"); if (isOn) classes("on"); attr("role", "menuitemcheckbox"); attr("aria-checked", isOn.toString()); attr("tabindex", "-1")
                        onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle(term)) }
                    }) {
                        Prio(p)
                        Span({ classes("ell") }) { Text(PRIO_NAME[p]) }
                        Span({ classes("mi-cnt", "num") }) { Text(n.toString()) }
                        if (isOn) Span({ classes("mchk") }) { Icon("check") }
                    }
                }
                if (on.isNotEmpty()) {
                    Div({ classes("mdiv"); attr("role", "separator") })
                    Div({
                        classes("mi", "mclear"); attr("role", "menuitem"); attr("tabindex", "-1")
                        onClick {
                            var t = BacklogPrefs.filter
                            on.forEach { p -> t = Filter(t).toggle("priority:P$p") }
                            BacklogPrefs.setFilter(t)
                        }
                    }) {
                        Icon("close"); Span({ classes("grow") }) { Text("Clear") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun KeyFilterChip(key: String, label: String, values: List<String>, enumKey: String? = null) {
    if (values.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    var alignRight by remember { mutableStateOf(false) }
    var clampLeft by remember { mutableStateOf<Int?>(null) }
    val counts = values.groupingBy { it }.eachCount().entries.sortedWith(compareBy({ -it.value }, { it.key }))
    val f = Filter(BacklogPrefs.filter)
    val active = counts.count { f.has("$key:${it.key.lowercase()}") }
    Div({ classes("anchor") }) {
        Button({
            classes("chip"); attr("aria-pressed", (active > 0).toString()); attr("aria-haspopup", "menu"); attr("aria-expanded", open.toString())
            onClick { e ->
                if (!open) {
                    val rect = (e.nativeEvent.target as? org.w3c.dom.Element)?.closest("button")?.getBoundingClientRect()
                    val vw = window.innerWidth.toDouble()
                    if (rect != null && rect.left + 248.0 > vw) {
                        if (rect.right >= 248.0) { alignRight = true; clampLeft = null }
                        else { alignRight = false; clampLeft = (8.0 - rect.left).toInt() }
                    } else {
                        alignRight = false; clampLeft = null
                    }
                }
                open = !open
            }
        }) {
            if (active > 0) Icon("check")
            Span { Text(label) }
            if (active > 0) B({ classes("num") }) { Text(active.toString()) }
            Icon("expand_more")
        }
        if (open) {
            Div({ classes("scrim-clear"); onClick { open = false } })
            Div({
                classes("pop", "sheet", "keymenu", "has-hints"); if (alignRight) classes("align-end")
                attr("role", "menu"); attr("tabindex", "-1")
                clampLeft?.let { dx -> style { property("left", "${dx}px") } }
                onKeyDown { e ->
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
                    counts.forEach { (v, n) ->
                        val term = "$key:${v.lowercase()}"
                        val on = f.has(term)
                        Div({
                            classes("mi"); if (on) classes("on"); attr("role", "menuitemcheckbox"); attr("aria-checked", on.toString()); attr("tabindex", "-1")
                            onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle(term)) }
                        }) {
                            when {
                                key == "type" -> {
                                    KindBadge(v)
                                    Span({ classes("ell") }) { Text(v.replaceFirstChar { it.uppercase() }) }
                                }
                                key == "tag" -> FreeTag(v)
                                enumKey != null -> EnumTag(enumKey, v)
                                else -> Span({ classes("ell") }) { Text(v) }
                            }
                            Span({ classes("mi-cnt", "num") }) { Text(n.toString()) }
                            if (on) Span({ classes("mchk") }) { Icon("check") }
                        }
                    }
                    if (active > 0) {
                        Div({ classes("mdiv"); attr("role", "separator") })
                        Div({
                            classes("mi", "mclear"); attr("role", "menuitem"); attr("tabindex", "-1")
                            onClick {
                                var t = BacklogPrefs.filter
                                counts.filter { f.has("$key:${it.key.lowercase()}") }.forEach { t = Filter(t).toggle("$key:${it.key.lowercase()}") }
                                BacklogPrefs.setFilter(t)
                            }
                        }) {
                            Icon("close"); Span({ classes("grow") }) { Text("Clear") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AssigneeFilterChip(ok: List<BoardRow>, filter: Filter, me: String?, isOwner: Boolean) {
    var open by remember { mutableStateOf(false) }
    var alignRight by remember { mutableStateOf(false) }
    var clampLeft by remember { mutableStateOf<Int?>(null) }
    val names = LocalPeople.current
    val meCount = ok.count { r -> Filter.matchesAttention(r, "me", me, isOwner) }
    val assignedIds = ok.flatMap { it.assignees }.map { it.lowercase() }.toSet()
    val candidateKeys = ok.flatMap { r ->
        r.assignees + r.enumTags["waiting"].orEmpty().filterNot { it.equals("none", ignoreCase = true) }
    }.filter { v ->
        me.isNullOrBlank() || !v.equals(me, ignoreCase = true)
    }.distinctBy { it.lowercase() }
    val others = candidateKeys
        .map { v -> v to ok.count { r -> Filter.matchesAttention(r, v, me, isOwner) } }
        .filter { it.second > 0 }
        .sortedWith(compareBy({ -it.second }, { it.first.lowercase() }))
    val meOn = filter.has("attention:me")
    val active = (if (meOn) 1 else 0) + others.count { filter.has("attention:${it.first.lowercase()}") }
    Div({ classes("anchor") }) {
        Button({
            classes("chip"); attr("title", "Attention (assignee or waiting)"); attr("aria-label", "Attention (assignee or waiting)"); attr("aria-pressed", (active > 0).toString()); attr("aria-haspopup", "menu"); attr("aria-expanded", open.toString())
            onClick { e ->
                if (!open) {
                    val rect = (e.nativeEvent.target as? org.w3c.dom.Element)?.closest("button")?.getBoundingClientRect()
                    val vw = window.innerWidth.toDouble()
                    if (rect != null && rect.left + 248.0 > vw) {
                        if (rect.right >= 248.0) { alignRight = true; clampLeft = null }
                        else { alignRight = false; clampLeft = (8.0 - rect.left).toInt() }
                    } else {
                        alignRight = false; clampLeft = null
                    }
                }
                open = !open
            }
        }) {
            Icon("person"); if (active > 0) B({ classes("num") }) { Text("$active") }; Icon("expand_more")
        }
        if (open) {
            Div({ classes("scrim-clear"); onClick { open = false } })
            Div({
                classes("pop", "sheet", "keymenu", "has-hints"); if (alignRight) classes("align-end")
                attr("role", "menu"); attr("tabindex", "-1")
                clampLeft?.let { dx -> style { property("left", "${dx}px") } }
                onKeyDown { e ->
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
                    Div({
                        classes("mi"); if (meOn) classes("on"); attr("role", "menuitemcheckbox"); attr("aria-checked", meOn.toString()); attr("tabindex", "-1")
                        onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle("attention:me")) }
                    }) {
                        Icon("person", "s")
                        Span({ classes("ell") }) { Text("Me") }
                        Span({ classes("mi-cnt", "num") }) { Text(meCount.toString()) }
                        if (meOn) Span({ classes("mchk") }) { Icon("check") }
                    }
                    if (others.isNotEmpty()) {
                        Div({ classes("mdiv"); attr("role", "separator") })
                        others.forEach { (v, n) ->
                            val term = "attention:${v.lowercase()}"
                            val on = filter.has(term)
                            val isPerson = v in names || v.lowercase() in assignedIds
                            val displayName = names[v]?.name ?: v
                            Div({
                                classes("mi"); if (on) classes("on"); attr("role", "menuitemcheckbox"); attr("aria-checked", on.toString()); attr("tabindex", "-1")
                                onClick { BacklogPrefs.setFilter(Filter(BacklogPrefs.filter).toggle(term)) }
                            }) {
                                if (isPerson) {
                                    Avatar(v, "xs")
                                    Span({ classes("ell") }) { Text(displayName) }
                                } else {
                                    Span({ classes("etag", "e-waiting") }) { Text(v) }
                                }
                                Span({ classes("mi-cnt", "num") }) { Text(n.toString()) }
                                if (on) Span({ classes("mchk") }) { Icon("check") }
                            }
                        }
                    }
                    if (active > 0) {
                        Div({ classes("mdiv"); attr("role", "separator") })
                        Div({
                            classes("mi", "mclear"); attr("role", "menuitem"); attr("tabindex", "-1")
                            onClick {
                                var t = BacklogPrefs.filter
                                if (meOn) t = Filter(t).toggle("attention:me")
                                others.filter { filter.has("attention:${it.first.lowercase()}") }.forEach { t = Filter(t).toggle("attention:${it.first.lowercase()}") }
                                BacklogPrefs.setFilter(t)
                            }
                        }) {
                            Icon("close"); Span({ classes("grow") }) { Text("Clear") }
                        }
                    }
                }
            }
        }
    }
}
