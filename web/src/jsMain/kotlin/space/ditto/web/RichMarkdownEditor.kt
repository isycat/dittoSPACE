package space.ditto.web

import space.ditto.web.ui.tip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.web.events.SyntheticEvent
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.ButtonType
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.attributes.type
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import org.w3c.dom.Element
import org.w3c.dom.HTMLDivElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.Node
import org.w3c.dom.Range
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.parsing.DOMParser
import space.ditto.web.ui.Icon

enum class RichEditorMode { Rich, Markdown }

/**
 * Markdown <-> editable HTML for [RichMarkdownEditor]. The text is read by the same parser as the read view and
 * written back as plain Markdown. [canEditLive] tells whether that round trip keeps a text's meaning: footnotes,
 * most raw HTML or an escaped `*`, for example, only survive in Source mode.
 *
 * In a document ([asDocument], a wiki page) a single line break in the text is only a space, so a break has to be written out.
 */
class RichMarkdownCodec private constructor(private val asDocument: Boolean) {
    companion object {
        private val NOTE = RichMarkdownCodec(asDocument = false)
        private val DOCUMENT = RichMarkdownCodec(asDocument = true)
        fun of(asDocument: Boolean) = if (asDocument) DOCUMENT else NOTE

        private val BETWEEN_TAGS = Regex("\\s*\\n\\s*")
        private val TASK_LINE = Regex(" ${Markdown.TASK_LINE}=\"\\d+\"")
        private val BLOCK_TAGS = setOf("P", "DIV", "H1", "H2", "H3", "H4", "H5", "H6", "UL", "OL", "BLOCKQUOTE", "PRE", "HR", "TABLE")
        private val OPEN_FENCE = Regex("^ {0,3}(`{3,})[^`\\n]*$")
        /** A line that goes on with the list, quote or table above it. */
        private val PART_OF_BLOCK = Regex("^\\s*(?:[-*+>|]|\\d{1,9}[.)] )")
    }

    private val lineBreak = if (asDocument) "\\\n" else "\n"


    fun markdownToRichHtml(md: String): String =
        if (md.isBlank()) "" else Markdown.parseToHtml(md, breaks = !asDocument)

    fun canEditLive(md: String): Boolean {
        if (md.isBlank()) return true
        return try {
            val html = markdownToRichHtml(md)
            // The Live editor would load a picture from another site; the read view shows it as a link. Looked up in a
            // separate document, because an <img> made in the page starts loading at once.
            val images = DOMParser().parseFromString(html, "text/html").querySelectorAll("img")
            val ownImages = (0 until images.length).all { i ->
                val src = (images.item(i) as Element).getAttribute("src").orEmpty()
                src.startsWith("/") && !src.startsWith("//")
            }
            if (!ownImages) return false
            val host = document.createElement("div") as HTMLElement
            Sanitize.renderSanitizedHtml(host, html)
            sameHtml(Markdown.parseToHtml(richDomToMarkdown(host), breaks = !asDocument), Markdown.parseToHtml(md, breaks = !asDocument))
        } catch (e: Throwable) {
            console.error("markdown could not be opened in the Live editor", e)
            false
        }
    }

    private fun sameHtml(a: String, b: String): Boolean = comparable(a) == comparable(b)

    private fun comparable(html: String) = html.replace("<br />", "<br>").replace(TASK_LINE, "").replace(BETWEEN_TAGS, "\n").trim()

    private data class BlockPiece(val text: String, val softDiv: Boolean = false, val blank: Boolean = false)

    fun richDomToMarkdown(root: HTMLElement): String {
        return joinBlocks(collectBlocks(root)).replace("\u00A0", " ").trimEnd('\n', ' ', '\t')
    }

    private fun joinBlocks(pieces: List<BlockPiece>): String {
        val sb = StringBuilder()
        var prev: BlockPiece? = null
        var fence = "" // open since a line of typed or pasted backticks; everything in it stays as it is
        for (p in pieces) {
            if (fence.isNotEmpty() && p.softDiv) {
                sb.append("\n").append(p.text)
                if (p.text.trim().let { it.startsWith(fence) && it.all { c -> c == '`' } }) fence = ""
                prev = p
                continue
            }
            if (p.blank) {
                if (sb.isNotEmpty() && !sb.endsWith("\n\n")) {
                    if (sb.endsWith("\n")) sb.append("\n") else sb.append("\n\n")
                }
                prev = p
                continue
            }
            if (sb.isNotEmpty()) {
                val sep = when {
                    prev?.blank == true -> if (sb.endsWith("\n\n")) "" else "\n\n"
                    p.softDiv && prev?.softDiv == true && (!asDocument || (PART_OF_BLOCK in p.text && PART_OF_BLOCK in prev.text)) -> "\n"
                    else -> "\n\n"
                }
                sb.append(sep)
            }
            sb.append(p.text)
            if (p.softDiv && !asDocument) fence = OPEN_FENCE.find(p.text)?.groupValues?.get(1).orEmpty()
            prev = p
        }
        return sb.toString()
    }

