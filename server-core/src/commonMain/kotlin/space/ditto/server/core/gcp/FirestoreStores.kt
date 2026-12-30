package space.ditto.server.core.gcp

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import space.ditto.core.ChatMessageDto
import space.ditto.core.SubscriptionPostDto
import space.ditto.server.core.CoreJson
import space.ditto.server.core.KeyedMutex
import space.ditto.server.core.SharedMap
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberStore
import space.ditto.server.core.auth.RemovedMember
import space.ditto.server.core.auth.Roles
import space.ditto.server.core.chat.ChannelRecord
import space.ditto.server.core.chat.ChatStore
import space.ditto.server.core.chat.ReadCursorRecord
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.normalizeTimestamp
import space.ditto.server.core.profile.MemberProfile
import space.ditto.server.core.profile.ProfileStore
import kotlin.concurrent.Volatile

/**
 * Firestore-backed [ProfileStore] reading/writing `profiles/{memberId}`.
 */
class FirestoreProfileStore(
    private val fs: DocumentStore,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) : ProfileStore {
    /** A list of people asks for everybody's, and each would be a read. Changes are made through this server only. */
    private val kept = SharedMap<String, Pair<Long, MemberProfile>>()

    override suspend fun getProfile(memberId: String): MemberProfile {
        kept[memberId]?.let { (until, profile) -> if (nowMillis() < until) return profile }
        return read(memberId).also { kept[memberId] = nowMillis() + PEOPLE_KEPT_MS to it }
    }

    private suspend fun read(memberId: String): MemberProfile {
        val doc = fs.getDocument("profiles/$memberId") ?: return MemberProfile()
        val f = doc.fields
        return MemberProfile(
            name = f["name"]?.jsonPrimitive?.content.orEmpty(),
            status = f["status"]?.jsonPrimitive?.content.orEmpty(),
            avatar = f["avatar"]?.jsonPrimitive?.content.orEmpty().ifBlank { "initial" },
            photo = f["photo"]?.jsonPrimitive?.content.orEmpty(),
            photoFrom = f["photo_from"]?.jsonPrimitive?.content.orEmpty(),
            avatarHash = f["avatar_hash"]?.jsonPrimitive?.content.orEmpty(),
        )
    }

    override suspend fun saveProfile(memberId: String, profile: MemberProfile) {
        val fields = buildJsonObject {
            put("name", profile.name)
            put("status", profile.status)
            put("avatar", profile.avatar)
            put("photo", profile.photo)
            put("photo_from", profile.photoFrom)
            put("avatar_hash", profile.avatarHash)
        }
        kept.remove(memberId)
        fs.patchDocument("profiles/$memberId", fields)
        kept[memberId] = nowMillis() + PEOPLE_KEPT_MS to profile
    }

    override suspend fun deleteProfile(memberId: String): Boolean {
        kept.remove(memberId)
        return fs.deleteDocument("profiles/$memberId").also { kept.remove(memberId) }
    }
}

/** How long people and their profiles are kept in memory, so that many of them don't cost many reads. */
private const val PEOPLE_KEPT_MS = 10 * 60_000L

/**
 * Firestore-backed [MemberStore] reading/writing server-only `members/{id}` documents.
 * Keeps user registrations and personal data out of the git data repo.
 * Deleted handles leave a zero-PII tombstone (`{id, deleted: true}`) so removed handles
 * can never be re-issued to someone else (DS-108).
 */
