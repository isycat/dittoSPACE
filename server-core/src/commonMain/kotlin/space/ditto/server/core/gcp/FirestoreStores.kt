package space.ditto.server.core.gcp

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import space.ditto.core.ChatMessageDto
import space.ditto.server.core.CoreJson
import space.ditto.server.core.chat.ChannelRecord
import space.ditto.server.core.chat.ChatStore
import space.ditto.server.core.chat.ReadCursorRecord
import space.ditto.server.core.profile.MemberProfile
import space.ditto.server.core.profile.ProfileStore

/**
 * Firestore-backed [ProfileStore] reading/writing `profiles/{memberId}`.
 */
class FirestoreProfileStore(
    private val fs: FirestoreClient,
) : ProfileStore {
    override suspend fun getProfile(memberId: String): MemberProfile {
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
        fs.patchDocument("profiles/$memberId", fields)
    }
}

/**
 * Firestore-backed [ChatStore] with write-through in-memory channel cache
 * (keeping Firestore read costs minimal, matching our Go cost-reduction work).
 */
class FirestoreChatStore(
    private val fs: FirestoreClient,
) : ChatStore {
    private var cachedChannels: MutableMap<String, ChannelRecord>? = null

    override suspend fun listChannels(): List<ChannelRecord> {
        cachedChannels?.let { return it.values.toList() }
        val docs = fs.listDocuments("chat_channels")
        val map = linkedMapOf<String, ChannelRecord>()
        for (doc in docs) {
            val f = doc.fields
            val rec = ChannelRecord(
                id = doc.id,
                name = f["name"]?.jsonPrimitive?.content.orEmpty().ifBlank { doc.id },
                kind = f["kind"]?.jsonPrimitive?.content.orEmpty().ifBlank { "channel" },
                project = f["project"]?.jsonPrimitive?.content.orEmpty(),
                topic = f["topic"]?.jsonPrimitive?.content.orEmpty(),
                owners = f["owners"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList(),
                headSeq = f["head_seq"]?.jsonPrimitive?.longOrNull ?: 0L,
                pins = f["pins"]?.jsonArray?.mapNotNull { it.jsonPrimitive.longOrNull } ?: emptyList(),
            )
            map[rec.id] = rec
        }
        cachedChannels = map
        return map.values.toList()
    }

    override suspend fun getChannel(id: String): ChannelRecord? {
        cachedChannels?.get(id)?.let { return it }
        return listChannels().firstOrNull { it.id == id }
    }

    override suspend fun saveChannel(channel: ChannelRecord) {
        val fields = buildJsonObject {
            put("name", channel.name)
            put("kind", channel.kind)
            put("project", channel.project)
            put("topic", channel.topic)
            put("owners", JsonArray(channel.owners.map(::JsonPrimitive)))
            put("head_seq", channel.headSeq)
            put("pins", JsonArray(channel.pins.map(::JsonPrimitive)))
        }
        fs.patchDocument("chat_channels/${channel.id}", fields)
        cachedChannels?.put(channel.id, channel)
    }

    override suspend fun listMessages(channelId: String): List<ChatMessageDto> {
        val docs = fs.listDocuments("chat_channels/$channelId/messages")
        return docs.mapNotNull { doc ->
            val raw = doc.fields["json"]?.jsonPrimitive?.content
            if (!raw.isNullOrBlank()) {
                runCatching { CoreJson.decodeFromString<ChatMessageDto>(raw) }.getOrNull()
            } else {
                val f = doc.fields
                val seq = f["seq"]?.jsonPrimitive?.longOrNull ?: doc.id.toLongOrNull() ?: return@mapNotNull null
                ChatMessageDto(
                    seq = seq,
                    author = f["author"]?.jsonPrimitive?.content.orEmpty(),
                    kind = f["kind"]?.jsonPrimitive?.content.orEmpty().ifBlank { "member" },
                    text = f["text"]?.jsonPrimitive?.content.orEmpty(),
                    mentions = f["mentions"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList(),
                    threadOf = f["thread_of"]?.jsonPrimitive?.longOrNull ?: 0L,
                    deleted = f["deleted"]?.jsonPrimitive?.booleanOrNull ?: false,
                    at = f["at"]?.jsonPrimitive?.content.orEmpty(),
                )
            }
        }.sortedBy { it.seq }
    }

    override suspend fun saveMessage(channelId: String, message: ChatMessageDto) {
        val fields = buildJsonObject {
            put("seq", message.seq)
            put("author", message.author)
            put("kind", message.kind)
            put("text", message.text)
            put("mentions", buildJsonArray { message.mentions.forEach { add(JsonPrimitive(it)) } })
            put("thread_of", message.threadOf)
            put("deleted", message.deleted)
            put("at", message.at)
            put("json", CoreJson.encodeToString(message))
        }
        fs.patchDocument("chat_channels/$channelId/messages/${message.seq}", fields)
    }

    override suspend fun getCursor(channelId: String, actorId: String): ReadCursorRecord {
        val doc = fs.getDocument("chat_channels/$channelId/read_cursors/$actorId") ?: return ReadCursorRecord()
        val f = doc.fields
        return ReadCursorRecord(
            lastReadSeq = f["last_read_seq"]?.jsonPrimitive?.longOrNull ?: 0L,
            muted = f["muted"]?.jsonPrimitive?.booleanOrNull ?: false,
            starred = f["starred"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    override suspend fun saveCursor(channelId: String, actorId: String, cursor: ReadCursorRecord) {
        val fields = buildJsonObject {
            put("last_read_seq", cursor.lastReadSeq)
            put("muted", cursor.muted)
            put("starred", cursor.starred)
        }
        fs.patchDocument("chat_channels/$channelId/read_cursors/$actorId", fields)
    }
}