    private fun collectBlocks(container: Node): List<BlockPiece> {
        val out = mutableListOf<BlockPiece>()
        val inlineBuf = StringBuilder()

        fun flushInline() {
            val s = cleanTrailingBr(inlineBuf.toString()).trimEnd(' ', '\t')
            // Browsers leave the first line bare and put each next one in a <div>.
            if (s.isNotEmpty()) out += BlockPiece(s, softDiv = true)
            inlineBuf.clear()
        }

        val children = container.childNodes
        for (idx in 0 until children.length) {
            val child = children.item(idx) ?: continue
            if (child.nodeType == Node.TEXT_NODE) {
                val raw = child.nodeValue ?: ""
                if (raw.isBlank() && '\n' in raw) continue // the line between two blocks
                val txt = inlineText(raw, afterBreak = inlineBuf.endsWith("\n"))
                if (txt.isNotEmpty()) inlineBuf.append(txt)
            } else if (child.nodeType == Node.ELEMENT_NODE) {
                val el = child as Element
                val tag = el.tagName.uppercase()
                if (tag in BLOCK_TAGS) {
                    flushInline()
                    when (tag) {
                        "H1", "H2", "H3", "H4", "H5", "H6" -> {
                            val lvl = tag.substring(1).toInt()
                            val content = serializeInlineChildren(el).trim()
                            if (content.isNotEmpty()) out += BlockPiece("${"#".repeat(lvl)} $content")
                        }
                        "PRE" -> {
                            val codeText = MarkdownTyping.codeText(el).replace('\u00A0', ' ').replace(MarkdownTyping.EDGE, "").trimEnd('\n')
                            val lang = el.querySelector("code")?.className.orEmpty().split(' ').firstOrNull { it.startsWith("language-") }.orEmpty().removePrefix("language-")
                            var fence = "```"
                            while (fence in codeText) fence += "`"
                            out += BlockPiece("$fence$lang\n$codeText\n$fence")
                        }
                        "UL" -> {
                            val items = serializeList(el, ordered = false)
                            if (items.isNotEmpty()) out += BlockPiece(items)
                        }
                        "OL" -> {
                            val items = serializeList(el, ordered = true)
                            if (items.isNotEmpty()) out += BlockPiece(items)
                        }
                        "BLOCKQUOTE" -> {
                            val inner = joinBlocks(collectBlocks(el)).trim()
                            if (inner.isNotEmpty()) {
                                val quoted = inner.split('\n').joinToString("\n") { line ->
                                    if (line.isBlank()) ">" else "> $line"
                                }
                                out += BlockPiece(quoted)
                            }
                        }
                        "TABLE" -> {
                            val table = serializeTable(el)
                            if (table.isNotEmpty()) out += BlockPiece(table)
                        }
                        "HR" -> out += BlockPiece("---")
                        "P", "DIV" -> {
                            if (hasBlockChild(el)) {
                                out += collectBlocks(el)
                            } else {
                                val content = serializeInlineChildren(el).trimEnd(' ', '\t')
                                if (content.isBlank()) {
                                    out += BlockPiece("", softDiv = tag == "DIV", blank = true)
                                } else {
                                    out += BlockPiece(content, softDiv = tag == "DIV")
                                }
                            }
                        }
                    }
                } else {
                    inlineBuf.append(serializeInlineNode(el))
                }
            }
        }
        flushInline()
        return out
    }

    private fun hasBlockChild(el: Element): Boolean {
        val children = el.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i) ?: continue
            if (n.nodeType == Node.ELEMENT_NODE && (n as Element).tagName.uppercase() in BLOCK_TAGS) return true
        }
        return false
    }

    private fun Element.childElements(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

    private fun serializeList(listEl: Element, ordered: Boolean): String {
        val items = listEl.childElements()
        val gap = if (items.any { li -> li.childElements().any { it.tagName == "P" } }) "\n\n" else "\n"
        val out = StringBuilder()
        var num = if (ordered) listEl.getAttribute("start")?.toIntOrNull() ?: 1 else 1
        var marker = "- "
        fun add(prefix: String, content: String, indent: Int) {
            if (content.isBlank()) return
            if (out.isNotEmpty()) out.append(if (prefix.isBlank()) "\n" else gap)
            out.append(prefix).append(content.split('\n').mapIndexed { i, line -> if (i == 0 || line.isEmpty()) line else " ".repeat(indent) + line }.joinToString("\n"))
        }
        for (item in items) when (item.tagName.uppercase()) {
            "LI" -> {
                marker = if (ordered) "$num. " else "- "
                val content = collectBlocks(item).filter { !it.blank }.joinToString(gap) { it.text }.trim()
                if (content.isNotEmpty()) num++
                add(marker, content, marker.length)
            }
            // Browsers put a list that was indented in the editor next to its item instead of inside it.
            "UL", "OL" -> add(" ".repeat(marker.length), serializeList(item, item.tagName.uppercase() == "OL"), marker.length)
        }
        return out.toString()
    }

    private fun serializeTable(table: Element): String {
        val found = table.querySelectorAll("tr")
        val rows = (0 until found.length).map { r -> (found.item(r) as Element).childElements() }.filter { it.isNotEmpty() }
        val head = rows.firstOrNull() ?: return ""
        fun line(cells: List<String>) = cells.joinToString(" | ", "| ", " |")
        fun text(cell: Element) = serializeInlineChildren(cell).trim().replace(lineBreak, " ").replace("\n", " ").replace("|", "\\|")
        val rule = head.map { cell ->
            when (cell.getAttribute("align")) { "left" -> ":--"; "center" -> ":-:"; "right" -> "--:"; else -> "---" }
        }
        return (listOf(line(head.map(::text)), line(rule)) + rows.drop(1).map { line(it.map(::text)) }).joinToString("\n")
    }

    /** Text as the editor shows it: a line end inside it is only a space, or nothing right after a `<br>`. */
    private fun inlineText(raw: String, afterBreak: Boolean): String {
        val text = raw.replace('\u00A0', ' ').replace(MarkdownTyping.EDGE, "")
        val rest = if (afterBreak) text.removePrefix("\n") else text
        return if (asDocument) rest else rest.replace('\n', ' ')
    }

    private fun serializeInlineChildren(el: Node): String {
        val sb = StringBuilder()
        val children = el.childNodes
        val len = children.length
        for (i in 0 until len) {
            val child = children.item(i) ?: continue
            // Ignore a single trailing sentinel <br> that browsers place at the end of editable blocks.
            if (i == len - 1 && child.nodeType == Node.ELEMENT_NODE && (child as Element).tagName.uppercase() == "BR") {
                continue
            }
            sb.append(if (child.nodeType == Node.TEXT_NODE) inlineText(child.nodeValue ?: "", afterBreak = sb.endsWith("\n")) else serializeInlineNode(child))
        }
        return sb.toString()
    }

    private fun serializeInlineNode(node: Node): String {
        if (node.nodeType == Node.TEXT_NODE) {
            return (node.nodeValue ?: "").replace('\u00A0', ' ').replace(MarkdownTyping.EDGE, "")
        }
        if (node.nodeType != Node.ELEMENT_NODE) return ""
        val el = node as Element
        return when (el.tagName.uppercase()) {
            "BR" -> lineBreak
            "INPUT" -> if (el.hasAttribute("checked")) "[x]" else "[ ]"
            // Markdown has no sign of its own for these.
            "KBD", "SUB", "SUP", "MARK", "INS", "U" -> {
                val tag = el.tagName.lowercase()
                serializeInlineChildren(el).let { if (it.isBlank()) it else "<$tag>$it</$tag>" }
            }
            "STRONG", "B" -> wrapInline(serializeInlineChildren(el), "**")
            "EM", "I" -> wrapInline(serializeInlineChildren(el), "*")
            "DEL", "S", "STRIKE" -> wrapInline(serializeInlineChildren(el), "~~")
            "CODE" -> {
                val inner = (el.textContent ?: "").replace('\u00A0', ' ').replace(MarkdownTyping.EDGE, "")
                if (inner.isEmpty()) "" else if (inner.contains('`')) "`` $inner ``" else "`$inner`"
            }
            "A" -> {
                val href = Sanitize.safeUrl(el.getAttribute("href"), allowRelative = true, allowFragment = false).orEmpty()
                val label = serializeInlineChildren(el).trim()
                val title = el.getAttribute("title")?.replace("\"", "\\\"")
                when {
                    href.isNotEmpty() && !title.isNullOrBlank() -> "[${label.ifEmpty { href }}]($href \"$title\")"
                    href.isEmpty() -> label
                    label.isEmpty() -> "[$href]($href)"
                    label == href && href.startsWith("http") -> href
                    else -> "[$label]($href)"
                }
            }
            "IMG" -> {
                val src = stripBasePath(Sanitize.safeImageUrl(el.getAttribute("src")).orEmpty())
                if (src.isEmpty()) "" else {
                    val alt = el.getAttribute("alt").orEmpty().ifBlank { "image" }
                    "![$alt]($src)"
                }
            }
            "SPAN" -> {
                val style = (el.asDynamic().style)
                val fw = (style?.fontWeight as? String).orEmpty().lowercase()
                val fs = (style?.fontStyle as? String).orEmpty().lowercase()
                val td = (style?.textDecoration as? String).orEmpty().lowercase()
                var s = serializeInlineChildren(el)
                if (fw == "bold" || (fw.toIntOrNull() ?: 0) >= 600) s = wrapInline(s, "**")
                if (fs == "italic") s = wrapInline(s, "*")
                if (td.contains("line-through")) s = wrapInline(s, "~~")
                s
            }
            else -> serializeInlineChildren(el)
        }
    }

    private fun wrapInline(s: String, marker: String): String {
        if (s.isBlank()) return s
        val leading = s.takeWhile { it == ' ' || it == '\t' }
        val trailing = s.takeLastWhile { it == ' ' || it == '\t' }
        val core = s.substring(leading.length, s.length - trailing.length)
        if (core.isEmpty()) return s
        return "$leading$marker$core$marker$trailing"
    }

    private fun cleanTrailingBr(s: String): String {
        var out = s
        while (out.endsWith("\n")) out = out.removeSuffix(lineBreak).removeSuffix("\n")
        return out
    }
}

