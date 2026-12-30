package space.ditto.core

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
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
    /** Branches of [repos] whose failed builds are posted in the project's channel. The default branch always counts as one. */
    @SerialName("tracked_branches") val trackedBranches: List<String> = emptyList(),
    /** Tags whose failed builds are posted too. `*` stands for any text, as in `v*`. */
    @SerialName("tracked_tags") val trackedTags: List<String> = emptyList(),
    /** Merging a pull request into a tracked branch marks the items it closes as done. */
    @SerialName("pr_merge_closes") val prMergeCloses: Boolean = false,
    val shared: Boolean = false,
    val icon: String = "",
    @SerialName("icon_image") val iconImage: String = "",
    @SerialName("icon_url") val iconUrl: String = "",
    @SerialName("icon_emoji") val iconEmoji: String = "",
    /** A logo without a background, for the public site: the path of a png, webp or svg file in the data repo, as in `config/logos/web.svg`. */
    val logo: String = "",
    val private: Boolean = false,
    /** Shown on the public site, to anybody without signing in. A private or deleted project never is, whatever this says. */
    @SerialName("public_site") val publicSite: Boolean = false,
    /** Project lifecycle status: presets (planning, active, paused, done, archived, cancelled) or any custom value (e.g. Idea, Parked, Retired). */
    val status: String = "active",
    /** Optional per-project custom metadata/links (e.g. `azure_devops: https://...`) surfaced as user-togglable columns on Overview. */
    @SerialName("custom_fields") val customFields: Map<String, String> = emptyMap(),
    /** Optional short project description. */
    val description: String = "",
    /** Optional project-level tags for categorizing and filtering projects. */
    val tags: List<String> = emptyList(),
    /** Whether the Roadmap view and roadmap fields are enabled for this project (default true). */
    @SerialName("roadmap_enabled") val roadmapEnabled: Boolean = true,
    /** When and by whom the project was deleted, both empty while it is there. Everything in it is kept, so it can be restored. */
    @SerialName("deleted_at") val deletedAt: String = "",
    @SerialName("deleted_by") val deletedBy: String = "",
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

/**
 * What an "app" or "system" chat message about a subscription says, for clients that lay it out.
 * The message's text says the same in plain words.
 */
@Serializable
data class SubscriptionPostDto(
    val event: String, // release | subscribed | unsubscribed
    val source: String,
    @SerialName("package") val packageId: String,
    val version: String = "",
    val previous: String = "",
    val link: String = "",
    val snapshots: Boolean = false,
    /** `owners`, `all` or a member id; empty mentions nobody. */
    val mention: String = "",
    /** Name of the person who changed the subscription. */
    val by: String = "",
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ChatMessageDto(
    val seq: Long,
    val author: String,
    val kind: String, // member | coordinator | system | app (the author is a source, not a member)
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
    @EncodeDefault(EncodeDefault.Mode.NEVER) val subscription: SubscriptionPostDto? = null,
)

@Serializable
data class HealthDto(
    val status: String = "ok",
    val engine: String = "kotlin-native",
    val version: String = "",
    val plugins: List<String> = emptyList(),
)
