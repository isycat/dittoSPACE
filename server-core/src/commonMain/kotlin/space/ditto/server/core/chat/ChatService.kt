package space.ditto.server.core.chat

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import space.ditto.core.ChatMentions
import space.ditto.core.ChatMessageDto
import space.ditto.core.SubscriptionPostDto
import space.ditto.server.core.KeyedMutex
import space.ditto.server.core.LoggedCause
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedList
import space.ditto.server.core.SharedMap
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.normalizeTimestamp
import space.ditto.server.core.notifySafely

@Serializable
data class ChannelRecord(
    val id: String,
    val name: String,
    val kind: String = "channel",
    val project: String = "",
    val topic: String = "",
    val owners: List<String> = emptyList(),
    val coordinators: List<String> = emptyList(),
    @SerialName("head_seq") val headSeq: Long = 0L,
    val pins: List<Long> = emptyList(),
    val public: Boolean = true,
    /** Out of the channel list and closed for writing. Everything in it stays, and it can be restored. */
    val archived: Boolean = false,
) {
    val isDm: Boolean get() = kind == "dm" || kind == "group_dm"
}

@Serializable
data class ChannelView(
    val id: String,
    val name: String,
    val kind: String = "channel",
    val project: String = "",
    val topic: String = "",
    val owners: List<String> = emptyList(),
    val coordinators: List<String> = emptyList(),
    @SerialName("head_seq") val headSeq: Long = 0L,
    @SerialName("last_read_seq") val lastReadSeq: Long = 0L,
    @SerialName("unread_count") val unreadCount: Long = 0L,
    val muted: Boolean = false,
    val starred: Boolean = false,
    val pins: List<Long> = emptyList(),
    val public: Boolean = true,
    val archived: Boolean = false,
)

@Serializable
data class ReadCursorRecord(
    @SerialName("last_read_seq") val lastReadSeq: Long = 0L,
    val muted: Boolean = false,
    val starred: Boolean = false,
)

@Serializable
data class ChatReadResponse(
    val channel: String,
    val messages: List<ChatMessageDto>,
    @SerialName("head_seq") val headSeq: Long,
    @SerialName("last_read_seq") val lastReadSeq: Long,
    @SerialName("has_more") val hasMore: Boolean = false,
)

class ChatException(val code: String, override val message: String) : RuntimeException(message), LoggedCause {
    override val logCause get() = code
}

/**
 * Generic core hook fired when a chat message is posted.
 * Core knows nothing about AI/wakes; optional plugins (e.g. :server-ai) can subscribe.
 */
fun interface ChatEventListener {
    suspend fun onMessagePosted(
        channel: ChannelRecord,
        message: ChatMessageDto,
        mentions: List<String>,
        authorRole: String,
    )
}

interface ChatStore {
    suspend fun listChannels(): List<ChannelRecord>
    suspend fun getChannel(id: String): ChannelRecord?
    suspend fun saveChannel(channel: ChannelRecord)
    suspend fun deleteChannel(id: String): Boolean
    suspend fun listMessages(channelId: String): List<ChatMessageDto>
    suspend fun saveMessage(channelId: String, message: ChatMessageDto)

    /**
     * Stores the message [make] returns under the next free number and moves the channel's head to it.
     * The caller lets changes to one channel run one after the other.
     */
    suspend fun appendMessage(channelId: String, make: (seq: Long) -> ChatMessageDto): ChatMessageDto {
        val ch = getChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
        val message = make(maxOf(ch.headSeq, listMessages(channelId).maxOfOrNull { it.seq } ?: 0L) + 1L)
        saveMessage(channelId, message)
        saveChannel(ch.copy(headSeq = message.seq))
        return message
    }

    suspend fun getCursor(channelId: String, actorId: String): ReadCursorRecord
    suspend fun saveCursor(channelId: String, actorId: String, cursor: ReadCursorRecord)
    suspend fun deleteActorCursors(actorId: String): Boolean = false
}

class InMemoryChatStore : ChatStore {
    private val channels = SharedMap<String, ChannelRecord>()
    private val messages = SharedMap<String, List<ChatMessageDto>>()
    private val cursors = SharedMap<Pair<String, String>, ReadCursorRecord>()

    override suspend fun listChannels(): List<ChannelRecord> = channels.values
    override suspend fun getChannel(id: String): ChannelRecord? = channels[id]
    override suspend fun saveChannel(channel: ChannelRecord) {
        channels[channel.id] = channel
    }

    override suspend fun deleteChannel(id: String): Boolean {
        messages.remove(id)
        cursors.removeIf { key, _ -> key.first == id }
        return channels.remove(id) != null
    }

    override suspend fun listMessages(channelId: String): List<ChatMessageDto> =
        messages[channelId].orEmpty()

    override suspend fun saveMessage(channelId: String, message: ChatMessageDto) {
        messages.update(channelId) { cur ->
            val list = cur.orEmpty()
            if (list.any { it.seq == message.seq }) list.map { if (it.seq == message.seq) message else it } else list + message
        }
    }

