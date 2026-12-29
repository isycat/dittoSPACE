package space.ditto.web

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.Node
import org.w3c.dom.Range

/**
 * Turns markdown into formatting while it is typed in the Live editor [root]: `**bold**`, `*italic*`, `~~struck~~`,
 * `` `code` `` and `[links](https://…)` when they are closed, `- `, `1. `, `> ` and `# ` at the start of a line, and
 * a line of three backticks with the line break after it. Undo gives the typed characters back.
 */
class MarkdownTyping(private val root: HTMLElement) {
    companion object {
        /** An invisible character that keeps the caret out of the formatting before it. It never gets into the text. */
        const val EDGE = "\u200B"

        private class Inline(val tag: String, val pattern: Regex)

        // Group 1 is what stands before the opening sign, group 2 what stands between the signs.
        private val INLINE = listOf(
            Inline("strong", Regex("(^|[^*\\w])\\*\\*([^\\s*](?:[^*]*[^\\s*])?)\\*\\*$")),
            Inline("strong", Regex("(^|[^_\\w])__([^\\s_](?:[^_]*[^\\s_])?)__$")),
            Inline("em", Regex("(^|[^*\\w])\\*([^\\s*](?:[^*]*[^\\s*])?)\\*$")),
            Inline("em", Regex("(^|[^_\\w])_([^\\s_](?:[^_]*[^\\s_])?)_$")),
            Inline("del", Regex("(^|[^~\\w])~~([^\\s~](?:[^~]*[^\\s~])?)~~$")),
            Inline("code", Regex("(^|[^`])`([^`]*[^`\\s][^`]*)`$")),
        )
        private val LINK = Regex("(^|[^!\\\\])\\[([^\\[\\]]+)\\]\\(((?:https?://|mailto:)[^\\s()]+)\\)$")
        private val LINE_START = Regex("^(?:([-*+])|(\\d{1,5})[.)]|(>)|(#{1,3})) $")
        private val FENCE = Regex("^```([\\w+#-]*)$")
        private val LINE_TAGS = setOf("P", "DIV")
        private val BLOCKS = "ul, ol, blockquote, pre, table, h1, h2, h3, h4, h5, h6"

        /** The text of a code block; a browser can write its line ends as `<br>`. */
        fun codeText(node: Node): String = when {
            node.nodeType == Node.TEXT_NODE -> node.nodeValue.orEmpty()
            node.nodeName.uppercase() == "BR" -> "\n"
            else -> (0 until node.childNodes.length).joinToString("") { codeText(node.childNodes.item(it)!!) }
        }

        private fun plain(text: String) = text.replace('\u00A0', ' ').replace(EDGE, "")
    }

    /** True while a rule changes the text, so that its own changes don't start another one. */
    var working = false
        private set

    private val selection: dynamic get() = window.asDynamic().getSelection()

    private fun caret(): Pair<Node, Int>? {
        val sel = selection
        val node = sel?.anchorNode as? Node ?: return null
        return if (sel.isCollapsed == true && root.contains(node)) node to (sel.anchorOffset as Int) else null
    }

    private fun placeCaret(node: Node, offset: Int) {
        selection.collapse(node, offset)
    }

    private fun closest(node: Node, tags: String): Element? {
        val el = if (node.nodeType == Node.ELEMENT_NODE) node as Element else node.parentElement
        return el?.closest(tags)?.takeIf { it !== root && root.contains(it) }
    }

    private fun command(name: String, value: String = "") = document.execCommand(name, false, value)

    private fun select(node: Node, from: Int, to: Int) {
        val range = document.createRange()
        range.setStart(node, from)
        range.setEnd(node, to)
        selection.removeAllRanges()
        selection.addRange(range)
    }

    private fun emptyLine(): HTMLElement = (document.createElement("div") as HTMLElement).apply { appendChild(document.createElement("br")) }

    /** Something was typed: applies the rule that it completes. */
    fun typed() {
        val (node, end) = caret() ?: return
        if (node.nodeType != Node.TEXT_NODE || closest(node, "code, pre, a") != null) return
        val before = node.nodeValue.orEmpty().take(end)
        working = true
        try { startOfLine(node, before) || inline(node, before) } finally { working = false }
    }

