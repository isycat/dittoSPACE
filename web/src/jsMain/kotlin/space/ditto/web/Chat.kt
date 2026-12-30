package space.ditto.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlin.js.Date

/** Client shapes of the chat service (backend/internal/chat: Channel, Message, ChannelInfo; spec §2.11). */
data class ChatChannel(
    val id: String,
    val kind: String, // channel | dm | group_dm
    val name: String,
    val topic: String = "",
    val members: List<String> = emptyList(),
    val agents: List<String> = emptyList(),
    val owners: List<String> = emptyList(),
    val pins: List<Long> = emptyList(),
    val unread: Int = 0,
    /** Latest message number in the channel (thread replies included). */
    val seq: Long = 0,
    /** Unread @mentions of me. */
    val mentions: Int = 0,
    val createdBy: String = "alex",
    val createdAt: String = "",
    /** Project id when this is a project's main channel (channel.project). */
    val project: String = "",
    /** Project channels: "all" (a plain message wakes subscribers) or "mentions" (only @mentions do). */
    val wakeOn: String = "all",
    val public: Boolean = true,
    /** Out of the list and closed for writing; its history stays, and it can be restored. */
    val archived: Boolean = false,
) {
    /** True when this channel has subscribers who are woken by plain messages (project channel). */
    val hasSubscribers: Boolean get() = kind == "channel" && project.isNotEmpty()
}

data class ChatMessage(
    val seq: Long,
    val author: String,
    val kind: String, // member | agent | system | app
    val text: String,
    val at: String,
    val threadOf: Long = 0,
    val replyCount: Int = 0,
    val lastReplyAt: String? = null,
    val reactions: Map<String, List<String>> = emptyMap(),
    val edited: Boolean = false,
    val deleted: Boolean = false,
    val via: String? = null,
    /** Client-only send state: null = saved, "sending", or "failed" (with [error]). */
    val status: String? = null,
    val error: String? = null,
    /** Client id of an unsaved message, for retry. */
    val local: Int = 0,
    val subscription: SubscriptionPost? = null,
)

/**
 * Chat data. The chat API (/api/chat/…, session cookie) is being built in another work stream; until it lands
 * the screen runs on [SampleChat]. An API-backed source implements the same calls.
 */
interface ChatSource {
    val note: String?
    /** A problem the screen must show (e.g. the live listener failed). */
    val problem: String? get() = null
    /** Try a failed send again. */
    fun retry(channel: String, local: Int) {}
    /** Drop a failed send. */
    fun discard(channel: String, local: Int) {}
    fun channels(): List<ChatChannel>
    /** Top-level messages of a channel, or the replies of one thread (oldest first). */
    fun messages(channel: String, threadOf: Long = 0): List<ChatMessage>
    /** [notify] false posts quietly: no wakes for channel members or followers. */
    fun post(channel: String, me: String, text: String, threadOf: Long = 0, alsoChannel: Boolean = false, notify: Boolean = true)
    fun react(channel: String, seq: Long, code: String, me: String)
    fun markRead(channel: String)
    /** The channel open on a visible tab (null when none): it is kept read as messages arrive, with no badge in between. */
    fun viewing(channel: String?) {}
    /** Project channels: who gets woken by a plain message ("all" or "mentions"). */
    fun setWakeOn(channel: String, mode: String) {}
    /** Replace a channel's explicit owner/admin list (humans and/or coordinators pinged by @owners). */
    fun setOwners(channel: String, owners: List<String>) {}
    /** What the channel is for; empty for no topic. Throws with the server's reason. */
    suspend fun setTopic(channel: String, topic: String)
    /** Change the text of my own message. Throws with the server's reason. */
    suspend fun edit(channel: String, seq: Long, text: String)
    /** Delete my own message (it stays as "This message was deleted."). Throws with the server's reason. */
    suspend fun delete(channel: String, seq: Long)
    /** Slack's "Mark unread": [seq] and everything after it count as new again until I leave the channel. */
    suspend fun markUnread(channel: String, seq: Long)
    /** New channel; returns its id. */
    suspend fun createChannel(name: String, topic: String, public: Boolean = true): String
    /** Permanently delete a channel on the server and drop it locally. Throws with the server's reason. */
    suspend fun deleteChannel(channel: String)
    /** Archives a channel, or restores it. Throws with the server's reason. */
    suspend fun setArchived(channel: String, archived: Boolean)
    /** Hide a conversation locally (e.g. a DM) so it disappears from the list immediately. */
    fun hideChannel(channel: String) {}
    /** Opens (or finds) the DM with [users] (one person or coordinator, or several for a group); returns its id. */
    suspend fun openDm(users: List<String>): String
    /** Shows messages the server posted on its own, where no listener brings them. */
    fun reload(channel: String) {}
    /** Bumped on every change, so screens recompose. */
    val version: Int
}