private fun showInRich(el: HTMLElement, html: String) {
    Sanitize.renderSanitizedHtml(el, html)
    val boxes = el.querySelectorAll("input")
    for (i in 0 until boxes.length) (boxes.item(i) as HTMLInputElement).disabled = false
}

/** Where the caret stands in the Live editor: in the text [node] at [end], with [before] in front of it. */
private class LiveCaret(val node: Node, val end: Int, val before: String, val whole: Boolean, val style: String?)

/** Changes the text of a [RichMarkdownEditor] from outside it, at once. */
class RichEditorHandle {
    internal var replace: (String) -> Unit = {}
    internal var insertText: (String) -> Unit = {}

    /** Puts [text] in place of everything, with the caret after it. */
    fun set(text: String) = replace(text)

    /** Inserts [text] where the caret is, or last was. */
    fun insert(text: String) = insertText(text)
}

private class RichSyncState(
    var lastMd: String = "",
    var currentValue: String = "",
    var onValue: (String) -> Unit = {},
) {
    /** Texts on their way to the owner. With fast typing an older one comes back after a newer one was typed. */
    val underway = mutableSetOf<String>()
}

/** The input events of typing, as opposed to undo, paste or deleting. */
private val TYPED = setOf("insertText", "insertCompositionText")

private fun pictures(files: dynamic): List<dynamic> =
    if (files == null) emptyList() else (js("Array").from(files) as Array<dynamic>).filter { Sanitize.isAllowedUploadMime(it?.type as? String) }

private val SOURCE_HEADING_RE = Regex("^#{1,6}[ \\t]+")
private val SOURCE_BULLET_RE = Regex("^[-*] ")
private val SOURCE_QUOTE_RE = Regex("^> ?")

/**
 * Reusable Material 3 WYSIWYG + Markdown source editor.
 *
 * - Defaults to Live WYSIWYG mode with a segmented M3 `Live | Source` toggle.
 * - Both Live and Source modes provide the full M3 formatting toolbar (Bold, Italic,
 *   Strikethrough, Inline Code, Heading, Bullet List, Quote, Link, and optional Attach Image).
 * - Source mode delegates to [MentionTextArea] so `@mention` autocomplete and
 *   Markdown keyboard shortcuts work seamlessly.
 * - Preserves image paste and drag-and-drop in BOTH modes.
 * - `@` offers people and `[[` the given [pages], in both modes.
 * - [asDocument]: the text is a wiki page, where single line breaks flow together.
 * - Markdown turns into formatting while it is typed in Live mode ([MarkdownTyping]).
 * - [message]: a chat message. Enter submits and Shift+Enter makes a new line, and there is no toolbar.
 *   [picker] offers its own completions, and [onFiles] gets pasted and dropped pictures.
 */
