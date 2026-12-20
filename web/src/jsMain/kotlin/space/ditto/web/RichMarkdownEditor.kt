package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.web.events.SyntheticEvent
import kotlin.math.max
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
import org.w3c.dom.Node
import org.w3c.dom.Range
import org.w3c.dom.events.KeyboardEvent
import space.ditto.web.ui.Icon
import space.ditto.web.ui.escapeHtml

enum class RichEditorMode { Rich, Markdown }

/**
 * Bidirectional Markdown <-> editable HTML codec for [RichMarkdownEditor].
 * Produces clean, canonical Markdown (`**bold**`, `*italic*`, `~~strike~~`, `` `code` ``,
 * `# Heading`, `- item`, `1. item`, `> quote`, `[text](url)`, `![alt](url)`).
 */
object RichMarkdownCodec {
    private val CODE = Regex("`([^`\\n]+)`")
    private val BOLD = Regex("\\*\\*([^*\\n]+)\\*\\*")
    private val STRIKE = Regex("~~([^~\\n]+)~~")
    private val EM = Regex("(?<![*\\w])\\*([^*\\n]+)\\*(?![*\\w])")
    private val OL = Regex("^\\s*(\\d{1,3})[.)] ")
    private val UL = Regex("^\\s*[-*] ")
    private val HEADING = Regex("^(#{1,4})\\s+(.*)$")
    private val QUOTE = Regex("^>\\s?(.*)$")
    // Restrict inline markdown images to same-origin uploaded images (matching Markdown.kt read view).
    private val IMG = Regex("!\\[([^\\]\\n]*)\\]\\(((?:/img/\\d{4}-[0-9a-f]{32}\\.(?:png|jpg|jpeg|webp|gif))|(?:/api/chat/images/[0-9a-f]{32})|(?:/api/images/[^)\\s]+))\\)")
    private val LINK = Regex("\\[([^\\]\\n]+)\\]\\((https?://[^)\\s]+)\\)")

