package space.ditto.web

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.Node
import org.w3c.dom.parsing.DOMParser
import space.ditto.core.ImageUrls
import space.ditto.web.md.MathSyntax
import space.ditto.web.md.compile
import space.ditto.web.md.gfm
import space.ditto.web.md.gfmHtml
import space.ditto.web.md.parse
import space.ditto.web.md.postprocess
import space.ditto.web.md.preprocess
import space.ditto.web.ui.escapeHtml

/**
 * Markdown as GitHub shows it: GitHub Flavored Markdown (micromark), plus notes (`> [!NOTE]`), footnotes, emoji
 * codes, math, diagrams, colour codes and the HTML tags GitHub allows. On top of that our own references: item
 * ids, `#channels`, `@people` and `[[wiki pages]]`.
 *
 * The result is untrusted HTML: show it with [space.ditto.web.ui.Md], which passes it through [Sanitize].
 */
object Markdown {
    class Heading(val level: Int, val text: String, val id: String)
    class Rendered(val html: String, val headings: List<Heading>)

    /** The wiki page a text belongs to, so `[[page]]` and relative links lead to the right place. */
    data class WikiPage(val space: String, val path: String)

    /** Element ids in user text get this prefix, as on GitHub, so they never clash with the app's own. */
    const val ID_PREFIX = "user-content-"

    /** On a task box: the line of the text it stands on, counted from 1. */
    const val TASK_LINE = "data-task"

    private const val CACHE_SIZE = 600
    private val cache = LinkedHashMap<String, Rendered>()

    /** Known channel names (open channels + reserved `#<projectid>` project handles), lowercased. */
    fun knownChannels(): Set<String> {
        val out = HashSet<String>()
        val src = if (Config.demo && !Config.demoApi) SampleChat else ApiChat
        src.channels().forEach { if (it.kind == "channel") out += it.id.lowercase() }
        Projects.list.forEach { if (it.id.isNotBlank()) out += it.id.lowercase() }
        return out
    }

    /** Items, comments, chat and the lawbook: a line break in the text is a line break on screen, as in GitHub comments. */
    fun toHtml(md: String, channels: Set<String> = knownChannels()): String = render(md, channels).html

    /**
     * Never throws: if rendering fails for any reason, the text is shown escaped as plain paragraphs.
     * With [wiki] the text is a document, where single line breaks flow together, as in a file on GitHub.
     */
    fun render(md: String, channels: Set<String> = knownChannels(), wiki: WikiPage? = null): Rendered {
        val key = "${wiki?.space}\n${wiki?.path}\n${Config.project}\n${channels.sorted().joinToString(",")}\n$md"
        cache.remove(key)?.let { cache[key] = it; return it }
        val out = try {
            decorate(parseToHtml(md, breaks = wiki == null), channels, wiki)
        } catch (e: Throwable) {
            console.error("markdown render failed", e)
            val plain = md.replace("\r\n", "\n").split("\n\n").filter { it.isNotBlank() }
                .joinToString("") { "<p>" + escapeHtml(it).replace("\n", "<br>") + "</p>" }
            return Rendered(plain, emptyList())
        }
        cache[key] = out
        if (cache.size > CACHE_SIZE) cache.remove(cache.keys.first())
        return out
    }

    // ---------------------------------------------------------------- markdown to HTML

    private val syntax: dynamic by lazy { arrayOf(gfm(), MathSyntax.syntax()) }
    private val htmlExtensions: dynamic by lazy { arrayOf(gfmHtml(), ownTokens()) }

    /** Calls [block] with micromark's compile context (its `this`) and the token. */
    private fun handler(block: (dynamic, dynamic) -> Unit): dynamic {
        val f = block
        return js("(function (token) { f(this, token); })")
    }

    private fun ownTokens(): dynamic {
        val enter: dynamic = js("({})")
        val exit: dynamic = js("({})")
        enter[BREAK] = handler { c, _ -> c.tag("<br>") }
        enter[LITERAL_BLOCK] = handler { c, _ -> c.lineEndingIfNeeded(); c.tag("<p>") }
        exit[LITERAL_BLOCK] = handler { c, _ -> c.tag("</p>") }
        // A task box carries the line it stands on, so a tick can be written back to the text (TaskBoxes).
        enter["taskListCheck"] = handler { c, token -> c.tag("<input type=\"checkbox\" disabled=\"\" $TASK_LINE=\"${token.start.line}\" ") }
        enter[MathSyntax.TOKEN] = handler { c, _ -> c.buffer() }
        exit[MathSyntax.TOKEN] = handler { c, token ->
            c.resume()
            val (tex, block) = MathSyntax.content(c.sliceSerialize(token) as String)
            c.tag(if (block) "<span class=\"mdmath block\">" else "<span class=\"mdmath\">")
            c.raw(c.encode(tex))
            c.tag("</span>")
        }
        val out: dynamic = js("({})")
        out.enter = enter
        out.exit = exit
        return out
    }

