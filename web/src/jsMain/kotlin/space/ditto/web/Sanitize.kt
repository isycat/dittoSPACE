package space.ditto.web

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.DocumentFragment
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.Node
import org.w3c.dom.parsing.DOMParser

/**
 * Centralized frontend XSS defense & sanitization utilities for dittoSPACE.
 *
 * Every untrusted HTML snippet, URL (`href`, `window.open`), image `src`, and rich-editor
 * DOM mutation passes through these allowlist-based functions so `<script>`, `<svg>`,
 * `<iframe>`, `on*` event handlers, `javascript:`, `vbscript:`, `data:text/html`, and
 * `data:image/svg+xml` can never execute.
 */
object Sanitize {
    private val ENCODED_TRAVERSAL_RE = Regex("%(?:2e|2f|5c|00)", RegexOption.IGNORE_CASE)
    private val RASTER_DATA_URL_RE = Regex(
        """^data:image/(png|jpeg|jpg|webp|gif);base64,[A-Za-z0-9+/=]+$""",
        RegexOption.IGNORE_CASE,
    )
    private val SAFE_CLASS_RE = Regex("""^[A-Za-z0-9 _-]+$""")
    private val SAFE_ID_RE = Regex("""^[A-Za-z0-9_-]{1,128}$""")
    private val SAFE_PID_RE = Regex("""^[A-Za-z0-9._-]{1,128}$""")
    private val SAFE_INT_RE = Regex("""^\d{1,5}$""")
    private val SAFE_SPAN_INT_RE = Regex("""^\d{1,3}$""")
    private val SAFE_REL_TOKENS = setOf("noopener", "noreferrer", "nofollow")

    val ALLOWED_UPLOAD_MIMES: Set<String> = setOf(
        "image/png",
        "image/jpeg",
        "image/webp",
        "image/gif",
        "image/bmp",
    )

    private val ALLOWED_HTML_TAGS: Set<String> = setOf(
        "P", "BR", "HR", "DIV", "SPAN",
        "B", "STRONG", "I", "EM", "U", "S", "DEL", "INS", "SUB", "SUP", "MARK", "SMALL",
        "CODE", "PRE", "KBD", "BLOCKQUOTE",
        "UL", "OL", "LI",
        "H1", "H2", "H3", "H4", "H5", "H6",
        "A", "IMG",
        "TABLE", "THEAD", "TBODY", "TFOOT", "TR", "TH", "TD",
        "DETAILS", "SUMMARY", "DL", "DT", "DD", "SECTION", "FIGURE", "FIGCAPTION", "CAPTION",
        "Q", "SAMP", "VAR", "TT", "STRIKE", "RUBY", "RT", "RP", "ABBR", "CITE", "DFN", "TIME", "WBR", "BDO",
    )

    /** Allowed in text, though only what is inside them is kept. */
    private val TRANSPARENT_TAGS: Set<String> = setOf("PICTURE", "SOURCE")

    fun isKnownTag(tag: String): Boolean = tag in ALLOWED_HTML_TAGS || tag in TRANSPARENT_TAGS

    private val ALIGNED_TAGS = setOf("P", "DIV", "H1", "H2", "H3", "H4", "H5", "H6", "IMG", "TABLE", "TR", "TH", "TD")
    private val SAFE_ALIGN = setOf("left", "center", "right")
    private val SAFE_SIZE_RE = Regex("""^\d{1,4}%?$""")

    /** Layout attributes that GitHub's markdown allows too. */
    private fun isSafeLayoutAttribute(tag: String, name: String, value: String): Boolean = when (name) {
        "align" -> tag in ALIGNED_TAGS && value.lowercase() in SAFE_ALIGN
        "width", "height" -> tag == "IMG" && SAFE_SIZE_RE.matches(value)
        "reversed" -> tag == "OL"
        "value" -> tag == "LI" && SAFE_INT_RE.matches(value)
        else -> false
    }