@Composable
fun RichMarkdownEditor(
    value: String,
    onValue: (String) -> Unit,
    placeholderText: String,
    ariaLabel: String,
    minHeight: String = "120px",
    rowCount: Int = 5,
    allowImages: Boolean = true,
    embedded: Boolean = false,
    asDocument: Boolean = false,
    autofocus: Boolean = false,
    pages: List<PageRef> = emptyList(),
    uploadImage: suspend (dynamic) -> String = { ChatImages.uploadGeneral(it) },
    onUploadingChange: ((Boolean) -> Unit)? = null,
    onSubmit: (() -> Unit)? = null,
    onSave: (() -> Unit)? = null,
    onEscape: (() -> Unit)? = null,
    message: Boolean = false,
    picker: TextPicker? = null,
    onFiles: ((List<dynamic>) -> Unit)? = null,
    handle: RichEditorHandle? = null,
) {
    val codec = RichMarkdownCodec.of(asDocument)
    val findOptions = picker ?: rememberTextPicker(pages)
    var caretAt by remember { mutableStateOf<LiveCaret?>(null) }
    fun currentPick(): TextPick? = caretAt?.let { findOptions(it.before, it.whole) }
    var pickIdx by remember { mutableStateOf(0) }
    var mode by remember { mutableStateOf(if (codec.canEditLive(value)) RichEditorMode.Rich else RichEditorMode.Markdown) }
    var lockedHeight by remember { mutableStateOf<String?>(null) }
    var rootEl by remember { mutableStateOf<HTMLDivElement?>(null) }
    var bodyHost by remember { mutableStateOf<HTMLElement?>(null) }
    var richEl by remember { mutableStateOf<HTMLDivElement?>(null) }
    var sourceEl by remember { mutableStateOf<HTMLTextAreaElement?>(null) }
    var focused by remember { mutableStateOf(false) }
    var kbBottom by remember { mutableStateOf(0) }
    val syncState = remember { RichSyncState(lastMd = "\u0000__init__") }
    syncState.currentValue = value
    syncState.onValue = onValue
    var uploading by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var linkOpen by remember { mutableStateOf(false) }
    var linkUrl by remember { mutableStateOf("") }
    var typing by remember { mutableStateOf<MarkdownTyping?>(null) }
    var leftAt by remember { mutableStateOf<Range?>(null) } // the caret when the focus went elsewhere
    var focusSource by remember { mutableStateOf(false) }
    var focusLive by remember { mutableStateOf(false) }
    var savedRange by remember { mutableStateOf<Range?>(null) }
    var sourceSelStart by remember { mutableStateOf<Int?>(null) }
    var sourceSelEnd by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()

    fun setUploading(v: Boolean) {
        uploading = v
        onUploadingChange?.invoke(v)
    }

    fun show(el: HTMLElement, md: String) {
        showInRich(el, codec.markdownToRichHtml(md))
        if (message) MarkdownTyping(el).splitLines()
        syncState.lastMd = md
        syncState.underway.clear()
    }

    fun emitFromRich(clean: Boolean = true, deleted: Boolean = false) {
        val el = richEl ?: return
        if (clean) Sanitize.sanitizeElementInPlace(el)
        val md = codec.richDomToMarkdown(el)
        // An empty list, quote or heading stays until something is typed in it, or until it is deleted.
        if (md.isEmpty() && el.querySelector(if (deleted) "img, ul, ol" else "img, ul, ol, blockquote, pre, h1, h2, h3") == null) {
            if (el.firstChild != null) Sanitize.renderSanitizedHtml(el, "")
        }
        val before = syncState.lastMd
        syncState.lastMd = md
        if (md != before) {
            syncState.underway += md
            syncState.onValue(md)
        }
    }

    fun findPick() {
        pickIdx = 0
        val sel = window.asDynamic().getSelection()
        val node = sel?.anchorNode as? Node
        val body = bodyHost
        if (node == null || body == null || sel.isCollapsed != true || node.nodeType != Node.TEXT_NODE || richEl?.contains(node) != true || node.parentElement?.closest("code") != null) {
            caretAt = null
            return
        }
        fun plain(text: String) = text.replace('\u00A0', ' ').replace(MarkdownTyping.EDGE, "")
        val end = sel.anchorOffset as Int
        val before = plain(node.nodeValue.orEmpty().take(end))
        val style = if (message) null else {
            val caret = (sel.getRangeAt(0) as Range).getBoundingClientRect()
            val box = body.getBoundingClientRect()
            val left = max(0.0, min(caret.left - box.left, box.width - 320))
            "top:${caret.bottom - box.top + 6}px;bottom:auto;left:${left}px;right:auto;width:320px;max-width:100%;transform-origin:top"
        }
        caretAt = LiveCaret(node, end, before, before == plain(richEl?.textContent.orEmpty()), style)
    }

    fun acceptPick(o: PickOption) {
        val at = caretAt ?: return
        val found = currentPick() ?: return
        caretAt = null
        richEl?.focus()
        val text = at.node.nodeValue.orEmpty()
        val range = document.createRange()
        range.setStart(at.node, (at.end - (at.before.length - found.start)).coerceIn(0, at.end))
        val spaceFollows = o.insert.endsWith(" ") && text.getOrNull(at.end).let { it == ' ' || it == '\u00A0' }
        range.setEnd(at.node, if (spaceFollows) at.end + 1 else at.end)
        val sel = window.asDynamic().getSelection()
        sel.removeAllRanges()
        sel.addRange(range)
        document.execCommand("insertText", false, o.insert)
        emitFromRich()
    }

    handle?.replace = { text ->
        val el = richEl
        if (el != null && codec.canEditLive(text)) {
            show(el, text)
            caretAt = null
            typing?.caretToEnd()
        } else {
            focusSource = true
            if (el != null) mode = RichEditorMode.Markdown
            else sourceEl?.let { ta -> window.setTimeout({ ta.focus(); ta.setSelectionRange(ta.value.length, ta.value.length) }, 50) }
        }
        syncState.onValue(text)
    }
    handle?.insertText = { text ->
        val el = richEl
        if (el != null) {
            val at = leftAt?.takeIf { el.contains(it.startContainer) }
            val inside = document.activeElement === el
            el.focus()
            val sel = window.asDynamic().getSelection()
            if (!inside && at != null) { sel.removeAllRanges(); sel.addRange(at) } else if (!inside) typing?.caretToEnd()
            document.execCommand("insertText", false, text)
        } else sourceEl?.let { ta ->
            val cur = syncState.currentValue
            val s = (ta.selectionStart ?: cur.length).coerceIn(0, cur.length)
            val e = (ta.selectionEnd ?: s).coerceIn(s, cur.length)
            syncState.onValue(cur.take(s) + text + cur.drop(e))
            window.setTimeout({ ta.focus(); ta.setSelectionRange(s + text.length, s + text.length) }, 50)
        }
    }

    DisposableEffect(Unit) {
        val timer = if (autofocus) window.setTimeout({
            if (message && richEl != null) typing?.caretToEnd() else (richEl ?: sourceEl)?.focus()
        }, 0) else null
        onDispose { timer?.let { window.clearTimeout(it) } }
    }

    // Sync external value changes (initial load, reset after submit, image append, mode switch) into contentEditable.
    DisposableEffect(value, mode, richEl) {
        if (mode == RichEditorMode.Rich) {
            val el = richEl
            if (el != null && focusLive) { focusLive = false; el.focus() }
            if (value == syncState.lastMd) syncState.underway.clear()
            if (value in syncState.underway) {
                // The newer text is what counts.
            } else if (el != null && value != syncState.lastMd && !codec.canEditLive(value)) {
                mode = RichEditorMode.Markdown
            } else if (el != null && value != syncState.lastMd) {
                show(el, value)
            }
        } else if (message && value.isEmpty()) {
            // Sent: the next message starts in Live again.
            focusLive = document.activeElement === sourceEl
            mode = RichEditorMode.Rich
        } else {
            syncState.lastMd = "\u0000__markdown__"
        }
        onDispose { }
    }

    // Track focus within this editor (across Live contentEditable, Source textarea, and link bar)
    // with a short blur grace window so tapping toolbar buttons or switching modes never flickers.
    DisposableEffect(rootEl) {
        val el = rootEl ?: return@DisposableEffect onDispose { }
        var blurTimer: Int? = null

        fun cancelBlur() {
            blurTimer?.let {
                window.clearTimeout(it)
                blurTimer = null
            }
        }

        val onFocusIn: (org.w3c.dom.events.Event) -> Unit = {
            cancelBlur()
            focused = true
        }
        val onFocusOut: (org.w3c.dom.events.Event) -> Unit = {
            cancelBlur()
            blurTimer = window.setTimeout({
                blurTimer = null
                val active = document.activeElement
                if (active == null || !el.contains(active)) {
                    focused = false
                }
            }, 120)
        }

        val active = document.activeElement
        if (active != null && el.contains(active)) {
            focused = true
        }

        el.addEventListener("focusin", onFocusIn)
        el.addEventListener("focus", onFocusIn, true)
        el.addEventListener("focusout", onFocusOut)
        onDispose {
            cancelBlur()
            el.removeEventListener("focusin", onFocusIn)
            el.removeEventListener("focus", onFocusIn, true)
            el.removeEventListener("focusout", onFocusOut)
        }
    }

    // Track visualViewport so the mobile accessory toolbar sits flush above the virtual keyboard.
    DisposableEffect(focused) {
        if (!focused) {
            kbBottom = 0
            return@DisposableEffect onDispose { }
        }
        val vv = window.asDynamic().visualViewport
        fun updateKbBottom() {
            if (vv == null) {
                kbBottom = 0
                return
            }
            val vvHeight = (vv.height as? Number)?.toDouble()
            val vvTop = (vv.offsetTop as? Number)?.toDouble() ?: 0.0
            if (vvHeight == null) {
                kbBottom = 0
                return
            }
            val raw = window.innerHeight.toDouble() - (vvHeight + vvTop)
            kbBottom = if (raw.isFinite()) max(0, raw.roundToInt()) else 0
        }
        updateKbBottom()
        val listener: (org.w3c.dom.events.Event) -> Unit = { updateKbBottom() }
        if (vv != null) {
            vv.addEventListener("resize", listener)
            vv.addEventListener("scroll", listener)
        }
        window.addEventListener("resize", listener)
        onDispose {
            if (vv != null) {
                vv.removeEventListener("resize", listener)
                vv.removeEventListener("scroll", listener)
            }
            window.removeEventListener("resize", listener)
        }
    }

    fun focusRich() {
        focused = true
        richEl?.focus()
    }

    fun commitSourceEdit(next: String, selStart: Int, selEnd: Int) {
        focused = true
        syncState.onValue(next)
        val clampedStart = selStart.coerceIn(0, next.length)
        val clampedEnd = selEnd.coerceIn(clampedStart, next.length)
        window.setTimeout({
            sourceEl?.let { ta ->
                ta.focus()
                ta.setSelectionRange(clampedStart, clampedEnd)
            }
        }, 0)
    }

    fun sourceToggleInlineWrap(marker: String, placeholder: String) {
        val cur = syncState.currentValue
        val ta = sourceEl
        val start = (ta?.selectionStart ?: cur.length).coerceIn(0, cur.length)
        val end = (ta?.selectionEnd ?: start).coerceIn(start, cur.length)
        val selected = cur.substring(start, end)
        val before = cur.substring(0, start)
        val after = cur.substring(end)

        val wrappedOutside = when (marker) {
            "*" -> before.takeLastWhile { it == '*' }.length % 2 == 1 &&
                after.takeWhile { it == '*' }.length % 2 == 1
            "`" -> before.endsWith("`") && !before.endsWith("``") &&
                after.startsWith("`") && !after.startsWith("``")
            else -> before.endsWith(marker) && after.startsWith(marker)
        }
        if (wrappedOutside) {
            val next = before.dropLast(marker.length) + selected + after.drop(marker.length)
            commitSourceEdit(next, start - marker.length, end - marker.length)
            return
        }

        val wrappedInside = selected.length >= marker.length * 2 && when (marker) {
            "*" -> selected.takeWhile { it == '*' }.length % 2 == 1 &&
                selected.takeLastWhile { it == '*' }.length % 2 == 1
            "`" -> selected.startsWith("`") && !selected.startsWith("``") &&
                selected.endsWith("`") && !selected.endsWith("``")
            else -> selected.startsWith(marker) && selected.endsWith(marker)
        }
        if (wrappedInside) {
            val inner = selected.substring(marker.length, selected.length - marker.length)
            val next = before + inner + after
            commitSourceEdit(next, start, start + inner.length)
            return
        }

        val inner = selected.ifEmpty { placeholder }
        val next = before + marker + inner + marker + after
        val ns = start + marker.length
        commitSourceEdit(next, ns, ns + inner.length)
    }

    fun sourceToggleCode() {
        val cur = syncState.currentValue
        val ta = sourceEl
        val start = (ta?.selectionStart ?: cur.length).coerceIn(0, cur.length)
        val end = (ta?.selectionEnd ?: start).coerceIn(start, cur.length)
        val selected = cur.substring(start, end)
        val before = cur.substring(0, start)
        val after = cur.substring(end)

        if (selected.contains('\n')) {
            if (before.endsWith("```\n") && after.startsWith("\n```")) {
                val next = before.dropLast(4) + selected + after.drop(4)
                commitSourceEdit(next, start - 4, end - 4)
                return
            }
            if (selected.startsWith("```\n") && selected.endsWith("\n```") && selected.length >= 8) {
                val inner = selected.substring(4, selected.length - 4)
                val next = before + inner + after
                commitSourceEdit(next, start, start + inner.length)
                return
            }
            val open = if (before.isNotEmpty() && !before.endsWith("\n")) "\n```\n" else "```\n"
            val close = if (after.isNotEmpty() && !after.startsWith("\n")) "\n```\n" else "\n```"
            val next = before + open + selected + close + after
            val ns = start + open.length
            commitSourceEdit(next, ns, ns + selected.length)
            return
        }
        sourceToggleInlineWrap("`", "code")
    }

    fun sourceToggleLinePrefix(prefix: String, stripRegex: Regex) {
        val cur = syncState.currentValue
        val ta = sourceEl
        val start = (ta?.selectionStart ?: cur.length).coerceIn(0, cur.length)
        val end = (ta?.selectionEnd ?: start).coerceIn(start, cur.length)
        val lineStart = if (start <= 0) 0 else cur.lastIndexOf('\n', start - 1) + 1
        val effEnd = if (end > start && cur[end - 1] == '\n') end - 1 else end
        val lineEnd = cur.indexOf('\n', effEnd).let { if (it < 0) cur.length else it }

        val block = cur.substring(lineStart, lineEnd)
        val lines = block.split('\n')
        val nonBlank = lines.filter { it.isNotBlank() }
        val targets = nonBlank.ifEmpty { lines }
        val allHave = targets.all { stripRegex.containsMatchIn(it) }

        var startShift = 0
        var endShift = 0
        var origPos = lineStart
        val newLines = lines.map { line ->
            val newLine = when {
                allHave -> line.replaceFirst(stripRegex, "")
                lines.size > 1 && line.isBlank() -> line
                else -> prefix + line
            }
            val delta = newLine.length - line.length
            if (delta > 0) {
                if (start >= origPos) startShift += delta
                if (end >= origPos) endShift += delta
            } else if (delta < 0) {
                val removed = -delta
                if (start > origPos) startShift -= min(removed, start - origPos)
                if (end > origPos) endShift -= min(removed, end - origPos)
            }
            origPos += line.length + 1
            newLine
        }

        val next = cur.substring(0, lineStart) + newLines.joinToString("\n") + cur.substring(lineEnd)
        commitSourceEdit(next, start + startShift, end + endShift)
    }

    fun execCmd(cmd: String, arg: String? = null) {
        focusRich()
        document.asDynamic().execCommand(cmd, false, arg)
        emitFromRich()
    }

    fun isInsideTag(tagName: String): Element? {
        val sel = window.asDynamic().getSelection() ?: return null
        if ((sel.rangeCount as Int) == 0) return null
        var node: Node? = sel.anchorNode as? Node
        val root = richEl ?: return null
        while (node != null && node != root) {
            if (node.nodeType == Node.ELEMENT_NODE && (node as Element).tagName.uppercase() == tagName) {
                return node
            }
            node = node.parentNode
        }
        return null
    }

    fun toggleHeading() {
        focusRich()
        val inH = isInsideTag("H1") ?: isInsideTag("H2") ?: isInsideTag("H3") ?: isInsideTag("H4")
        document.asDynamic().execCommand("formatBlock", false, if (inH != null) "<p>" else "<h1>")
        emitFromRich()
    }

    fun toggleQuote() {
        focusRich()
        val bq = isInsideTag("BLOCKQUOTE")
        if (bq != null) {
            // Unwrap blockquote cleanly.
            val parent = bq.parentNode
            if (parent != null) {
                while (bq.firstChild != null) {
                    parent.insertBefore(bq.firstChild!!, bq)
                }
                parent.removeChild(bq)
            }
            emitFromRich()
        } else {
            document.asDynamic().execCommand("formatBlock", false, "<blockquote>")
            emitFromRich()
        }
    }

    fun toggleInlineCode() {
        focusRich()
        val sel = window.asDynamic().getSelection() ?: return
        if ((sel.rangeCount as Int) == 0) return
        val existing = isInsideTag("CODE")
        if (existing != null) {
            val parent = existing.parentNode ?: return
            val txt = document.createTextNode(existing.textContent ?: "")
            parent.replaceChild(txt, existing)
            val range = document.createRange()
            range.setStart(txt, txt.length)
            range.collapse(true)
            sel.removeAllRanges()
            sel.addRange(range)
            emitFromRich()
            return
        }
        val range = sel.getRangeAt(0) as Range
        val selectedText = range.toString()
        val codeEl = document.createElement("code")
        codeEl.textContent = selectedText.ifEmpty { "code" }
        range.deleteContents()
        range.insertNode(codeEl)
        if (selectedText.isEmpty()) sel.selectAllChildren(codeEl) else typing?.stepOutOf(codeEl)
        emitFromRich()
    }

    fun openLinkBar() {
        if (mode == RichEditorMode.Markdown) {
            val cur = syncState.currentValue
            val ta = sourceEl
            val s = (ta?.selectionStart ?: cur.length).coerceIn(0, cur.length)
            val e = (ta?.selectionEnd ?: s).coerceIn(s, cur.length)
            sourceSelStart = s
            sourceSelEnd = e
            savedRange = null
            val selected = cur.substring(s, e).trim()
            linkUrl = if (selected.startsWith("http://", ignoreCase = true) || selected.startsWith("https://", ignoreCase = true)) {
                selected
            } else {
                "https://"
            }
            linkOpen = true
            return
        }
        sourceSelStart = null
        sourceSelEnd = null
        val sel = window.asDynamic().getSelection()
        if (sel != null && (sel.rangeCount as Int) > 0) {
            savedRange = (sel.getRangeAt(0) as Range).cloneRange()
        } else {
            savedRange = null
        }
        val existingA = isInsideTag("A")
        linkUrl = existingA?.getAttribute("href").orEmpty().ifBlank { "https://" }
        linkOpen = true
    }

    fun cancelLinkBar() {
        linkOpen = false
        savedRange = null
        if (mode == RichEditorMode.Markdown) {
            val s = sourceSelStart
            val e = sourceSelEnd
            sourceSelStart = null
            sourceSelEnd = null
            focused = true
            window.setTimeout({
                sourceEl?.let { ta ->
                    ta.focus()
                    if (s != null && e != null) {
                        val len = ta.value.length
                        val cs = s.coerceIn(0, len)
                        val ce = e.coerceIn(cs, len)
                        ta.setSelectionRange(cs, ce)
                    }
                }
            }, 0)
        } else {
            sourceSelStart = null
            sourceSelEnd = null
            focusRich()
        }
    }

    fun insertLink() {
        val raw = linkUrl.trim()
        if (raw.isEmpty() || raw == "https://") {
            cancelLinkBar()
            return
        }
        val lower = raw.lowercase()
        val candidate = if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:") || raw.contains(':')) {
            raw
        } else {
            "https://$raw"
        }
        val url = Sanitize.safeUrl(candidate, allowRelative = false, allowFragment = false)
        if (url == null) {
            Ui.toast("Invalid link URL (use https://, http://, or mailto:)")
            cancelLinkBar()
            return
        }
        linkOpen = false
        if (mode == RichEditorMode.Markdown) {
            val cur = syncState.currentValue
            val s = (sourceSelStart ?: sourceEl?.selectionStart ?: cur.length).coerceIn(0, cur.length)
            val e = (sourceSelEnd ?: sourceEl?.selectionEnd ?: s).coerceIn(s, cur.length)
            sourceSelStart = null
            sourceSelEnd = null
            val rawSel = cur.substring(s, e)
            val leadWs = rawSel.takeWhile { it == ' ' || it == '\t' }
            val trailWs = rawSel.takeLastWhile { it == ' ' || it == '\t' }
            val trimmed = rawSel.trim()
            val label = trimmed.ifEmpty { url }
            val inserted = if (trimmed.isEmpty()) "[$label]($url)" else "$leadWs[$label]($url)$trailWs"
            val next = cur.substring(0, s) + inserted + cur.substring(e)
            val afterPos = s + inserted.length
            commitSourceEdit(next, afterPos, afterPos)
            return
        }
        focusRich()
        val sel = window.asDynamic().getSelection()
        val r = savedRange
        if (sel != null && r != null) {
            sel.removeAllRanges()
            sel.addRange(r)
        }
        val selected = sel?.toString()?.trim().orEmpty()
        if (selected.isNotEmpty()) {
            document.asDynamic().execCommand("createLink", false, url)
            val a = isInsideTag("A")
            a?.setAttribute("target", "_blank")
            a?.setAttribute("rel", "noopener noreferrer")
        } else if (sel != null && (sel.rangeCount as Int) > 0) {
            val range = sel.getRangeAt(0) as Range
            val a = document.createElement("a")
            a.setAttribute("href", url)
            a.setAttribute("target", "_blank")
            a.setAttribute("rel", "noopener noreferrer")
            a.textContent = url
            range.deleteContents()
            range.insertNode(a)
            val after = document.createRange()
            after.setStartAfter(a)
            after.collapse(true)
            sel.removeAllRanges()
            sel.addRange(after)
        }
        savedRange = null
        emitFromRich()
    }

    fun uploadImageFiles(files: dynamic) {
        if (!allowImages || files == null || (files.length as Int) == 0) return
        var imgFile: dynamic = null
        for (i in 0 until (files.length as Int)) {
            val f = files[i]
            val mime = (f?.type as? String).orEmpty()
            if (Sanitize.isAllowedUploadMime(mime)) {
                imgFile = f
                break
            }
        }
        if (imgFile == null) return
        if (Config.demo && !Config.demoApi) {
            notYet("Attach image")
            return
        }
        setUploading(true)
        scope.launch {
            try {
                val url = uploadImage(imgFile)
                val mdImg = ChatImages.markdown(url)
                val cur = syncState.currentValue
                val ta = if (mode == RichEditorMode.Markdown) sourceEl else null
                if (ta != null) {
                    val s = (ta.selectionStart ?: cur.length).coerceIn(0, cur.length)
                    val e = (ta.selectionEnd ?: s).coerceIn(s, cur.length)
                    val before = cur.substring(0, s)
                    val after = cur.substring(e)
                    val leadSep = if (before.isEmpty() || before.endsWith("\n")) "" else "\n"
                    val trailSep = if (after.startsWith("\n")) "" else "\n"
                    val inserted = leadSep + mdImg + trailSep
                    val next = before + inserted + after
                    val pos = s + inserted.length
                    commitSourceEdit(next, pos, pos)
                } else {
                    val sep = if (cur.isBlank() || cur.endsWith("\n")) "" else "\n"
                    val next = cur + sep + mdImg + "\n"
                    syncState.onValue(next)
                }
            } catch (e: Throwable) {
                Ui.toast("Image upload failed: ${e.message}")
            } finally {
                setUploading(false)
            }
        }
    }

    fun handlePasteEvent(e: SyntheticEvent<*>, richMode: Boolean) {
        val cd = e.nativeEvent.asDynamic().clipboardData
        if (onFiles != null) {
            val files = pictures(cd?.files)
            if (files.isNotEmpty()) { e.preventDefault(); onFiles(files); return }
        }
        val items = cd?.items
        if (allowImages && items != null) {
            for (i in 0 until (items.length as Int)) {
                val it = items[i]
                if (Sanitize.isAllowedUploadMime(it.type as? String)) {
                    e.preventDefault()
                    uploadImageFiles(arrayOf(it.getAsFile()))
                    return
                }
            }
        }
        if (richMode && cd != null) {
            e.preventDefault()
            val plain = (cd.getData("text/plain") as? String)?.takeIf { it.isNotEmpty() }
            val fallbackFromHtml = if (plain == null) {
                val html = cd.getData("text/html") as? String
                if (!html.isNullOrEmpty()) {
                    val tmp = document.createElement("div") as HTMLElement
                    Sanitize.renderSanitizedHtml(tmp, html)
                    tmp.textContent.orEmpty()
                } else {
                    ""
                }
            } else {
                plain
            }
            if (fallbackFromHtml.isNotEmpty()) {
                document.asDynamic().execCommand("insertText", false, fallbackFromHtml)
                richEl?.let { Sanitize.sanitizeElementInPlace(it) }
                emitFromRich()
            }
        }
    }

    fun pickImageFile() {
        val inp = document.createElement("input") as HTMLInputElement
        inp.type = "file"
        inp.accept = "image/png,image/jpeg,image/webp,image/gif"
        inp.onchange = {
            val fs = inp.asDynamic().files
            if (fs != null && (fs.length as Int) > 0) uploadImageFiles(fs)
        }
        inp.click()
    }

    Div({
        classes("rme")
        if (embedded) classes("embedded")
        if (message) classes("message")
        if (dragging) classes("dragging")
        if (focused) classes("focused")
        if (focused && kbBottom > 0) classes("kb-open")
        if (focused) {
            style {
                property("--rme-kb-bottom", "${kbBottom}px")
            }
        }
        ref { el ->
            rootEl = el
            onDispose { rootEl = null }
        }
        onDragOver { e ->
            if (allowImages || onFiles != null) {
                e.preventDefault()
                dragging = true
            }
        }
        onDragLeave { dragging = false }
        onDrop { e ->
            dragging = false
            val dt = e.nativeEvent.asDynamic().dataTransfer
            if (onFiles != null && dt?.files != null && (dt.files.length as Int) > 0) {
                e.preventDefault()
                pictures(dt.files).takeIf { it.isNotEmpty() }?.let(onFiles)
            } else if (allowImages && dt?.files != null && (dt.files.length as Int) > 0) {
                e.preventDefault()
                uploadImageFiles(dt.files)
            } else if (mode == RichEditorMode.Rich) {
                // Prevent browser from mounting raw dragged text/html into contenteditable; insert sanitized plain text instead.
                e.preventDefault()
                val text = (dt?.getData("text/plain") as? String).orEmpty()
                if (text.isNotEmpty()) {
                    document.execCommand("insertText", false, text)
                    emitFromRich()
                }
            }
        }
    }) {
        if (!message) Div({ classes("rme-bar") }) {
            Div({ classes("rme-tools"); attr("role", "toolbar"); attr("aria-label", "Formatting") }) {
                RmeToolBtn("Bold", listOf("Ctrl", "B"), {
                    if (mode == RichEditorMode.Rich) execCmd("bold") else sourceToggleInlineWrap("**", "bold")
                }) {
                    Span({ classes("rme-glyph", "b") }) { Text("B") }
                }
                RmeToolBtn("Italic", listOf("Ctrl", "I"), {
                    if (mode == RichEditorMode.Rich) execCmd("italic") else sourceToggleInlineWrap("*", "italic")
                }) {
                    Span({ classes("rme-glyph", "i") }) { Text("I") }
                }
                RmeToolBtn("Strikethrough", listOf("Ctrl", "Shift", "X"), {
                    if (mode == RichEditorMode.Rich) execCmd("strikeThrough") else sourceToggleInlineWrap("~~", "text")
                }) {
                    Span({ classes("rme-glyph", "s") }) { Text("S") }
                }
                RmeToolBtn("Inline code", listOf("Ctrl", "E"), {
                    if (mode == RichEditorMode.Rich) toggleInlineCode() else sourceToggleCode()
                }) {
                    Icon("code", "s")
                }
                Span({ classes("rme-sep"); attr("aria-hidden", "true") })
                RmeToolBtn("Heading", emptyList(), {
                    if (mode == RichEditorMode.Rich) toggleHeading() else sourceToggleLinePrefix("# ", SOURCE_HEADING_RE)
                }) {
                    Span({ classes("rme-glyph", "h") }) { Text("H") }
                }
                RmeToolBtn("Bullet list", emptyList(), {
                    if (mode == RichEditorMode.Rich) execCmd("insertUnorderedList") else sourceToggleLinePrefix("- ", SOURCE_BULLET_RE)
                }) {
                    Icon("list", "s")
                }
                RmeToolBtn("Quote", emptyList(), {
                    if (mode == RichEditorMode.Rich) toggleQuote() else sourceToggleLinePrefix("> ", SOURCE_QUOTE_RE)
                }) {
                    Icon("format_quote", "s")
                }
                RmeToolBtn("Insert link", listOf("Ctrl", "K"), { openLinkBar() }) {
                    Icon("link", "s")
                }
                if (allowImages) {
                    RmeToolBtn("Attach image", emptyList(), { pickImageFile() }) {
                        Icon("add_photo_alternate", "s")
                    }
                }
                if (uploading) {
                    Span({ classes("small", "mut", "rme-up") }) { Text("Uploading…") }
                }
            }
            Div({ classes("tabs", "rme-mode"); attr("role", "group"); attr("aria-label", "Editor mode") }) {
                Button({
                    type(ButtonType.Button)
                    attr("aria-pressed", (mode == RichEditorMode.Rich).toString())
                    onMouseDown { e -> e.preventDefault() }
                    onClick {
                        if (mode != RichEditorMode.Rich && !codec.canEditLive(syncState.currentValue)) {
                            Ui.toast("This text has formatting that only Source can edit without losing it.")
                        } else if (mode != RichEditorMode.Rich) {
                            val wasFocused = focused
                            val h = bodyHost?.offsetHeight ?: 0
                            if (h > 0) lockedHeight = "${h}px"
                            linkOpen = false
                            savedRange = null
                            sourceSelStart = null
                            sourceSelEnd = null
                            mode = RichEditorMode.Rich
                            if (wasFocused) {
                                window.setTimeout({ richEl?.focus() }, 0)
                            }
                        }
                    }
                }) { Text("Live") }
                Button({
                    type(ButtonType.Button)
                    attr("aria-pressed", (mode == RichEditorMode.Markdown).toString())
                    onMouseDown { e -> e.preventDefault() }
                    onClick {
                        if (mode != RichEditorMode.Markdown) {
                            val wasFocused = focused
                            val h = richEl?.offsetHeight ?: bodyHost?.offsetHeight ?: 0
                            if (h > 0) lockedHeight = "${h}px"
                            emitFromRich()
                            linkOpen = false
                            savedRange = null
                            sourceSelStart = null
                            sourceSelEnd = null
                            mode = RichEditorMode.Markdown
                            if (wasFocused) {
                                window.setTimeout({
                                    (sourceEl ?: bodyHost?.querySelector("textarea") as? HTMLElement)?.focus()
                                }, 0)
                            }
                        }
                    }
                }) { Text("Source") }
            }
        }

        if (linkOpen) {
            Div({ classes("rme-linkbar") }) {
                Input(InputType.Url) {
                    classes("inp", "rme-linkinp")
                    placeholder("https://...")
                    attr("aria-label", "Link URL")
                    value(linkUrl)
                    onInput { linkUrl = it.value }
                    onKeyDown { e ->
                        if (e.key == "Enter") { e.preventDefault(); insertLink() }
                        if (e.key == "Escape") { e.preventDefault(); e.stopPropagation(); cancelLinkBar() }
                    }
                    ref { it.focus(); it.select(); onDispose { } }
                }
                Button({ type(ButtonType.Button); classes("btn", "sm"); onMouseDown { e -> e.preventDefault() }; onClick { insertLink() } }) { Text("Insert") }
                Button({ type(ButtonType.Button); classes("btn", "sm", "txt"); onMouseDown { e -> e.preventDefault() }; onClick { cancelLinkBar() } }) { Text("Cancel") }
            }
        }

        val effHeight = lockedHeight ?: minHeight
        Div({
            classes("rme-body")
            style { property("width", "100%") }
            ref { el -> bodyHost = el; onDispose { bodyHost = null } }
        }) {
        if (mode == RichEditorMode.Rich) {
            Div({
                classes("rme-rich")
                attr("contenteditable", "true")
                attr("role", "textbox")
                attr("aria-multiline", "true")
                attr("aria-label", ariaLabel)
                attr("data-placeholder", placeholderText)
                style {
                    property("min-height", minHeight)
                    if (lockedHeight != null) property("height", effHeight)
                }
                ref { el ->
                    richEl = el
                    val rules = MarkdownTyping(el)
                    typing = rules
                    show(el, value)
                    val listener: (org.w3c.dom.events.Event) -> Unit = listener@{ e ->
                        if (rules.working) return@listener
                        val how = (e.asDynamic().inputType as? String).orEmpty()
                        // A chat command is plain text to its end.
                        val command = message && el.textContent.orEmpty().startsWith("/")
                        if (how in TYPED && e.asDynamic().isComposing != true && !command) rules.typed()
                        // A tick changes only the box's state; the text is written from its attribute.
                        val box = e.target as? HTMLInputElement
                        if (box != null) { if (box.checked) box.setAttribute("checked", "") else box.removeAttribute("checked") }
                        emitFromRich(clean = box == null, deleted = how.startsWith("delete")) // cleaning swaps the box for a new one, which would lose the focus
                        findPick()
                    }
                    el.addEventListener("input", listener)
                    onDispose {
                        el.removeEventListener("input", listener)
                        richEl = null
                        typing = null
                        leftAt = null
                    }
                }
                onFocus { focused = true }
                onBlur {
                    caretAt = null
                    val sel = window.asDynamic().getSelection()
                    leftAt = if (sel != null && (sel.rangeCount as Int) > 0 && richEl?.contains(sel.anchorNode as? Node) == true) (sel.getRangeAt(0) as Range).cloneRange() else null
                }
                onClick { findPick() }
                onKeyUp { e -> if (e.key in setOf("ArrowLeft", "ArrowRight", "Home", "End")) findPick() }
                onPaste { e -> handlePasteEvent(e, richMode = true) }
                onKeyDown { e ->
                    val ke = e.nativeEvent as? KeyboardEvent ?: return@onKeyDown
                    if (ke.isComposing) return@onKeyDown
                    val found = currentPick()
                    if (found != null && !(ke.key == "Enter" && (ke.shiftKey && message || found.enterSends))) {
                        val options = found.options
                        when (ke.key) {
                            "ArrowDown" -> { e.preventDefault(); pickIdx = (pickIdx + 1) % options.size; return@onKeyDown }
                            "ArrowUp" -> { e.preventDefault(); pickIdx = (pickIdx - 1 + options.size) % options.size; return@onKeyDown }
                            "Enter", "Tab" -> { e.preventDefault(); acceptPick(options[pickIdx.coerceIn(0, options.size - 1)]); return@onKeyDown }
                            "Escape" -> { e.preventDefault(); e.stopPropagation(); caretAt = null; return@onKeyDown }
                        }
                    }
                    if (ke.key == "Escape") {
                        if (linkOpen) {
                            e.preventDefault(); e.stopPropagation(); linkOpen = false
                        } else if (onEscape != null) {
                            e.preventDefault(); if (message) e.stopPropagation(); onEscape()
                        }
                        return@onKeyDown
                    }
                    if (ke.key == "Enter" && message && !ke.shiftKey) {
                        // What was typed is known already; writing it again could change a message that nobody edited.
                        e.preventDefault(); onSubmit?.invoke()
                        return@onKeyDown
                    }
                    val alone = !ke.ctrlKey && !ke.metaKey && !ke.altKey
                    val ruled = alone && when (ke.key) {
                        "Enter" -> typing?.newLine(always = message)
                        "Backspace" -> typing?.backspace()
                        "ArrowRight" -> if (ke.shiftKey) false else typing?.leaveCode(down = false)
                        "ArrowDown" -> if (ke.shiftKey) false else typing?.leaveCode(down = true)
                        else -> false
                    } == true
                    if (ruled) { e.preventDefault(); emitFromRich(); findPick(); return@onKeyDown }
                    if ((ke.ctrlKey || ke.metaKey) && !ke.altKey) {
                        when (ke.key.lowercase()) {
                            "enter" -> if (onSubmit != null) { e.preventDefault(); emitFromRich(); onSubmit() }
                            "b" -> if (!ke.shiftKey) { e.preventDefault(); execCmd("bold") }
                            "i" -> if (!ke.shiftKey) { e.preventDefault(); execCmd("italic") }
                            "e", "`" -> if (!ke.shiftKey) { e.preventDefault(); toggleInlineCode() }
                            "k" -> if (!ke.shiftKey) { e.preventDefault(); openLinkBar() }
                            "s", "x" -> if (ke.shiftKey) { e.preventDefault(); execCmd("strikeThrough") }
                                else if (ke.key.lowercase() == "s" && onSave != null) { e.preventDefault(); emitFromRich(); onSave() }
                        }
                    }
                }
            })
            currentPick()?.let { p -> TextPickList(p, pickIdx.coerceIn(0, p.options.size - 1), caretAt?.style) { acceptPick(it) } }
        } else {
            MentionTextArea(
                value = value,
                onValue = onValue,
                placeholderText = placeholderText,
                ariaLabel = ariaLabel,
                textareaClass = "rme-md",
                rowCount = rowCount,
                minHeight = minHeight,
                height = lockedHeight,
                onPasteImage = if (allowImages || onFiles != null) { e -> handlePasteEvent(e, richMode = false) } else null,
                onSubmit = onSubmit,
                onEscape = if (linkOpen || onEscape != null) {
                    { if (linkOpen) cancelLinkBar() else onEscape?.invoke() }
                } else {
                    null
                },
                onTextareaRef = { ta ->
                    sourceEl = ta
                    if (ta != null && focusSource) {
                        focusSource = false
                        window.setTimeout({ ta.focus(); ta.setSelectionRange(ta.value.length, ta.value.length) }, 0)
                    }
                },
                pages = pages,
                pickStyle = if (pages.isEmpty()) null else "top:44px;bottom:auto;right:auto;width:320px;max-width:100%;transform-origin:top",
                onSave = onSave,
                ownPicker = picker,
                enterSubmits = message,
            )
        }
        }
    }
}

@Composable
private fun RmeToolBtn(
    label: String,
    keys: List<String>,
    onAction: () -> Unit,
    content: @Composable () -> Unit,
) {
    Button({
        type(ButtonType.Button)
        classes("rme-tb")
        tip(label, *keys.toTypedArray())
        attr("aria-label", label)
        onMouseDown { e -> e.preventDefault() } // keep editor focus and selection intact
        onClick { onAction() }
    }) { content() }
}