    private fun inline(node: Node, typed: String): Boolean {
        val before = typed.replace('\u00A0', ' ')
        val link = LINK.find(before)
        val rule = if (link == null) INLINE.firstOrNull { it.pattern.containsMatchIn(before) } else null
        val found = link ?: rule?.pattern?.find(before) ?: return false
        val text = Sanitize.escapeHtml(found.groupValues[2].replace(EDGE, ""))
        val html = if (rule != null) "<${rule.tag}>$text</${rule.tag}>" else {
            val url = Sanitize.safeUrl(found.groupValues[3], allowRelative = false, allowFragment = false) ?: return false
            "<a href=\"${Sanitize.escapeAttr(url)}\" target=\"_blank\" rel=\"noopener noreferrer\">$text</a>"
        }
        select(node, found.range.first + found.groupValues[1].length, typed.length)
        command("insertHTML", html + EDGE)
        return true
    }

    private fun startOfLine(node: Node, typed: String): Boolean {
        val before = node.previousSibling
        val firstInLine = before == null || before.nodeName.uppercase() == "BR" || (before as? Element)?.matches("div, p, $BLOCKS") == true
        if (!firstInLine || node.parentNode !== root && node.parentElement?.tagName !in LINE_TAGS || closest(node, BLOCKS) != null) return false
        val (bullet, number, quote, heading) = LINE_START.find(plain(typed))?.destructured ?: return false
        select(node, 0, typed.length)
        command("delete")
        when {
            bullet.isNotEmpty() -> command("insertUnorderedList")
            number.isNotEmpty() -> {
                command("insertOrderedList")
                if (number.toInt() != 1) caret()?.let { closest(it.first, "ol") }?.setAttribute("start", number.toInt().toString())
            }
            heading.isNotEmpty() -> command("formatBlock", "<h${heading.length}>")
            quote.isNotEmpty() -> wrapInQuote()
        }
        return true
    }

    /** The element that holds the caret's line, directly in the editor; made when the line has none. */
    private fun ownLine(): HTMLElement? {
        val at = caret()?.first
        if (at != null && at !== root) {
            var node: Node = at
            while (node.parentNode !== root) node = node.parentNode ?: return null
            if (node is HTMLElement && node.tagName in LINE_TAGS && node.querySelector("br:not(:last-child)") == null) return node
        }
        command("formatBlock", "<div>")
        val made = caret()?.first ?: return null
        if (made === root) return emptyLine().also { root.appendChild(it) }
        return closest(made, "div") as? HTMLElement
    }

    private fun wrapInQuote() {
        val line = ownLine() ?: return
        val quote = document.createElement("blockquote")
        line.parentNode?.replaceChild(quote, line)
        quote.appendChild(line)
        if (line.firstChild == null) line.appendChild(document.createElement("br"))
        placeCaret(line, 0)
    }

    /** Leaves a block for an empty line after it. */
    private fun leave(block: Element) {
        val line = emptyLine()
        block.parentNode?.insertBefore(line, block.nextSibling)
        placeCaret(line, 0)
    }

    /**
     * A line break was asked for. Returns false when the browser's own one is right.
     * With [always], as in a message box where Enter alone sends, it makes that one too.
     */
    fun newLine(always: Boolean): Boolean {
        if (selection?.isCollapsed == false && (always || caret()?.let { closest(it.first, "pre") } != null)) command("delete")
        val (node, end) = caret() ?: return false
        working = true
        try {
            closest(node, "pre")?.let { newLineInCode(it, node, end); return true }
            if (openCodeBlock(node, end)) return true
            val quote = closest(node, "blockquote")
            val line = closest(node, "div, p, li")
            if (quote != null && line != null && line.tagName != "LI" && quote.contains(line) && plain(line.textContent.orEmpty()).isBlank()) {
                leave(quote)
                line.parentNode?.removeChild(line)
                if (plain(quote.textContent.orEmpty()).isBlank()) quote.parentNode?.removeChild(quote)
                return true
            }
            if (always) command("insertParagraph")
            return always
        } finally { working = false }
    }

    private fun newLineInCode(pre: Element, node: Node, end: Int) {
        fun part(set: (Range) -> Unit): String {
            val range = document.createRange()
            range.selectNodeContents(pre)
            set(range)
            return codeText(range.cloneContents())
        }
        val before = part { it.setEnd(node, end) }
        val after = part { it.setStart(node, end) }
        val code = pre.querySelector("code") ?: pre
        // A third line end in a row, at the end, leaves the block.
        if (before.endsWith("\n\n") && after.isBlank()) {
            code.textContent = before.trimEnd('\n')
            leave(pre)
            return
        }
        // The last line end of a block isn't shown, so there is always one more.
        val text = document.createTextNode(before + "\n" + after.ifEmpty { "\n" })
        while (code.firstChild != null) code.removeChild(code.firstChild!!)
        code.appendChild(text)
        placeCaret(text, before.length + 1)
    }