    private const val BREAK = "mdBreak"
    private const val LITERAL = "mdLiteral"
    private const val LITERAL_BLOCK = "mdLiteralBlock"
    private val HTML_TAG = Regex("^</?([A-Za-z][A-Za-z0-9-]*)")
    private val TEXT_BLOCKS = setOf("paragraph", "setextHeadingText")
    private val NO_BREAK = setOf("codeText", "htmlText", "resource", "reference", MathSyntax.TOKEN, LITERAL)

    /** The parser's plain HTML, before links to items, people and the like are added. The Live editor starts from this. */
    fun parseToHtml(md: String, breaks: Boolean): String {
        val clean = md.replace("\r\n", "\n").replace('\r', '\n')
            .filter { ch -> ch == '\n' || ch == '\t' || (ch.code >= 0x20 && ch.code != 0x7F) }
        val parseOptions: dynamic = js("({})")
        parseOptions.extensions = syntax
        val events = postprocess(parse(parseOptions).document().write(preprocess()(MathSyntax.blocksToFences(clean), undefined, true)))
        val compileOptions: dynamic = js("({ allowDangerousHtml: true })")
        compileOptions.htmlExtensions = htmlExtensions
        return compile(compileOptions)(adjust(events, breaks)) as String
    }

    /**
     * Line breaks inside a paragraph become real ones when [breaks] is set. Something in angle brackets that is no
     * HTML tag GitHub allows, such as `<project>`, is shown as written instead of vanishing.
     */
    private fun adjust(events: Array<dynamic>, breaks: Boolean): Array<dynamic> {
        val out = ArrayList<dynamic>(events.size)
        val open = ArrayList<String>()
        for ((i, event) in events.withIndex()) {
            val token = event[1]
            val entering = event[0] == "enter"
            if (entering && (token.type == "htmlText" || token.type == "htmlFlow")) {
                val tag = HTML_TAG.find(event[2].sliceSerialize(token) as String)?.groupValues?.get(1)?.uppercase()
                if (tag != null && !Sanitize.isKnownTag(tag)) token.type = if (token.type == "htmlText") LITERAL else LITERAL_BLOCK
            }
            if ((token.type == "htmlTextData" || token.type == "htmlFlowData") && open.any { it == LITERAL || it == LITERAL_BLOCK }) token.type = "data"
            val type = token.type as String
            if (breaks && entering && type == "lineEnding" && open.any { it in TEXT_BLOCKS } && open.none { it in NO_BREAK }) {
                val before = if (i > 0) events[i - 1][1].type as String else ""
                if (!before.startsWith("hardBreak")) {
                    val token2: dynamic = js("({})")
                    token2.type = BREAK
                    out.add(arrayOf("enter", token2, event[2]))
                    out.add(arrayOf("exit", token2, event[2]))
                }
            }
            if (entering) open.add(type) else open.removeLastOrNull()
            out.add(event)
        }
        return out.toTypedArray()
    }

    // ---------------------------------------------------------------- what GitHub adds after parsing

    private val KEPT_CLASSES = setOf("footnotes", "sr-only", "data-footnote-backref", "mdmath", "block")
    private val ALERT = Regex("^\\s*\\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)\\][ \\t]*(?:\\n|$)", RegexOption.IGNORE_CASE)
    private val COLOR = Regex("^(?:#[0-9A-Fa-f]{6}|rgba?\\([0-9., %/]+\\)|hsla?\\([0-9., %/deg]+\\))$")
    private val OWN_IMAGE = Regex("^(?:${ImageUrls.GENERAL}|${ImageUrls.CHAT})$")
    private val GITHUB_THREAD = Regex("^https://github\\.com/([\\w.-]+/[\\w.-]+)/(?:issues|pull|discussions)/(\\d+)$")
    private val GITHUB_COMMIT = Regex("^https://github\\.com/([\\w.-]+/[\\w.-]+)/commit/([0-9a-f]{7})[0-9a-f]{0,33}$")
    private val NOT_SLUG = Regex("[^\\p{L}\\p{M}\\p{N}\\p{Pc}\\- ]")

