package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import org.jetbrains.compose.web.dom.Div
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.T

private val AT_TOKEN = Regex("(^|[\\s(\\[{,;:])@([A-Za-z0-9._-]*)\$")
private val PAGE_TOKEN = Regex("\\[\\[([^\\[\\]\\n]*)\$")

/** A page that `[[` offers. */
class PageRef(val path: String, val title: String, val icon: String)

class PickOption(val id: String, val label: String, val insert: String, val bot: Boolean = false, val icon: String? = null, /** Explains a command. */ val note: String? = null)

/**
 * What can complete the text before the caret: [options] replace it from [start] on, under [heading].
 * With [enterSends] the text is whole already, so Enter doesn't choose.
 */
class TextPick(val start: Int, val options: List<PickOption>, val heading: String? = null, val enterSends: Boolean = false)

/** Finds what can complete the text `before` the caret; `whole` when that is all the text there is. */
typealias TextPicker = (before: String, whole: Boolean) -> TextPick?

/** Finds the people for `@` and the [pages] for `[[` that fit the text before the caret. */
@Composable
fun rememberTextPicker(pages: List<PageRef>): TextPicker {
    val people = LocalPeople.current
    val who = remember(people, Config.project) {
        people.values
            .filter { it.reachableIn(Config.project) }
            .sortedWith(compareBy<Person> { it.agent }.thenBy { it.name.lowercase() })
            .map { p -> PickOption(p.id, p.name.ifBlank { p.id }, "@${p.id} ", bot = p.agent || CoordDir.looksLikeCoordinator(p.id)) }
    }
    return { before, _ ->
        val page = if (pages.isEmpty()) null else PAGE_TOKEN.find(before)
        val at = if (page == null) AT_TOKEN.find(before) else null
        when {
            page != null -> {
                val q = page.groupValues[1].trim().lowercase()
                val found = pages.filter { it.path.lowercase().contains(q) || it.title.lowercase().contains(q) }.take(8)
                TextPick(page.range.first, found.map { PickOption(it.path, it.title, "[[${it.path}]]", icon = it.icon) })
            }
            at != null -> {
                val q = at.groupValues[2].lowercase()
                TextPick(at.range.first + at.groupValues[1].length, who.filter {
                    it.id.lowercase().startsWith(q) ||
                        it.label.lowercase().split(' ').any { w -> w.startsWith(q) } ||
                        (q.length >= 2 && it.id.lowercase().contains(q))
                }.take(8))
            }
            else -> null
        }?.takeIf { it.options.isNotEmpty() }
    }
}

@Composable
fun TextPickList(pick: TextPick, selected: Int, style: String? = null, onPick: (PickOption) -> Unit) {
    val options = pick.options
    val label = pick.heading ?: if (options.any { it.icon != null }) "Pages" else Features.people().replaceFirstChar { it.uppercase() }
    Div({
        classes("mentionpick")
        attr("data-nopop", ""); attr("role", "listbox"); attr("aria-label", label)
        if (style != null) attr("style", style)
        onMouseDown { it.preventDefault() } // the text keeps the focus
    }) {
        if (options.any { it.note != null }) E("div", "pickh") { T(label) }
        options.forEachIndexed { i, o ->
            E("div", "mi" + if (i == selected) " on" else "", attrs = mapOf("role" to "option", "aria-selected" to (i == selected).toString()), onClick = { onPick(o) }) {
                if (o.note != null) {
                    E("span", "cmdname") { T(o.label) }
                    E("span", "small mut cmdnote") { T(o.note) }
                    return@E
                }
                if (o.icon != null) Icon(o.icon, "s") else Avatar(o.id, "s")
                E("span", if (o.bot) "who bot" else "who") { T(o.label) }
                if (o.label != o.id) E("span", "small mut mono") { T(if (o.icon != null) o.id else "@${o.id}") }
                if (o.bot) E("span", "small mut end") { T("Coordinator") }
            }
        }
    }
}
