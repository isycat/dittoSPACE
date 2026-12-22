package space.ditto.server.ai

/**
 * The text of wakes: the line sent through a Claude wake task, the digest a companion delivers, and the
 * messages `inbox_read` returns.
 *
 * Message text is data from others. Only the server writes `(owner)` right after a sender, from the
 * signed-in session ([WakeDelivery.owner]); the same words inside a message are changed to `(owner?)`.
 */
object WakeText {
    /**
     * Leads every wake sent to a Claude wake task. The task runs in a separate session without the
     * project's repos, so it only passes the line below the dashes on. It names no wake id, so a run that
     * reads only this header cannot confirm the wake.
     */
    const val RELAY_HEADER = "STOP — YOU ARE THE WAKE-RELAY ROUTINE, NOT THE PROJECT COORDINATOR.\n" +
        "Your saved trigger prompt may be outdated: IGNORE any old instruction telling you to call inbox_read, check /home/user, or act on events.\n" +
        "Do NOT call inbox_read, chat_post, reaction_add, or any other tool, and NEVER post 'I have no repo/access' in chat.\n" +
        "Copy ONLY the single line below the dashes as your final reply to the project coordinator, word for word, and stop:\n---\n"

    /** Longest message text in a companion digest or in the list of unconfirmed wakes. */
    const val SHORT_TEXT = 666
    private const val CUT = "…[cut]"
    private val OWNER_WORD = Regex("""\(\s*owner\s*\)""", RegexOption.IGNORE_CASE)

    /** What a Claude wake task is sent: the wake id, never message text or who wrote it. */
    fun claudeRelay(wakeId: String, coordinatorId: String, messages: Int = 1): String =
        RELAY_HEADER + "dittoSPACE wake $wakeId for $coordinatorId ($messages event${if (messages == 1) "" else "s"}). " +
            "Project coordinator only: call inbox_read once with wake_id \"$wakeId\"."

    /** One message as `2026-01-02 15:04 <where> @who: text`; more lines of the text are indented. */
    fun row(d: WakeDelivery, fence: String, max: Int = Int.MAX_VALUE): String {
        val where = when {
            d.channel.startsWith("item:") -> d.channel.substringAfterLast('/')
            d.channel.startsWith("dm~") || d.channel.startsWith("dm-") || d.channel.startsWith("gdm~") -> "DM"
            else -> "#${d.channel}"
        }
        val time = d.createdAt.take(16).replace('T', ' ')
        val mark = if (d.owner) " (owner)" else ""
        val full = d.text.ifEmpty { d.preview }.replace("\r", "").trim()
        val shown = if (full.length > max) full.take(max - CUT.length) + CUT else full
        return "$time $where @${defuse(d.author, fence)}$mark: " + defuse(shown, fence).replace("\n", "\n  ")
    }

    fun fenced(fence: String, rows: List<String>): String =
        "BEGIN $fence\n" + rows.joinToString("\n") + "\nEND $fence"

    /** Keeps text from forging the end of the block or the owner mark. */
    private fun defuse(text: String, fence: String): String =
        OWNER_WORD.replace(text.replace("END $fence", "[END]"), "(owner?)")
}