    private fun Element.all(selector: String): List<Element> {
        val found = querySelectorAll(selector)
        return (0 until found.length).map { found.item(it) as Element }
    }

    private fun decorate(html: String, channels: Set<String>, wiki: WikiPage?): Rendered {
        val doc = DOMParser().parseFromString(html, "text/html")
        val body = doc.body ?: return Rendered("", emptyList())
        body.all("*").forEach(::keepOwnNames)
        val headings = nameHeadings(doc, body, linked = wiki != null)
        body.all("pre > code").forEach { codeBlock(doc, it) }
        body.all("code").forEach { if (it.closest("pre") == null && COLOR.matches(it.textContent.orEmpty())) it.className = "mdcolor" }
        body.all("img").forEach { image(doc, it) }
        body.all("a[href]").forEach { link(it, wiki) }
        body.all("blockquote").forEach { if (it.parentElement == body) alert(doc, it) }
        body.all("li").forEach { li ->
            val first = li.firstElementChild
            val box = if (first?.tagName == "P") first.firstElementChild else first
            if (box?.tagName == "INPUT") li.className = "mdtask"
        }
        references(doc, body, References(channels, wiki))
        return Rendered(body.innerHTML, headings)
    }

    /** Classes and data attributes are ours to give, never the text's; ids are kept under [ID_PREFIX]. */
    private fun keepOwnNames(el: Element) {
        el.getAttribute("class")?.let { value ->
            val kept = value.split(' ').filter { it in KEPT_CLASSES || (el.tagName == "CODE" && it.startsWith("language-")) }
            if (kept.isEmpty()) el.removeAttribute("class") else el.className = kept.joinToString(" ")
        }
        el.removeAttribute("data-pid")
        val id = el.getAttribute("id")?.ifEmpty { null } ?: if (el.tagName == "A") el.getAttribute("name")?.ifEmpty { null } else null
        if (id != null) el.id = if (id.startsWith(ID_PREFIX)) id else ID_PREFIX + id
    }

    private fun nameHeadings(doc: Document, body: Element, linked: Boolean): List<Heading> {
        val used = HashMap<String, Int>()
        return body.all("h1, h2, h3, h4, h5, h6").filter { it.closest(".footnotes") == null }.map { h ->
            val text = h.textContent.orEmpty().trim()
            val base = text.lowercase().replace(NOT_SLUG, "").replace(' ', '-')
            var slug = base
            while (slug in used) {
                val n = (used[base] ?: 0) + 1
                used[base] = n
                slug = "$base-$n"
            }
            used[slug] = 0
            h.id = ID_PREFIX + slug
            if (linked) {
                val a = doc.createElement("a")
                a.className = "mdanchor"
                a.setAttribute("href", "#$slug")
                a.setAttribute("title", "Link to this heading")
                h.insertBefore(a, h.firstChild)
            }
            Heading(h.tagName.substring(1).toInt(), text, h.id)
        }
    }

    private fun codeBlock(doc: Document, code: Element) {
        val pre = code.parentElement ?: return
        val lang = code.className.removePrefix("language-").substringBefore(' ').lowercase()
        val special = when (lang) { "math" -> "mdmath block"; "mermaid" -> "mdmermaid"; else -> null }
        if (special != null) {
            val box = doc.createElement(if (lang == "math") "div" else "pre")
            box.className = special
            box.textContent = code.textContent.orEmpty().trimEnd('\n')
            pre.parentNode?.replaceChild(box, pre)
            return
        }
        val name = when (lang) { "c++" -> "cpp"; "c#" -> "csharp"; "f#" -> "fsharp"; else -> lang.filter { it.isLetterOrDigit() || it == '-' } }
        if (name.isEmpty()) code.removeAttribute("class") else code.className = "language-$name"
    }

    /** Pictures uploaded here are shown. One from another site is a link, so opening a page never reports the reader to that site. */
    private fun image(doc: Document, img: Element) {
        val src = img.getAttribute("src").orEmpty().let { ownPath(it) ?: it }
        val alt = img.getAttribute("alt").orEmpty()
        val inLink = img.closest("a") != null
        val shown = if (inLink) img else doc.createElement("a")
        if (OWN_IMAGE.matches(stripBasePath(src))) {
            val url = withBasePath(src)
            img.setAttribute("src", url)
            img.setAttribute("loading", "lazy")
            img.className = "mdimg"
            if (inLink) return
            shown.className = "imglink"
            shown.setAttribute("href", url)
            shown.setAttribute("target", "_blank")
            img.parentNode?.replaceChild(shown, img)
            shown.appendChild(img)
            return
        }
        val label = alt.ifBlank { src.substringAfterLast('/').ifBlank { "picture" } }
        if (inLink) {
            img.parentNode?.replaceChild(doc.createTextNode(label), img)
        } else {
            shown.className = "mdextimg"
            shown.setAttribute("href", src)
            shown.textContent = label
            img.parentNode?.replaceChild(shown, img)
        }
    }