    /** The box of a task list item. */
    private fun isCheckbox(el: Element): Boolean =
        el.tagName.uppercase() == "INPUT" && el.getAttribute("type")?.lowercase() == "checkbox"

    /** Not clickable unless [clickable]: who shows the text decides whether its boxes can be ticked. */
    private fun cleanCheckbox(from: Element, clickable: Boolean = false): Element {
        val box = document.createElement("input")
        box.setAttribute("type", "checkbox")
        if (!clickable) box.setAttribute("disabled", "")
        from.getAttribute(Markdown.TASK_LINE)?.takeIf { SAFE_INT_RE.matches(it) }?.let { box.setAttribute(Markdown.TASK_LINE, it) }
        if (from.hasAttribute("checked")) box.setAttribute("checked", "")
        return box
    }

    /** Elements whose entire subtree is dropped (never unwrapped into text). */
    private val DROP_SUBTREE_TAGS: Set<String> = setOf(
        "SCRIPT", "STYLE", "NOSCRIPT", "IFRAME", "FRAME", "FRAMESET",
        "OBJECT", "EMBED", "APPLET", "SVG", "MATH", "TEMPLATE",
        "TEXTAREA", "TITLE", "XMP", "NOEMBED", "NOFRAMES",
        "META", "LINK", "BASE", "FORM", "INPUT", "BUTTON", "SELECT", "OPTION",
        "AUDIO", "VIDEO", "SOURCE", "TRACK", "CANVAS", "PORTAL", "HEAD",
    )

    private fun hasControlChar(s: String): Boolean =
        s.any { it.code < 0x20 || it.code == 0x7F }

    private fun hasWhitespace(s: String): Boolean =
        s.any { it.isWhitespace() }

    /** Escapes HTML special characters including single and double quotes. */
    fun escapeHtml(raw: String): String =
        raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")

    /** Escapes an HTML attribute value and strips ASCII control characters. */
    fun escapeAttr(raw: String): String =
        escapeHtml(buildString(raw.length) {
            for (c in raw) {
                if (c.code >= 0x20 && c.code != 0x7F) append(c)
            }
        })

    /** Escapes a value for safe interpolation inside a CSS attribute selector (`[data-row="..."]`). */
    fun escapeCssAttr(raw: String): String = buildString(raw.length) {
        for (c in raw) {
            when {
                c.code < 0x20 || c.code == 0x7F -> {}
                c == '\\' || c == '"' -> { append('\\'); append(c) }
                else -> append(c)
            }
        }
    }

    /** Returns true if the MIME type is a safe raster image format for upload/preview (never SVG/HTML). */
    fun isAllowedUploadMime(rawMime: String?): Boolean {
        val base = rawMime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return base in ALLOWED_UPLOAD_MIMES
    }

    /**
     * Allowlists ONLY `https://`, `http://`, `mailto:`, safe `#fragment` (when [allowFragment]),
     * or safe root-relative `/...` (when [allowRelative], blocking `//evil.com`).
     *
     * Rejects `javascript:`, `vbscript:`, `data:`, `blob:`, `file:`, HTML-entity-obfuscated
     * schemes, control characters, newlines, spaces, and backslashes.
     */
    fun safeUrl(raw: String?, allowRelative: Boolean = true, allowFragment: Boolean = true): String? {
        if (raw.isNullOrEmpty() || hasControlChar(raw)) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || hasWhitespace(trimmed)) return null
        if (trimmed.contains('\\')) return null

        if (trimmed.startsWith("#")) {
            return if (allowFragment) trimmed else null
        }
        if (trimmed.startsWith("/")) {
            if (!allowRelative || trimmed.startsWith("//")) return null
            return trimmed
        }

