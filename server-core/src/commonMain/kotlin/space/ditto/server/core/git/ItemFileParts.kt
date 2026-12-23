package space.ditto.server.core.git

import space.ditto.server.core.backlog.ItemComment
import space.ditto.server.core.backlog.ItemLink
import space.ditto.server.core.backlog.ItemRecord

/**
 * The parts of an item file (docs/spec.md §2.3) that are more than one line: comments in the `## Log` section, and
 * `links` and `reactions` in the front matter.
 */
internal object ItemFileParts {
    private const val LOG_HEADING = "## Log"
    private const val NOTE = "  > "
    private val LOG_ENTRY = Regex("^- c(\\d+) · (\\S+) · (.*)$")
    private val ACTOR = Regex("^(.*?)(?: \\((.*)\\))?$")
    private const val COMMENT = " · comment"

    class Entry(val lines: List<String>) {
        private val match = LOG_ENTRY.matchEntire(lines.first())
        val number: Int? = match?.groupValues?.get(1)?.toIntOrNull()
        val at: String = match?.groupValues?.get(2).orEmpty()

        /** This entry as a comment, or null when it logs something else. */
        fun comment(): ItemComment? {
            val rest = match?.groupValues?.get(3) ?: return null
            if (!rest.endsWith(COMMENT)) return null
            val note = lines.drop(1).dropLastWhile { it.isBlank() }
            if (note.isEmpty() || note.any { !it.startsWith("  >") }) return null
            val (actor, via) = ACTOR.matchEntire(rest.removeSuffix(COMMENT))?.destructured ?: return null
            return ItemComment(
                id = "c$number",
                author = actor,
                textMd = note.joinToString("\n") { it.removePrefix(NOTE.trimEnd()).removePrefix(" ") },
                at = at,
                via = via,
            )
        }
    }

    /** The text before the last `## Log` heading and the entries under it, or null when [body] does not end in a log. */
    private fun splitLog(body: String): Pair<String, List<Entry>>? {
        val lines = body.split('\n')
        val heading = lines.indexOfLast { it.trimEnd() == LOG_HEADING }
        if (heading < 0) return null
        val entries = mutableListOf<MutableList<String>>()
        for (line in lines.drop(heading + 1)) {
            when {
                LOG_ENTRY.matches(line) -> entries += mutableListOf(line)
                line.isBlank() -> entries.lastOrNull()?.add(line)
                line.startsWith("  ") -> (entries.lastOrNull() ?: return null).add(line)
                else -> return null
            }
        }
        return lines.take(heading).joinToString("\n").trimEnd('\n') to entries.map(::Entry)
    }

    private fun joinLog(text: String, entries: List<List<String>>): String = buildString {
        append(text)
        if (entries.isEmpty()) return@buildString
        if (text.isNotEmpty()) append("\n\n")
        append(LOG_HEADING).append('\n')
        for (entry in entries) for (line in entry) append(line).append('\n')
    }

    /** Takes the comments out of the log of [body]. Its other entries stay in the text. */
    fun takeComments(body: String): Pair<String, List<ItemComment>> {
        val (text, entries) = splitLog(body) ?: return body to emptyList()
        val comments = entries.mapNotNull(Entry::comment)
        if (comments.isEmpty()) return body to emptyList()
        val others = entries.filter { it.comment() == null }.map { it.lines.dropLastWhile(String::isBlank) }
        return joinLog(text, others) to comments.sortedBy { it.id.drop(1).toInt() }
    }