    private fun link(a: Element, wiki: WikiPage?) {
        val href = a.getAttribute("href").orEmpty()
        when {
            href.startsWith("http://", ignoreCase = true) || href.startsWith("https://", ignoreCase = true) -> {
                a.setAttribute("href", atMainAddress(href))
                a.setAttribute("target", "_blank")
                a.setAttribute("rel", "noopener noreferrer nofollow")
                if (a.textContent == href) {
                    GITHUB_THREAD.find(href)?.let { a.textContent = "${it.groupValues[1]}#${it.groupValues[2]}" }
                    GITHUB_COMMIT.find(href)?.let { a.textContent = "${it.groupValues[1]}@${it.groupValues[2]}" }
                }
            }
            href.startsWith("/") && !href.startsWith("//") -> a.setAttribute("href", withBasePath(href))
            wiki != null && href.isNotEmpty() && !href.startsWith("#") && ':' !in href && !href.startsWith("//") ->
                a.setAttribute("href", relativePage(wiki, href))
        }
    }

    /** `other-page`, `./other-page.md` and `../other-page` count from the page's own directory. */
    private fun relativePage(wiki: WikiPage, href: String): String {
        val parts = wiki.path.split('/').dropLast(1).toMutableList()
        for (part in href.substringBefore('#').substringBefore('?').removeSuffix(".md").split('/')) when (part) {
            "", "." -> {}
            ".." -> parts.removeLastOrNull()
            else -> parts += part
        }
        val fragment = href.substringAfter('#', "")
        return wikiUrl(wiki.space, parts.joinToString("/")) + if (fragment.isEmpty()) "" else "#$fragment"
    }

    private fun alert(doc: Document, quote: Element) {
        val p = quote.firstElementChild?.takeIf { it.tagName == "P" } ?: return
        val first = p.firstChild?.takeIf { it.nodeType == Node.TEXT_NODE } ?: return
        val match = ALERT.find(first.nodeValue.orEmpty()) ?: return
        val next = first.nextSibling
        val aloneOnLine = match.value.endsWith("\n") || next == null || (next as? Element)?.tagName == "BR"
        if (!aloneOnLine) return
        val rest = first.nodeValue.orEmpty().substring(match.value.length)
        if (rest.isBlank() && next == null && p.nextElementSibling == null) return
        first.nodeValue = rest
        if ((next as? Element)?.tagName == "BR") p.removeChild(next)
        val kind = match.groupValues[1].lowercase()
        val box = doc.createElement("div")
        box.className = "mdalert $kind"
        val title = doc.createElement("p")
        title.className = "mdalert-title"
        title.textContent = kind.replaceFirstChar { it.uppercase() }
        box.appendChild(title)
        if (p.textContent.isNullOrBlank() && p.firstElementChild == null) quote.removeChild(p)
        while (quote.firstChild != null) box.appendChild(quote.firstChild!!)
        quote.parentNode?.replaceChild(box, quote)
    }

    // ---------------------------------------------------------------- references in running text

    private class References(val channels: Set<String>, val wiki: WikiPage?)

    // Every literal ] is escaped: Kotlin/JS compiles Regex with the "u" flag, where a lone ] is a syntax error.
    private val REFERENCE = Regex(
        "\\[\\[([^\\[\\]\\n|]+)(?:\\|([^\\]\\n]+))?\\]\\]" + // 1, 2: [[page or item|label]]
            "|(?<![\\w/@.])@([a-z0-9][a-z0-9-]*)" + // 3: @person
            "|(?<![\\w/.-])([A-Za-z0-9][\\w-]*/[A-Za-z0-9][\\w.-]*)(?:#(\\d+)|@([0-9a-f]{7,40}))\\b" + // 4, 5, 6: owner/repo#12, owner/repo@1a2b3c4
            "|(?<![\\w/.-])([A-Za-z0-9]+#\\d+|[a-z]+@[0-9a-f]{4,})\\b" + // 7: repo#12, repo@1a2b
            "|(?<![\\w/&])#([A-Za-z0-9][A-Za-z0-9_-]*)" + // 8: #channel or #item
            "|(?<![\\w/#-])([A-Z][A-Z0-9]{1,5}-\\d+)\\b" + // 9: item id
            "|(?<![\\w:]):([a-z0-9_+-]+):(?![\\w:])", // 10: emoji code
    )
    private val ITEM_ID = Regex("^[A-Za-z][A-Za-z0-9]{1,11}(?:-[A-Za-z0-9]{1,8})?-\\d+$")
    private val SHORT_ITEM_ID = Regex("^[A-Za-z][A-Za-z0-9]{1,5}-\\d+$")
    private val LEAVE_ALONE = setOf("A", "CODE", "PRE", "KBD", "SAMP")