object SampleChat : ChatSource {
    override val note = "Sample data"
    override var version: Int by androidx.compose.runtime.mutableStateOf(0)
        private set

    private val now = Date.now()
    private fun ago(min: Int) = Date(now - min * 60_000.0).toISOString()

    private var chans = listOf(
        ChatChannel("general", "channel", "general", "Everything else."),
        ChatChannel("examplecad", "channel", "examplecad", "Example CAD kernel and app. Fillets, chamfers, STEP import.", members = listOf("alex", "corin"), agents = listOf("cad-coord", "code-coord"), pins = listOf(7)),
        ChatChannel("website", "channel", "website", "The public website."),
        ChatChannel("Example UI", "channel", "Example UI", "Bin sensors and the Example UI app.", unread = 1),
        ChatChannel("design", "channel", "design", "Mockups and icons.", unread = 2),
        ChatChannel("host", "channel", "host", "Servers, DNS, deploys."),
        ChatChannel("planning", "channel", "planning", "What comes next.", unread = 1),
        ChatChannel("dm-cad", "dm", "cad-coord", members = listOf("alex", "cad-coord"), unread = 1),
        ChatChannel("dm-dsp", "dm", "dsp-coord", members = listOf("alex", "dsp-coord")),
        ChatChannel("dm-corin", "dm", "Corin", members = listOf("alex", "corin")),
        ChatChannel("gdm-1", "group_dm", "cad-coord, code-coord", members = listOf("alex", "cad-coord", "code-coord")),
    )

    private val msgs: MutableMap<String, MutableList<ChatMessage>> = mutableMapOf(
        "examplecad" to mutableListOf(
            ChatMessage(1, "alex", "member", "fillet regression after the kernel bump, see CAD-139", ago(4 * 1440 + 60)),
            ChatMessage(2, "cad-coord", "coordinator", "Bisected to kernel@4f1a. Reverted in cad#301.", ago(4 * 1440 + 53), reactions = mapOf("hooray" to listOf("alex", "corin")), via = "claude-1"),
            ChatMessage(3, "corin", "member", "nice. I'm in a game for a bit, so no local builds please 🎮", ago(4 * 1440 + 40), edited = true),
            ChatMessage(4, "corin", "member", "", ago(4 * 1440 + 38), deleted = true),
            ChatMessage(5, "alex", "member", "@cad-coord can you pick up CAD-142? Bracket-07 is the repro.", ago(95)),
            ChatMessage(6, "cad-coord", "coordinator", "On it. Claimed CAD-142 for 60 min. Plan goes in the item before I touch the kernel.", ago(92), replyCount = 3, lastReplyAt = ago(22), reactions = mapOf("+1" to listOf("alex")), via = "claude-1"),
            ChatMessage(7, "system", "system", "Paused d3d-coord: 120 writes in the last hour.", ago(37)),
            ChatMessage(8, "cad-coord", "coordinator", "@alex proposed fix for CAD-142: drop coplanar edges from the chain instead of failing. 👍 to go ahead?", ago(33), reactions = mapOf("+1" to listOf("alex"), "eyes" to listOf("corin")), via = "claude-1"),
        ),
    )