        val lower = trimmed.lowercase()
        return when {
            lower.startsWith("https://") -> {
                val host = trimmed.substring(8).substringBefore('/').substringBefore('?').substringBefore('#')
                if (host.isEmpty() || host.contains('@')) null else trimmed
            }
            lower.startsWith("http://") -> {
                val host = trimmed.substring(7).substringBefore('/').substringBefore('?').substringBefore('#')
                if (host.isEmpty() || host.contains('@')) null else trimmed
            }
            lower.startsWith("mailto:") -> {
                val addr = trimmed.substring(7)
                if (addr.isEmpty() || !addr.contains('@')) null else trimmed
            }
            else -> null
        }
    }

    /**
     * Allowlists ONLY safe image URLs:
     * - `https://...`
     * - Safe root-relative `/api/...`, `/img/...`, `/space/api/...`, `/space/img/...`
     * - Raster `data:image/(png|jpeg|jpg|webp|gif);base64,...`
     * - Same-origin `blob:` URLs ONLY when [allowBlob] is true (local upload previews)
     *
     * Explicitly BLOCKS `data:image/svg+xml`, `data:text/html`, `javascript:`, `//evil.com`,
     * and path traversal segments.
     */
    fun safeImageUrl(raw: String?, allowBlob: Boolean = false): String? {
        if (raw.isNullOrEmpty() || hasControlChar(raw)) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || hasWhitespace(trimmed)) return null
        if (trimmed.contains('\\')) return null

        val lower = trimmed.lowercase()
        if (lower.startsWith("https://")) {
            return safeUrl(trimmed, allowRelative = false, allowFragment = false)
        }
        if (allowBlob && lower.startsWith("blob:")) {
            val origin = window.location.origin
            return if (trimmed.startsWith("blob:$origin/")) trimmed else null
        }
        if (trimmed.startsWith("/")) {
            if (trimmed.startsWith("//")) return null
            if (trimmed.contains("..") || ENCODED_TRAVERSAL_RE.containsMatchIn(trimmed)) return null
            val pathOnly = trimmed.substringBefore('?').substringBefore('#')
            val allowedPrefix = pathOnly.startsWith("/api/") ||
                pathOnly.startsWith("/img/") ||
                pathOnly.startsWith("/space/api/") ||
                pathOnly.startsWith("/space/img/")
            return if (allowedPrefix) trimmed else null
        }
        if (lower.startsWith("data:")) {
            return if (RASTER_DATA_URL_RE.matches(trimmed)) trimmed else null
        }
        return null
    }

    /** Opens a validated external or relative URL in a new tab with `noopener,noreferrer`. */
    fun safeWindowOpen(raw: String?, allowRelative: Boolean = false): Boolean {
        val url = safeUrl(raw, allowRelative = allowRelative, allowFragment = false) ?: return false
        window.open(url, "_blank", "noopener,noreferrer")
        return true
    }

    /**
     * Parses [rawHtml] in an inert DOMParser document, builds a sanitized DOM fragment
     * using strict tag & attribute allowlists, and replaces [target]'s children directly
     * (never re-parsing serialized HTML, eliminating mXSS).
     */
    fun renderSanitizedHtml(target: HTMLElement, rawHtml: String) {
        while (target.firstChild != null) {
            target.removeChild(target.firstChild!!)
        }
        if (rawHtml.isEmpty()) return
        target.appendChild(parseToSanitizedFragment(rawHtml))
    }

    /** Returns sanitized HTML string (prefer [renderSanitizedHtml] when populating a live element). */
    fun sanitizeHtml(rawHtml: String): String {
        if (rawHtml.isEmpty()) return ""
        val host = document.createElement("div")
        host.appendChild(parseToSanitizedFragment(rawHtml))
        return host.innerHTML
    }

    /**
     * Sanitizes an existing live DOM container (such as a `contenteditable` editor root)
     * in place, removing disallowed tags (`<script>`, `<svg>`, `<iframe>`, `<style>`, etc.),
     * all `on*` event attributes, unsafe `href`/`src` URLs, and arbitrary inline styles.
     */
    fun sanitizeElementInPlace(root: HTMLElement) {
        val nodes = mutableListOf<Node>()
        val children = root.childNodes
        for (i in 0 until children.length) {
            children.item(i)?.let { nodes += it }
        }
        for (node in nodes) {
            sanitizeLiveNode(node, root)
        }
    }

    private fun sanitizeLiveNode(node: Node, parent: Node) {
        if (node.nodeType == Node.TEXT_NODE) return
        if (node.nodeType != Node.ELEMENT_NODE) {
            parent.removeChild(node)
            return
        }
        val el = node as Element
        val tag = el.tagName.uppercase()
        if (isCheckbox(el)) {
            parent.replaceChild(cleanCheckbox(el, clickable = true), el)
            return
        }
        if (tag in DROP_SUBTREE_TAGS) {
            parent.removeChild(el)
            return
        }
        if (tag !in ALLOWED_HTML_TAGS) {
            // Unwrap disallowed non-executable wrapper tags while sanitizing their children.
            val kids = mutableListOf<Node>()
            for (i in 0 until el.childNodes.length) {
                el.childNodes.item(i)?.let { kids += it }
            }
            for (k in kids) {
                parent.insertBefore(k, el)
                sanitizeLiveNode(k, parent)
            }
            parent.removeChild(el)
            return
        }

        // Remove disallowed attributes first.
        val attrsToRemove = mutableListOf<String>()
        val attrs = el.attributes
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i) ?: continue
            val name = attr.name.lowercase()
            val value = attr.value
            val keep = when {
                name.startsWith("on") -> false
                name == "style" -> false
                name == "class" -> SAFE_CLASS_RE.matches(value)
                name == "id" -> SAFE_ID_RE.matches(value)
                name == "title" -> true
                name == "data-pid" -> SAFE_PID_RE.matches(value)
                tag == "A" && name == "href" -> safeUrl(value, allowRelative = true, allowFragment = true) != null
                tag == "A" && name == "target" -> value == "_blank"
                tag == "A" && name == "rel" -> value.lowercase().split(Regex("\\s+")).all { it in SAFE_REL_TOKENS }
                tag == "IMG" && name == "src" -> safeImageUrl(value) != null
                tag == "IMG" && name == "alt" -> true
                tag == "IMG" && name == "loading" -> value == "lazy" || value == "eager"
                tag == "IMG" && name == "referrerpolicy" -> value == "no-referrer"
                tag == "OL" && name == "start" -> SAFE_INT_RE.matches(value)
                (tag == "TH" || tag == "TD") && (name == "colspan" || name == "rowspan") -> SAFE_SPAN_INT_RE.matches(value)
                tag == "DETAILS" && name == "open" -> true
                else -> isSafeLayoutAttribute(tag, name, value)
            }
            if (!keep) attrsToRemove += attr.name
        }
        for (a in attrsToRemove) el.removeAttribute(a)

        if (tag == "IMG") {
            if (el.getAttribute("src").isNullOrEmpty()) {
                parent.removeChild(el)
                return
            }
            el.setAttribute("referrerpolicy", "no-referrer")
        }
        if (tag == "A" && el.getAttribute("target") == "_blank") {
            el.setAttribute("rel", "noopener noreferrer")
        }

        val kids = mutableListOf<Node>()
        for (i in 0 until el.childNodes.length) {
            el.childNodes.item(i)?.let { kids += it }
        }
        for (k in kids) {
            sanitizeLiveNode(k, el)
        }
    }

    private fun parseToSanitizedFragment(rawHtml: String): DocumentFragment {
        val doc = DOMParser().parseFromString(rawHtml, "text/html")
        val frag = document.createDocumentFragment()
        val body = doc.body ?: return frag
        appendSanitizedChildren(body, frag)
        return frag
    }

    private fun appendSanitizedChildren(srcParent: Node, dstParent: Node) {
        val children = srcParent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) ?: continue
            when (child.nodeType) {
                Node.TEXT_NODE -> {
                    dstParent.appendChild(document.createTextNode(child.nodeValue ?: ""))
                }
                Node.ELEMENT_NODE -> {
                    val srcEl = child as Element
                    val tag = srcEl.tagName.uppercase()
                    if (isCheckbox(srcEl)) {
                        dstParent.appendChild(cleanCheckbox(srcEl))
                        continue
                    }
                    if (tag in DROP_SUBTREE_TAGS) {
                        continue
                    }
                    if (tag !in ALLOWED_HTML_TAGS) {
                        appendSanitizedChildren(srcEl, dstParent)
                        continue
                    }
                    if (tag == "IMG") {
                        val safeSrc = safeImageUrl(srcEl.getAttribute("src")) ?: continue
                        val img = document.createElement("img")
                        img.setAttribute("src", safeSrc)
                        srcEl.getAttribute("alt")?.let { img.setAttribute("alt", it) }
                        srcEl.getAttribute("class")?.takeIf { SAFE_CLASS_RE.matches(it) }?.let { img.setAttribute("class", it) }
                        srcEl.getAttribute("title")?.let { img.setAttribute("title", it) }
                        val loading = srcEl.getAttribute("loading")
                        if (loading == "lazy" || loading == "eager") img.setAttribute("loading", loading)
                        img.setAttribute("referrerpolicy", "no-referrer")
                        copyLayoutAttributes(tag, srcEl, img)
                        dstParent.appendChild(img)
                        continue
                    }
                    val cleanEl = document.createElement(tag.lowercase())
                    copySafeAttributes(tag, srcEl, cleanEl)
                    appendSanitizedChildren(srcEl, cleanEl)
                    dstParent.appendChild(cleanEl)
                }
            }
        }
    }

    private fun copyLayoutAttributes(tag: String, src: Element, dst: Element) {
        for (name in listOf("align", "width", "height", "reversed", "value")) {
            val value = src.getAttribute(name) ?: continue
            if (isSafeLayoutAttribute(tag, name, value)) dst.setAttribute(name, value)
        }
    }

    private fun copySafeAttributes(tag: String, src: Element, dst: Element) {
        copyLayoutAttributes(tag, src, dst)
        src.getAttribute("class")?.takeIf { SAFE_CLASS_RE.matches(it) }?.let { dst.setAttribute("class", it) }
        src.getAttribute("id")?.takeIf { SAFE_ID_RE.matches(it) }?.let { dst.setAttribute("id", it) }
        src.getAttribute("title")?.let { dst.setAttribute("title", it) }
        src.getAttribute("data-pid")?.takeIf { SAFE_PID_RE.matches(it) }?.let { dst.setAttribute("data-pid", it) }

        when (tag) {
            "A" -> {
                val safeHref = safeUrl(src.getAttribute("href"), allowRelative = true, allowFragment = true)
                if (safeHref != null) {
                    dst.setAttribute("href", safeHref)
                }
                val target = src.getAttribute("target")
                val relTokens = src.getAttribute("rel")
                    .orEmpty()
                    .split(Regex("\\s+"))
                    .map { it.lowercase() }
                    .filter { it in SAFE_REL_TOKENS }
                    .toMutableSet()
                if (target == "_blank") {
                    dst.setAttribute("target", "_blank")
                    relTokens += "noopener"
                    relTokens += "noreferrer"
                }
                if (relTokens.isNotEmpty()) {
                    dst.setAttribute("rel", relTokens.joinToString(" "))
                }
            }
            "OL" -> {
                src.getAttribute("start")?.takeIf { SAFE_INT_RE.matches(it) }?.let { dst.setAttribute("start", it) }
            }
            "TH", "TD" -> {
                src.getAttribute("colspan")?.takeIf { SAFE_SPAN_INT_RE.matches(it) }?.let { dst.setAttribute("colspan", it) }
                src.getAttribute("rowspan")?.takeIf { SAFE_SPAN_INT_RE.matches(it) }?.let { dst.setAttribute("rowspan", it) }
            }
            "DETAILS" -> {
                if (src.hasAttribute("open")) dst.setAttribute("open", "")
            }
        }
    }
}
