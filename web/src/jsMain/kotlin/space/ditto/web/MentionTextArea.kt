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
import space.ditto.web.ui.E

/**
 * TextArea with Slack-style autocomplete (`@` people + coordinators, `[[` the given [pages])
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
    pages: List<PageRef> = emptyList(),
    pickStyle: String? = null,
    onSave: (() -> Unit)? = null,
    /** Offers these instead of people and [pages]. */
    ownPicker: TextPicker? = null,
    /** Enter alone submits, and Shift+Enter makes a new line. */
    enterSubmits: Boolean = false,
) {
    val picker = ownPicker ?: rememberTextPicker(pages)
    var caret by remember { mutableStateOf(value.length) }
    var pickIdx by remember { mutableStateOf(0) }
    var pickOff by remember { mutableStateOf(false) }
    var elRef by remember { mutableStateOf<HTMLTextAreaElement?>(null) }

    val safeCaret = caret.coerceIn(0, value.length)
    val pick = if (pickOff) null else picker(value.take(safeCaret), safeCaret == value.length)
    val matches = pick?.options.orEmpty()

    fun accept(o: PickOption) {
        val before = value.substring(0, pick?.start ?: return)
        val after = value.substring(safeCaret)
        onValue(before + o.insert + if (o.insert.endsWith(" ")) after.trimStart() else after)
        val pos = before.length + o.insert.length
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
                if ((e.nativeEvent as? org.w3c.dom.events.KeyboardEvent)?.isComposing == true) return@onKeyDown
                if (matches.isNotEmpty() && !(e.key == "Enter" && (e.shiftKey && enterSubmits || pick?.enterSends == true))) {
                    when (e.key) {
                        "ArrowDown" -> { e.preventDefault(); pickIdx = (pickIdx + 1) % matches.size; return@onKeyDown }
                        "ArrowUp" -> { e.preventDefault(); pickIdx = (pickIdx - 1 + matches.size) % matches.size; return@onKeyDown }
                        "Enter", "Tab" -> { e.preventDefault(); accept(matches[pickIdx.coerceIn(0, matches.size - 1)]); return@onKeyDown }
                        "Escape" -> { e.preventDefault(); e.stopPropagation(); pickOff = true; return@onKeyDown }
                    }
                }
                if (MarkdownShortcuts.handle(e, value, onValue)) return@onKeyDown
                if (onSave != null && e.key == "s" && (e.ctrlKey || e.metaKey)) { e.preventDefault(); onSave(); return@onKeyDown }
                if (e.key == "Escape" && onEscape != null) { e.preventDefault(); onEscape(); return@onKeyDown }
                if (e.key == "Enter" && (e.ctrlKey || e.metaKey || enterSubmits && !e.shiftKey) && onSubmit != null) { e.preventDefault(); onSubmit() }
            }
        }
        if (pick != null) TextPickList(pick, pickIdx.coerceIn(0, matches.size - 1), pickStyle) { accept(it) }
    }
}
