package space.ditto.core

/**
 * Shared mention parser used identically by backend and Compose HTML frontend.
 * Skips Markdown inline code (`...`) and fenced code blocks (```...```) so
 * quoting examples like `@owners` or `@all` never triggers live notifications.
 * The same goes for a line of a wake, which says who was tagged: whoever copies it into a chat tags nobody.
 */
object ChatMentions {
    const val GROUP_OWNERS = "owners"
    const val GROUP_ALL = "all"
    const val GROUP_ALL_COORDINATORS = "all-coordinators"
    const val GROUP_ALL_RUNTIMES = "all-runtimes"

    private val groupWords = mapOf(
        "owners" to GROUP_OWNERS,
        "all" to GROUP_ALL,
        "all-coordinators" to GROUP_ALL_COORDINATORS,
        "all-agents" to GROUP_ALL_COORDINATORS,
        "all-runtimes" to GROUP_ALL_RUNTIMES,
    )

    /** `[wake](https://…?wake_id=w_1)`, and the longer form that Claude gets. */
    private val WAKE_LINK = Regex("""\[(?:dittoSPACE )?wake]\([^)\s]*[?&]wake_id=[^)\s]*\)""")

    private fun isIdChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' || c == '.'

    fun parse(text: String, resolve: (String) -> String?): List<String> {
        val out = linkedSetOf<String>()
        forEachMention(text) { _, word -> resolve(word)?.let { out += it } }
        return out.toList()
    }

    /** [text] with every mention of [from] turned into one of [to]. Code is left as it is. */
    fun rename(text: String, from: String, to: String): String {
        val out = StringBuilder()
        var copied = 0
        forEachMention(text) { at, word ->
            if (word.equals(from, ignoreCase = true)) {
                out.append(text, copied, at).append(to)
                copied = at + word.length
            }
        }
        return if (copied == 0) text else out.append(text, copied, text.length).toString()
    }

    /** Calls [action] with the position and the name of each mention, without its `@`. */
    private inline fun forEachMention(text: String, action: (at: Int, word: String) -> Unit) {
        var i = 0
        while (i < text.length) {
            if (text[i] == '`') {
                // Fenced code block (3+ backticks).
                if (i + 2 < text.length && text[i + 1] == '`' && text[i + 2] == '`') {
                    var n = 3
                    while (i + n < text.length && text[i + n] == '`') n++
                    val fence = text.substring(i, i + n)
                    val end = text.indexOf(fence, startIndex = i + n)
                    if (end >= 0) {
                        i = end + n
                        continue
                    }
                    break
                }
                // Inline code span on the same line.
                val nl = text.indexOf('\n', startIndex = i + 1)
                val limit = if (nl >= 0) nl else text.length
                val end = text.indexOf('`', startIndex = i + 1)
                if (end in (i + 1) until limit) {
                    i = end + 1
                    continue
                }
                i++
                continue
            }
            if (text[i] == '[' && WAKE_LINK.matchesAt(text, i)) {
                val nl = text.indexOf('\n', startIndex = i)
                if (nl < 0) break
                i = nl
                continue
            }
            if (text[i] != '@') {
                i++
                continue
            }
            if (i > 0 && isIdChar(text[i - 1])) {
                i++ // email like a@b.com
                continue
            }
            var j = i + 1
            while (j < text.length && isIdChar(text[j])) j++
            val word = text.substring(i + 1, j).trimEnd('.', '-', '_')
            if (word.isNotEmpty()) action(i + 1, word)
            i = j
        }
    }

    fun parseGroups(text: String): List<String> = parse(text) { w -> groupWords[w.lowercase()] }
}
