package space.ditto.server.core.chat

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import space.ditto.core.ChatMessageDto
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.normalizeTimestamp

@Serializable
data class ChatSearchHit(
    val channel: String,
    val message: ChatMessageDto,
)

@Serializable
data class AnnouncementCounts(
    val sent: Int = 0,
    val read: Int = 0,
    val acked: Int = 0,
    val skipped: Int = 0,
)

@Serializable
data class AnnouncementRecord(
    val id: String,
    val author: String,
    val kind: String = "info",
    val text: String,
    val item: String = "",
    @SerialName("ack_required") val ackRequired: Boolean = false,
    val recipients: List<String> = emptyList(),
    val readBy: List<String> = emptyList(),
    val ackedBy: List<String> = emptyList(),
    @SerialName("created_at") val createdAt: String = "",
    val at: String = createdAt,
    val counts: AnnouncementCounts = AnnouncementCounts(
        sent = recipients.size,
        read = readBy.size,
        acked = ackedBy.size,
        skipped = 0,
    ),
)

/**
 * Core search, DM, and announcement operations layered cleanly onto [ChatService].
 */
class ChatExtensions(
    private val service: ChatService,
    private val store: ChatStore,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl = AccessControl(),
) {
    private val announcements = mutableListOf<AnnouncementRecord>()
    private val robotTargetResolvers = mutableListOf<suspend (String) -> Boolean>()
    private val groupResolvers = mutableListOf<suspend (String) -> List<String>>()
    private var annSeq = 0

    fun addRobotTargetResolver(resolver: suspend (String) -> Boolean) {
        robotTargetResolvers += resolver
    }

    fun addGroupResolver(resolver: suspend (String) -> List<String>) {
        groupResolvers += resolver
    }

    suspend fun resolveAnnouncementRecipients(recipients: List<String>, groups: List<String>): List<String> {
        val out = linkedSetOf<String>()
        recipients.map { it.trim() }.filter { it.isNotEmpty() }.forEach { out += it }
        for (rawGroup in groups) {
            val g = rawGroup.trim()
            if (g.isEmpty()) continue
            for (resolver in groupResolvers) {
                resolver(g).map { it.trim() }.filter { it.isNotEmpty() }.forEach { out += it }
            }
        }
        return out.toList()
    }

    suspend fun isRobotTarget(actorId: String): Boolean {
        if (accessControl.hasRole(actorId, "robot")) return true
        return robotTargetResolvers.any { it(actorId) }
    }

    suspend fun openDm(actorId: String, users: List<String>, actorRole: String = "owner"): ChannelRecord {
        val rawParticipants = (users + actorId).map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        if (rawParticipants.size < 2) throw ChatException("invalid", "DM requires at least 2 participants")
        val participants = rawParticipants.map { u ->
            SecurityValidators.safePathSegment(u)
                ?: throw ChatException("invalid", "invalid DM participant")
        }
        for (target in participants) {
            if (target == actorId) continue
            val perm = if (isRobotTarget(target)) Permission.CHAT_DM_ROBOT else Permission.CHAT_DM_HUMAN
            accessControl.require(actorId, actorRole, perm)
        }
        val id = "dm-" + participants.joinToString("-")
        store.getChannel(id)?.let { return it }
        val kind = if (participants.size == 2) "dm" else "group_dm"
        val rec = ChannelRecord(
            id = id,
            name = participants.joinToString(", "),
            kind = kind,
            owners = participants,
            public = false,
        )
        store.saveChannel(rec)
        return rec
    }

    suspend fun search(query: String, limit: Int = 20, actorId: String? = null): List<ChatSearchHit> {
        val tokens = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        var inChannel: String? = null
        var fromAuthor: String? = null
        val terms = mutableListOf<String>()
        for (t in tokens) {
            when {
                t.startsWith("in:", ignoreCase = true) -> inChannel = t.substring(3).trimStart('#').lowercase()
                t.startsWith("from:", ignoreCase = true) -> fromAuthor = t.substring(5).trimStart('@').lowercase()
                else -> terms += t.lowercase()
            }
        }
        val hits = mutableListOf<ChatSearchHit>()
        val channels = store.listChannels()
            .filter { ch -> ch.public || (actorId != null && actorId in ch.owners) }
            .filter { inChannel == null || it.id.equals(inChannel, ignoreCase = true) }
        for (ch in channels) {
            val msgs = store.listMessages(ch.id).asReversed()
            for (m in msgs) {
                if (m.deleted) continue
                if (fromAuthor != null && !m.author.equals(fromAuthor, ignoreCase = true)) continue
                val hay = m.text.lowercase()
                if (terms.all { it in hay }) {
                    val normMsg = m.copy(
                        at = normalizeTimestamp(m.at),
                        editedAt = m.editedAt?.let(::normalizeTimestamp),
                        lastReplyAt = m.lastReplyAt?.let(::normalizeTimestamp),
                    )
                    hits += ChatSearchHit(channel = ch.id, message = normMsg)
                    if (hits.size >= limit.coerceIn(1, 50)) return hits
                }
            }
        }
        return hits
    }

    fun listAnnouncements(author: String? = null, limit: Int = 25): List<AnnouncementRecord> =
        announcements
            .asReversed()
            .filter { author.isNullOrBlank() || it.author.equals(author, ignoreCase = true) }
            .take(limit.coerceIn(1, 100))
            .map { rec ->
                val normCreated = normalizeTimestamp(rec.createdAt)
                val normAt = normalizeTimestamp(rec.at.ifBlank { normCreated })
                if (normCreated != rec.createdAt || normAt != rec.at) rec.copy(createdAt = normCreated, at = normAt) else rec
            }

    fun createAnnouncement(
        author: String,
        kind: String,
        text: String,
        item: String = "",
        ackRequired: Boolean = false,
        recipients: List<String> = emptyList(),
    ): AnnouncementRecord {
        val clean = text.trim()
        if (clean.isEmpty()) throw ChatException("invalid", "announcement text is required")
        annSeq++
        val now = formatEpochMillisIso(nowMillis())
        val rec = AnnouncementRecord(
            id = "an_$annSeq",
            author = author,
            kind = kind.ifBlank { "info" },
            text = clean,
            item = item.trim(),
            ackRequired = ackRequired,
            recipients = recipients.distinct(),
            createdAt = now,
            at = now,
        )
        announcements += rec
        return rec
    }

    fun markAnnouncement(id: String, actorId: String, ack: Boolean): AnnouncementRecord {
        val idx = announcements.indexOfFirst { it.id == id }
        if (idx < 0) throw ChatException("not_found", "announcement $id not found")
        val cur = announcements[idx]
        val nextRead = (cur.readBy + actorId).distinct()
        val nextAck = if (ack) (cur.ackedBy + actorId).distinct() else cur.ackedBy
        val updated = cur.copy(
            readBy = nextRead,
            ackedBy = nextAck,
            counts = AnnouncementCounts(
                sent = cur.recipients.size,
                read = nextRead.size,
                acked = nextAck.size,
                skipped = 0,
            ),
        )
        announcements[idx] = updated
        return updated
    }
}