class FirestoreMemberStore(
    private val fs: DocumentStore,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) : MemberStore {
    /** The whole list, until when it counts. Changes are made through this server only, and each one ends it. */
    @Volatile
    private var kept: Pair<Long, List<FirestoreDocument>>? = null
    private val listing = Mutex()

    private suspend fun allDocuments(): List<FirestoreDocument> = listing.withLock {
        kept?.let { (until, docs) -> if (nowMillis() < until) return docs }
        fs.listDocuments("members").also { kept = nowMillis() + PEOPLE_KEPT_MS to it }
    }

    /** Makes a change to the documents, while nobody reads the list. */
    private suspend fun <T> changing(change: suspend () -> T): T = listing.withLock {
        try {
            change()
        } finally {
            kept = null
        }
    }

    override suspend fun listMembers(): List<Member> {
        val docs = allDocuments()
        return docs.mapNotNull { doc -> if (isTakenOut(doc)) null else memberOf(doc) }
    }

    /** True for removed people too: servers from before people could be restored only know this mark, and must not let them in. */
    private fun isTakenOut(doc: FirestoreDocument): Boolean = doc.fields["deleted"]?.jsonPrimitive?.booleanOrNull == true

    private fun removedAt(doc: FirestoreDocument): String = doc.fields["removed_at"]?.jsonPrimitive?.contentOrNull.orEmpty()

    private fun memberOf(doc: FirestoreDocument): Member? {
        val f = doc.fields
        val id = f["id"]?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { doc.id } ?: doc.id
        if (id.isBlank()) return null
        val emails = (f["emails"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { e -> e.isNotEmpty() } }
            ?: emptyList()
        return Member(
            id = id,
            name = f["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            role = Roles.canonical(f["role"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { Roles.CONTRIBUTOR }),
            google = f["google"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            githubId = f["github_id"]?.jsonPrimitive?.longOrNull ?: 0L,
            github = f["github"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            emails = emails,
            firebaseUid = f["firebase_uid"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    override suspend fun saveMember(member: Member) = changing {
        val clean = member.id.trim().lowercase()
        check(!isHandleRetired(clean)) { "Handle @$clean was previously used and cannot be reused." }
        fs.patchDocument("members/$clean", fieldsOf(clean, member))
        Unit
    }

    private fun fieldsOf(id: String, member: Member): JsonObject = buildJsonObject {
        put("id", id)
        put("name", member.name)
        put("role", member.role)
        put("google", member.google)
        put("github_id", member.githubId)
        put("github", member.github)
        put("emails", buildJsonArray {
            for (e in member.emails) add(JsonPrimitive(e))
        })
        put("firebase_uid", member.firebaseUid)
    }

    override suspend fun removeMember(removed: RemovedMember): Boolean = changing { takeOut(removed) }

    private suspend fun takeOut(removed: RemovedMember): Boolean {
        val raw = removed.member.id.trim()
        val clean = raw.lowercase()
        val isLegacy = raw != clean && fs.getDocument("members/$clean") == null
        val existing = fs.getDocument(if (isLegacy) "members/$raw" else "members/$clean") ?: return false
        if (isTakenOut(existing)) return false
        val fields = JsonObject(
            fieldsOf(clean, removed.member) + buildJsonObject {
                put("deleted", true)
                put("removed_at", removed.removedAt)
                put("removed_by", removed.removedBy)
                put("removed_roles", buildJsonObject {
                    for ((project, names) in removed.roles) put(project.ifEmpty { EVERYWHERE }, buildJsonArray { names.forEach { add(JsonPrimitive(it)) } })
                })
            },
        )
        fs.patchDocument("members/$clean", fields)
        // Last, so that the handle is never free in between.
        if (isLegacy) fs.deleteDocument("members/$raw")
        return true
    }

    override suspend fun listRemoved(): List<RemovedMember> = allDocuments().mapNotNull(::removedOf)

    private fun removedOf(doc: FirestoreDocument): RemovedMember? {
        val at = removedAt(doc).ifEmpty { return null }
        val roles = (doc.fields["removed_roles"] as? JsonObject).orEmpty().entries.associate { (project, names) ->
            project.takeUnless { it == EVERYWHERE }.orEmpty() to (names as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
        }
        return RemovedMember(memberOf(doc) ?: return null, at, doc.fields["removed_by"]?.jsonPrimitive?.contentOrNull.orEmpty(), roles)
    }

    override suspend fun removedNow(id: String): RemovedMember? = fs.getDocument("members/${id.trim().lowercase()}")?.let(::removedOf)

    override suspend fun restoreMember(id: String): Member? = changing { bringBack(id) }

    private suspend fun bringBack(id: String): Member? {
        val clean = id.trim().lowercase()
        if (clean.isEmpty()) return null
        val member = fs.getDocument("members/$clean")?.let(::removedOf)?.member ?: return null
        fs.patchDocument("members/$clean", fieldsOf(clean, member))
        return member
    }

    private companion object {
        /** The key of the roles for everything, as a field may not have an empty name. No project id has a star. */
        const val EVERYWHERE = "*"
    }

    override suspend fun deleteMember(id: String): Boolean = changing { erase(id) }

    private suspend fun erase(id: String): Boolean {
        val raw = id.trim()
        val clean = raw.lowercase()
        if (clean.isEmpty()) return false
        val cleanDoc = fs.getDocument("members/$clean")
        val legacyDoc = if (cleanDoc == null && raw != clean) fs.getDocument("members/$raw") else null
        val existing = cleanDoc ?: legacyDoc ?: return false
        if (isTakenOut(existing) && removedAt(existing).isEmpty()) return false
        // Replace the entire document (no updateMask) with a zero-PII tombstone so all personal data
        // is erased while permanently reserving the handle against reuse.
        val tombstone = buildJsonObject {
            put("id", clean)
            put("deleted", true)
        }
        fs.patchDocument("members/$clean", tombstone)
        // Last, so that the handle is never free in between.
        if (legacyDoc != null) fs.deleteDocument("members/$raw")
        return true
    }

    override suspend fun isHandleRetired(id: String): Boolean {
        val clean = id.trim().lowercase()
        if (clean.isEmpty()) return false
        val doc = fs.getDocument("members/$clean") ?: return false
        return doc.fields["deleted"]?.jsonPrimitive?.booleanOrNull == true
    }
}

/**
 * Firestore-backed [ChatStore] matching the live dittoSPACE Firestore schema used by the web app:
 * - Channel docs at `channels/{id}` (`kind`, `name`, `project`, `topic`, `members`, `owners`,
 *   `pins`, `seq`, `chunks`, `created_by`, `created_at`, `wake_on`, `coordinators`)
 * - Message chunks at `channels/{id}/chunks/{000000}` holding `msgs: [...]` (~200 msgs/chunk)
 * - Read cursors at `chat_state/{actorId}` with nested `channels.{channelId}` map
 *
 * Keeps a short-TTL write-through in-memory channel & cursor cache to minimize Firestore read costs while
 * converging across multi-instance deployments (e.g. Cloud Run) when another instance creates, edits, or
 * deletes a channel.
 * Reads never wait for a write: changes to one channel, and to one actor's cursors, run one after the other.
 */
class FirestoreChatStore(
    private val fs: FirestoreClient,
    private val chunkMaxMessages: Int = DEFAULT_CHUNK_MAX_MESSAGES,
    private val projectAccessResolver: (suspend (String) -> Pair<Boolean, List<String>>)? = null,
    private val channelCacheTtlMillis: Long = DEFAULT_CHANNEL_CACHE_TTL_MS,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl? = null,
) : ChatStore {
    init {
        accessControl?.addOnProjectAccessChangedListener { affectedProjects ->
            syncProjectsAccess(affectedProjects)
        }
    }
    private val channelWrites = KeyedMutex<String>()
    private val cursorWrites = KeyedMutex<String>()

    private data class ChunkMeta(
        val n: Int,
        val firstSeq: Long = 0L,
        val count: Int = 0,
    )

    private data class ChannelExtras(
        val members: List<String> = emptyList(),
        val coordinators: List<String> = emptyList(),
        val createdBy: String = "",
        val createdAt: String = "",
        val wakeOn: String = "",
    )

    private val cachedChannels = SharedMap<String, ChannelRecord>()

    @Volatile
    private var channelsCachedAtMillis: Long = Long.MIN_VALUE
    private val channelCachedAt = SharedMap<String, Long>()
    private val channelLastWrittenAt = SharedMap<String, Long>()
    private val channelChunks = SharedMap<String, List<ChunkMeta>>()
    private val channelExtras = SharedMap<String, ChannelExtras>()
    private val channelHeadSeqs = SharedMap<String, Long>()

    /** Per actor, an immutable map that is replaced on every change. */
    private val cachedChatStates = SharedMap<String, Map<String, JsonObject>>()

    private fun isListCacheFresh(now: Long = nowMillis()): Boolean {
        val cachedAt = channelsCachedAtMillis
        return cachedAt != Long.MIN_VALUE && channelCacheTtlMillis > 0L && (now - cachedAt) < channelCacheTtlMillis
    }

    private fun isChannelFresh(id: String, now: Long = nowMillis()): Boolean {
        val cachedAt = channelCachedAt[id] ?: return false
        return channelCacheTtlMillis > 0L && (now - cachedAt) < channelCacheTtlMillis
    }

    private fun evictChannel(id: String) {
        cachedChannels.remove(id)
        channelCachedAt.remove(id)
        channelChunks.remove(id)
        channelExtras.remove(id)
        channelHeadSeqs.remove(id)
    }

    override suspend fun listChannels(): List<ChannelRecord> {
        val now = nowMillis()
        if (isListCacheFresh(now)) return cachedChannels.values
        val fetchStart = now
        val docs = fs.listDocuments("channels")
        val liveIds = HashSet<String>(docs.size)
        val needsBackfill = mutableListOf<ChannelRecord>()
        val refreshTime = nowMillis()
        for (doc in docs) {
            liveIds += doc.id
            val locallyWrittenDuringFetch = (channelLastWrittenAt[doc.id] ?: Long.MIN_VALUE) >= fetchStart
            val rec = decodeAndCacheChannelDoc(doc, overwrite = !locallyWrittenDuringFetch, cachedAt = refreshTime)
            if (doc.fields["public_visible"] == null) {
                needsBackfill += rec
            }
        }
        // Evict channels that no longer exist in Firestore (e.g. deleted by another instance),
        // keeping any channel created locally while this list call was in flight.
        for (id in cachedChannels.keys) {
            if (id !in liveIds && (channelLastWrittenAt[id] ?: Long.MIN_VALUE) < fetchStart) {
                evictChannel(id)
            }
        }
        channelsCachedAtMillis = refreshTime
        // Backfill public_visible & members on legacy channel docs once so strict Firestore rules match immediately.
        for (rec in needsBackfill) {
            runCatching { saveChannel(cachedChannels[rec.id] ?: rec) }
        }
        return cachedChannels.values
    }

    override suspend fun getChannel(id: String): ChannelRecord? {
        val now = nowMillis()
        if (isChannelFresh(id, now)) {
            cachedChannels[id]?.let { return it }
        }
        if (channelsCachedAtMillis == Long.MIN_VALUE && id !in cachedChannels) {
            return listChannels().firstOrNull { it.id == id }
        }
        val fetchStart = now
        val doc = fs.getDocument("channels/$id")
        if (doc == null) {
            if ((channelLastWrittenAt[id] ?: Long.MIN_VALUE) < fetchStart) {
                evictChannel(id)
            }
            return cachedChannels[id]
        }
        val locallyWrittenDuringFetch = (channelLastWrittenAt[id] ?: Long.MIN_VALUE) >= fetchStart
        return decodeAndCacheChannelDoc(doc, overwrite = !locallyWrittenDuringFetch, cachedAt = nowMillis())
    }

    private suspend fun resolveProjectAccess(projectId: String): Pair<Boolean, List<String>> {
        if (projectId.isBlank()) return false to emptyList()
        val resolver = projectAccessResolver
        if (resolver != null) {
            return try {
                resolver.invoke(projectId)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                // Fail closed: if visibility cannot be read, treat project as private with no extra members.
                true to emptyList()
            }
        }
        val ac = accessControl ?: return false to emptyList()
        return try {
            val isPriv = ac.isProjectPrivate(projectId)
            val allowed = if (isPriv) ac.allowedMembersForProject(projectId) else emptyList()
            isPriv to allowed
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            true to emptyList()
        }
    }

    /**
     * Immediately updates live Firestore `channels/{id}` access fields (`members`, `public_visible`,
     * `private_project`) for every channel belonging to [affectedProjects], without touching `seq` or `chunks`.
     */
    suspend fun syncProjectsAccess(affectedProjects: Set<String>) {
        val normProjects = affectedProjects.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (normProjects.isEmpty()) return
        val targets = linkedMapOf<String, ChannelRecord>()
        val liveDocs = runCatching { fs.listDocuments("channels") }
            .onFailure { currentCoroutineContext().ensureActive() }
            .getOrNull()
        if (liveDocs != null) {
            for (doc in liveDocs) {
                val rec = decodeAndCacheChannelDoc(doc, overwrite = false)
                if (rec.project.trim().lowercase() in normProjects) {
                    targets[rec.id] = cachedChannels[rec.id] ?: rec
                }
            }
        }
        for (ch in cachedChannels.values) {
            if (ch.project.trim().lowercase() in normProjects && ch.id !in targets) {
                targets[ch.id] = ch
            }
        }
        for (proj in normProjects) {
            if (targets.values.none { it.id.equals(proj, ignoreCase = true) }) {
                val doc = runCatching { fs.getDocument("channels/$proj") }
                    .onFailure { currentCoroutineContext().ensureActive() }
                    .getOrNull()
                if (doc != null) {
                    val rec = decodeAndCacheChannelDoc(doc, overwrite = false)
                    if (rec.project.trim().lowercase() in normProjects || rec.project.isBlank()) {
                        targets[rec.id] = cachedChannels[rec.id] ?: rec
                    }
                }
            }
        }
        for ((id, ch) in targets) {
            syncChannelAccess(id, ch)
        }
    }

    private suspend fun syncChannelAccess(id: String, fallback: ChannelRecord) = channelWrites.withLock(id) {
        val channel = cachedChannels[id] ?: fallback
        val effectiveProject = channel.project.ifBlank { channel.id }
        val (isPrivProject, projectAllowed) = resolveProjectAccess(effectiveProject)
        val publicVisible = channel.kind == "channel" && channel.public && !isPrivProject
        val prevExtras = channelExtras[id]
        val resolvedMembers = when {
            channel.kind != "channel" || !channel.public -> channel.owners.distinct()
            isPrivProject -> (channel.owners + projectAllowed).distinct()
            effectiveProject.isNotBlank() -> emptyList()
            else -> prevExtras?.members.orEmpty()
        }
        val extras = prevExtras?.copy(members = resolvedMembers)
            ?: ChannelExtras(members = resolvedMembers, wakeOn = "mentions")
        channelExtras[id] = extras

        val fields = buildJsonObject {
            put("members", JsonArray(resolvedMembers.map(::JsonPrimitive)))
            put("public_visible", publicVisible)
            put("private_project", isPrivProject)
        }
        fs.patchDocument(
            path = "channels/$id",
            fields = fields,
            updateMask = listOf("members", "public_visible", "private_project"),
        )
        val now = nowMillis()
        cachedChannels[id] = channel
        channelCachedAt[id] = now
        channelLastWrittenAt[id] = now
    }

    override suspend fun saveChannel(channel: ChannelRecord) = channelWrites.withLock(channel.id) {
        val (isPrivProject, projectAllowed) = resolveProjectAccess(channel.project)
        val publicVisible = channel.kind == "channel" && channel.public && !isPrivProject
        val existingChunks = channelChunks.putIfAbsent(channel.id, emptyList())
        val prevExtras = channelExtras[channel.id]
        val resolvedMembers = when {
            channel.kind != "channel" || !channel.public -> channel.owners.distinct()
            isPrivProject -> (channel.owners + projectAllowed).distinct()
            channel.project.isNotBlank() -> emptyList()
            else -> prevExtras?.members.orEmpty()
        }
        val extras = prevExtras?.copy(members = resolvedMembers, coordinators = channel.coordinators)
            ?: ChannelExtras(members = resolvedMembers, coordinators = channel.coordinators, wakeOn = "mentions")
        channelExtras[channel.id] = extras

        val fields = buildJsonObject {
            put("kind", channel.kind)
            put("name", channel.name)
            put("project", channel.project)
            put("topic", channel.topic)
            put("members", JsonArray(extras.members.map(::JsonPrimitive)))
            put("owners", JsonArray(channel.owners.map(::JsonPrimitive)))
            put("pins", JsonArray(channel.pins.map(::JsonPrimitive)))
            put("seq", channel.headSeq)
            put("chunks", encodeChunks(existingChunks))
            put("created_by", extras.createdBy)
            put("created_at", extras.createdAt)
            put("wake_on", extras.wakeOn.ifBlank { "mentions" })
            put("coordinators", JsonArray(channel.coordinators.map(::JsonPrimitive)))
            put("public", channel.public)
            put("archived", channel.archived)
            put("public_visible", publicVisible)
            put("private_project", isPrivProject)
        }
        fs.patchDocument("channels/${channel.id}", fields)
        val now = nowMillis()
        channelHeadSeqs.update(channel.id) { maxOf(it ?: 0L, channel.headSeq) }
        cachedChannels[channel.id] = channel
        channelCachedAt[channel.id] = now
        channelLastWrittenAt[channel.id] = now
    }

    override suspend fun deleteChannel(id: String): Boolean = channelWrites.withLock(id) {
        val chunkDocs = runCatching { fs.listDocuments("channels/$id/chunks") }.getOrDefault(emptyList())
        for (doc in chunkDocs) {
            runCatching { fs.deleteDocument("channels/$id/chunks/${doc.id}") }
        }
        val deleted = fs.deleteDocument("channels/$id")
        evictChannel(id)
        channelLastWrittenAt.remove(id)
        deleted
    }

    override suspend fun listMessages(channelId: String): List<ChatMessageDto> {
        ensureChannelMetaLoaded(channelId)
        val chunks = channelChunks[channelId].orEmpty()
        val chunkNums = if (chunks.isEmpty()) {
            listOf(0)
        } else {
            chunks.sortedBy { it.n }.takeLast(2).map { it.n }
        }
        val bySeq = linkedMapOf<Long, ChatMessageDto>()
        for (n in chunkNums) {
            val doc = fs.getDocument(chunkPath(channelId, n)) ?: continue
            for (msg in decodeChunkMessages(doc.fields)) {
                bySeq[msg.seq] = msg
            }
        }
        return bySeq.values.sortedBy { it.seq }
    }

    override suspend fun saveMessage(channelId: String, message: ChatMessageDto) =
        channelWrites.withLock(channelId) { saveMessageLocked(channelId, message) }

    override suspend fun appendMessage(channelId: String, make: (seq: Long) -> ChatMessageDto): ChatMessageDto =
        channelWrites.withLock(channelId) {
            ensureChannelMetaLoaded(channelId)
            val chunks = channelChunks[channelId].orEmpty().sortedBy { it.n }.toMutableList()
            val newestN = chunks.lastOrNull()?.n ?: 0
            val stored = fs.getDocument(chunkPath(channelId, newestN))?.let { decodeChunkMessages(it.fields) }.orEmpty()
            // The stored messages count too: the head may be behind them.
            val head = maxOf(
                channelHeadSeqs[channelId] ?: 0L,
                cachedChannels[channelId]?.headSeq ?: 0L,
                stored.maxOfOrNull { it.seq } ?: 0L,
            )
            val message = make(head + 1L)
            appendMessageToChunk(channelId, chunks, newestN, stored.toMutableList(), message)
            message
        }

    private suspend fun saveMessageLocked(channelId: String, message: ChatMessageDto) {
        ensureChannelMetaLoaded(channelId)
        val chunks = channelChunks[channelId].orEmpty().sortedBy { it.n }.toMutableList()

        // 1. Check if updating an existing message in place (edit / delete / reaction).
        if (chunks.isNotEmpty()) {
            val locatedN = locateChunkForSeq(chunks, message.seq)
            val searchOrder = buildList {
                if (locatedN != null) add(locatedN)
                for (c in chunks.asReversed()) {
                    if (c.n != locatedN) add(c.n)
                }
            }
            for ((idx, candidateN) in searchOrder.withIndex()) {
                val doc = fs.getDocument(chunkPath(channelId, candidateN))
                val existingMsgs = doc?.let { decodeChunkMessages(it.fields).toMutableList() } ?: mutableListOf()
                val msgIdx = existingMsgs.indexOfFirst { it.seq == message.seq }
                if (msgIdx >= 0) {
                    existingMsgs[msgIdx] = message
                    upsertChunkMeta(chunks, candidateN, existingMsgs)
                    writeChunkAndHead(channelId, candidateN, existingMsgs, message, chunks)
                    return
                }
                // If this is the newest chunk and seq is strictly greater than its max seq, it's a new append.
                val newestN = chunks.last().n
                if (candidateN == newestN) {
                    val maxInNewest = existingMsgs.maxOfOrNull { it.seq } ?: 0L
                    if (message.seq > maxInNewest) {
                        appendMessageToChunk(channelId, chunks, newestN, existingMsgs, message)
                        return
                    }
                }
                // Stop scanning older chunks if we already checked a chunk whose first_seq <= message.seq.
                val minInChunk = existingMsgs.firstOrNull()?.seq
                if (idx == 0 && minInChunk != null && message.seq >= minInChunk) {
                    break
                }
            }
        }

        // 2. Append to newest chunk (or chunk 0 if channel has no chunks yet), rolling over at chunkMaxMessages.
        val newestN = chunks.lastOrNull()?.n ?: 0
        val newestDoc = fs.getDocument(chunkPath(channelId, newestN))
        val newestMsgs = newestDoc?.let { decodeChunkMessages(it.fields).toMutableList() } ?: mutableListOf()
        val existingIdx = newestMsgs.indexOfFirst { it.seq == message.seq }
        if (existingIdx >= 0) {
            newestMsgs[existingIdx] = message
            upsertChunkMeta(chunks, newestN, newestMsgs)
            writeChunkAndHead(channelId, newestN, newestMsgs, message, chunks)
            return
        }
        appendMessageToChunk(channelId, chunks, newestN, newestMsgs, message)
    }

    override suspend fun getCursor(channelId: String, actorId: String): ReadCursorRecord {
        val state = loadActorChatState(actorId)
        val obj = state[channelId] ?: return ReadCursorRecord()
        return ReadCursorRecord(
            lastReadSeq = obj["last_read_seq"]?.jsonPrimitive?.longOrNull ?: 0L,
            muted = obj["muted"]?.jsonPrimitive?.booleanOrNull ?: false,
            starred = obj["starred"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    override suspend fun saveCursor(channelId: String, actorId: String, cursor: ReadCursorRecord) = cursorWrites.withLock(actorId) {
        val prev = loadActorChatState(actorId)[channelId]
        val prevReadSeq = prev?.get("last_read_seq")?.jsonPrimitive?.longOrNull ?: 0L
        val prevMentions = prev?.get("mentions")?.jsonPrimitive?.intOrNull ?: 0
        val nextMentions = if (cursor.lastReadSeq > prevReadSeq) 0 else prevMentions
        val updatedEntry = buildJsonObject {
            put("last_read_seq", cursor.lastReadSeq)
            put("muted", cursor.muted)
            put("starred", cursor.starred)
            put("mentions", nextMentions)
        }
        val state = cachedChatStates.update(actorId) { it.orEmpty() + (channelId to updatedEntry) }.orEmpty()
        val channelsObj = JsonObject(state)
        fs.patchDocument(
            path = "chat_state/$actorId",
            fields = buildJsonObject { put("channels", channelsObj) },
            updateMask = listOf("channels"),
        )
        Unit
    }

    override suspend fun deleteActorCursors(actorId: String): Boolean = cursorWrites.withLock(actorId) {
        cachedChatStates.remove(actorId)
        fs.deleteDocument("chat_state/$actorId")
    }

    private suspend fun loadActorChatState(actorId: String): Map<String, JsonObject> {
        cachedChatStates[actorId]?.let { return it }
        val doc = fs.getDocument("chat_state/$actorId")
        val map = linkedMapOf<String, JsonObject>()
        val rawChannels = doc?.fields?.get("channels")
        if (rawChannels is JsonObject) {
            for ((chId, el) in rawChannels) {
                if (el is JsonObject) {
                    map[chId] = el
                }
            }
        }
        // Someone else may have loaded and changed it meanwhile: theirs is newer.
        return cachedChatStates.putIfAbsent(actorId, map)
    }

    private suspend fun ensureChannelMetaLoaded(channelId: String) {
        if (channelId in channelChunks) return
        val doc = fs.getDocument("channels/$channelId") ?: return
        decodeAndCacheChannelDoc(doc)
    }

    /** Decodes [doc] into cache; when [overwrite] is false, keeps any newer local entry already cached. */
    private fun decodeAndCacheChannelDoc(
        doc: FirestoreDocument,
        overwrite: Boolean = false,
        cachedAt: Long = nowMillis(),
    ): ChannelRecord {
        val f = doc.fields
        val kind = f["kind"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "channel" }
        val owners = stringList(f["owners"])
        val members = stringList(f["members"])
        val coordinators = stringList(f["coordinators"])
        val headSeq = f["seq"]?.jsonPrimitive?.longOrNull
            ?: f["head_seq"]?.jsonPrimitive?.longOrNull
            ?: 0L
        val chunks = parseChunks(f["chunks"])
        if (overwrite) {
            channelChunks[doc.id] = chunks
        } else {
            channelChunks.putIfAbsent(doc.id, chunks)
        }
        val effectiveHead = channelHeadSeqs.update(doc.id) { maxOf(it ?: 0L, headSeq) } ?: headSeq
        val extras = ChannelExtras(
            members = members,
            coordinators = coordinators,
            createdBy = f["created_by"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            createdAt = normalizeTimestamp(f["created_at"]?.jsonPrimitive?.contentOrNull.orEmpty()),
            wakeOn = f["wake_on"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
        if (overwrite) {
            channelExtras[doc.id] = extras
        } else {
            channelExtras.putIfAbsent(doc.id, extras)
        }
        val rec = ChannelRecord(
            id = doc.id,
            name = f["name"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { doc.id },
            kind = kind,
            project = f["project"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            topic = f["topic"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            owners = owners,
            coordinators = coordinators,
            headSeq = effectiveHead,
            pins = longList(f["pins"]),
            public = f["public"]?.jsonPrimitive?.booleanOrNull ?: (kind == "channel"),
            archived = f["archived"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
        channelCachedAt[doc.id] = cachedAt
        return if (overwrite) {
            cachedChannels[doc.id] = rec
            rec
        } else {
            cachedChannels.putIfAbsent(doc.id, rec)
        }
    }

    private suspend fun appendMessageToChunk(
        channelId: String,
        chunks: MutableList<ChunkMeta>,
        newestN: Int,
        newestMsgs: MutableList<ChatMessageDto>,
        message: ChatMessageDto,
    ) {
        val targetN: Int
        val targetMsgs: List<ChatMessageDto>
        if (newestMsgs.size >= chunkMaxMessages) {
            targetN = newestN + 1
            targetMsgs = listOf(message)
        } else {
            targetN = newestN
            newestMsgs.add(message)
            newestMsgs.sortBy { it.seq }
            targetMsgs = newestMsgs
        }
        upsertChunkMeta(chunks, targetN, targetMsgs)
        writeChunkAndHead(channelId, targetN, targetMsgs, message, chunks)
    }

    /**
     * Writes a chunk and the channel's head in one step. Written one after the other, a failure in between
     * left a stored message that the head did not count, and the next message took its number.
     */
    private suspend fun writeChunkAndHead(
        channelId: String,
        chunkN: Int,
        msgs: List<ChatMessageDto>,
        message: ChatMessageDto,
        chunks: List<ChunkMeta>,
    ) {
        val sorted = msgs.sortedBy { it.seq }
        val lastSeq = sorted.lastOrNull()?.seq ?: 0L
        val chunk = buildJsonObject {
            put("n", chunkN)
            put("first_seq", sorted.firstOrNull()?.seq ?: 0L)
            put("last_seq", lastSeq)
            put("count", sorted.size)
            put("msgs", buildJsonArray { sorted.forEach { add(encodeMessage(it)) } })
            put("updated_at", normalizeTimestamp(message.at))
        }
        val head = maxOf(channelHeadSeqs[channelId] ?: 0L, cachedChannels[channelId]?.headSeq ?: 0L, lastSeq)
        val channel = buildJsonObject {
            put("seq", head)
            put("chunks", encodeChunks(chunks))
        }
        fs.commit(
            listOf(
                FirestoreClient.Write(chunkPath(channelId, chunkN), chunk),
                FirestoreClient.Write("channels/$channelId", channel, updateMask = listOf("seq", "chunks")),
            ),
        )
        channelHeadSeqs.update(channelId) { maxOf(it ?: 0L, head) }
        channelChunks[channelId] = chunks.toList()
        cachedChannels.update(channelId) { it?.copy(headSeq = maxOf(it.headSeq, head)) }
    }

    private fun locateChunkForSeq(chunks: List<ChunkMeta>, seq: Long): Int? {
        if (chunks.isEmpty()) return null
        val withFirstSeq = chunks.filter { it.firstSeq > 0L }
        if (withFirstSeq.size == chunks.size) {
            val match = chunks.lastOrNull { it.firstSeq <= seq }
            return match?.n ?: chunks.first().n
        }
        return chunks.last().n
    }

    private fun upsertChunkMeta(chunks: MutableList<ChunkMeta>, n: Int, msgs: List<ChatMessageDto>) {
        val meta = ChunkMeta(
            n = n,
            firstSeq = msgs.minOfOrNull { it.seq } ?: 0L,
            count = msgs.size,
        )
        val idx = chunks.indexOfFirst { it.n == n }
        if (idx >= 0) chunks[idx] = meta else chunks.add(meta)
        chunks.sortBy { it.n }
    }

    companion object {
        const val DEFAULT_CHUNK_MAX_MESSAGES = 200
        const val DEFAULT_CHANNEL_CACHE_TTL_MS = 15_000L

        fun chunkDocId(n: Int): String = n.toString().padStart(6, '0')

        private fun chunkPath(channelId: String, n: Int): String =
            "channels/$channelId/chunks/${chunkDocId(n)}"

        private fun stringList(el: JsonElement?): List<String> =
            (el as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()

        private fun longList(el: JsonElement?): List<Long> =
            (el as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.longOrNull } ?: emptyList()

        private fun parseChunks(el: JsonElement?): List<ChunkMeta> {
            val arr = el as? JsonArray ?: return emptyList()
            return arr.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val n = obj["n"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                ChunkMeta(
                    n = n,
                    firstSeq = obj["first_seq"]?.jsonPrimitive?.longOrNull ?: 0L,
                    count = obj["count"]?.jsonPrimitive?.intOrNull ?: 0,
                )
            }.sortedBy { it.n }
        }

        private fun encodeChunks(chunks: List<ChunkMeta>): JsonArray = buildJsonArray {
            for (c in chunks.sortedBy { it.n }) {
                add(buildJsonObject {
                    put("n", c.n)
                    put("first_seq", c.firstSeq)
                    put("count", c.count)
                })
            }
        }

        private fun decodeChunkMessages(fields: JsonObject): List<ChatMessageDto> {
            val arr = fields["msgs"] as? JsonArray ?: return emptyList()
            return arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                decodeMessage(obj)
            }
        }

        internal fun encodeMessage(message: ChatMessageDto): JsonObject = buildJsonObject {
            put("seq", message.seq)
            put("author", message.author)
            put("kind", message.kind)
            put("text", message.text)
            put("at", message.at)
            put("mentions", JsonArray(message.mentions.map(::JsonPrimitive)))
            put("thread_of", message.threadOf)
            put("also_channel", message.alsoChannel)
            put("in_channel", message.threadOf == 0L || message.alsoChannel)
            put("reply_count", message.replyCount)
            if (message.lastReplyAt != null) {
                put("last_reply_at", message.lastReplyAt)
            }
            put("last_reply_seq", message.lastReplySeq)
            put("reactions", buildJsonObject {
                for ((emoji, users) in message.reactions) {
                    put(emoji, JsonArray(users.map(::JsonPrimitive)))
                }
            })
            if (message.editedAt != null) {
                put("edited_at", message.editedAt)
            }
            put("deleted", message.deleted)
            message.subscription?.let {
                put("subscription", CoreJson.encodeToJsonElement(SubscriptionPostDto.serializer(), it))
            }
        }

        internal fun decodeMessage(obj: JsonObject): ChatMessageDto? {
            val seq = obj["seq"]?.jsonPrimitive?.longOrNull ?: return null
            val reactionsObj = obj["reactions"] as? JsonObject
            val reactions = if (reactionsObj != null) {
                buildMap<String, List<String>> {
                    for ((emoji, usersEl) in reactionsObj) {
                        val users = stringList(usersEl)
                        if (users.isNotEmpty()) put(emoji, users)
                    }
                }
            } else {
                emptyMap()
            }
            val editedAt = obj["edited_at"]?.let { el ->
                if (el is JsonNull) null else (el as? JsonPrimitive)?.contentOrNull?.let(::normalizeTimestamp)?.takeIf { it.isNotBlank() }
            }
            val lastReplyAt = obj["last_reply_at"]?.let { el ->
                if (el is JsonNull) null else (el as? JsonPrimitive)?.contentOrNull?.let(::normalizeTimestamp)?.takeIf { it.isNotBlank() }
            }
            return ChatMessageDto(
                seq = seq,
                author = obj["author"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                kind = obj["kind"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "member" },
                text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                mentions = stringList(obj["mentions"]),
                threadOf = obj["thread_of"]?.jsonPrimitive?.longOrNull ?: 0L,
                alsoChannel = obj["also_channel"]?.jsonPrimitive?.booleanOrNull ?: false,
                replyCount = obj["reply_count"]?.jsonPrimitive?.intOrNull ?: 0,
                lastReplyAt = lastReplyAt,
                lastReplySeq = obj["last_reply_seq"]?.jsonPrimitive?.longOrNull ?: 0L,
                reactions = reactions,
                editedAt = editedAt,
                deleted = obj["deleted"]?.jsonPrimitive?.booleanOrNull ?: false,
                at = normalizeTimestamp(obj["at"]?.jsonPrimitive?.contentOrNull.orEmpty()),
                subscription = (obj["subscription"] as? JsonObject)?.let {
                    runCatching { CoreJson.decodeFromJsonElement(SubscriptionPostDto.serializer(), it) }.getOrNull()
                },
            )
        }
    }
}
