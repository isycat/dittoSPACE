package space.ditto.server.core.subscriptions

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import space.ditto.server.core.CoreJson
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes

/** A package a source has sent an event for. [recent] holds the versions seen last, newest first. */
@Serializable
data class SeenPackage(
    val id: String,
    val release: String = "",
    val snapshot: String = "",
    val recent: List<String> = emptyList(),
)

/** Something outside dittoSPACE that sends events, such as a package repository. The secret itself is never stored. */
@Serializable
data class SourceRecord(
    val name: String,
    val description: String = "",
    @SerialName("secret_hash") val secretHash: String = "",
    @SerialName("created_by") val createdBy: String = "",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("last_event_at") val lastEventAt: String = "",
    /** The server's configuration sets this source and its secret, so neither can be changed in the app. */
    val configured: Boolean = false,
    /** The one that had an event last comes first. */
    val packages: List<SeenPackage> = emptyList(),
)

@Serializable
data class SubscriptionRecord(
    val source: String,
    @SerialName("package") val packageId: String,
    val snapshots: Boolean = false,
    /** `owners`, `all` or a member id; empty mentions nobody. */
    val mention: String = "",
    val by: String = "",
    @SerialName("by_role") val byRole: String = "",
    val at: String = "",
)

@Serializable
data class ChannelSubscriptions(
    val channel: String,
    val list: List<SubscriptionRecord> = emptyList(),
)

@Serializable
data class SubscriptionData(
    val sources: List<SourceRecord> = emptyList(),
    val channels: List<ChannelSubscriptions> = emptyList(),
)

/** Keeps sources and subscriptions. [SubscriptionService] reads everything once and is the only writer. */
interface SubscriptionStore {
    suspend fun load(): SubscriptionData
    suspend fun saveSource(source: SourceRecord)
    suspend fun deleteSource(name: String)

    /** An empty list removes the channel's entry. */
    suspend fun saveChannel(channel: ChannelSubscriptions)
}

open class InMemorySubscriptionStore : SubscriptionStore {
    private val mutex = Mutex()
    private var data = SubscriptionData()

    override suspend fun load(): SubscriptionData = mutex.withLock { data }

    override suspend fun saveSource(source: SourceRecord) = change { d ->
        d.copy(sources = d.sources.filter { it.name != source.name } + source)
    }

    override suspend fun deleteSource(name: String) = change { d ->
        d.copy(sources = d.sources.filter { it.name != name })
    }

    override suspend fun saveChannel(channel: ChannelSubscriptions) = change { d ->
        val others = d.channels.filter { it.channel != channel.channel }
        d.copy(channels = if (channel.list.isEmpty()) others else others + channel)
    }

    private suspend fun change(edit: (SubscriptionData) -> SubscriptionData) = mutex.withLock {
        val next = edit(data)
        persist(next)
        data = next
    }

    protected open fun persist(data: SubscriptionData) = Unit

    protected suspend fun restore(from: SubscriptionData) = mutex.withLock { data = from }
}

/** Kept in `<vaultDir>/.dittospace-local/subscriptions.json`. */
class LocalVaultSubscriptionStore(vaultDir: String) : InMemorySubscriptionStore() {
    private val file = "${vaultDir.trimEnd('/', '\\')}/.dittospace-local/subscriptions.json"

    override suspend fun load(): SubscriptionData {
        readFileBytes(file)?.decodeToString()?.takeIf { it.isNotBlank() }?.let {
            restore(CoreJson.decodeFromString<SubscriptionData>(it))
        }
        return super.load()
    }

    override fun persist(data: SubscriptionData) {
        check(writeFileBytes(file, CoreJson.encodeToString(data).encodeToByteArray())) { "could not write $file" }
    }
}

/** `event_sources/{name}` and `channel_subscriptions/{channel}`. Clients cannot read either: see `deploy/firestore.rules`. */
class FirestoreSubscriptionStore(private val fs: FirestoreClient) : SubscriptionStore {
    override suspend fun load(): SubscriptionData = SubscriptionData(
        sources = fs.listDocuments(SOURCES).map { CoreJson.decodeFromJsonElement(SourceRecord.serializer(), it.fields) },
        channels = fs.listDocuments(CHANNELS).map { CoreJson.decodeFromJsonElement(ChannelSubscriptions.serializer(), it.fields) },
    )

    override suspend fun saveSource(source: SourceRecord) {
        fs.patchDocument("$SOURCES/${source.name}", CoreJson.encodeToJsonElement(SourceRecord.serializer(), source).jsonObject)
    }

    override suspend fun deleteSource(name: String) {
        fs.deleteDocument("$SOURCES/$name")
    }

    override suspend fun saveChannel(channel: ChannelSubscriptions) {
        val path = "$CHANNELS/${channel.channel}"
        if (channel.list.isEmpty()) {
            fs.deleteDocument(path)
        } else {
            fs.patchDocument(path, CoreJson.encodeToJsonElement(ChannelSubscriptions.serializer(), channel).jsonObject)
        }
    }

    private companion object {
        const val SOURCES = "event_sources"
        const val CHANNELS = "channel_subscriptions"
    }
}
