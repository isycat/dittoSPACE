package space.ditto.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Pure core domain DTOs shared between the Kotlin/Native backend and the
 * Compose HTML frontend. Strictly zero AI / coordinator / wake concepts here.
 */

@Serializable
data class ProjectDto(
    val id: String,
    val key: String,
    val name: String,
    val repos: List<String> = emptyList(),
    val shared: Boolean = false,
    val icon: String = "",
    @SerialName("icon_image") val iconImage: String = "",
    @SerialName("icon_url") val iconUrl: String = "",
    @SerialName("icon_emoji") val iconEmoji: String = "",
    val private: Boolean = false,
    /** Project lifecycle status: presets (planning, active, paused, done, archived, cancelled) or any custom value (e.g. Idea, Parked, Retired). */
    val status: String = "active",
    /** Optional per-project custom metadata/links (e.g. `azure_devops: https://...`) surfaced as user-togglable columns on Overview. */
    @SerialName("custom_fields") val customFields: Map<String, String> = emptyMap(),
)

@Serializable
data class ChatChannelDto(
    val id: String,
    val kind: String, // channel | dm | group_dm
    val name: String,
    val topic: String = "",
    val project: String = "",
    val members: List<String> = emptyList(),
    val owners: List<String> = emptyList(),
    val pins: List<Long> = emptyList(),
    val seq: Long = 0,
    @SerialName("last_read_seq") val lastReadSeq: Long = 0,
    val unread: Long = 0,
    @SerialName("unread_mentions") val unreadMentions: Int = 0,
    @SerialName("created_by") val createdBy: String = "",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("last_at") val lastAt: String = "",
    @SerialName("can_post") val canPost: Boolean = true,
)

@Serializable
data class ChatMessageDto(
    val seq: Long,
    val author: String,
    val kind: String, // member | coordinator | system
    val text: String = "",
    val mentions: List<String> = emptyList(),
    @SerialName("thread_of") val threadOf: Long = 0,
    @SerialName("also_channel") val alsoChannel: Boolean = false,
    @SerialName("reply_count") val replyCount: Int = 0,
    @SerialName("last_reply_at") val lastReplyAt: String? = null,
    @SerialName("last_reply_seq") val lastReplySeq: Long = 0,
    val reactions: Map<String, List<String>> = emptyMap(),
    @SerialName("edited_at") val editedAt: String? = null,
    val deleted: Boolean = false,
    val at: String = "",
)

@Serializable
data class HealthDto(
    val status: String = "ok",
    val engine: String = "kotlin-native",
    val version: String = "",
    val plugins: List<String> = emptyList(),
)
