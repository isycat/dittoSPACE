package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.web.events.SyntheticEvent
import kotlinx.browser.window
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.attributes.rows
import org.jetbrains.compose.web.dom.TextArea
import org.w3c.dom.HTMLTextAreaElement
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.T

private val AT_TOKEN = Regex("(^|[\\s(\\[{,;:])@([A-Za-z0-9._-]*)\$")

/**
 * TextArea with Slack-style `@mention` autocomplete (people + coordinators)
 * and Markdown keyboard shortcuts (`Ctrl/Cmd+B/I/E/K`).
 */
@Composable
fun MentionTextArea(
    value: String,
    onValue: (String) -> Unit,
    placeholderText: String,
    ariaLabel: String,
    textareaClass: String = "inp",
    rowCount: Int = 4,
    minHeight: String? = null,
    height: String? = null,
    onPasteImage: ((SyntheticEvent<*>) -> Unit)? = null,
    onSubmit: (() -> Unit)? = null,
    onEscape: (() -> Unit)? = null,
    onTextareaRef: ((HTMLTextAreaElement?) -> Unit)? = null,
) {
    val people = LocalPeople.current
    val cands = remember(people) {
        people.values
            .sortedWith(compareBy<Person> { it.agent }.thenBy { it.name.lowercase() })
            .map { p -> MentionCand("@", p.id, p.name.ifBlank { p.id }, p.agent || CoordDir.looksLikeCoordinator(p.id)) }
    }
    var caret by remember { mutableStateOf(value.length) }
    var pickIdx by remember { mutableStateOf(0) }
    var pickOff by remember { mutableStateOf(false) }
    var elRef by remember { mutableStateOf<HTMLTextAreaElement?>(null) }

    val safeCaret = caret.coerceIn(0, value.length)
    val tok = AT_TOKEN.find(value.take(safeCaret))
    val q = tok?.groupValues?.get(2)?.lowercase() ?: ""
    val matches = if (tok == null || pickOff) emptyList() else cands.filter {
        it.id.lowercase().startsWith(q) ||
            it.label.lowercase().split(' ').any { w -> w.startsWith(q) } ||
            (q.length >= 2 && it.id.lowercase().contains(q))
    }.take(8)

    fun accept(c: MentionCand) {
        val m = tok ?: return
        val start = m.range.first + m.groupValues[1].length
        val before = value.substring(0, start)
        val after = value.substring(safeCaret)
        val ins = "@${c.id} "
        onValue(before + ins + after.trimStart())
        val pos = before.length + ins.length
        caret = pos
        pickIdx = 0
        pickOff = false
        window.setTimeout({
            elRef?.let {
                it.focus()
                it.setSelectionRange(pos, pos)
            }
        }, 0)
    }

    E("div", "anchor", "width:100%") {
        TextArea(value) {
            classes(textareaClass)
            rows(if (height != null) 1 else rowCount)
            placeholder(placeholderText)
            attr("aria-label", ariaLabel)
            if (minHeight != null || height != null) {
                style {
                    if (minHeight != null) property("min-height", minHeight)
                    if (height != null) property("height", height)
                }
            }
            ref { el ->
                elRef = el
                onTextareaRef?.invoke(el)
                onDispose {
                    elRef = null
                    onTextareaRef?.invoke(null)
                }
            }
            onInput {
                onValue(it.value)
                caret = it.target.selectionStart ?: it.value.length
                pickOff = false
                pickIdx = 0
            }
            onClick { e -> caret = (e.target as? HTMLTextAreaElement)?.selectionStart ?: caret }
            onKeyUp { e ->
                if (e.key in setOf("ArrowLeft", "ArrowRight", "Home", "End")) {
                    caret = (e.target as? HTMLTextAreaElement)?.selectionStart ?: caret
                }
            }
            if (onPasteImage != null) onPaste { onPasteImage(it) }
            onKeyDown { e ->
                if (matches.isNotEmpty()) {
                    when (e.key) {
                        "ArrowDown" -> { e.preventDefault(); pickIdx = (pickIdx + 1) % matches.size; return@onKeyDown }
                        "ArrowUp" -> { e.preventDefault(); pickIdx = (pickIdx - 1 + matches.size) % matches.size; return@onKeyDown }
                        "Enter", "Tab" -> { e.preventDefault(); accept(matches[pickIdx.coerceIn(0, matches.size - 1)]); return@onKeyDown }
                        "Escape" -> { e.preventDefault(); e.stopPropagation(); pickOff = true; return@onKeyDown }
                    }
                }
                if (MarkdownShortcuts.handle(e, value, onValue)) return@onKeyDown
                if (e.key == "Escape" && onEscape != null) { e.preventDefault(); onEscape(); return@onKeyDown }
                if (e.key == "Enter" && (e.ctrlKey || e.metaKey) && onSubmit != null) { e.preventDefault(); onSubmit() }
            }
        }
        if (matches.isNotEmpty()) E("div", "mentionpick", attrs = mapOf("data-nopop" to "", "role" to "listbox", "aria-label" to Features.people().replaceFirstChar { it.uppercase() })) {
            matches.forEachIndexed { i, c ->
                E("div", "mi" + if (i == pickIdx.coerceIn(0, matches.size - 1)) " on" else "", attrs = mapOf("role" to "option"), onClick = { accept(c) }) {
                    Avatar(c.id, "s")
                    E("span", if (c.bot) "who bot" else "who") { T(c.label) }
                    if (c.label != c.id) E("span", "small mut mono") { T("@${c.id}") }
                    if (c.bot) E("span", "small mut end") { T("Coordinator") }
                }
            }
        }
    }
}
