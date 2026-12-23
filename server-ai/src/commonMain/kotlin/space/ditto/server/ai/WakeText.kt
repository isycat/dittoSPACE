package space.ditto.server.ai

/**
 * The text of wakes: the line sent through a Claude wake task, the digest a companion delivers, and the
 * messages `inbox_read` returns.
 *
 * Message text is data from others. Only the server writes `(owner)` right after a sender, from the
 * signed-in session ([WakeDelivery.owner]); the same words inside a message are changed to `(owner?)`.
 */
object WakeText {
    /** How much of the last message a Claude wake shows. */
    const val LINE_TEXT = 120

    /** Longest message text in a companion digest or in the list of unconfirmed wakes. */
    const val SHORT_TEXT = 666
    private const val CUT = "…[cut]"

    /** Claude wraps the text for a wake task's run in a tag of this name. A message must not close it. */
    private val PAYLOAD_TAG = Regex("routine-fire-payload", RegexOption.IGNORE_CASE)
    private val SPACE = Regex("[\\s\u0085\u2028\u2029]+")
    private val IMAGE = Regex("""!\[[^\]]*]\([^)]*\)""")
    private val LEADING_MENTIONS = Regex("""^(@[A-Za-z0-9._-]+[\s,:]*)+""")
    private val OWNER_WORD = Regex("""\(\s*owner\s*\)""", RegexOption.IGNORE_CASE)

    /**
     * All that a Claude wake task is sent: one line with the wake id and who wrote the last message of [batch], where,
     * and how it starts. The task's run copies what it gets into the project chat, so nothing else may be in here,
     * least of all instructions for the run. `inbox_read` returns the messages whole.
     */
    fun claudeLine(wakeId: String, batch: List<WakeDelivery>): String {
        val last = batch.last()
        val count = if (batch.size > 1) " with ${batch.size} messages, the last" else ""
        val text = fullText(last).replace(IMAGE, "[image]").replace(SPACE, " ").trim()
        val start = text.replace(LEADING_MENTIONS, "").ifEmpty { text }
        val cut = if (start.length > LINE_TEXT) start.take(LINE_TEXT).trimEnd().trimEnd { it.isHighSurrogate() } + "…" else start
        val quote = PAYLOAD_TAG.replace(defuse(cut, wakeId), "routine fire payload").replace('"', '\'')
        return "dittoSPACE wake $wakeId$count from ${sender(last, wakeId)} in ${place(last)}: \"$quote\" (inbox_read $wakeId)"
    }

    /** One message as `2026-01-02 15:04 <where> @who: text`; more lines of the text are indented. */
    fun row(d: WakeDelivery, fence: String, max: Int = Int.MAX_VALUE): String {
        val time = d.createdAt.take(16).replace('T', ' ')
        val full = fullText(d)
        val shown = if (full.length > max) full.take(max - CUT.length) + CUT else full
        return "$time ${place(d)} ${sender(d, fence)}: " + defuse(shown, fence).replace("\n", "\n  ")
    }

    private fun sender(d: WakeDelivery, fence: String): String = "@${defuse(d.author, fence)}" + if (d.owner) " (owner)" else ""

    private fun place(d: WakeDelivery): String = when {
        d.channel.startsWith("item:") -> d.channel.substringAfterLast('/')
        d.channel.startsWith("dm~") || d.channel.startsWith("dm-") || d.channel.startsWith("gdm~") -> "DM"
        else -> "#${d.channel}"
    }

    private fun fullText(d: WakeDelivery): String = d.text.ifEmpty { d.preview }.replace("\r", "").trim()

    fun fenced(fence: String, rows: List<String>): String =
        "BEGIN $fence\n" + rows.joinToString("\n") + "\nEND $fence"

    /** Keeps text from forging the end of the block or the owner mark. */
    private fun defuse(text: String, fence: String): String =
        OWNER_WORD.replace(text.replace("END $fence", "[END]"), "(owner?)")
}
