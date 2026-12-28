package space.ditto.web

/** Ticks task boxes (`- [ ] item`) in a markdown text. A box is known by the line it stands on ([Markdown.TASK_LINE]). */
object TaskBoxes {
    private val BOX = Regex("\\[[ \\txX]\\]")
    private val LONE_CR = Regex("\r(?!\n)")

    private fun lines(md: String): List<String> = md.replace(LONE_CR, "\n").split('\n')
    private fun ticked(line: String): Boolean? = BOX.find(line)?.value?.let { it.equals("[x]", ignoreCase = true) }
    private fun withoutBox(line: String): String = line.replaceFirst(BOX, "").trim()

    /** The text with [ticks] written into it. */
    fun apply(md: String, ticks: Map<Int, Boolean>): String =
        lines(md).mapIndexed { i, line ->
            ticks[i + 1]?.let { on -> line.replaceFirst(BOX, if (on) "[x]" else "[ ]") } ?: line
        }.joinToString("\n")

    /**
     * The [ticks] made on the text [from], for the text [to] that it has become since. A box follows its line when that
     * moved. Left out are boxes that are already as wanted, and those whose line is gone or no longer unique.
     */
    fun carry(from: String, ticks: Map<Int, Boolean>, to: String): Map<Int, Boolean> {
        if (ticks.isEmpty()) return ticks
        val old = lines(from)
        val new = lines(to)
        return ticks.mapNotNull { (number, on) ->
            val line = withoutBox(old.getOrNull(number - 1) ?: return@mapNotNull null)
            fun isIt(i: Int) = new.getOrNull(i)?.let { ticked(it) != null && withoutBox(it) == line } == true
            val at = if (isIt(number - 1)) number - 1 else new.indices.filter(::isIt).singleOrNull() ?: return@mapNotNull null
            if (ticked(new[at]) == on) null else at + 1 to on
        }.toMap()
    }

    /** How many of the [ticks] have no box in [to] any more. */
    fun lost(from: String, ticks: Map<Int, Boolean>, to: String): Int {
        val opposite = ticks.mapValues { !it.value }
        return ticks.keys.size - (carry(from, ticks, to).size + carry(from, opposite, to).size)
    }
}