    fun markdownToRichHtml(md: String): String {
        if (md.isBlank()) return ""
        val out = StringBuilder()
        val lines = md.replace("\r\n", "\n").split('\n')
        var i = 0
        val para = mutableListOf<String>()

        fun flushPara() {
            if (para.isNotEmpty()) {
                out.append("<p>").append(para.joinToString("<br>") { inlineToHtml(it) }).append("</p>")
                para.clear()
            }
        }

        while (i < lines.size) {
            val l = lines[i]
            when {
                l.trimStart().startsWith("```") -> {
                    flushPara()
                    val code = mutableListOf<String>()
                    i++
                    while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                        code += lines[i]
                        i++
                    }
                    out.append("<pre><code>").append(escapeHtml(code.joinToString("\n"))).append("</code></pre>")
                }
                HEADING.containsMatchIn(l) -> {
                    flushPara()
                    val m = HEADING.find(l)!!
                    val level = m.groupValues[1].length.coerceIn(1, 4)
                    out.append("<h$level>").append(inlineToHtml(m.groupValues[2].trim())).append("</h$level>")
                }
                QUOTE.containsMatchIn(l) -> {
                    flushPara()
                    val qlines = mutableListOf<String>()
                    while (i < lines.size && QUOTE.containsMatchIn(lines[i])) {
                        qlines += QUOTE.find(lines[i])!!.groupValues[1]
                        i++
                    }
                    out.append("<blockquote><p>").append(qlines.joinToString("<br>") { inlineToHtml(it) }).append("</p></blockquote>")
                    continue
                }
                UL.containsMatchIn(l) -> {
                    flushPara()
                    out.append("<ul>")
                    while (i < lines.size && UL.containsMatchIn(lines[i])) {
                        out.append("<li>").append(inlineToHtml(lines[i].replaceFirst(UL, ""))).append("</li>")
                        i++
                    }
                    out.append("</ul>")
                    continue
                }
                OL.containsMatchIn(l) -> {
                    flushPara()
                    out.append("<ol>")
                    while (i < lines.size && OL.containsMatchIn(lines[i])) {
                        out.append("<li>").append(inlineToHtml(lines[i].replaceFirst(OL, ""))).append("</li>")
                        i++
                    }
                    out.append("</ol>")
                    continue
                }
                l.isBlank() -> flushPara()
                else -> para += l
            }
            i++
        }
        flushPara()
        return out.toString()
    }

    private fun inlineToHtml(s: String): String {
        val clean = s.replace("\u0000", "").replace("\u0001", "")
        val codes = mutableListOf<String>()
        val anchors = mutableListOf<String>()
        var h = CODE.replace(clean) { m -> codes += m.groupValues[1]; "\u0000${codes.size - 1}\u0000" }
        h = escapeHtml(h)
        h = IMG.replace(h) { m ->
            val alt = m.groupValues[1].ifBlank { "image" }
            val rawUrl = m.groupValues[2].replace("&amp;", "&")
            val safeImg = Sanitize.safeImageUrl(if (rawUrl.startsWith("/")) withBasePath(rawUrl) else rawUrl)
            if (safeImg != null) {
                anchors += "<img class=\"rme-img\" src=\"${Sanitize.escapeAttr(safeImg)}\" alt=\"$alt\">"
                "\u0001${anchors.size - 1}\u0001"
            } else {
                ""
            }
        }
        h = LINK.replace(h) { m ->
            val rawHref = m.groupValues[2].replace("&amp;", "&")
            val safeHref = Sanitize.safeUrl(rawHref, allowRelative = false, allowFragment = false)
            if (safeHref != null) {
                anchors += "<a href=\"${Sanitize.escapeAttr(safeHref)}\" target=\"_blank\" rel=\"noopener noreferrer\">${m.groupValues[1]}</a>"
                "\u0001${anchors.size - 1}\u0001"
            } else {
                m.groupValues[1]
            }
        }
        h = BOLD.replace(h) { m -> "<strong>${m.groupValues[1]}</strong>" }
        h = STRIKE.replace(h) { m -> "<del>${m.groupValues[1]}</del>" }
        h = EM.replace(h) { m -> "<em>${m.groupValues[1]}</em>" }
        h = Regex("\u0001(\\d+)\u0001").replace(h) { m -> anchors.getOrNull(m.groupValues[1].toIntOrNull() ?: -1) ?: "" }
        return Regex("\u0000(\\d+)\u0000").replace(h) { m -> "<code>${escapeHtml(codes.getOrNull(m.groupValues[1].toIntOrNull() ?: -1) ?: "")}</code>" }
    }

    private data class BlockPiece(val text: String, val softDiv: Boolean = false, val blank: Boolean = false)

    fun richDomToMarkdown(root: HTMLElement): String {
        val pieces = collectBlocks(root)
        if (pieces.isEmpty()) return ""
        val sb = StringBuilder()
        var prev: BlockPiece? = null
        for (p in pieces) {
            if (p.blank) {
                if (sb.isNotEmpty() && !sb.endsWith("\n\n")) {
                    if (sb.endsWith("\n")) sb.append("\n") else sb.append("\n\n")
                }
                prev = p
                continue
            }
            if (sb.isNotEmpty()) {
                val sep = when {
                    prev?.blank == true -> ""
                    p.softDiv && prev?.softDiv == true -> "\n"
                    else -> "\n\n"
                }
                sb.append(sep)
            }
            sb.append(p.text)
            prev = p
        }
        return sb.toString().replace("\u00A0", " ").trimEnd('\n', ' ', '\t')
    }

    private val BLOCK_TAGS = setOf("P", "DIV", "H1", "H2", "H3", "H4", "H5", "H6", "UL", "OL", "BLOCKQUOTE", "PRE", "HR")

    private fun collectBlocks(container: Node): List<BlockPiece> {
        val out = mutableListOf<BlockPiece>()
        val inlineBuf = StringBuilder()

        fun flushInline() {
            val s = cleanTrailingBr(inlineBuf.toString()).trimEnd(' ', '\t')
            if (s.isNotEmpty()) out += BlockPiece(s)
            inlineBuf.clear()
        }

        val children = container.childNodes
        for (idx in 0 until children.length) {
            val child = children.item(idx) ?: continue
            if (child.nodeType == Node.TEXT_NODE) {
                val txt = (child.nodeValue ?: "").replace('\u00A0', ' ')
                if (txt.isNotEmpty()) inlineBuf.append(txt)
            } else if (child.nodeType == Node.ELEMENT_NODE) {
                val el = child as Element
                val tag = el.tagName.uppercase()
                if (tag in BLOCK_TAGS) {
                    flushInline()
                    when (tag) {
                        "H1", "H2", "H3", "H4", "H5", "H6" -> {
                            val lvl = tag.substring(1).toInt().coerceIn(1, 4)
                            val content = serializeInlineChildren(el).trim()
                            if (content.isNotEmpty()) out += BlockPiece("${"#".repeat(lvl)} $content")
                        }
                        "PRE" -> {
                            val codeText = (el.textContent ?: "").replace('\u00A0', ' ').trimEnd('\n')
                            out += BlockPiece("```\n$codeText\n```")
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
                            val inner = collectBlocks(el).filter { !it.blank }.joinToString("\n\n") { it.text }.trim()
                            if (inner.isNotEmpty()) {
                                val quoted = inner.split('\n').joinToString("\n") { line ->
                                    if (line.isBlank()) ">" else "> $line"
                                }
                                out += BlockPiece(quoted)
                            }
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

    private fun serializeList(listEl: Element, ordered: Boolean): String {
        val lines = mutableListOf<String>()
        var num = 1
        val children = listEl.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i) ?: continue
            if (n.nodeType == Node.ELEMENT_NODE && (n as Element).tagName.uppercase() == "LI") {
                val content = serializeInlineChildren(n).trim()
                if (content.isNotEmpty()) {
                    val prefix = if (ordered) "${num++}. " else "- "
                    lines += prefix + content.replace("\n", "\n  ")
                }
            }
        }
        return lines.joinToString("\n")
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
            sb.append(serializeInlineNode(child))
        }
        return sb.toString()
    }

    private fun serializeInlineNode(node: Node): String {
        if (node.nodeType == Node.TEXT_NODE) {
            return (node.nodeValue ?: "").replace('\u00A0', ' ')
        }
        if (node.nodeType != Node.ELEMENT_NODE) return ""
        val el = node as Element
        return when (el.tagName.uppercase()) {
            "BR" -> "\n"
            "STRONG", "B" -> wrapInline(serializeInlineChildren(el), "**")
            "EM", "I" -> wrapInline(serializeInlineChildren(el), "*")
            "DEL", "S", "STRIKE" -> wrapInline(serializeInlineChildren(el), "~~")
            "CODE" -> {
                val inner = (el.textContent ?: "").replace('\u00A0', ' ')
                if (inner.isEmpty()) "" else if (inner.contains('`')) "`` $inner ``" else "`$inner`"
            }
            "A" -> {
                val href = Sanitize.safeUrl(el.getAttribute("href"), allowRelative = true, allowFragment = false).orEmpty()
                val label = serializeInlineChildren(el).trim()
                when {
                    href.isEmpty() -> label
                    label.isEmpty() -> "[$href]($href)"
                    else -> "[$label]($href)"
                }
            }
            "IMG" -> {
                val src = Sanitize.safeImageUrl(el.getAttribute("src")).orEmpty()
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

    private fun cleanTrailingBr(s: String): String = s.trimEnd('\n')
}

private class RichSyncState(
    var lastMd: String = "",
    var currentValue: String = "",
    var onValue: (String) -> Unit = {},
)

/**
 * Reusable Material 3 WYSIWYG + Markdown source editor (DS-32).
 *
 * - Defaults to Rich WYSIWYG mode with a segmented M3 `Rich | Markdown` toggle.
 * - Rich mode provides a compact M3 formatting toolbar (Bold, Italic, Strikethrough,
 *   Inline Code, Heading, Bullet List, Quote, Link, and optional Attach Image).
 * - Markdown mode delegates to [MentionTextArea] so `@mention` autocomplete and
 *   Markdown keyboard shortcuts work seamlessly.
 * - Preserves image paste and drag-and-drop in BOTH modes.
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
    onUploadingChange: ((Boolean) -> Unit)? = null,
    onSubmit: (() -> Unit)? = null,
    onEscape: (() -> Unit)? = null,
) {
    var mode by remember { mutableStateOf(RichEditorMode.Rich) }
    var lockedHeight by remember { mutableStateOf<String?>(null) }
    var rootEl by remember { mutableStateOf<HTMLDivElement?>(null) }
    var bodyHost by remember { mutableStateOf<HTMLElement?>(null) }
    var richEl by remember { mutableStateOf<HTMLDivElement?>(null) }
    var focused by remember { mutableStateOf(false) }
    var kbBottom by remember { mutableStateOf(0) }
    val syncState = remember { RichSyncState(lastMd = "\u0000__init__") }
    syncState.currentValue = value
    syncState.onValue = onValue
    var uploading by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var linkOpen by remember { mutableStateOf(false) }
    var linkUrl by remember { mutableStateOf("") }
    var savedRange by remember { mutableStateOf<Range?>(null) }
    val scope = rememberCoroutineScope()

    fun setUploading(v: Boolean) {
        uploading = v
        onUploadingChange?.invoke(v)
    }

    fun emitFromRich() {
        val el = richEl ?: return
        Sanitize.sanitizeElementInPlace(el)
        val md = RichMarkdownCodec.richDomToMarkdown(el)
        if (md.isEmpty() && el.querySelector("img") == null) {
            if (el.firstChild != null) Sanitize.renderSanitizedHtml(el, "")
        }
        syncState.lastMd = md
        if (md != syncState.currentValue) syncState.onValue(md)
    }

    // Sync external value changes (initial load, reset after submit, image append, mode switch) into contentEditable.
    DisposableEffect(value, mode, richEl) {
        if (mode == RichEditorMode.Rich) {
            val el = richEl
            if (el != null && value != syncState.lastMd) {
                Sanitize.renderSanitizedHtml(el, RichMarkdownCodec.markdownToRichHtml(value))
                syncState.lastMd = value
            }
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
        val after = document.createRange()
        if (selectedText.isEmpty()) {
            after.selectNodeContents(codeEl)
        } else {
            after.setStartAfter(codeEl)
            after.collapse(true)
        }
        sel.removeAllRanges()
        sel.addRange(after)
        emitFromRich()
    }

    fun openLinkBar() {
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

    fun insertLink() {
        val raw = linkUrl.trim()
        linkOpen = false
        if (raw.isEmpty() || raw == "https://") {
            focusRich()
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
            savedRange = null
            focusRich()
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
                val url = ChatImages.uploadGeneral(imgFile)
                val sep = if (value.isBlank() || value.endsWith("\n")) "" else "\n"
                val next = value + sep + ChatImages.markdown(url) + "\n"
                onValue(next)
            } catch (e: Throwable) {
                Ui.toast("Image upload failed: ${e.message}")
            } finally {
                setUploading(false)
            }
        }
    }

    fun handlePasteEvent(e: SyntheticEvent<*>, richMode: Boolean) {
        val cd = e.nativeEvent.asDynamic().clipboardData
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
            if (allowImages) {
                e.preventDefault()
                dragging = true
            }
        }
        onDragLeave { dragging = false }
        onDrop { e ->
            dragging = false
            val dt = e.nativeEvent.asDynamic().dataTransfer
            if (allowImages && dt?.files != null && (dt.files.length as Int) > 0) {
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
        Div({ classes("rme-bar") }) {
            Div({ classes("rme-tools"); attr("role", "toolbar"); attr("aria-label", "Formatting") }) {
                if (mode == RichEditorMode.Rich) {
                    RmeToolBtn("Bold (Ctrl+B)", "Bold", { execCmd("bold") }) {
                        Span({ classes("rme-glyph", "b") }) { Text("B") }
                    }
                    RmeToolBtn("Italic (Ctrl+I)", "Italic", { execCmd("italic") }) {
                        Span({ classes("rme-glyph", "i") }) { Text("I") }
                    }
                    RmeToolBtn("Strikethrough (Ctrl+Shift+X)", "Strikethrough", { execCmd("strikeThrough") }) {
                        Span({ classes("rme-glyph", "s") }) { Text("S") }
                    }
                    RmeToolBtn("Inline code (Ctrl+E)", "Inline code", { toggleInlineCode() }) {
                        Icon("code", "s")
                    }
                    Span({ classes("rme-sep"); attr("aria-hidden", "true") })
                    RmeToolBtn("Heading", "Heading", { toggleHeading() }) {
                        Span({ classes("rme-glyph", "h") }) { Text("H") }
                    }
                    RmeToolBtn("Bullet list", "Bullet list", { execCmd("insertUnorderedList") }) {
                        Icon("list", "s")
                    }
                    RmeToolBtn("Quote", "Quote", { toggleQuote() }) {
                        Icon("format_quote", "s")
                    }
                    RmeToolBtn("Link (Ctrl+K)", "Insert link", { openLinkBar() }) {
                        Icon("link", "s")
                    }
                }
                if (allowImages) {
                    RmeToolBtn("Attach image", "Attach image", { pickImageFile() }) {
                        Icon("add_photo_alternate", "s")
                    }
                }
                if (uploading) {
                    Span({ classes("small", "mut", "rme-up") }) { Text("Uploading…") }
                }
            }
            Div({ classes("seg", "sm", "rme-mode"); attr("role", "group"); attr("aria-label", "Editor mode") }) {
                Button({
                    type(ButtonType.Button)
                    attr("aria-pressed", (mode == RichEditorMode.Rich).toString())
                    onMouseDown { e -> e.preventDefault() }
                    onClick {
                        if (mode != RichEditorMode.Rich) {
                            val wasFocused = focused
                            val h = bodyHost?.offsetHeight ?: 0
                            if (h > 0) lockedHeight = "${h}px"
                            linkOpen = false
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
                            mode = RichEditorMode.Markdown
                            if (wasFocused) {
                                window.setTimeout({
                                    (bodyHost?.querySelector("textarea") as? HTMLElement)?.focus()
                                }, 0)
                            }
                        }
                    }
                }) { Text("Source") }
            }
        }

        if (linkOpen && mode == RichEditorMode.Rich) {
            Div({ classes("rme-linkbar") }) {
                Input(InputType.Url) {
                    classes("inp", "rme-linkinp")
                    placeholder("https://...")
                    attr("aria-label", "Link URL")
                    value(linkUrl)
                    onInput { linkUrl = it.value }
                    onKeyDown { e ->
                        if (e.key == "Enter") { e.preventDefault(); insertLink() }
                        if (e.key == "Escape") { e.preventDefault(); e.stopPropagation(); linkOpen = false; focusRich() }
                    }
                    ref { it.focus(); it.select(); onDispose { } }
                }
                Button({ type(ButtonType.Button); classes("btn", "sm"); onMouseDown { e -> e.preventDefault() }; onClick { insertLink() } }) { Text("Insert") }
                Button({ type(ButtonType.Button); classes("btn", "sm", "txt"); onMouseDown { e -> e.preventDefault() }; onClick { linkOpen = false; focusRich() } }) { Text("Cancel") }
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
                    Sanitize.renderSanitizedHtml(el, RichMarkdownCodec.markdownToRichHtml(value))
                    syncState.lastMd = value
                    val listener: (org.w3c.dom.events.Event) -> Unit = { emitFromRich() }
                    el.addEventListener("input", listener)
                    onDispose {
                        el.removeEventListener("input", listener)
                        richEl = null
                    }
                }
                onFocus { focused = true }
                onPaste { e -> handlePasteEvent(e, richMode = true) }
                onKeyDown { e ->
                    val ke = e.nativeEvent as? KeyboardEvent ?: return@onKeyDown
                    if (ke.key == "Escape") {
                        if (linkOpen) {
                            e.preventDefault(); e.stopPropagation(); linkOpen = false
                        } else if (onEscape != null) {
                            e.preventDefault(); onEscape()
                        }
                        return@onKeyDown
                    }
                    if ((ke.ctrlKey || ke.metaKey) && !ke.altKey) {
                        when (ke.key.lowercase()) {
                            "enter" -> if (onSubmit != null) { e.preventDefault(); emitFromRich(); onSubmit() }
                            "b" -> if (!ke.shiftKey) { e.preventDefault(); execCmd("bold") }
                            "i" -> if (!ke.shiftKey) { e.preventDefault(); execCmd("italic") }
                            "e", "`" -> if (!ke.shiftKey) { e.preventDefault(); toggleInlineCode() }
                            "k" -> if (!ke.shiftKey) { e.preventDefault(); openLinkBar() }
                            "s", "x" -> if (ke.shiftKey) { e.preventDefault(); execCmd("strikeThrough") }
                        }
                    }
                }
            })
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
                onPasteImage = if (allowImages) { e -> handlePasteEvent(e, richMode = false) } else null,
                onSubmit = onSubmit,
                onEscape = onEscape,
            )
        }
        }
    }
}

@Composable
private fun RmeToolBtn(
    tooltip: String,
    ariaLabel: String,
    onAction: () -> Unit,
    content: @Composable () -> Unit,
) {
    Button({
        type(ButtonType.Button)
        classes("rme-tb")
        attr("title", tooltip)
        attr("aria-label", ariaLabel)
        onMouseDown { e -> e.preventDefault() } // keep contentEditable selection intact
        onClick { onAction() }
    }) { content() }
}
