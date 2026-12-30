package space.ditto.server.core.publicsite

import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.accept
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.GeneratingProvider
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.html.URI
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser

/** Where links and pictures in a public text lead. Null means that strangers may not go there. */
interface PublicLinks {
    /** The public address of what a link in the text points to. */
    fun link(href: String): String?

    /** The public address of the page that `[[page]]` names. */
    fun page(name: String): String?

    /** The public address of an item. */
    fun item(id: String): String?

    /** The public address of a picture that was uploaded here. */
    fun picture(src: String): String?
}

/**
 * Markdown for pages that anybody can read. HTML in the text is shown as written, except for a few plain tags. What the
 * markdown library makes of it is written again tag by tag, and only tags and attributes named here come through.
 */
object PublicMarkdown {
    class Heading(val level: Int, val html: String, val id: String)
    class Rendered(val html: String, val headings: List<Heading>)

    private val PLAIN_TAG = Regex("</?(?:br|kbd|sub|sup|details|summary|b|i|em|strong|u|s|ins|del|mark)\\s*/?>", RegexOption.IGNORE_CASE)
    private val COMMENT = Regex("<!--[\\s\\S]*?-->")

    private object Flavour : GFMFlavourDescriptor(useSafeLinks = true, absolutizeAnchorLinks = false, makeHttpsAutoLinks = true) {
        override fun createHtmlGeneratingProviders(linkMap: LinkMap, baseURI: URI?): Map<IElementType, GeneratingProvider> =
            super.createHtmlGeneratingProviders(linkMap, baseURI) + mapOf(
                MarkdownElementTypes.HTML_BLOCK to RawHtml(block = true),
                MarkdownTokenTypes.HTML_TAG to RawHtml(block = false),
                GFMElementTypes.ALERT to Alert,
            )
    }

    /** `> [!NOTE]` and the like. The library reads them, but would show them without their kind. */
    private object Alert : GeneratingProvider {
        override fun processNode(visitor: HtmlGenerator.HtmlGeneratingVisitor, text: String, node: ASTNode) {
            val kind = ALERT.find(node.getTextInNode(text))?.groupValues?.get(1)?.lowercase() ?: "note"
            visitor.consumeHtml("<div class=\"$kind\">")
            node.children.forEach { it.accept(visitor) }
            visitor.consumeHtml("</div>")
        }
    }

    private class RawHtml(private val block: Boolean) : GeneratingProvider {
        override fun processNode(visitor: HtmlGenerator.HtmlGeneratingVisitor, text: String, node: ASTNode) {
            val raw = node.getTextInNode(text).toString().replace(COMMENT, "")
            if (raw.isBlank()) return
            val shown = buildString {
                var at = 0
                for (m in PLAIN_TAG.findAll(raw)) {
                    append(escapeHtml(raw.substring(at, m.range.first))).append(m.value.lowercase())
                    at = m.range.last + 1
                }
                append(escapeHtml(raw.substring(at)))
            }
            visitor.consumeHtml(if (block) "<div>$shown</div>" else shown)
        }
    }

    fun render(md: String, links: PublicLinks): Rendered {
        val clean = md.replace("\r\n", "\n").replace('\r', '\n').filter { it == '\n' || it == '\t' || (it.code >= 0x20 && it.code != 0x7F) }
        val html = try {
            HtmlGenerator(clean, MarkdownParser(Flavour).buildMarkdownTreeFromString(clean), Flavour).generateHtml()
        } catch (e: Exception) {
            println("public site: a text could not be read as markdown: ${e::class.simpleName}")
            clean.split("\n\n").filter { it.isNotBlank() }.joinToString("") { "<p>${escapeHtml(it)}</p>" }
        }
        return Writer(links).write(html)
    }

    /** Writes the library's HTML again, keeping only what is allowed. */
    private class Writer(private val links: PublicLinks) {
        private val out = StringBuilder()
        private val open = ArrayList<String>()
        private val headings = ArrayList<Heading>()
        private val slugs = HashMap<String, Int>()
        private var headingStart = -1

