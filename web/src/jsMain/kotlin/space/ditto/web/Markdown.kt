package space.ditto.web

import space.ditto.web.ui.escapeHtml

/**
 * Small, safe markdown renderer for item bodies and comments from the API (which sends markdown, marked as
 * untrusted data). Everything is HTML-escaped first; only these constructs become markup: paragraphs, line
 * breaks, `- ` and `1. ` lists, fenced code, inline code, **bold**, *italic*, [text](https://…) links and item ids.
 * No raw HTML passes through, and only http(s) links are made.
 */
object Markdown {
    private val ITEM = Regex("(?<![\\w/#-])([A-Z]{2,6}-\\d+)\\b")
    private val CODE = Regex("`([^`\\n]+)`")
    private val BOLD = Regex("\\*\\*([^*\\n]+)\\*\\*")
    private val STRIKE = Regex("~~([^~\\n]+)~~")
    private val EM = Regex("(?<![*\\w])\\*([^*\\n]+)\\*(?![*\\w])")
    // Every literal ] is escaped: Kotlin/JS compiles Regex with the "u" flag, where a lone ] is a syntax error
    // (that broke the whole Markdown object, so every item failed to open with "reading 'yb'").
    private val OL = Regex("^\\s*(\\d{1,3})[.)] ")
    private val IMG = Regex("!\\[([^\\]\\n]*)\\]\\((/img/\\d{4}-[0-9a-f]{32}\\.(?:png|jpg|webp|gif)|/api/chat/images/[0-9a-f]{32})\\)")
    private val LINK = Regex("\\[([^\\]\\n]+)\\]\\((https?://[^)\\s]+)\\)")

    /** Never throws: if rendering fails for any reason, the text is shown escaped as plain paragraphs. */
    fun toHtml(md: String): String =
        try { render(md) } catch (e: Throwable) {
            console.error("markdown render failed", e)
            md.replace("\r\n", "\n").split("\n\n").filter { it.isNotBlank() }
                .joinToString("") { "<p>" + escapeHtml(it).replace("\n", "<br>") + "</p>" }
        }

    private fun render(md: String): String {
        val out = StringBuilder()
        val lines = md.replace("\r\n", "\n").split('\n')
        var i = 0
        val para = mutableListOf<String>()
        fun flush() {
            if (para.isNotEmpty()) { out.append("<p>").append(para.joinToString("<br>") { inline(it) }).append("</p>"); para.clear() }
        }
        while (i < lines.size) {
            val l = lines[i]
            when {
                l.trimStart().startsWith("```") -> {
                    flush()
                    val code = mutableListOf<String>()
                    i++
                    while (i < lines.size && !lines[i].trimStart().startsWith("```")) { code += lines[i]; i++ }
                    out.append("<pre>").append(escapeHtml(code.joinToString("\n"))).append("</pre>")
                }
                Regex("^\\s*[-*] ").containsMatchIn(l) -> {
                    flush()
                    out.append("<ul>")
                    while (i < lines.size && Regex("^\\s*[-*] ").containsMatchIn(lines[i])) {
                        out.append("<li>").append(inline(lines[i].trimStart().drop(2))).append("</li>"); i++
                    }
                    out.append("</ul>")
                    continue
                }
                OL.containsMatchIn(l) -> {
                    flush()
                    val start = OL.find(l)!!.groupValues[1].toIntOrNull() ?: 1
                    out.append(if (start == 1) "<ol>" else "<ol start=\"$start\">")
                    while (i < lines.size && OL.containsMatchIn(lines[i])) {
                        out.append("<li>").append(inline(lines[i].replace(OL, ""))).append("</li>"); i++
                    }
                    out.append("</ol>")
                    continue
                }
                Regex("^#{1,4} ").containsMatchIn(l) -> { flush(); out.append("<p><b>").append(inline(l.trimStart('#').trim())).append("</b></p>") }
                l.isBlank() -> flush()
                else -> para += l
            }
            i++
        }
        flush()
        return out.toString()
    }

    private fun inline(s: String): String {
        // Pull code spans out first so nothing inside them is formatted.
        val codes = mutableListOf<String>()
        var h = CODE.replace(s) { m -> codes += m.groupValues[1]; "\u0000${codes.size - 1}\u0000" }
        h = escapeHtml(h)
        h = IMG.replace(h) { m -> "<a class=\"imglink\" href=\"${m.groupValues[2]}\" target=\"_blank\" rel=\"noopener\"><img class=\"mdimg\" src=\"${m.groupValues[2]}\" alt=\"${m.groupValues[1]}\" loading=\"lazy\"></a>" }
        h = LINK.replace(h) { m -> "<a href=\"${m.groupValues[2]}\" target=\"_blank\" rel=\"noopener nofollow\">${m.groupValues[1]}</a>" }
        h = BOLD.replace(h) { m -> "<b>${m.groupValues[1]}</b>" }
        h = STRIKE.replace(h) { m -> "<del>${m.groupValues[1]}</del>" }
        h = EM.replace(h) { m -> "<i>${m.groupValues[1]}</i>" }
        h = ITEM.replace(h) { m -> "<a class=\"ref\" href=\"${Route.Item(m.groupValues[1]).path}\">${m.groupValues[1]}</a>" }
        return Regex("\u0000(\\d+)\u0000").replace(h) { m -> "<code>${escapeHtml(codes[m.groupValues[1].toInt()])}</code>" }
    }
}
