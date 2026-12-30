package space.ditto.server.core.subscriptions

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import space.ditto.core.SubscriptionCommand
import space.ditto.core.SubscriptionCommands
import space.ditto.core.SubscriptionPostDto
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedMap
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.chat.ChannelRecord
import space.ditto.server.core.chat.ChatException
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.secureRandomBytes
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Who makes a change. [name] is how the channel reads it. */
data class SubscriptionActor(val id: String, val role: String, val name: String = "")

/** What an event did: [posted] is the number of channels that got a post. */
data class EventResult(val duplicate: Boolean, val posted: Int)

/**
 * Sources outside dittoSPACE send an event for each new version of a package, and channels follow packages.
 *
 * An event is untrusted: only a package, a version and an https link are taken from it, each in a strict form.
 */
@OptIn(ExperimentalEncodingApi::class)
class SubscriptionService(
    private val store: SubscriptionStore,
    private val chat: ChatService,
    private val accessControl: AccessControl = AccessControl(),
    private val members: suspend () -> List<Member> = { emptyList() },
    private val nowMillis: () -> Long = ::currentEpochMillis,
    /** Sources the server's configuration sets: name to the hex SHA-256 of the secret. See [parseConfigured]. */
    configured: Map<String, String> = emptyMap(),
) {
    private val configured = configured.mapValues { (_, hex) -> Base64.encode(hex.hexToByteArray()) }

    private val sources = SharedMap<String, SourceRecord>()
    private val channels = SharedMap<String, List<SubscriptionRecord>>()

    /** Times of the events that posted something in the last hour, by source. */
    private val posting = HashMap<String, List<Long>>()
    private val writes = Mutex()

    @Volatile
    private var loaded = false

    init {
        chat.onChannelDeleted { id ->
            change { if (channels[id] != null) keep(id, emptyList()) }
        }
    }

    /** One change at a time. [block] stores first and updates the copy in memory after that. */
    private suspend fun <T> change(block: suspend () -> T): T = writes.withLock {
        loadLocked()
        block()
    }

    private suspend fun loadLocked() {
        if (loaded) return
        val data = store.load()
        val stored = data.sources.associateBy { it.name }.mapValues { (name, source) ->
            // One that left the configuration loses its secret and becomes an ordinary source.
            if (source.configured && name !in configured) source.copy(secretHash = "", configured = false) else source
        }
        sources.replaceAll(
            stored + configured.mapValues { (name, hash) ->
                (stored[name] ?: SourceRecord(name = name)).copy(secretHash = hash, configured = true)
            },
        )
        channels.replaceAll(data.channels.associate { it.channel to it.list })
        loaded = true
    }

    private suspend fun ensureLoaded() {
        if (!loaded) writes.withLock { loadLocked() }
    }

    private suspend fun keep(channel: String, list: List<SubscriptionRecord>) {
        store.saveChannel(ChannelSubscriptions(channel, list))
        if (list.isEmpty()) channels.remove(channel) else channels[channel] = list
    }

    // Sources

    suspend fun listSources(actor: SubscriptionActor): List<SourceRecord> {
        accessControl.require(actor.id, actor.role, Permission.CHANNELS_READ_PUBLIC)
        ensureLoaded()
        return sources.values.sortedBy { it.name }
    }

    suspend fun hasSource(name: String): Boolean {
        ensureLoaded()
        return name in sources
    }

    /** Puts [to] wherever a source or subscription names the member [from]. */
    suspend fun renameMember(from: String, to: String) = change {
        for (source in sources.values) {
            if (source.createdBy != from) continue
            val renamed = source.copy(createdBy = to)
            store.saveSource(renamed)
            sources[source.name] = renamed
        }
        for ((channel, list) in channels.entries) {
            val renamed = list.map {
                it.copy(by = if (it.by == from) to else it.by, mention = if (it.mention == from) to else it.mention)
            }
            if (renamed != list) keep(channel, renamed)
        }
    }

    fun channelsFollowing(source: String): Int = channels.values.count { list -> list.any { it.source == source } }

    /** Returns the new source's secret. It is not stored and cannot be shown again. */
    suspend fun addSource(actor: SubscriptionActor, name: String, description: String): Pair<SourceRecord, String> {
        accessControl.require(actor.id, actor.role, Permission.SOURCES_WRITE)
        val clean = name.trim().lowercase()
        if (!SOURCE_NAME.matches(clean) || SecurityValidators.safePathSegment(clean) == null) {
            throw ChatException("invalid", "A name has up to 64 letters, digits, dots, dashes or underscores, and no spaces")
        }
        // Its posts carry its name, so it must not read like someone else.
        if (clean in GROUPS || members().any { it.id.equals(clean, ignoreCase = true) } || chat.isRobot(clean)) {
            throw ChatException("invalid", "$clean is the name of a member. Pick another one")
        }
        return change {
            if (clean in sources) throw ChatException("invalid", "There is already a source named $clean")
            val secret = newSecret()
            val record = SourceRecord(
                name = clean,
                description = SecurityValidators.safeHeaderValue(description).trim().take(140),
                secretHash = hash(secret),
                createdBy = actor.id,
                createdAt = now(),
            )
            store.saveSource(record)
            sources[clean] = record
            record to secret
        }
    }

    suspend fun renewSecret(actor: SubscriptionActor, name: String): Pair<SourceRecord, String> {
        accessControl.require(actor.id, actor.role, Permission.SOURCES_WRITE)
        return change {
            val secret = newSecret()
            val record = requireOwnSource(name).copy(secretHash = hash(secret))
            store.saveSource(record)
            sources[name] = record
            record to secret
        }
    }

    suspend fun removeSource(actor: SubscriptionActor, name: String) {
        accessControl.require(actor.id, actor.role, Permission.SOURCES_WRITE)
        change {
            requireOwnSource(name)
            for ((channel, list) in channels.entries) {
                if (list.any { it.source == name }) keep(channel, list.filter { it.source != name })
            }
            store.deleteSource(name)
            sources.remove(name)
            posting.remove(name)
        }
    }

    private fun requireOwnSource(name: String): SourceRecord = requireSource(name).also {
        if (it.configured) throw ChatException("invalid", "$name is set in the server's configuration. Change it there")
    }

    private fun requireSource(name: String): SourceRecord =
        sources[name] ?: throw ChatException("not_found", "There is no source named $name")

    // Subscriptions

    suspend fun listSubscriptions(actor: SubscriptionActor, channel: String): List<SubscriptionRecord> {
        accessControl.require(actor.id, actor.role, Permission.CHANNELS_READ_PUBLIC)
        requireChannel(actor, channel)
        ensureLoaded()
        return channels[channel].orEmpty()
    }

    /** [replaces] is the source and package of the subscription this one takes the place of. */
    suspend fun subscribe(
        actor: SubscriptionActor,
        channel: String,
        wanted: SubscriptionCommand.Subscribe,
        replaces: Pair<String, String>? = null,
    ): SubscriptionRecord {
        requireChange(actor, channel)
        if (!SubscriptionCommands.isPackageId(wanted.packageId)) {
            throw ChatException("invalid", "Write the package as group:package")
        }
        val mention = resolveMention(wanted.mention)
        val record = change {
            requireSource(wanted.source)
            val record = SubscriptionRecord(
                source = wanted.source,
                packageId = wanted.packageId,
                snapshots = wanted.snapshots,
                mention = mention,
                by = actor.id,
                byRole = actor.role,
                at = now(),
            )
            val before = channels[channel].orEmpty()
            val old = before.firstOrNull { it.source == record.source && it.packageId == record.packageId }
            if (old != null && old.snapshots == record.snapshots && old.mention == record.mention) return@change null
            val taken = setOfNotNull(replaces, record.source to record.packageId)
            val at = before.indexOfFirst { (it.source to it.packageId) in taken }
            val next = before.filter { (it.source to it.packageId) !in taken }.toMutableList()
            next.add(if (at < 0) next.size else minOf(at, next.size), record)
            if (next.size > MAX_PER_CHANNEL) throw ChatException("invalid", "A channel can follow up to $MAX_PER_CHANNEL packages")
            keep(channel, next)
            record
        } ?: return channels[channel].orEmpty().first { it.source == wanted.source && it.packageId == wanted.packageId }
        val who = actor.name.ifBlank { actor.id }
        chat.postAboutSubscription(
            channelId = channel,
            author = SYSTEM,
            kind = "system",
            text = "$who subscribed this channel to ${record.packageId} from ${record.source}. " +
                (if (record.snapshots) "Snapshots too, " else "Releases only, ") +
                (if (mention.isEmpty()) "nobody is mentioned." else "mentions @$mention."),
            subscription = SubscriptionPostDto(
                event = "subscribed",
                source = record.source,
                packageId = record.packageId,
                snapshots = record.snapshots,
                mention = mention,
                by = who,
            ),
        )
        return record
    }

    /** With an empty [source], the one subscription to [packageId]. */
    suspend fun unsubscribe(actor: SubscriptionActor, channel: String, source: String, packageId: String): SubscriptionRecord {
        requireChange(actor, channel)
        val gone = change {
            val list = channels[channel].orEmpty()
            val hits = list.filter { it.packageId == packageId && (source.isEmpty() || it.source == source) }
            if (hits.isEmpty()) throw ChatException("not_found", "This channel does not follow $packageId")
            if (hits.size > 1) {
                throw ChatException("invalid", "Say which one: ${SubscriptionCommands.UNSUBSCRIBE} source $packageId")
            }
            keep(channel, list - hits.first())
            hits.first()
        }
        val who = actor.name.ifBlank { actor.id }
        chat.postAboutSubscription(
            channelId = channel,
            author = SYSTEM,
            kind = "system",
            text = "$who unsubscribed this channel from ${gone.packageId}.",
            subscription = SubscriptionPostDto("unsubscribed", gone.source, gone.packageId, by = who),
        )
        return gone
    }

    /** Runs [text] if it is a subscription command, and returns what to tell the sender. Null: it is an ordinary message. */
    suspend fun runCommand(actor: SubscriptionActor, channel: String, text: String): String? =
        when (val command = SubscriptionCommands.parse(text)) {
            null -> null
            is SubscriptionCommand.Invalid -> throw ChatException("invalid", command.reason)
            is SubscriptionCommand.Subscribe -> subscribe(actor, channel, command).let { "#$channel follows ${describe(it)}" }
            is SubscriptionCommand.Unsubscribe ->
                unsubscribe(actor, channel, command.source, command.packageId).let { "#$channel no longer follows ${it.packageId}" }
            SubscriptionCommand.Show -> listSubscriptions(actor, channel).let { list ->
                if (list.isEmpty()) "#$channel follows nothing" else "#$channel follows:\n" + list.joinToString("\n", transform = ::describe)
            }
        }

    private fun describe(s: SubscriptionRecord): String =
        "${s.packageId} from ${s.source} snapshots=${s.snapshots} mention=${if (s.mention.isEmpty()) "false" else "@${s.mention}"}"

    private suspend fun requireChannel(actor: SubscriptionActor, id: String): ChannelRecord {
        val channel = chat.getChannel(id) ?: throw ChatException("not_found", "channel $id not found")
        if (!chat.canAccessChannel(channel, actor.id, actor.role)) {
            throw ChatException("forbidden", "cannot access private channel $id")
        }
        if (channel.isDm) throw ChatException("invalid", "Only a channel can follow a package")
        return channel
    }

    private suspend fun requireChange(actor: SubscriptionActor, id: String) {
        val channel = requireChannel(actor, id)
        accessControl.require(actor.id, actor.role, Permission.SUBSCRIPTIONS_MANAGE)
        if (channel.archived) throw ChatException("forbidden", "#$id is archived. Restore it to change what it follows.")
    }

    private suspend fun resolveMention(raw: String): String {
        val wanted = raw.trim().removePrefix("@")
        if (wanted.isEmpty()) return ""
        if (wanted.lowercase() in GROUPS) return wanted.lowercase()
        members().firstOrNull { it.id.equals(wanted, ignoreCase = true) }?.let { return it.id }
        if (chat.isRobot(wanted)) return wanted
        throw ChatException("invalid", "There is no member named $wanted")
    }

    // Events

    /** The source [name] if [secret] is its secret. Tells nothing about which of the two was wrong. */
    suspend fun authenticate(name: String, secret: String): Boolean {
        ensureLoaded()
        val expected = sources[name]?.secretHash.orEmpty()
        val given = hash(secret)
        return SecurityValidators.constantTimeEquals(given, expected.ifEmpty { "-".repeat(given.length) }) && expected.isNotEmpty()
    }

    /** Posts [version] of [packageId] in the channels that follow it, once. */
    suspend fun receive(source: String, packageId: String, version: String, link: String): EventResult {
        if (!SubscriptionCommands.isPackageId(packageId)) throw ChatException("invalid", "package must be group:package")
        if (!VERSION.matches(version)) throw ChatException("invalid", "version must be up to 100 letters, digits, dots, dashes, underscores or pluses")
        val safeLink = if (link.isEmpty()) "" else {
            SecurityValidators.safeUrl(link, allowRelative = false)?.takeIf { it.startsWith("https://") && it.length <= 500 }
                ?: throw ChatException("invalid", "link must be an https address")
        }
        val snapshot = version.endsWith("-SNAPSHOT", ignoreCase = true)
        var previous = ""
        val targets = change {
            val record = requireSource(source)
            val seen = record.packages.firstOrNull { it.id == packageId } ?: SeenPackage(packageId)
            if (version in seen.recent) return@change null
            previous = if (snapshot) seen.snapshot else seen.release
            val targets = channels.entries.mapNotNull { (channel, list) ->
                list.firstOrNull { it.source == source && it.packageId == packageId && (it.snapshots || !snapshot) }?.let { channel to it }
            }
            val hourAgo = nowMillis() - HOUR_MS
            val lately = posting[source].orEmpty().filter { it > hourAgo }
            if (targets.isNotEmpty() && lately.size >= MAX_POSTING_EVENTS_PER_HOUR) {
                throw ChatException("too_many", "$source already had $MAX_POSTING_EVENTS_PER_HOUR versions posted in the last hour")
            }
            val next = seen.copy(
                release = if (snapshot) seen.release else version,
                snapshot = if (snapshot) version else seen.snapshot,
                recent = (listOf(version) + seen.recent).take(MAX_RECENT_VERSIONS),
            )
            val updated = record.copy(
                lastEventAt = now(),
                packages = (listOf(next) + record.packages.filter { it.id != packageId }).take(MAX_PACKAGES),
            )
            store.saveSource(updated)
            sources[source] = updated
            if (targets.isNotEmpty()) posting[source] = lately + nowMillis()
            targets
        } ?: return EventResult(duplicate = true, posted = 0)
        var posted = 0
        for ((channel, subscription) in targets) {
            // An archived channel keeps what it follows, and hears of new versions again once it is restored.
            if (runCatching { chat.getChannel(channel)?.archived }.getOrNull() == true) continue
            // One channel that fails must not keep the version from the others.
            runCatching { postRelease(channel, subscription, version, previous, safeLink) }
                .onSuccess { posted++ }
                .onFailure { println("release post failed: $packageId $version in $channel: ${it.message}") }
        }
        return EventResult(duplicate = false, posted = posted)
    }

    private suspend fun postRelease(channel: String, s: SubscriptionRecord, version: String, previous: String, link: String) {
        val text = buildString {
            if (s.mention.isNotEmpty()) append("@${s.mention} ")
            append("${s.packageId} $version is out")
            if (previous.isNotEmpty()) append(" (before: $previous)")
            if (link.isNotEmpty()) append("\n$link")
        }
        // A subscription reaches robots only when the person who made it may talk to them.
        val role = members().firstOrNull { it.id == s.by }?.role ?: ChatService.ROBOT_ROLE.takeIf { it == s.byRole } ?: "default"
        val listenerRole = if (accessControl.can(s.by, role, Permission.ROBOTS_TALK)) ChatService.SOURCE_ROLE else "default"
        chat.postAboutSubscription(
            channelId = channel,
            author = s.source,
            kind = "app",
            text = text,
            subscription = SubscriptionPostDto(
                event = "release",
                source = s.source,
                packageId = s.packageId,
                version = version,
                previous = previous,
                link = link,
                mention = s.mention,
            ),
            mentions = listOf(s.mention).filter { it.isNotEmpty() },
            listenerRole = listenerRole,
        )
    }

    private fun now(): String = formatEpochMillisIso(nowMillis())

    private fun newSecret(): String = Base64.UrlSafe.encode(secureRandomBytes(32)).trimEnd('=')

    /** The secret is 32 random bytes, so a plain SHA-256 is enough to keep it unreadable. */
    private fun hash(secret: String): String = Base64.encode(Rs256Verifier.sha256(secret.encodeToByteArray()))

    companion object {
        const val SYSTEM = "system"
        const val MAX_PER_CHANNEL = 100
        const val MAX_PACKAGES = 1000
        const val MAX_RECENT_VERSIONS = 10
        const val MAX_POSTING_EVENTS_PER_HOUR = 60
        private const val HOUR_MS = 3_600_000L
        private val GROUPS = setOf("owners", "all", SYSTEM)
        private val SOURCE_NAME = Regex("[a-z0-9][a-z0-9._-]{0,63}")
        private val VERSION = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,99}")
        private val SHA256_HEX = Regex("[0-9a-f]{64}")

        /** Reads `name=<hex SHA-256 of its secret>`, separated by `;`. An entry that isn't valid is left out and logged. */
        fun parseConfigured(text: String): Map<String, String> = text.split(';').map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull {
            val name = it.substringBefore('=').trim().lowercase()
            val hash = it.substringAfter('=', "").trim().lowercase()
            val valid = SOURCE_NAME.matches(name) && SecurityValidators.safePathSegment(name) != null && name !in GROUPS && SHA256_HEX.matches(hash)
            if (!valid) println("DS_EVENT_SOURCES: an entry was left out; each one is name=<hex SHA-256 of its secret>")
            if (valid) name to hash else null
        }.toMap()
    }
}
