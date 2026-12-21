package space.ditto.web

import space.ditto.web.ui.escapeHtml

/**
 * Small, safe markdown renderer for item bodies and comments from the API (which sends markdown, marked as
 * untrusted data). Everything is HTML-escaped first; only these constructs become markup: paragraphs, line
 * breaks, `- ` and `1. ` lists, fenced code, inline code, **bold**, *italic*, [text](https://…) links and item ids.
 * No raw HTML passes through, and only http(s) links are made.
 */
object Markdown {
    private val ITEM = Regex("(?<![\\w/#-])([A-Z][A-Z0-9]{1,5}-\\d+)\\b")
    private val HASH_REF = Regex("(?<![\\w/&])#([A-Za-z0-9][A-Za-z0-9_-]*)")
    private val ITEM_ID_EXACT = Regex("^[A-Za-z][A-Za-z0-9]{1,5}-\\d+$")
    private val CODE = Regex("`([^`\\n]+)`")
    private val BOLD = Regex("\\*\\*([^*\\n]+)\\*\\*")
    private val STRIKE = Regex("~~([^~\\n]+)~~")
    private val EM = Regex("(?<![*\\w])\\*([^*\\n]+)\\*(?![*\\w])")
    // Every literal ] is escaped: Kotlin/JS compiles Regex with the "u" flag, where a lone ] is a syntax error
    // (that broke the whole Markdown object, so every item failed to open with "reading 'yb'").
    private val OL = Regex("^\\s*(\\d{1,3})[.)] ")
    private val IMG = Regex("!\\[([^\\]\\n]*)\\]\\((/img/\\d{4}-[0-9a-f]{32}\\.(?:png|jpg|webp|gif)|/api/chat/images/[0-9a-f]{32})\\)")
    private val LINK = Regex("\\[([^\\]\\n]+)\\]\\((https?://[^)\\s]+)\\)")
    private val WIKILINK_ITEM = Regex("\\[\\[([A-Za-z][A-Za-z0-9]{1,11}(?:-[A-Za-z0-9]{1,8})?-\\d+)(?:\\|([^\\]\\n]+))?\\]\\]")

    /** Known channel names (open channels + reserved `#<projectid>` project handles), lowercased. */
    fun knownChannels(): Set<String> {
        val out = HashSet<String>()
        val src = if (Config.demo && !Config.demoApi) SampleChat else ApiChat
        src.channels().forEach { if (it.kind == "channel") out += it.id.lowercase() }
        Projects.list.forEach { if (it.id.isNotBlank()) out += it.id.lowercase() }
        return out
    }

    /**
     * Links `#ref` tokens in HTML-escaped text with **channel priority over item** (DS-31):
     * - If `#<ref>` matches a known channel name (case-insensitive), links to `/chat/<ref>`.
     * - Otherwise if `<ref>` looks like an item ID (e.g. `#DS-31`), links to the item.
     * - Otherwise leaves the token untouched.
     */
    fun linkHashRefs(escapedHtml: String, channels: Set<String> = knownChannels()): String {
        val chans = if (channels.isEmpty()) emptySet() else channels.mapTo(HashSet()) { it.lowercase() }
        return HASH_REF.replace(escapedHtml) { m ->
            val raw = m.groupValues[1]
            val lower = raw.lowercase()
            when {
                lower in chans -> "<a class=\"at h\" href=\"${withBasePath("/chat/$lower")}\">#$raw</a>"
                ITEM_ID_EXACT.matches(raw) -> {
                    val itemId = raw.uppercase()
                    "<a class=\"ref\" href=\"${Route.Item(itemId).path}\">#$itemId</a>"
                }
                else -> m.value
            }
        }
    }

    /** Never throws: if rendering fails for any reason, the text is shown escaped as plain paragraphs. */
    fun toHtml(md: String, channels: Set<String> = knownChannels()): String =
        try { render(md, channels) } catch (e: Throwable) {
            console.error("markdown render failed", e)
            md.replace("\r\n", "\n").split("\n\n").filter { it.isNotBlank() }
                .joinToString("") { "<p>" + escapeHtml(it).replace("\n", "<br>") + "</p>" }
        }