    /** Puts the comments of [item] into the log at the end of its text, newest first. */
    fun bodyWithComments(item: ItemRecord): String {
        val split = splitLog(item.bodyMd)
        // Comments come only from task_comment: text that looks like one must not be read as someone's comment.
        val others = split?.second.orEmpty().map { entry ->
            if (entry.comment() == null) entry else Entry(listOf(entry.lines.first() + " (copied text)") + entry.lines.drop(1))
        }
        if (item.comments.isEmpty()) {
            return if (split != null && split.second.any { it.comment() != null }) joinLog(split.first, others.map { it.lines }) else item.bodyMd
        }
        val written = item.comments.map { c ->
            val via = if (c.via.isBlank()) "" else " (${oneLine(c.via)})"
            val head = "- ${c.id} · ${oneLine(c.at)} · ${oneLine(c.author)}$via$COMMENT"
            val text = c.textMd.replace("\r\n", "\n").replace('\r', '\n')
            Entry(listOf(head) + text.split('\n').map { if (it.isEmpty()) NOTE.trimEnd() else NOTE + it })
        }
        // Stable, so entries of the same number keep their order.
        val entries = (written + others).sortedByDescending { it.number ?: 0 }
        return joinLog(split?.first ?: item.bodyMd.trimEnd('\n'), entries.map { e -> e.lines.dropLastWhile(String::isBlank) })
    }

    /** The number of the next log entry of [item]. Numbers are never reused, because reactions point at them. */
    fun nextNumber(item: ItemRecord): Int {
        val inLog = splitLog(item.bodyMd)?.second.orEmpty().mapNotNull { it.number }
        val ids = item.comments.map { it.id } + item.reactions.keys
        return (inLog + ids.mapNotNull { it.removePrefix("c").removePrefix("-").toIntOrNull() }).maxOrNull()?.plus(1) ?: 1
    }

    private fun oneLine(raw: String): String = raw.filterNot { it.isISOControl() || it == '\u2028' || it == '\u2029' }.trim()

    private fun scalar(raw: String): String = GitHubBacklogStore.yamlQuoteIfNeeded(oneLine(raw))

    fun renderLinks(links: List<ItemLink>): String = buildString {
        if (links.isEmpty()) return@buildString
        appendLine("links:")
        for (link in links) {
            appendLine("  - type: ${scalar(link.type)}")
            for ((k, v) in listOf("url" to link.url, "id" to link.id, "label" to link.label, "status" to link.status)) {
                if (v.isNotBlank()) appendLine("    $k: ${scalar(v)}")
            }
        }
    }

    fun renderReactions(reactions: Map<String, Map<String, List<String>>>): String = buildString {
        val given = reactions.mapValues { (_, m) -> m.filterValues { it.isNotEmpty() } }.filterValues { it.isNotEmpty() }
        if (given.isEmpty()) return@buildString
        appendLine("reactions:")
        for ((target, emojis) in given) {
            appendLine("  ${scalar(target)}:")
            for ((emoji, users) in emojis) {
                appendLine("    ${scalar(emoji)}:")
                for (user in users) appendLine("      - ${scalar(user)}")
            }
        }
    }

    /** The links in the lines of a `links` key, or null when they are written in a way this does not read. */
    fun parseLinks(block: List<String>): List<ItemLink>? {
        val list = YamlSubset.parseValue(block) as? List<*> ?: return null
        return list.map { entry ->
            val map = entry as? Map<*, *> ?: return null
            if (map.keys.any { it !in LINK_KEYS } || map.values.any { it !is String }) return null
            fun str(k: String) = map[k] as? String ?: ""
            ItemLink(type = str("type").ifBlank { "url" }, url = str("url"), id = str("id"), label = str("label"), status = str("status"))
        }
    }

    /** The reactions in the lines of a `reactions` key, or null when they are written in a way this does not read. */
    fun parseReactions(block: List<String>): Map<String, Map<String, List<String>>>? {
        val targets = YamlSubset.parseValue(block) as? Map<*, *> ?: return null
        return targets.entries.associate { (target, emojis) ->
            target.toString() to (emojis as? Map<*, *> ?: return null).entries.associate { (emoji, users) ->
                emoji.toString() to (users as? List<*> ?: return null).map { it as? String ?: return null }
            }
        }
    }

    private val LINK_KEYS = setOf("type", "url", "id", "label", "status")
}

/** Reads nested maps and lists of plain or quoted text, in block or flow style. Anything else gives null. */
internal object YamlSubset {
    private class Unreadable : Exception()

