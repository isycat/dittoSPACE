package space.ditto.web

import androidx.compose.web.events.SyntheticEvent
import kotlinx.browser.window
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.events.KeyboardEvent

/**
 * Standard Markdown WYSIWYG keyboard shortcuts for all Markdown textareas (DS-25):
 * - Ctrl/Cmd+B: **bold**
 * - Ctrl/Cmd+I: *italic*
 * - Ctrl/Cmd+E or Ctrl/Cmd+`: `inline code`
 * - Ctrl/Cmd+K: [text](url)
 * - Ctrl/Cmd+Shift+S or Ctrl/Cmd+Shift+X: ~~strikethrough~~
 */
object MarkdownShortcuts {
    fun handle(e: SyntheticEvent<*>, value: String, onChange: (String) -> Unit): Boolean {
        val ke = e.nativeEvent as? KeyboardEvent ?: return false
        if (!(ke.ctrlKey || ke.metaKey) || ke.altKey) return false
        val ta = e.target as? HTMLTextAreaElement ?: return false
        val key = ke.key.lowercase()

        val spec: Triple<String, String, String>? = when {
            !ke.shiftKey && key == "b" -> Triple("**", "**", "bold")
            !ke.shiftKey && key == "i" -> Triple("*", "*", "italic")
            !ke.shiftKey && (key == "e" || key == "`") -> Triple("`", "`", "code")
            ke.shiftKey && (key == "s" || key == "x") -> Triple("~~", "~~", "text")
            !ke.shiftKey && key == "k" -> {
                e.preventDefault()
                applyLink(ta, value, onChange)
                return true
            }
            else -> null
        }
        val (prefix, suffix, placeholder) = spec ?: return false
        e.preventDefault()
        applyWrap(ta, value, prefix, suffix, placeholder, onChange)
        return true
    }

    private fun applyWrap(
        ta: HTMLTextAreaElement,
        value: String,
        prefix: String,
        suffix: String,
        placeholder: String,
        onChange: (String) -> Unit,
    ) {
        val start = (ta.selectionStart ?: value.length).coerceIn(0, value.length)
        val end = (ta.selectionEnd ?: start).coerceIn(start, value.length)
        val selected = value.substring(start, end)
        val before = value.substring(0, start)
        val after = value.substring(end)

        // Toggle off if already wrapped with the same marker.
        if (before.endsWith(prefix) && after.startsWith(suffix)) {
            val next = before.dropLast(prefix.length) + selected + after.drop(suffix.length)
            val ns = start - prefix.length
            val ne = end - prefix.length
            onChange(next)
            restoreSelection(ta, ns, ne)
            return
        }
        if (selected.length >= prefix.length + suffix.length && selected.startsWith(prefix) && selected.endsWith(suffix)) {
            val inner = selected.substring(prefix.length, selected.length - suffix.length)
            val next = before + inner + after
            onChange(next)
            restoreSelection(ta, start, start + inner.length)
            return
        }

        val inner = selected.ifEmpty { placeholder }
        val next = before + prefix + inner + suffix + after
        val ns = start + prefix.length
        val ne = ns + inner.length
        onChange(next)
        restoreSelection(ta, ns, ne)
    }

    private fun applyLink(
        ta: HTMLTextAreaElement,
        value: String,
        onChange: (String) -> Unit,
    ) {
        val start = (ta.selectionStart ?: value.length).coerceIn(0, value.length)
        val end = (ta.selectionEnd ?: start).coerceIn(start, value.length)
        val selected = value.substring(start, end)
        val before = value.substring(0, start)
        val after = value.substring(end)
        val label = selected.ifEmpty { "link text" }
        val inserted = "[$label](https://)"
        val next = before + inserted + after
        val urlStart = start + label.length + 3
        val urlEnd = urlStart + "https://".length
        onChange(next)
        restoreSelection(ta, urlStart, urlEnd)
    }

    private fun restoreSelection(ta: HTMLTextAreaElement, start: Int, end: Int) {
        window.requestAnimationFrame {
            ta.focus()
            ta.setSelectionRange(start, end)
        }
    }
}
