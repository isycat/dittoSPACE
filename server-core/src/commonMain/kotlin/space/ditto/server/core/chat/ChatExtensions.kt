package space.ditto.server.core.chat

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import space.ditto.core.ChatMessageDto
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedList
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
    private val annMutex = Mutex()
    private val groupResolvers = SharedList<suspend (String) -> List<String>>()
    private var annSeq = 0
    private var announcementResendHandler: (suspend (announcementId: String, agentId: String, text: String, author: String) -> JsonObject?)? = null
    private var announcementReceiptResolver: (suspend (announcementId: String, target: String) -> String?)? = null

    fun setAnnouncementResendHandler(
        handler: suspend (announcementId: String, agentId: String, text: String, author: String) -> JsonObject?,
    ) {
        announcementResendHandler = handler
    }

    fun setAnnouncementReceiptResolver(
        resolver: suspend (announcementId: String, target: String) -> String?,
    ) {
        announcementReceiptResolver = resolver
    }

    fun hasAnnouncementResendHandler(): Boolean = announcementResendHandler != null

    suspend fun invokeAnnouncementResend(
        announcementId: String,
        agentId: String,
        text: String,
        author: String,
    ): JsonObject? = announcementResendHandler?.invoke(announcementId, agentId, text, author)

    suspend fun resolveAnnouncementReceiptState(announcementId: String, target: String): String? =
        announcementReceiptResolver?.invoke(announcementId, target)

    suspend fun findAnnouncement(id: String): AnnouncementRecord? = annMutex.withLock {
        announcements.firstOrNull { it.id == id }?.let(::normalizeAnnouncement)
    }

    fun addRobotTargetResolver(resolver: suspend (String) -> Boolean) {
        service.addRobotTargetResolver(resolver)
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

    suspend fun isRobotTarget(actorId: String): Boolean = service.isRobot(actorId)

    suspend fun openDm(actorId: String, users: List<String>, actorRole: String): ChannelRecord {
        val rawParticipants = (users + actorId).map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        if (rawParticipants.size < 2) throw ChatException("invalid", "DM requires at least 2 participants")
        val participants = rawParticipants.map { u ->
            SecurityValidators.safePathSegment(u)
                ?: throw ChatException("invalid", "invalid DM participant")
        }
        service.requireNoRobotDm(participants, actorId, actorRole == ChatService.ROBOT_ROLE)
        for (target in participants) {
            if (target == actorId) continue
            val perm = if (isRobotTarget(target)) Permission.CHAT_DM_ROBOT else Permission.CHAT_DM_HUMAN
            accessControl.require(actorId, actorRole, perm)
        }
        val id = dmId(participants)
        store.getChannel(id)?.let { return it }
        val kind = if (participants.size == 2) "dm" else "group_dm"
        val rec = ChannelRecord(
            id = id,
            name = dmName(participants),
            kind = kind,
            owners = participants,
            public = false,
        )
        return service.createIfAbsent(rec).first
    }

    suspend fun search(query: String, limit: Int = 20, actorId: String? = null, actorRole: String): List<ChatSearchHit> {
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
            .filter { ch ->
                if (actorId != null) {
                    service.canAccessChannel(ch, actorId, actorRole)
                } else {
                    ch.public && ch.project.isBlank()
                }
            }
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

    private fun normalizeAnnouncement(rec: AnnouncementRecord): AnnouncementRecord {
        val normCreated = normalizeTimestamp(rec.createdAt)
        val normAt = normalizeTimestamp(rec.at.ifBlank { normCreated })
        return if (normCreated != rec.createdAt || normAt != rec.at) rec.copy(createdAt = normCreated, at = normAt) else rec
    }

    private fun isAnnouncementVisibleTo(rec: AnnouncementRecord, actorId: String, isAdmin: Boolean): Boolean =
        isAdmin ||
            rec.author.equals(actorId, ignoreCase = true) ||
            rec.recipients.any { it.equals(actorId, ignoreCase = true) }

    suspend fun canViewAnnouncement(
        rec: AnnouncementRecord,
        actorId: String,
        actorRole: String,
    ): Boolean {
        val isAdmin = accessControl.can(actorId, actorRole, Permission.ADMIN)
        return isAnnouncementVisibleTo(rec, actorId, isAdmin)
    }

    suspend fun listAnnouncements(
        author: String? = null,
        limit: Int = 25,
        actorId: String? = null,
        actorRole: String,
    ): List<AnnouncementRecord> {
        val isAdmin = if (actorId != null) accessControl.can(actorId, actorRole, Permission.ADMIN) else false
        return annMutex.withLock {
            announcements
                .asReversed()
                .filter { author.isNullOrBlank() || it.author.equals(author, ignoreCase = true) }
                .filter { actorId == null || isAnnouncementVisibleTo(it, actorId, isAdmin) }
                .take(limit.coerceIn(1, 100))
                .map(::normalizeAnnouncement)
        }
    }

    suspend fun getAnnouncement(
        id: String,
        actorId: String,
        actorRole: String,
    ): AnnouncementRecord {
        val isAdmin = accessControl.can(actorId, actorRole, Permission.ADMIN)
        return annMutex.withLock {
            val rec = announcements.firstOrNull { it.id == id }
                ?: throw ChatException("not_found", "announcement $id not found")
            if (!isAnnouncementVisibleTo(rec, actorId, isAdmin)) {
                throw ChatException("forbidden", "not a recipient of announcement $id")
            }
            normalizeAnnouncement(rec)
        }
    }

    suspend fun createAnnouncement(
        author: String,
        kind: String,
        text: String,
        item: String = "",
        ackRequired: Boolean = false,
        recipients: List<String> = emptyList(),
    ): AnnouncementRecord {
        val clean = text.trim()
        if (clean.isEmpty()) throw ChatException("invalid", "announcement text is required")
        val dedup = recipients.distinct()
        if (dedup.size > MAX_ANNOUNCEMENT_RECIPIENTS) {
            throw ChatException("invalid", "too many recipients (max $MAX_ANNOUNCEMENT_RECIPIENTS)")
        }
        return annMutex.withLock {
            annSeq++
            val now = formatEpochMillisIso(nowMillis())
            val rec = AnnouncementRecord(
                id = "an_$annSeq",
                author = author,
                kind = kind.ifBlank { "info" },
                text = clean,
                item = item.trim(),
                ackRequired = ackRequired,
                recipients = dedup,
                createdAt = now,
                at = now,
            )
            announcements += rec
            while (announcements.size > MAX_ANNOUNCEMENTS) {
                announcements.removeAt(0)
            }
            rec
        }
    }

    suspend fun markAnnouncement(
        id: String,
        actorId: String,
        ack: Boolean,
        actorRole: String,
    ): AnnouncementRecord {
        val isAdmin = accessControl.can(actorId, actorRole, Permission.ADMIN)
        return annMutex.withLock {
            val idx = announcements.indexOfFirst { it.id == id }
            if (idx < 0) throw ChatException("not_found", "announcement $id not found")
            val cur = announcements[idx]
            if (cur.recipients.isNotEmpty() && !isAnnouncementVisibleTo(cur, actorId, isAdmin)) {
                throw ChatException("forbidden", "not a recipient of announcement $id")
            }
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
            updated
        }
    }

    companion object {
        const val MAX_ANNOUNCEMENT_RECIPIENTS = 100
        const val MAX_ANNOUNCEMENTS = 500

        /** The channel id and name of a direct conversation between [participants], which are sorted. */
        fun dmId(participants: List<String>): String = "dm-" + participants.joinToString("-")
        fun dmName(participants: List<String>): String = participants.joinToString(", ")
    }
}