    override suspend fun getCursor(channelId: String, actorId: String): ReadCursorRecord =
        cursors[channelId to actorId] ?: ReadCursorRecord()

    override suspend fun saveCursor(channelId: String, actorId: String, cursor: ReadCursorRecord) {
        cursors[channelId to actorId] = cursor
    }

    override suspend fun deleteActorCursors(actorId: String): Boolean {
        val toRemove = cursors.entries.filter { it.first.second.equals(actorId, ignoreCase = true) }.map { it.first }
        for (k in toRemove) cursors.remove(k)
        return toRemove.isNotEmpty()
    }
}

class ChatService(
    private val store: ChatStore,
    listeners: List<ChatEventListener> = emptyList(),
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl = AccessControl(),
    private val projectPrivateResolver: suspend (String) -> Boolean = { false },
    robotTargetResolver: suspend (String) -> Boolean = { false },
) {
    private val listeners = SharedList(listeners)
    private val deletedListeners = SharedList<suspend (String) -> Unit>()
    private val robotTargetResolvers = SharedList(listOf(robotTargetResolver))
    private var projectsProvider: (suspend () -> List<String>)? = null
    private var channelAgentListener: (suspend (channelId: String, project: String, agentId: String, added: Boolean) -> Unit)? = null

    val hasProjectsProvider: Boolean get() = projectsProvider != null

    fun setProjectsProvider(provider: suspend () -> List<String>) {
        projectsProvider = provider
    }

    fun setChannelAgentListener(
        listener: suspend (channelId: String, project: String, agentId: String, added: Boolean) -> Unit,
    ) {
        channelAgentListener = listener
    }

    /** Changes to one channel (messages, reactions, pins, settings) run one after the other. Reads never wait. */
    private val channelWrites = KeyedMutex<String>()

    /** Creates the project's primary channel (`#<projectId>`) if missing, or links an unlinked one. */
    suspend fun ensureProjectChannel(projectId: String): ChannelRecord? {
        val clean = projectId.trim().lowercase()
        if (clean.isEmpty()) return null
        return channelWrites.withLock(clean) {
            val existing = store.getChannel(clean)
            if (existing != null) {
                if (existing.kind == "channel" && existing.project.isBlank()) {
                    val linked = existing.copy(project = clean, archived = false)
                    store.saveChannel(linked)
                    linked
                } else {
                    existing
                }
            } else {
                val rec = ChannelRecord(id = clean, name = clean, project = clean, public = true)
                store.saveChannel(rec)
                rec
            }
        }
    }

    /** Ensures [projectId]'s channel exists and re-persists its visibility metadata (e.g. on create or privacy change). */
    suspend fun syncProjectChannel(projectId: String): ChannelRecord? {
        val clean = projectId.trim().lowercase()
        if (clean.isEmpty()) return null
        return channelWrites.withLock(clean) {
            val existing = store.getChannel(clean)
            val target = when {
                existing == null -> ChannelRecord(id = clean, name = clean, project = clean, public = true)
                existing.kind == "channel" && existing.project.isBlank() -> existing.copy(project = clean, archived = false)
                else -> existing
            }
            store.saveChannel(target)
            target
        }
    }

    /** Ensures every known project has its primary channel. No-ops with zero writes when all channels already exist. */
    suspend fun ensureProjectChannels(): List<ChannelRecord> {
        val current = store.listChannels()
        val provider = projectsProvider ?: return current
        val projectIds = runCatching { provider() }.getOrNull() ?: return current
        if (projectIds.isEmpty()) return current
        val byId = current.associateBy { it.id.lowercase() }
        var changed = false
        for (rawId in projectIds) {
            val clean = rawId.trim().lowercase()
            if (clean.isEmpty()) continue
            val existing = byId[clean]
            if (existing == null || (existing.kind == "channel" && existing.project.isBlank())) {
                ensureProjectChannel(clean)
                changed = true
            }
        }
        return if (changed) store.listChannels() else current
    }

    private suspend fun findOrEnsureChannel(id: String): ChannelRecord? {
        store.getChannel(id)?.let { return it }
        val provider = projectsProvider ?: return null
        val clean = id.trim().lowercase()
        if (clean.isEmpty()) return null
        val match = runCatching { provider() }.getOrNull()
            ?.firstOrNull { it.trim().equals(clean, ignoreCase = true) }
            ?: return null
        return ensureProjectChannel(match)
    }

    private suspend fun isProjectPrivate(project: String): Boolean {
        val norm = project.trim().lowercase()
        return norm.isNotEmpty() && accessControl.isProjectPrivate(norm, projectPrivateResolver(norm))
    }

    /** Creates [rec] unless the channel exists, and returns the stored one and whether it is new. */
    internal suspend fun createIfAbsent(rec: ChannelRecord): Pair<ChannelRecord, Boolean> = channelWrites.withLock(rec.id) {
        val existing = store.getChannel(rec.id)
        if (existing != null) {
            existing to false
        } else {
            store.saveChannel(rec)
            rec to true
        }
    }

    private fun normalizeMessage(m: ChatMessageDto): ChatMessageDto {
        val normAt = normalizeTimestamp(m.at)
        val normEdited = m.editedAt?.let(::normalizeTimestamp)
        val normLastReply = m.lastReplyAt?.let(::normalizeTimestamp)
        return if (normAt != m.at || normEdited != m.editedAt || normLastReply != m.lastReplyAt) {
            m.copy(at = normAt, editedAt = normEdited, lastReplyAt = normLastReply)
        } else {
            m
        }
    }

    fun addListener(listener: ChatEventListener) {
        listeners += listener
    }

    /** [listener] runs after a channel is deleted. */
    fun onChannelDeleted(listener: suspend (channelId: String) -> Unit) {
        deletedListeners += listener
    }

    fun addRobotTargetResolver(resolver: suspend (String) -> Boolean) {
        robotTargetResolvers += resolver
    }

    suspend fun isRobot(actorId: String): Boolean =
        accessControl.hasRole(actorId, "robot") || robotTargetResolvers.any { it(actorId) }

    /**
     * Robots talk to each other in channels, where people can read along. A DM may hold one robot at most,
     * whatever `config/access.yaml` allows. [actorIsRobot] covers a robot that is not registered yet.
     */
    internal suspend fun requireNoRobotDm(participants: List<String>, actorId: String, actorIsRobot: Boolean) {
        val robots = participants.distinct().count { (it == actorId && actorIsRobot) || isRobot(it) }
        if (robots > 1) throw ChatException("forbidden", ROBOT_DM_TEXT)
    }

    suspend fun canAccessChannel(ch: ChannelRecord, actorId: String, actorRole: String): Boolean {
        // Robots talk here, also in private channels somebody untrusted was added to.
        if (!accessControl.isTrusted(actorId, actorRole, ch.project.takeIf { it.isNotBlank() })) return false
        if (!ch.public) {
            return actorId.isNotBlank() && ch.owners.any { it.equals(actorId, ignoreCase = true) }
        }
        if (ch.project.isNotBlank()) {
            val normProj = ch.project.trim().lowercase()
            val isPriv = accessControl.isProjectPrivate(normProj, projectPrivateResolver(normProj))
            if (isPriv) {
                return accessControl.canViewProject(actorId, actorRole, normProj, true)
            }
        }
        return true
    }

    private suspend fun requireChannelAccess(ch: ChannelRecord, actorId: String, actorRole: String) {
        if (!canAccessChannel(ch, actorId, actorRole)) {
            throw ChatException("forbidden", "cannot access private channel ${ch.id}")
        }
    }

    /** Whether the actor may post in [ch] and change what they posted there. */
    suspend fun canWriteIn(ch: ChannelRecord, actorId: String, actorRole: String): Boolean =
        !ch.archived && accessControl.can(actorId, actorRole, writePermission(ch))

    private fun writePermission(ch: ChannelRecord): Permission =
        if (ch.public) Permission.CHANNELS_POST_PUBLIC else Permission.CHANNELS_POST_PRIVATE

    private suspend fun requireCanWrite(ch: ChannelRecord, actorId: String, actorRole: String) =
        accessControl.require(actorId, actorRole, writePermission(ch))

    /** Nobody writes in an archived channel, whatever they may do elsewhere. */
    private fun requireOpen(ch: ChannelRecord) {
        if (ch.archived) throw ChatException("forbidden", "#${ch.name} is archived. Restore it to write there.")
    }

    /** The channel as it is stored now, open for writing. Asked again once its changes wait for each other. */
    private suspend fun openChannel(channelId: String): ChannelRecord =
        (findOrEnsureChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")).also(::requireOpen)

    suspend fun getChannel(id: String): ChannelRecord? = findOrEnsureChannel(id)

    suspend fun listChannels(actorId: String, actorRole: String): List<ChannelView> =
        ensureProjectChannels()
            .filter { canAccessChannel(it, actorId, actorRole) }
            .map { ch ->
            val cur = store.getCursor(ch.id, actorId)
            val unread = if (ch.archived) 0L else (ch.headSeq - cur.lastReadSeq).coerceAtLeast(0L)
            val effectivePublic = ch.public && !isProjectPrivate(ch.project)
            ChannelView(
                id = ch.id,
                name = ch.name,
                kind = ch.kind,
                project = ch.project,
                topic = ch.topic,
                owners = ch.owners,
                coordinators = ch.coordinators,
                headSeq = ch.headSeq,
                lastReadSeq = cur.lastReadSeq,
                unreadCount = unread,
                muted = cur.muted,
                starred = cur.starred,
                pins = ch.pins,
                public = effectivePublic,
                archived = ch.archived,
            )
        }

    suspend fun createChannel(
        name: String,
        project: String = "",
        topic: String = "",
        owners: List<String> = emptyList(),
        public: Boolean = true,
        actorId: String = "",
        actorRole: String,
    ): ChannelRecord {
        if (!public) {
            accessControl.require(actorId, actorRole, Permission.CHANNELS_CREATE_PRIVATE)
        } else if (actorId.isNotBlank()) {
            accessControl.require(actorId, actorRole, Permission.CHANNELS_CREATE_PUBLIC)
        }
        val slug = name.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "-")
            .trim('-')
        if (slug.isEmpty()) throw ChatException("invalid", "channel name is required")
        val cleanProject = project.trim().lowercase()
        if (cleanProject.isNotEmpty()) {
            val isPriv = accessControl.isProjectPrivate(cleanProject, projectPrivateResolver(cleanProject))
            accessControl.requireProjectView(actorId, actorRole, cleanProject, isPriv)
        }
        val resolvedOwners = owners.map { it.trim() }.filter { it.isNotEmpty() }.distinct().let { list ->
            if (!public && actorId.isNotBlank() && actorId !in list) list + actorId else list
        }
        val existing = store.getChannel(slug)
        if (existing != null) {
            // Allow internal/test setup calls (actorId blank) to configure a freshly auto-created empty project channel.
            val isAutoProjectChannel = actorId.isBlank() &&
                cleanProject.equals(slug, ignoreCase = true) &&
                existing.project.equals(slug, ignoreCase = true) &&
                existing.headSeq == 0L
            if (existing.archived && canAccessChannel(existing, actorId, actorRole)) {
                throw ChatException("invalid", "#$slug already exists. It is archived, and can be restored.")
            }
            if (!isAutoProjectChannel) throw ChatException("invalid", "channel $slug already exists")
            val merged = existing.copy(
                topic = topic.trim().ifEmpty { existing.topic },
                owners = resolvedOwners.ifEmpty { existing.owners },
                public = public,
            )
            if (merged != existing) {
                channelWrites.withLock(slug) { store.saveChannel(merged) }
            }
            return merged
        }
        val rec = ChannelRecord(
            id = slug,
            name = slug,
            project = cleanProject,
            topic = topic.trim(),
            owners = resolvedOwners,
            public = public,
        )
        if (!createIfAbsent(rec).second) throw ChatException("invalid", "channel $slug already exists")
        return rec
    }

    suspend fun patchChannel(
        channelId: String,
        actorId: String,
        topic: String? = null,
        owners: List<String>? = null,
        muted: Boolean? = null,
        starred: Boolean? = null,
        actorRole: String,
    ): ChannelView {
        if (store.getChannel(channelId) == null) findOrEnsureChannel(channelId)
        return channelWrites.withLock(channelId) {
        val ch = store.getChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
        if (topic == null && owners == null) {
            requireChannelAccess(ch, actorId, actorRole)
            if (ch.public) {
                accessControl.require(actorId, actorRole, Permission.CHANNELS_READ_PUBLIC)
            }
        } else {
            if (topic != null) {
                requireChannelAccess(ch, actorId, actorRole)
                accessControl.require(actorId, actorRole, Permission.CHANNELS_TOPIC_WRITE)
            }
            if (owners != null) {
                if (ch.kind == "dm") {
                    throw ChatException("forbidden", "cannot modify 1-on-1 DM participants")
                }
                val isChannelOwner = actorId in ch.owners
                if (!isChannelOwner) {
                    accessControl.require(actorId, actorRole, Permission.CHANNELS_OWNERS_WRITE)
                } else {
                    requireCanWrite(ch, actorId, actorRole)
                }
                if (ch.project.isNotBlank() && !accessControl.can(actorId, actorRole, Permission.ADMIN)) {
                    requireChannelAccess(ch, actorId, actorRole)
                }
                val nextOwners = owners.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (ch.kind == "group_dm") {
                    val canRemoveDm = accessControl.can(actorId, actorRole, Permission.CHANNELS_OWNERS_WRITE)
                    if (!canRemoveDm && ch.owners.any { it !in nextOwners }) {
                        throw ChatException("forbidden", "only admins can remove group DM participants")
                    }
                    val added = nextOwners.filter { it !in ch.owners && it != actorId }
                    if (added.isNotEmpty()) requireNoRobotDm(nextOwners, actorId, actorRole == ROBOT_ROLE)
                    for (target in added) {
                        val perm = if (isRobot(target)) Permission.CHAT_DM_ROBOT else Permission.CHAT_DM_HUMAN
                        accessControl.require(actorId, actorRole, perm)
                    }
                }
            }
        }
        val updatedCh = ch.copy(
            topic = topic?.trim() ?: ch.topic,
            owners = owners?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct() ?: ch.owners,
        )
        if (updatedCh != ch) store.saveChannel(updatedCh)
        val cur = store.getCursor(channelId, actorId)
        val updatedCur = cur.copy(
            muted = muted ?: cur.muted,
            starred = starred ?: cur.starred,
        )
        if (updatedCur != cur) store.saveCursor(channelId, actorId, updatedCur)
        ChannelView(
            id = updatedCh.id,
            name = updatedCh.name,
            kind = updatedCh.kind,
            project = updatedCh.project,
            topic = updatedCh.topic,
            owners = updatedCh.owners,
            coordinators = updatedCh.coordinators,
            headSeq = updatedCh.headSeq,
            lastReadSeq = updatedCur.lastReadSeq,
            unreadCount = (updatedCh.headSeq - updatedCur.lastReadSeq).coerceAtLeast(0L),
            muted = updatedCur.muted,
            starred = updatedCur.starred,
            pins = updatedCh.pins,
            public = updatedCh.public && !isProjectPrivate(updatedCh.project),
            archived = updatedCh.archived,
        )
        }
    }

    /**
     * Archives a channel, or restores it. An archived one leaves the channel list, and nobody writes in it, but its history
     * stays readable and can be searched. Whoever may delete channels may do this.
     */
    suspend fun setArchived(channelId: String, archived: Boolean, actorId: String, actorRole: String): ChannelRecord {
        accessControl.require(actorId, actorRole, Permission.CHANNELS_DELETE)
        return channelWrites.withLock(channelId) {
            val ch = store.getChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
            if (ch.isDm) throw ChatException("invalid", "a direct message can't be archived")
            if (!accessControl.can(actorId, actorRole, Permission.ADMIN)) requireChannelAccess(ch, actorId, actorRole)
            if (archived) {
                if (ch.id.equals("general", ignoreCase = true)) throw ChatException("forbidden", "cannot archive #general")
                if (ch.project.isNotBlank() && ch.project.equals(ch.id, ignoreCase = true)) {
                    throw ChatException("forbidden", "cannot archive a project's own channel")
                }
            }
            val next = ch.copy(archived = archived)
            if (next != ch) store.saveChannel(next)
            next
        }
    }

    suspend fun postMessage(
        channelId: String,
        author: String,
        text: String,
        threadOf: Long? = null,
        actorRole: String,
        /** The role listeners see. Differs from [actorRole] when the server posts text that no member wrote. */
        listenerRole: String = actorRole,
    ): ChatMessageDto {
        val before = findOrEnsureChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
        requireCanWrite(before, author, actorRole)
        requireChannelAccess(before, author, actorRole)
        // Older DMs between robots stay readable, but robots cannot add to them.
        if (before.isDm && actorRole == ROBOT_ROLE) requireNoRobotDm(before.owners, author, actorIsRobot = true)
        val trimmed = text.trim()
        if (trimmed.isEmpty()) throw ChatException("invalid", "message text is required")
        if (trimmed.length > 16_000) throw ChatException("too_large", "message too large")

        val mentions = ChatMentions.parse(trimmed) { it.lowercase() }
        val (updatedCh, msg) = channelWrites.withLock(channelId) {
            requireOpen(store.getChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found"))
            val stored = store.appendMessage(channelId) { seq ->
                ChatMessageDto(
                    seq = seq,
                    author = author,
                    kind = "member",
                    text = trimmed,
                    mentions = mentions,
                    threadOf = threadOf ?: 0L,
                    at = formatEpochMillisIso(nowMillis()),
                )
            }
            (store.getChannel(channelId) ?: before).copy(headSeq = stored.seq) to stored
        }
        // Advance author's own read cursor monotonically.
        val cur = store.getCursor(channelId, author)
        if (msg.seq > cur.lastReadSeq) {
            store.saveCursor(channelId, author, cur.copy(lastReadSeq = msg.seq))
        }
        notifyPosted(updatedCh, msg, listenerRole)
        return msg
    }

    /** The message is saved: a listener that fails must not make the author post it again. */
    private suspend fun notifyPosted(channel: ChannelRecord, msg: ChatMessageDto, role: String) {
        for (listener in listeners) {
            notifySafely("chat listener") { listener.onMessagePosted(channel, msg, msg.mentions, role) }
        }
    }

    /**
     * Posts what the server says about a subscription. No member wrote it, so nothing is checked against [author];
     * whoever changed the subscription was checked then. Listeners hear of it only with a [listenerRole].
     */
    internal suspend fun postAboutSubscription(
        channelId: String,
        author: String,
        kind: String,
        text: String,
        subscription: SubscriptionPostDto,
        mentions: List<String> = emptyList(),
        listenerRole: String? = null,
    ): ChatMessageDto {
        val (channel, msg) = channelWrites.withLock(channelId) {
            val before = openChannel(channelId)
            val stored = store.appendMessage(channelId) { seq ->
                ChatMessageDto(
                    seq = seq,
                    author = author,
                    kind = kind,
                    text = text,
                    mentions = mentions,
                    at = formatEpochMillisIso(nowMillis()),
                    subscription = subscription,
                )
            }
            before.copy(headSeq = stored.seq) to stored
        }
        if (listenerRole != null) notifyPosted(channel, msg, listenerRole)
        return msg
    }

    suspend fun deleteActorCursors(actorId: String): Boolean = store.deleteActorCursors(actorId)

    /** Returns messages authored by [actorId] across channels they can access, for GDPR data export. */
    suspend fun exportMessagesByAuthor(actorId: String, actorRole: String): List<Pair<String, ChatMessageDto>> {
        val out = mutableListOf<Pair<String, ChatMessageDto>>()
        for (ch in store.listChannels()) {
            if (!canAccessChannel(ch, actorId, actorRole)) continue
            for (m in store.listMessages(ch.id)) {
                if (m.author.equals(actorId, ignoreCase = true)) {
                    out += ch.id to m
                }
            }
        }
        return out
    }

    /**
     * Posts a message from an external app (e.g. GitHub webhook). Stored with `kind = "app"`,
     * no parsed mentions, and without waking listeners, so external text never triggers robots.
     */
    suspend fun postAppMessage(
        channelId: String,
        author: String,
        text: String,
    ): ChatMessageDto {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) throw ChatException("invalid", "message text is required")
        if (trimmed.length > 16_000) throw ChatException("too_large", "message too large")
        val (_, msg) = channelWrites.withLock(channelId) {
            val before = openChannel(channelId)
            val stored = store.appendMessage(channelId) { seq ->
                ChatMessageDto(
                    seq = seq,
                    author = author,
                    kind = "app",
                    text = trimmed,
                    mentions = emptyList(),
                    at = formatEpochMillisIso(nowMillis()),
                )
            }
            before.copy(headSeq = stored.seq) to stored
        }
        return msg
    }

    suspend fun readMessages(
        channelId: String,
        actorId: String,
        before: Long? = null,
        since: Long? = null,
        seq: Long? = null,
        context: Int = 0,
        threadOf: Long? = null,
        limit: Int = 50,
        unreadOnly: Boolean = false,
        markRead: Boolean = true,
        actorRole: String,
    ): ChatReadResponse {
        val ch = findOrEnsureChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
        requireChannelAccess(ch, actorId, actorRole)
        val cur = store.getCursor(channelId, actorId)
        val all = store.listMessages(channelId).map(::normalizeMessage).sortedBy { it.seq }
        val boundedLimit = limit.coerceIn(1, 200)

        var hasMore = false
        val selected: List<ChatMessageDto> = when {
            seq != null -> {
                val ctx = context.coerceIn(0, 3)
                val lo = (seq - ctx).coerceAtLeast(1L)
                val hi = seq + ctx
                all.filter { it.seq in lo..hi }
            }
            threadOf != null -> {
                val thread = all.filter { it.seq == threadOf || it.threadOf == threadOf }
                thread.takeLast(boundedLimit)
            }
            unreadOnly -> {
                val unread = all.filter { it.seq > cur.lastReadSeq }
                if (unread.size > boundedLimit) {
                    hasMore = true
                    unread.take(boundedLimit)
                } else {
                    unread
                }
            }
            since != null -> {
                val after = all.filter { it.seq > since }
                if (after.size > boundedLimit) {
                    hasMore = true
                    after.take(boundedLimit)
                } else {
                    after
                }
            }
            before != null -> {
                val older = all.filter { it.seq < before }
                if (older.size > boundedLimit) {
                    hasMore = true
                    older.takeLast(boundedLimit)
                } else {
                    older
                }
            }
            else -> {
                if (all.size > boundedLimit) {
                    hasMore = true
                    all.takeLast(boundedLimit)
                } else {
                    all
                }
            }
        }

        var nextReadSeq = cur.lastReadSeq
        val isForwardOrTail = before == null && seq == null && threadOf == null
        if (markRead && isForwardOrTail && selected.isNotEmpty()) {
            val highest = selected.maxOf { it.seq }
            if (highest > cur.lastReadSeq) {
                nextReadSeq = highest
                store.saveCursor(channelId, actorId, cur.copy(lastReadSeq = nextReadSeq))
            }
        }
        return ChatReadResponse(
            channel = channelId,
            messages = selected,
            headSeq = maxOf(ch.headSeq, all.lastOrNull()?.seq ?: 0L),
            lastReadSeq = nextReadSeq,
            hasMore = hasMore,
        )
    }

    suspend fun markRead(
        channelId: String,
        actorId: String,
        seq: Long? = null,
        unread: Boolean = false,
        actorRole: String,
    ): Long {
        val ch = findOrEnsureChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
        requireChannelAccess(ch, actorId, actorRole)
        if (ch.public) {
            accessControl.require(actorId, actorRole, Permission.CHANNELS_READ_PUBLIC)
        }
        val cur = store.getCursor(channelId, actorId)
        val target = when {
            unread && seq != null -> (seq - 1L).coerceAtLeast(0L)
            seq != null -> seq.coerceIn(0L, ch.headSeq)
            else -> ch.headSeq
        }
        val next = if (unread) target else maxOf(cur.lastReadSeq, target)
        if (next != cur.lastReadSeq) {
            store.saveCursor(channelId, actorId, cur.copy(lastReadSeq = next))
        }
        return next
    }

    suspend fun editMessage(
        channelId: String,
        seq: Long,
        actorId: String,
        newText: String,
        actorRole: String,
    ): ChatMessageDto {
        if (store.getChannel(channelId) == null) findOrEnsureChannel(channelId)
        return channelWrites.withLock(channelId) {
        val ch = store.getChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
        requireChannelAccess(ch, actorId, actorRole)
        val all = store.listMessages(channelId)
        val existing = all.firstOrNull { it.seq == seq }?.let(::normalizeMessage) ?: throw ChatException("not_found", "message #$seq not found")
        if (existing.author != actorId || existing.subscription != null) throw ChatException("forbidden", "only the author can edit")
        requireCanWrite(ch, actorId, actorRole)
        requireOpen(ch)
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) throw ChatException("invalid", "message text is required")
        if (trimmed.length > 16_000) throw ChatException("too_large", "message too large")
        val updated = existing.copy(text = trimmed, editedAt = formatEpochMillisIso(nowMillis()))
        store.saveMessage(channelId, updated)
        updated
        }
    }

    suspend fun deleteMessage(
        channelId: String,
        seq: Long,
        actorId: String,
        isOwner: Boolean = false,
        actorRole: String,
    ): ChatMessageDto {
        if (store.getChannel(channelId) == null) findOrEnsureChannel(channelId)
        return channelWrites.withLock(channelId) {
        val ch = store.getChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
        val isAdmin = isOwner || accessControl.can(actorId, actorRole, Permission.ADMIN)
        if (!isAdmin) requireChannelAccess(ch, actorId, actorRole)
        val all = store.listMessages(channelId)
        val existing = all.firstOrNull { it.seq == seq }?.let(::normalizeMessage) ?: throw ChatException("not_found", "message #$seq not found")
        if (existing.author != actorId && !isOwner) {
            accessControl.require(actorId, actorRole, Permission.MESSAGES_DELETE_OTHERS)
        } else if (!isAdmin && !accessControl.can(actorId, actorRole, Permission.MESSAGES_DELETE_OTHERS)) {
            requireCanWrite(ch, actorId, actorRole)
            requireOpen(ch)
        }
        val updated = existing.copy(text = "", deleted = true, reactions = emptyMap())
        store.saveMessage(channelId, updated)
        updated
        }
    }

    suspend fun toggleReaction(
        channelId: String,
        seq: Long,
        actorId: String,
        emoji: String,
        add: Boolean,
        actorRole: String,
    ): ChatMessageDto {
        if (store.getChannel(channelId) == null) findOrEnsureChannel(channelId)
        return channelWrites.withLock(channelId) {
        val ch = store.getChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
        requireChannelAccess(ch, actorId, actorRole)
        if (ch.public) {
            accessControl.require(actorId, actorRole, Permission.CHANNELS_READ_PUBLIC)
        }
        accessControl.require(actorId, actorRole, Permission.REACTIONS_WRITE)
        requireOpen(ch)
        val all = store.listMessages(channelId)
        val existing = all.firstOrNull { it.seq == seq }?.let(::normalizeMessage) ?: throw ChatException("not_found", "message #$seq not found")
        val clean = emoji.trim()
        if (clean.isEmpty()) throw ChatException("invalid", "emoji is required")
        val map = existing.reactions.mapValues { it.value.toMutableList() }.toMutableMap()
        val reactors = map.getOrPut(clean) { mutableListOf() }
        if (add) {
            if (actorId !in reactors) reactors.add(actorId)
        } else {
            reactors.remove(actorId)
            if (reactors.isEmpty()) map.remove(clean)
        }
        val updated = existing.copy(reactions = map)
        store.saveMessage(channelId, updated)
        updated
        }
    }

    suspend fun deleteChannel(channelId: String, actorRole: String, actorId: String = ""): Boolean {
        if (actorId.isNotBlank()) {
            accessControl.require(actorId, actorRole, Permission.CHANNELS_DELETE)
        } else {
            val role = actorRole.trim().lowercase()
            if (role != "owner" && role != "admin") {
                accessControl.require("", actorRole, Permission.CHANNELS_DELETE)
            }
        }
        val clean = channelId.trim()
        if (clean.equals("general", ignoreCase = true)) {
            throw ChatException("forbidden", "cannot delete #general")
        }
        val ch = store.getChannel(clean) ?: throw ChatException("not_found", "channel $clean not found")
        if (actorId.isNotBlank() && !accessControl.can(actorId, actorRole, Permission.ADMIN) && ch.project.isNotBlank()) {
            requireChannelAccess(ch, actorId, actorRole)
        }
        val deleted = channelWrites.withLock(clean) { store.deleteChannel(clean) }
        for (listener in deletedListeners) notifySafely("channel deleted listener") { listener(clean) }
        return deleted
    }

    suspend fun togglePin(
        channelId: String,
        seq: Long,
        pin: Boolean,
        actorId: String = "",
        actorRole: String,
    ): List<Long> {
        if (store.getChannel(channelId) == null) findOrEnsureChannel(channelId)
        return channelWrites.withLock(channelId) {
        val ch = store.getChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
        if (actorId.isNotBlank()) {
            requireChannelAccess(ch, actorId, actorRole)
            accessControl.require(actorId, actorRole, Permission.CHANNELS_PIN)
        }
        requireOpen(ch)
        val pins = ch.pins.toMutableList()
        if (pin) {
            if (seq !in pins) pins.add(seq)
        } else {
            pins.remove(seq)
        }
        store.saveChannel(ch.copy(pins = pins))
        pins
        }
    }

    suspend fun addChannelAgent(
        channelId: String,
        agentId: String,
        actorId: String,
        actorRole: String,
    ): ChannelRecord {
        accessControl.require(actorId, actorRole, Permission.ROBOTS_MANAGE)
        val cleanAgent = SecurityValidators.safePathSegment(agentId.trim())
            ?: throw ChatException("invalid", "agent is required")
        if (store.getChannel(channelId) == null) findOrEnsureChannel(channelId)
        val updated = channelWrites.withLock(channelId) {
            val ch = store.getChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
            requireChannelAccess(ch, actorId, actorRole)
            val nextCoords = if (ch.coordinators.any { it.equals(cleanAgent, ignoreCase = true) }) {
                ch.coordinators
            } else {
                ch.coordinators + cleanAgent
            }
            val next = ch.copy(coordinators = nextCoords)
            if (next != ch) store.saveChannel(next)
            next
        }
        channelAgentListener?.let { listener ->
            notifySafely("channel agent listener") { listener(updated.id, updated.project, cleanAgent, true) }
        }
        return updated
    }

    /** Takes [agentId] off the channel. It is no longer one of its owners either. */
    suspend fun removeChannelAgent(
        channelId: String,
        agentId: String,
        actorId: String,
        actorRole: String,
    ): ChannelRecord {
        accessControl.require(actorId, actorRole, Permission.ROBOTS_MANAGE)
        val cleanAgent = SecurityValidators.safePathSegment(agentId.trim())
            ?: throw ChatException("invalid", "agent is required")
        if (store.getChannel(channelId) == null) findOrEnsureChannel(channelId)
        val updated = channelWrites.withLock(channelId) {
            val ch = store.getChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
            requireChannelAccess(ch, actorId, actorRole)
            val nextCoords = ch.coordinators.filterNot { it.equals(cleanAgent, ignoreCase = true) }
            // The owners of a direct message are the people in it.
            val nextOwners = if (ch.isDm) ch.owners else ch.owners.filterNot { it.equals(cleanAgent, ignoreCase = true) }
            val next = ch.copy(coordinators = nextCoords, owners = nextOwners)
            if (next != ch) store.saveChannel(next)
            next
        }
        channelAgentListener?.let { listener ->
            notifySafely("channel agent listener") { listener(updated.id, updated.project, cleanAgent, false) }
        }
        return updated
    }

    /**
     * Makes [robots] the robots that own a public channel. With none, the robots of its project and those subscribed to it do.
     * The people who own it stay: they need [Permission.CHANNELS_OWNERS_WRITE].
     */
    suspend fun setRobotOwners(
        channelId: String,
        robots: List<String>,
        actorId: String,
        actorRole: String,
    ): ChannelRecord {
        accessControl.require(actorId, actorRole, Permission.ROBOTS_MANAGE)
        for (robot in robots) if (!isRobot(robot)) throw ChatException("invalid", "$robot is not a robot")
        if (store.getChannel(channelId) == null) findOrEnsureChannel(channelId)
        return channelWrites.withLock(channelId) {
            val ch = store.getChannel(channelId) ?: throw ChatException("not_found", "channel $channelId not found")
            requireChannelAccess(ch, actorId, actorRole)
            // In the others, the owners are who may read them.
            if (ch.isDm || !ch.public) throw ChatException("forbidden", "only a public channel's robots can be set")
            val people = ch.owners.filterNot { isRobot(it) }
            val next = ch.copy(owners = (people + robots).distinctBy { it.lowercase() })
            if (next != ch) store.saveChannel(next)
            next
        }
    }

    companion object {
        /** The role of every call a robot makes. */
        const val ROBOT_ROLE = "robot"

        /** What listeners see for a release post: a source outside dittoSPACE caused it, not a member. */
        const val SOURCE_ROLE = "source"
        private const val ROBOT_DM_TEXT =
            "robots cannot DM each other, and a DM can hold only one robot: post in a channel and @mention the robot instead"
    }
}