    private fun openCodeBlock(node: Node, end: Int): Boolean {
        if (node.nodeType != Node.TEXT_NODE || end != node.nodeValue.orEmpty().length || closest(node, BLOCKS) != null) return false
        val language = FENCE.find(plain(node.nodeValue.orEmpty()))?.groupValues?.get(1) ?: return false
        val line = if (node.parentNode === root) node else node.parentElement?.takeIf { it.parentNode === root && plain(it.textContent.orEmpty()) == "```$language" } ?: return false
        val pre = document.createElement("pre")
        val code = document.createElement("code")
        if (language.isNotEmpty() && language.all { it.isLetterOrDigit() || it == '-' || it == '_' }) code.className = "language-$language"
        val text = document.createTextNode("\n")
        code.appendChild(text)
        pre.appendChild(code)
        root.replaceChild(pre, line)
        placeCaret(text, 0)
        return true
    }

    /** Backspace in an empty quote or code block takes the block away. */
    fun backspace(): Boolean {
        val node = caret()?.first ?: return false
        val block = closest(node, "pre, blockquote") ?: return false
        if (plain(block.textContent.orEmpty()).isNotBlank() || block.querySelector("img, input") != null) return false
        val line = emptyLine()
        block.parentNode?.replaceChild(line, block)
        placeCaret(line, 0)
        return true
    }

    /** An arrow key at the very end of code goes on after it. */
    fun leaveCode(down: Boolean): Boolean {
        val (node, end) = caret() ?: return false
        val pre = closest(node, "pre")
        val code = pre ?: closest(node, "code") ?: return false
        val rest = document.createRange()
        rest.selectNodeContents(code)
        rest.setStart(node, end)
        if (codeText(rest.cloneContents()).trim('\n').isNotEmpty() || code.nextSibling != null) return false
        if (pre != null) leave(pre) else if (down) return false else stepOutOf(code)
        return true
    }

    /** Puts the caret right after [el], where typing isn't formatted like it. */
    fun stepOutOf(el: Node) {
        val edge = document.createTextNode(EDGE)
        el.parentNode?.insertBefore(edge, el.nextSibling)
        placeCaret(edge, 1)
    }

    /** Puts the caret after everything, on a line of its own when the text ends with a block. */
    fun caretToEnd() {
        root.focus()
        val last = root.lastChild
        when {
            last == null -> placeCaret(root, 0)
            last is Element && last.matches("blockquote, pre, table, hr") -> leave(last)
            else -> {
                selection.selectAllChildren(root)
                selection.collapseToEnd()
                caret()?.first?.let { closest(it, "code") }?.let(::stepOutOf)
            }
        }
    }

    /** Takes out the line ends between elements, which a message box would show. */
    private fun dropLineEnds(within: Node) {
        for (child in (0 until within.childNodes.length).mapNotNull { within.childNodes.item(it) }) {
            if (child.nodeType != Node.TEXT_NODE) { if (child.nodeName.uppercase() != "PRE") dropLineEnds(child); continue }
            val text = child.nodeValue.orEmpty()
            if ('\n' in text && text.isBlank()) within.removeChild(child)
            else if (child.previousSibling?.nodeName?.uppercase() == "BR") child.nodeValue = text.removePrefix("\n")
        }
    }

    /** Gives every line its own element, as typing does, so that the rules see lines and not paragraphs. */
    fun splitLines(within: Element = root) {
        if (within === root) dropLineEnds(root)
        val children = (0 until within.childNodes.length).mapNotNull { within.childNodes.item(it) }
        var afterParagraph = false
        for (child in children) {
            if (child !is Element) continue
            if (child.tagName == "BLOCKQUOTE") splitLines(child)
            if (child.tagName != "P") { afterParagraph = false; continue }
            if (afterParagraph) within.insertBefore(emptyLine(), child)
            var line = document.createElement("div")
            while (child.firstChild != null) {
                val part = child.firstChild!!
                if (part.nodeName.uppercase() == "BR") {
                    child.removeChild(part)
                    if (line.firstChild == null) line.appendChild(part)
                    within.insertBefore(line, child)
                    line = document.createElement("div")
                } else line.appendChild(part)
            }
            within.insertBefore(line, child)
            within.removeChild(child)
            afterParagraph = true
        }
    }
}