        /** Links that lead nowhere for a stranger: their text stays, without the link. */
        private var deadLinks = 0

        fun write(html: String): Rendered {
            var at = 0
            for (m in TAG.findAll(html)) {
                text(html.substring(at, m.range.first))
                tag(m.groupValues[1] == "/", m.groupValues[2].lowercase(), m.groupValues[3])
                at = m.range.last + 1
            }
            text(html.substring(at))
            while (open.isNotEmpty()) close(open.last())
            return Rendered(out.toString(), headings)
        }

        private fun text(raw: String) {
            if (raw.isEmpty()) return
            // The library escapes text. What it missed is escaped here.
            val safe = raw.replace("<", "&lt;").replace(">", "&gt;")
            out.append(if (open.any { it in NO_REFERENCES }) safe else references(safe))
        }

        private fun references(text: String): String = REFERENCE.replace(text) { m ->
            val (page, label, id) = m.destructured
            if (page.isNotEmpty()) {
                val target = unescape(page).trim()
                val href = if (ITEM_ID.matches(target)) links.item(target.uppercase()) else links.page(target)
                if (href == null) label.ifEmpty { page } else "<a href=\"${escapeHtml(href)}\">${label.ifEmpty { page }}</a>"
            } else {
                val href = links.item(id)
                if (href == null) id else "<a href=\"${escapeHtml(href)}\">$id</a>"
            }
        }

        private fun tag(closing: Boolean, rawName: String, rawAttributes: String) {
            val strikes = rawName == "span"
            if (closing) {
                if (rawName == "a" && deadLinks > 0) { deadLinks--; return }
                if (!strikes) close(rawName)
                return
            }
            val attributes = ATTRIBUTE.findAll(rawAttributes).associate { it.groupValues[1].lowercase() to unescape(it.groupValues[2]) }
            when (rawName) {
                "br", "hr" -> out.append("<$rawName>")
                "img" -> picture(attributes)
                "input" -> out.append("<input type=\"checkbox\" disabled").append(if ("checked" in rawAttributes) " checked>" else ">")
                "a" -> {
                    val href = attributes["href"].orEmpty()
                    val to = if (href.startsWith("#")) href else links.link(href)
                    if (to == null || "a" in open) { deadLinks++; return }
                    val outside = if (to.startsWith("http")) " rel=\"nofollow noopener noreferrer\"" else ""
                    push("a", " href=\"${escapeHtml(to)}\"$outside")
                }
                "code" -> push("code", attributes["class"]?.takeIf(LANGUAGE::matches)?.let { " class=\"$it\"" }.orEmpty())
                "ol" -> push("ol", attributes["start"]?.takeIf { s -> s.length <= 9 && s.all(Char::isDigit) }?.let { " start=\"$it\"" }.orEmpty())
                "li" -> push("li", if ("task-list-item" in attributes["class"].orEmpty()) " class=\"mdtask\"" else "")
                "div" -> {
                    val kind = attributes["class"]?.takeIf { it in ALERT_KINDS }
                    push("div", if (kind == null) "" else " class=\"mdalert $kind\"")
                    if (kind != null) out.append("<p class=\"mdalert-title\">").append(kind.replaceFirstChar { it.uppercase() }).append("</p>")
                }
                "th", "td" -> push(rawName, attributes["align"]?.takeIf { it in ALIGNMENTS }?.let { " class=\"$it\"" }.orEmpty())
                "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    open += rawName
                    headingStart = out.length
                }
                in SIMPLE_TAGS -> push(rawName, "")
            }
        }

        private fun picture(attributes: Map<String, String>) {
            val src = attributes["src"].orEmpty()
            val alt = attributes["alt"].orEmpty()
            val own = links.picture(src)
            if (own != null) {
                out.append("<img src=\"${escapeHtml(own)}\" alt=\"${escapeHtml(alt)}\" loading=\"lazy\">")
                return
            }
            // A picture from another site would tell that site who reads the page, so it is a link.
            val label = escapeHtml(alt.ifBlank { "picture" })
            val href = links.link(src)?.takeIf { it.startsWith("https://") }
            out.append(if (href == null || "a" in open) label else "<a href=\"${escapeHtml(href)}\" rel=\"nofollow noopener noreferrer\">$label</a>")
        }