    init {
        msgs["examplecad"]!!.addAll(
            listOf(
                ChatMessage(10, "alex", "member", "Bracket-07 also fails with a 2 mm radius, if that helps.", ago(89), threadOf = 6),
                ChatMessage(11, "cad-coord", "coordinator", "Same root cause: the edge chain crosses a seam. Added it to the repro in CAD-142.", ago(83), threadOf = 6, reactions = mapOf("+1" to listOf("alex")), via = "claude-1"),
                ChatMessage(12, "cad-coord", "coordinator", "Plan is in the item. Waiting for your 👍 on the channel post.", ago(22), threadOf = 6, via = "claude-1"),
            ),
        )
        msgs["dm-cad"] = mutableListOf(ChatMessage(1, "cad-coord", "coordinator", "Heads up: CAD-139 is ready for review.", ago(50), via = "claude-1"))
        msgs["general"] = mutableListOf(ChatMessage(1, "alex", "member", "Welcome to dittoSPACE chat. History is kept for good.", ago(9 * 1440)))
    }

    override fun channels() = chans

    override fun messages(channel: String, threadOf: Long): List<ChatMessage> =
        msgs[channel].orEmpty().filter { if (threadOf == 0L) it.threadOf == 0L else it.threadOf == threadOf || it.seq == threadOf }.sortedBy { it.seq }

    override fun post(channel: String, me: String, text: String, threadOf: Long, alsoChannel: Boolean, notify: Boolean) {
        val list = msgs.getOrPut(channel) { mutableListOf() }
        val seq = (list.maxOfOrNull { it.seq } ?: 0) + 1
        val at = Date().toISOString()
        list += ChatMessage(seq, me, "member", text, at, threadOf = threadOf)
        if (threadOf != 0L) {
            val i = list.indexOfFirst { it.seq == threadOf }
            if (i >= 0) list[i] = list[i].copy(replyCount = list[i].replyCount + 1, lastReplyAt = at)
            if (alsoChannel) list += ChatMessage(seq + 1, me, "member", text, at)
        }
        version++
    }

    override fun react(channel: String, seq: Long, code: String, me: String) {
        val list = msgs[channel] ?: return
        val i = list.indexOfFirst { it.seq == seq }.takeIf { it >= 0 } ?: return
        val m = list[i]
        val who = m.reactions[code].orEmpty()
        list[i] = m.copy(reactions = (m.reactions + (code to if (me in who) who - me else who + me)).filterValues { it.isNotEmpty() })
        version++
    }

    private fun change(channel: String, seq: Long, f: (ChatMessage) -> ChatMessage) {
        val list = msgs[channel] ?: return
        val i = list.indexOfFirst { it.seq == seq }.takeIf { it >= 0 } ?: return
        list[i] = f(list[i]); version++
    }
    override suspend fun edit(channel: String, seq: Long, text: String) = change(channel, seq) { it.copy(text = text, edited = true) }
    override suspend fun delete(channel: String, seq: Long) = change(channel, seq) { it.copy(text = "", deleted = true, reactions = emptyMap()) }
    override suspend fun markUnread(channel: String, seq: Long) {
        val n = msgs[channel].orEmpty().count { it.seq >= seq && it.threadOf == 0L }
        chans = chans.map { if (it.id == channel) it.copy(unread = n) else it }; version++
    }
    override suspend fun createChannel(name: String, topic: String, public: Boolean): String {
        val id = name.lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-')
        if (chans.none { it.id == id }) chans = chans + ChatChannel(id, "channel", id, topic, public = public)
        version++; return id
    }
    override suspend fun setTopic(channel: String, topic: String) {
        chans = chans.map { if (it.id == channel) it.copy(topic = topic) else it }
        version++
    }
    override suspend fun deleteChannel(channel: String) {
        if (channel == "general") error("cannot delete #general")
        chans = chans.filter { it.id != channel }
        msgs.remove(channel)
        version++
    }
    override suspend fun setArchived(channel: String, archived: Boolean) {
        chans = chans.map { if (it.id == channel) it.copy(archived = archived, unread = 0) else it }
        version++
    }
    override fun hideChannel(channel: String) {
        chans = chans.filter { it.id != channel }
        version++
    }
    override suspend fun openDm(users: List<String>): String {
        val id = "dm~" + users.sorted().joinToString("~")
        if (chans.none { it.id == id }) chans = chans + ChatChannel(id, if (users.size > 1) "group_dm" else "dm", users.joinToString(), members = users + "alex")
        version++; return id
    }

    override fun markRead(channel: String) {
        if (chans.any { it.id == channel && it.unread > 0 }) {
            chans = chans.map { if (it.id == channel) it.copy(unread = 0) else it }
            version++
        }
    }
}