    /** The value of a key, from the `key:` line and the indented lines under it: a String, a List or a Map. */
    fun parseValue(block: List<String>): Any? = try {
        val inline = block.first().substringAfter(':').trim()
        val rest = block.drop(1).filter { it.isNotBlank() }
        when {
            inline.isNotEmpty() && rest.isEmpty() -> inlineValue(inline)
            inline.isEmpty() && rest.isNotEmpty() -> Block(rest.map { it.trimEnd() }).run { value(indentOf(0)).also { if (pos != lines.size) throw Unreadable() } }
            else -> null
        }
    } catch (_: Unreadable) {
        null
    }

    private fun inlineValue(raw: String): Any = if (raw[0] == '{' || raw[0] == '[') Flow(raw).whole() else {
        if (raw[0] in "&*!|>") throw Unreadable()
        GitHubBacklogStore.unquote(raw)
    }

    /** Splits `key: value` at the first colon outside quotes. */
    private fun keyAndRest(text: String): Pair<String, String> {
        val quote = text[0].takeIf { it == '"' || it == '\'' }
        val from = if (quote == null) 0 else text.indexOf(quote, 1).also { if (it < 0) throw Unreadable() }
        val colon = text.indexOf(':', from)
        if (colon <= 0 || (colon + 1 < text.length && text[colon + 1] != ' ')) throw Unreadable()
        return GitHubBacklogStore.unquote(text.substring(0, colon).trim()) to text.substring(colon + 1).trim()
    }

    private class Block(lines: List<String>) {
        val lines = lines.toMutableList()
        var pos = 0

        fun indentOf(i: Int): Int = lines[i].length - lines[i].trimStart(' ').length

        fun value(indent: Int): Any = if (lines[pos].startsWith("- ", indent)) list(indent) else map(indent)

        private fun list(indent: Int): List<Any> = buildList {
            while (pos < lines.size && indentOf(pos) == indent && lines[pos].startsWith("- ", indent)) {
                val item = lines[pos].substring(indent + 2).trim()
                if (item[0] !in "{['\"" && Regex("^[^\\s:]+:( |$)").containsMatchIn(item)) {
                    // A map whose first key is on the line of the dash.
                    lines[pos] = " ".repeat(indent + 2) + item
                    add(map(indent + 2))
                } else {
                    pos++
                    add(inlineValue(item))
                }
            }
        }

        private fun map(indent: Int): Map<String, Any> = buildMap {
            while (pos < lines.size && indentOf(pos) == indent && !lines[pos].startsWith("- ", indent)) {
                val (key, rest) = keyAndRest(lines[pos].substring(indent))
                pos++
                val nested = pos < lines.size && (indentOf(pos) > indent || (indentOf(pos) == indent && lines[pos].startsWith("- ", indent)))
                put(key, if (rest.isNotEmpty()) inlineValue(rest) else if (nested) value(indentOf(pos)) else "")
            }
        }
    }

    private class Flow(private val s: String) {
        private var i = 0

        fun whole(): Any = value().also { skipSpace(); if (i != s.length) throw Unreadable() }

        private fun skipSpace() { while (i < s.length && s[i] == ' ') i++ }

        private fun peek(): Char { skipSpace(); return s.getOrNull(i) ?: throw Unreadable() }

        private fun value(): Any = when (peek()) {
            '[' -> buildList<Any> { items(']') { add(value()) } }
            '{' -> buildMap<String, Any> { items('}') { val k = text(true); if (peek() != ':') throw Unreadable(); i++; put(k, value()) } }
            else -> text(false)
        }

        private fun items(end: Char, item: () -> Unit) {
            i++
            while (peek() != end) {
                item()
                if (peek() == ',') i++ else if (peek() != end) throw Unreadable()
            }
            i++
        }

        private fun text(key: Boolean): String {
            val start = i
            val quote = peek().takeIf { it == '"' || it == '\'' }
            if (quote != null) {
                i++
                while (i < s.length && s[i] != quote) i += if (quote == '"' && s[i] == '\\') 2 else 1
                if (i >= s.length) throw Unreadable()
                i++
            } else {
                while (i < s.length && s[i] !in ",]}" && !(key && s[i] == ':')) i++
            }
            return GitHubBacklogStore.unquote(s.substring(start, i).trim())
        }
    }
}