        private fun push(name: String, attributes: String) {
            open += name
            out.append('<').append(name).append(attributes).append('>')
        }

        /** Closes the last open [name] and what is open inside it. A closing tag that has no start is left out. */
        private fun close(name: String) {
            val index = open.lastIndexOf(name)
            if (index < 0) return
            while (open.size > index) {
                val last = open.removeAt(open.lastIndex)
                if (last.length == 2 && last[0] == 'h' && headingStart >= 0) heading(last) else out.append("</").append(last).append('>')
            }
        }

        private fun heading(name: String) {
            val inner = out.substring(headingStart).trim()
            out.setLength(headingStart)
            headingStart = -1
            val plain = inner.replace(TAG, "")
            val base = unescape(plain).lowercase().filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == ' ' }.replace(' ', '-').ifEmpty { "section" }
            val n = slugs[base] ?: 0
            slugs[base] = n + 1
            val id = if (n == 0) base else "$base-$n"
            headings += Heading(name[1].digitToInt(), plain, id)
            out.append("<$name id=\"${escapeHtml(id)}\">$inner</$name>")
        }
    }

    private val TAG = Regex("<(/?)([A-Za-z][A-Za-z0-9]*)((?:\\s+[^\\s\"'>/=]+(?:\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s\"'>]+))?)*)\\s*/?>")
    private val ATTRIBUTE = Regex("([A-Za-z-]+)\\s*=\\s*\"([^\"]*)\"")
    private val LANGUAGE = Regex("language-[A-Za-z0-9_+#-]{1,30}")
    private val ALERT = Regex("\\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)]", RegexOption.IGNORE_CASE)
    private val ALERT_KINDS = setOf("note", "tip", "important", "warning", "caution")
    private val ITEM_ID = Regex("[A-Za-z][A-Za-z0-9]{1,11}(?:-[A-Za-z0-9]{1,8})?-\\d+")
    private val REFERENCE = Regex("\\[\\[([^\\[\\]\\n|]+)(?:\\|([^\\]\\n]+))?\\]\\]|(?<![\\w/#&;-])([A-Z][A-Z0-9]{1,7}(?:-[A-Z][A-Z0-9]{1,7})?-\\d+)\\b")
    private val ALIGNMENTS = setOf("left", "center", "right")
    private val NO_REFERENCES = setOf("a", "code", "pre", "kbd")
    private val SIMPLE_TAGS = setOf(
        "p", "ul", "blockquote", "pre", "em", "strong", "del", "table", "thead", "tbody", "tr", "kbd", "sub", "sup",
        "details", "summary", "b", "i", "u", "s", "ins", "mark",
    )
}

private val ENTITY = Regex("&(?:#(\\d{1,7})|#[xX]([0-9A-Fa-f]{1,6})|(amp|lt|gt|quot|apos));")

/** Undoes [escapeHtml] and number codes, once. */
internal fun unescape(html: String): String = ENTITY.replace(html) { m ->
    val (decimal, hex, name) = m.destructured
    when {
        name.isNotEmpty() -> when (name) { "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; else -> "'" }
        else -> {
            val code = if (decimal.isNotEmpty()) decimal.toInt() else hex.toInt(16)
            if (code in 0x20..0xD7FF || code in 0xE000..0xFFFD) code.toChar().toString() else ""
        }
    }
}

/** For text and for attributes in double quotes, in HTML and in SVG. */
internal fun escapeHtml(raw: String): String = buildString(raw.length + 16) {
    for (c in raw) when {
        c == '&' -> append("&amp;")
        c == '<' -> append("&lt;")
        c == '>' -> append("&gt;")
        c == '"' -> append("&quot;")
        c == '\'' -> append("&#39;")
        c.code < 0x20 && c != '\n' && c != '\t' -> {}
        c.code == 0x7F || c.code == 0xFFFE || c.code == 0xFFFF -> {}
        else -> append(c)
    }
}