    private fun render(md: String, channels: Set<String>): String {
        val out = StringBuilder()
        // Strip NUL / internal placeholder bytes and unsafe C0 control chars (keeping \n and \t).
        val cleanMd = md.replace("\r\n", "\n").replace('\r', '\n')
            .filter { ch -> ch == '\n' || ch == '\t' || (ch.code >= 0x20 && ch.code != 0x7F) }
        val lines = cleanMd.split('\n')
        var i = 0
        val para = mutableListOf<String>()
        fun flush() {
            if (para.isNotEmpty()) { out.append("<p>").append(para.joinToString("<br>") { inline(it, channels) }).append("</p>"); para.clear() }
        }
        while (i < lines.size) {
            val l = lines[i]
            val trimmedStart = l.trimStart()
            when {
                trimmedStart.startsWith("```") -> {
                    flush()
                    val fenceLen = trimmedStart.takeWhile { it == '`' }.length
                    val code = mutableListOf<String>()
                    i++
                    while (i < lines.size) {
                        val candidate = lines[i].trim()
                        if (candidate.length >= fenceLen && candidate.all { it == '`' }) break
                        code += lines[i]
                        i++
                    }
                    out.append("<pre>").append(escapeHtml(code.joinToString("\n"))).append("</pre>")
                }
                Regex("^\\s*[-*] ").containsMatchIn(l) -> {
                    flush()
                    out.append("<ul>")
                    while (i < lines.size && Regex("^\\s*[-*] ").containsMatchIn(lines[i])) {
                        out.append("<li>").append(inline(lines[i].trimStart().drop(2), channels)).append("</li>"); i++
                    }
                    out.append("</ul>")
                    continue
                }
                OL.containsMatchIn(l) -> {
                    flush()
                    val start = OL.find(l)!!.groupValues[1].toIntOrNull() ?: 1
                    out.append(if (start == 1) "<ol>" else "<ol start=\"$start\">")
                    while (i < lines.size && OL.containsMatchIn(lines[i])) {
                        out.append("<li>").append(inline(lines[i].replace(OL, ""), channels)).append("</li>"); i++
                    }
                    out.append("</ol>")
                    continue
                }
                Regex("^>\\s?").containsMatchIn(l) -> {
                    flush()
                    val q = mutableListOf<String>()
                    while (i < lines.size && Regex("^>\\s?").containsMatchIn(lines[i])) {
                        q += lines[i].replaceFirst(Regex("^>\\s?"), ""); i++
                    }
                    out.append("<blockquote><p>").append(q.joinToString("<br>") { inline(it, channels) }).append("</p></blockquote>")
                    continue
                }
                Regex("^#{1,4} ").containsMatchIn(l) -> { flush(); out.append("<p><b>").append(inline(l.trimStart('#').trim(), channels)).append("</b></p>") }
                l.isBlank() -> flush()
                else -> para += l
            }
            i++
        }
        flush()
        return out.toString()
    }

    private fun inline(s: String, channels: Set<String>): String {
        // Strip placeholder sentinel bytes so untrusted input cannot forge or index placeholders.
        val clean = s.replace("\u0000", "").replace("\u0001", "")
        // Pull code spans out first so nothing inside them is formatted.
        val codes = mutableListOf<String>()
        val anchors = mutableListOf<String>()
        var h = CODE.replace(clean) { m -> codes += m.groupValues[1]; "\u0000${codes.size - 1}\u0000" }
        h = escapeHtml(h)
        h = IMG.replace(h) { m ->
            val rawUrl = withBasePath(m.groupValues[2])
            val safeImg = Sanitize.safeImageUrl(rawUrl)
            if (safeImg != null) {
                val u = Sanitize.escapeAttr(safeImg)
                anchors += "<a class=\"imglink\" href=\"$u\" target=\"_blank\" rel=\"noopener noreferrer\"><img class=\"mdimg\" src=\"$u\" alt=\"${m.groupValues[1]}\" loading=\"lazy\"></a>"
                "\u0001${anchors.size - 1}\u0001"
            } else {
                m.value
            }
        }
        h = WIKILINK_ITEM.replace(h) { m ->
            val itemId = m.groupValues[1].uppercase()
            val label = m.groupValues[2].ifBlank { itemId }
            anchors += "<a class=\"ref\" href=\"${Route.Item(itemId).path}\">$label</a>"
            "\u0001${anchors.size - 1}\u0001"
        }
        h = LINK.replace(h) { m ->
            val rawHref = m.groupValues[2].replace("&amp;", "&")
            val safeHref = Sanitize.safeUrl(rawHref, allowRelative = false, allowFragment = false)
            if (safeHref != null) {
                anchors += "<a href=\"${Sanitize.escapeAttr(safeHref)}\" target=\"_blank\" rel=\"noopener noreferrer nofollow\">${m.groupValues[1]}</a>"
                "\u0001${anchors.size - 1}\u0001"
            } else {
                m.groupValues[1]
            }
        }
        h = BOLD.replace(h) { m -> "<b>${m.groupValues[1]}</b>" }
        h = STRIKE.replace(h) { m -> "<del>${m.groupValues[1]}</del>" }
        h = EM.replace(h) { m -> "<i>${m.groupValues[1]}</i>" }
        h = linkHashRefs(h, channels)
        h = ITEM.replace(h) { m -> "<a class=\"ref\" href=\"${Sanitize.escapeAttr(Route.Item(m.groupValues[1]).path)}\">${m.groupValues[1]}</a>" }
        h = Regex("\u0001(\\d+)\u0001").replace(h) { m -> anchors.getOrNull(m.groupValues[1].toIntOrNull() ?: -1).orEmpty() }
        return Regex("\u0000(\\d+)\u0000").replace(h) { m ->
            val code = codes.getOrNull(m.groupValues[1].toIntOrNull() ?: -1) ?: return@replace ""
            "<code>${escapeHtml(code)}</code>"
        }
    }
}
