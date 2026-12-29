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
    private const val LINE_TITLE = 80

    /** Starts the text of a wake about an item given to the coordinator. */
    const val ASSIGNED = "Assigned to you: "

    /** Stands in for the channel of the wake that is sent when a wake token is saved. No channel id has a colon. */
    const val SETUP = "setup:wake"

    /** Stands in for the channel of the wake that tells a coordinator that it was paused or resumed. */
    const val PAUSE = "setup:pause"

    /** [WakeDelivery.reason] of a message that names the robot itself. A group that it is in has the group's name instead. */
    const val YOU = "@YOU"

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
     * All that a Claude wake task is sent: one line with who wrote the last message of [batch], whom they tagged,
     * where, and how it starts. The task's run copies what it gets into the project chat, so nothing else may be in here, least of all
     * instructions for the run. It must stay one line and begin with [start], a link, see [ClaudeWakeSetup.lineStart]; the rest can change.
     * The wake id is only in the link to the message on [origin]: it means nothing to the people who read the chat, but
     * a saved prompt reports a wake without one. `inbox_read` returns the messages whole.
     */
    fun claudeLine(wakeId: String, batch: List<WakeDelivery>, origin: String, start: String): String {
        // What someone wrote says more than that the coordinator was resumed.
        val last = batch.lastOrNull { it.channel != PAUSE } ?: batch.last()
        val item = itemOf(last)
        val full = fullText(last)
        val assigned = item != null && full.startsWith(ASSIGNED)
        val title = last.title.ifEmpty { item.orEmpty() }
        val said = if (item == null) full else full.removePrefix(ASSIGNED).removePrefix("$item: ").removePrefix(title)
        val text = plain(said, wakeId)
        val excerpt = text.replace(LEADING_MENTIONS, "").ifEmpty { text }
        val quote = if (excerpt.isEmpty()) "" else ": \"${short(excerpt, LINE_TEXT)}\""
        val who = defuse(last.author, wakeId)
        val about = "\"${short(plain(title, wakeId), LINE_TITLE)}\""
        val what = if (assigned) "$who assigned you $about" else "$who ${tagged(last, if (item != null) about else place(last))}"
        val more = if (batch.size > 1) " and ${batch.size - 1} more" else ""
        return "$start${origin.trimEnd('/')}${path(last)}?wake_id=$wakeId): $what$quote$more"
    }

    private fun itemOf(d: WakeDelivery): String? =
        if (d.channel.startsWith("item:")) d.channel.substringAfterLast('/') else null

    private fun path(d: WakeDelivery): String {
        if (d.channel == SETUP || d.channel == PAUSE) return "/coordinators"
        if (d.channel.startsWith("announcement:")) return "/announcements"
        val item = itemOf(d) ?: return "/chat/${d.channel}/${d.seq}"
        return "/p/${d.channel.removePrefix("item:").substringBefore('/')}/items/$item"
    }

    /** Text on one line, which can close neither its quotation marks nor the run's payload. */
    private fun plain(text: String, fence: String): String =
        PAYLOAD_TAG.replace(defuse(text.replace(IMAGE, "[image]").replace(SPACE, " ").trim(), fence), "routine fire payload")
            .replace('"', '\'')

    private fun short(text: String, max: Int): String =
        if (text.length > max) text.take(max).trimEnd().trimEnd { it.isHighSurrogate() } + "…" else text

    /** One message as `2026-01-02 15:04 <reason> in <where> @who: text`; more lines of the text are indented. */
    fun row(d: WakeDelivery, fence: String, max: Int = Int.MAX_VALUE): String {
        val time = d.createdAt.take(16).replace('T', ' ')
        val full = fullText(d)
        val shown = if (full.length > max) full.take(max - CUT.length) + CUT else full
        val where = if (d.reason.isEmpty()) place(d) else tagged(d, place(d))
        return "$time $where ${sender(d, fence)}: " + defuse(shown, fence).replace("\n", "\n  ")
    }

    private fun sender(d: WakeDelivery, fence: String): String = "@${defuse(d.author, fence)}" + if (d.owner) " (owner)" else ""

    /** Why the robot was woken, and [where]: `@owners in #garden (subscribed)`. Wakes saved before 2026-12-29 have no reason. */
    private fun tagged(d: WakeDelivery, where: String): String =
        (if (d.reason.isEmpty()) "in $where" else "${d.reason} in $where") + if (d.subscribed) " (subscribed)" else ""

    private fun place(d: WakeDelivery): String = when {
        d.channel == SETUP -> "wake setup"
        d.channel == PAUSE -> "pause"
        d.channel.startsWith("announcement:") -> "announcement"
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