    private fun references(doc: Document, parent: Element, refs: References) {
        val children = (0 until parent.childNodes.length).mapNotNull { parent.childNodes.item(it) }
        for (node in children) {
            if (node.nodeType == Node.TEXT_NODE) replaceReferences(doc, node, refs)
            else if (node.nodeType == Node.ELEMENT_NODE) {
                val el = node as Element
                if (el.tagName !in LEAVE_ALONE && !el.className.startsWith("mdmath")) references(doc, el, refs)
            }
        }
    }

    private fun replaceReferences(doc: Document, node: Node, refs: References) {
        val text = node.nodeValue.orEmpty()
        var done = 0
        val out = doc.createDocumentFragment()
        for (m in REFERENCE.findAll(text)) {
            val el = reference(doc, m.groupValues, refs) ?: continue
            if (m.range.first > done) out.appendChild(doc.createTextNode(text.substring(done, m.range.first)))
            out.appendChild(el)
            done = m.range.last + 1
        }
        if (done == 0) return
        if (done < text.length) out.appendChild(doc.createTextNode(text.substring(done)))
        node.parentNode?.replaceChild(out, node)
    }

    private fun reference(doc: Document, g: List<String>, refs: References): Element? {
        fun make(tag: String, cls: String, text: String, href: String? = null): Element {
            val el = doc.createElement(tag)
            el.className = cls
            el.textContent = text
            if (href != null) el.setAttribute("href", href)
            return el
        }
        fun github(label: String, path: String): Element {
            val a = make("a", "", label, "https://github.com/$path")
            a.setAttribute("target", "_blank")
            a.setAttribute("rel", "noopener noreferrer nofollow")
            return a
        }
        return when {
            g[1].isNotEmpty() -> {
                val target = g[1].trim()
                val label = g[2].trim()
                when {
                    ITEM_ID.matches(target) -> make("a", "ref", label.ifEmpty { target.uppercase() }, Route.Item(target.uppercase()).path)
                    refs.wiki != null -> {
                        val page = target.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/")
                        make("a", "wikilink", label.ifEmpty { target }, wikiUrl(refs.wiki.space, page))
                    }
                    else -> null
                }
            }
            g[3].isNotEmpty() -> make("span", MarkdownExtras.PERSON, "@${g[3]}")
            g[5].isNotEmpty() -> github("${g[4]}#${g[5]}", "${g[4]}/issues/${g[5]}")
            g[6].isNotEmpty() -> github("${g[4]}@${g[6].take(7)}", "${g[4]}/commit/${g[6]}")
            g[7].isNotEmpty() -> make("span", "mono", g[7])
            g[8].isNotEmpty() -> {
                val channel = g[8].lowercase()
                when {
                    channel in refs.channels -> make("a", "at h", "#${g[8]}", withBasePath("/chat/$channel"))
                    SHORT_ITEM_ID.matches(g[8]) -> make("a", "ref", "#${g[8].uppercase()}", Route.Item(g[8].uppercase()).path)
                    else -> null
                }
            }
            g[9].isNotEmpty() -> make("a", "ref", g[9], Route.Item(g[9]).path)
            else -> make("span", MarkdownExtras.EMOJI, ":${g[10]}:")
        }
    }

    /** Scrolls to the heading or footnote that [a] (an `href="#…"` link inside rendered markdown) points at. */
    fun followFragment(a: HTMLElement): Boolean {
        val root = a.closest(".mdx") ?: return false
        val name = a.getAttribute("href").orEmpty().removePrefix("#")
        val id = js("decodeURIComponent")(name) as String
        val target = root.all("[id]").firstOrNull { it.id == id || it.id == ID_PREFIX + id } ?: return true
        val how: dynamic = js("({ behavior: 'smooth', block: 'start' })")
        target.asDynamic().scrollIntoView(how)
        return true
    }
}
