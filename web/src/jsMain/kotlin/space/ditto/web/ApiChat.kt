package space.ditto.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.browser.window
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import org.w3c.fetch.RequestInit
import kotlin.js.json

/** JSON call to the backend web API (same origin, `__session` cookie). Throws with the API's message on error. */
suspend fun api(method: String, path: String, body: Any? = null): dynamic {
    val init = RequestInit(
        method = method,
        headers = json("Content-Type" to "application/json", "Accept" to "application/json"),
        body = body?.let { JSON.stringify(it) },
        credentials = "same-origin".asDynamic(),
    )
    val res = window.fetch(withBasePath(path), init).await()
    val text = res.text().await()
    val data: dynamic = if (text.isEmpty()) null else try { JSON.parse<dynamic>(text) } catch (_: Throwable) { null }
    if (!res.ok) {
        val err: dynamic = data?.error
        val msg = (data?.message as? String) ?: (err as? String) ?: (err?.message as? String) ?: (err?.code as? String) ?: "HTTP ${res.status}"
        throw ApiError(res.status.toInt(), msg)
    }
    return data
}

class ApiError(val status: Int, message: String) : Exception(message)

/**
 * Chat on the real backend (backend/internal/chat/http.go). Reads of the open channel come from a Firestore
 * listener on the newest chunk doc channels/{c}/chunks/{n} (backend 60688f8), so new messages arrive live with no polling;
 * threads, the channel list and every write go through /api/chat.
 */
object ApiChat : ChatSource {
    override val note: String? = null
    override var version: Int by mutableStateOf(0)
        private set
    /** Set when the API answered; false makes the screen fall back to the sample. */
    var available: Boolean? by mutableStateOf(null)
        private set

    private val scope = MainScope()
    private var chans = listOf<ChatChannel>()
    private val top = mutableMapOf<String, List<ChatMessage>>()
    private val threads = mutableMapOf<Pair<String, Long>, List<ChatMessage>>()
    private var listening: String? = null
    /** Messages this tab sent, from the POST answer (shown at once, deduped by seq when the listener catches up). */
    private val sent = mutableMapOf<String, List<ChatMessage>>()
    /** Sends in flight or failed, by channel. */
    private val pending = mutableMapOf<String, List<ChatMessage>>()
    private var nextLocal = 1
    override var problem: String? by mutableStateOf(null)
        private set
    private var stop: (() -> Unit)? = null

    fun start() {
        if (available != null) return
        scope.launch {
            try { loadChannels(); available = true; watchSidebar() } catch (e: Throwable) { available = false; problem = "Couldn't load chat (${e.message}). Reload to try again." }
        }
    }

    /** POST /api/chat/dms {users} returns the DM channel (existing or new); reload the list so it shows. */
    suspend fun openDm(id: String): String = openDm(listOf(id))

    override suspend fun openDm(users: List<String>): String {
        val d = api("POST", "/api/chat/dms", kotlin.js.json("users" to users.toTypedArray()))
        val cid = (d?.id ?: d?.channel?.id) as String
        recentlyDeleted.remove(cid)
        unhideChannel(cid)
        loadChannels()
        return cid
    }

    override suspend fun createChannel(name: String, topic: String, public: Boolean): String {
        val d = api("POST", "/api/chat/channels", json("name" to name, "topic" to topic, "public" to public))
        val cid = (d?.id ?: d?.channel?.id) as String
        recentlyDeleted.remove(cid)
        Follows.invalidateChannels()
        loadChannels()
        return cid
    }

    override suspend fun deleteChannel(channel: String) {
        api("DELETE", "/api/chat/channels/$channel")
        recentlyDeleted[channel] = kotlin.js.Date.now()
        removeChannel(channel)
        Follows.invalidateChannels()
    }

    override suspend fun setArchived(channel: String, archived: Boolean) {
        api("POST", "/api/chat/channels/$channel/" + if (archived) "archive" else "restore")
        live[channel]?.let { live[channel] = it.copy(archived = archived) }
        apiChans[channel]?.let { apiChans[channel] = it.copy(archived = archived) }
        rebuildChannels()
    }

    override fun hideChannel(channel: String) {
        if (hiddenDms.add(channel)) saveHiddenDms()
        // Clear any pending unread state for this DM before removing it locally.
        val c = live[channel] ?: apiChans[channel] ?: chans.firstOrNull { it.id == channel }
        val head = maxOf(c?.seq ?: 0L, top[channel]?.maxOfOrNull { it.seq } ?: 0L)
        val read = maxOf(lastRead[channel] ?: 0L, localRead[channel] ?: 0L)
        if (head > read || (mentions[channel] ?: 0) > 0) {
            scope.launch {
                runCatching { api("POST", "/api/chat/channels/$channel/read", json("seq" to head.toDouble())) }
            }
        }
        removeChannel(channel)
    }

    /** Immediately drops [id] from all local caches, unread state, and active listeners. */
    fun removeChannel(id: String) {
        purgeChannelState(id)
        rebuildChannels()
    }

    private fun unhideChannel(id: String) {
        if (hiddenDms.remove(id)) saveHiddenDms()
    }

    private fun saveHiddenDms() {
        runCatching { kotlinx.browser.localStorage.setItem("ds-hidden-dms", hiddenDms.joinToString(",")) }
    }

    /** Replace a message in every copy this tab holds (the chunk listener confirms it a moment later). */
    private fun patchLocal(channel: String, seq: Long, f: (ChatMessage) -> ChatMessage) {
        fun fix(l: List<ChatMessage>?) = l?.map { if (it.seq == seq) f(it) else it }
        top[channel]?.let { top[channel] = fix(it)!! }
        current[channel]?.let { current[channel] = fix(it)!! }
        older[channel]?.let { older[channel] = fix(it)!! }
        sent[channel]?.let { sent[channel] = fix(it)!! }
        threads.keys.filter { it.first == channel }.forEach { k -> threads[k] = fix(threads[k])!! }
        version++
    }

    override suspend fun edit(channel: String, seq: Long, text: String) {
        val d = api("PATCH", "/api/chat/channels/$channel/messages/$seq", json("text" to text))
        val saved = msg(d.message ?: d)
        patchLocal(channel, seq) { it.copy(text = saved.text, edited = true) }
    }

    override suspend fun delete(channel: String, seq: Long) {
        api("DELETE", "/api/chat/channels/$channel/messages/$seq")
        if (ChatUi.editing == "$channel:$seq") ChatUi.editing = null
        patchLocal(channel, seq) { it.copy(text = "", deleted = true, reactions = emptyMap()) }
    }

    /** Channel left marked unread on purpose: it is not marked read again until I leave it (Slack). */
    private var holdUnread: String? = null

    override suspend fun markUnread(channel: String, seq: Long) {
        holdUnread = channel
        readJobs[channel]?.cancel()
        api("POST", "/api/chat/channels/$channel/read", json("seq" to seq.toDouble(), "unread" to true))
        lastRead[channel] = seq - 1
        localRead[channel] = seq - 1
        refresh()
    }

    private suspend fun loadChannels() {
        val d = api("GET", "/api/chat/channels")
        pruneRecentlyDeleted()
        val api = (d.channels as Array<dynamic>).mapNotNull { c ->
            val id = c.id as String
            if (id in hiddenDms || id in recentlyDeleted) return@mapNotNull null
            val ch = channelOf(id, c)
            // The API row carries this member's read state; keep it unless the chat_state listener already has newer.
            val unreadRaw = (c.unread as Number?)?.toLong() ?: (c.unread_count as Number?)?.toLong() ?: 0L
            val r = (c.last_read_seq as Number?)?.toLong() ?: (ch.seq - unreadRaw)
            if (r > (lastRead[ch.id] ?: -1)) lastRead[ch.id] = r
            (c.unread_mentions as Number?)?.let { mentions[ch.id] = it.toInt() }
            ch
        }
        val apiIds = api.mapTo(HashSet()) { it.id }
        apiChans.clear()
        api.forEach { apiChans[it.id] = it }
        // Drop stale live entries that the server no longer returns so deleted channels are never resurrected.
        val staleLive = (livePublic.keys + liveMember.keys + live.keys).filter { it !in apiIds }
        staleLive.forEach { purgeChannelState(it) }
        rebuildLiveMap()
        rebuildChannels()
    }

    /** A channel row from the API JSON or a Firestore channel doc (same field names). */
    private fun channelOf(id: String, c: dynamic): ChatChannel {
        val kind = (c.kind as String?) ?: "channel"
        val seq = (c.seq as Number?)?.toLong() ?: (c.head_seq as Number?)?.toLong() ?: 0L
        val isPublic = (c.public as? Boolean) ?: (kind == "channel")
        return ChatChannel(
            id = id, kind = kind, name = (c.name as String?) ?: id,
            topic = (c.topic as String?) ?: "", members = strs(c.members), agents = if (Features.ai) strs(c.coordinators ?: c.agents) else emptyList(),
            owners = strs(c.owners),
            pins = (c.pins as Array<dynamic>?)?.map { (it as Number).toLong() } ?: emptyList(),
            project = (c.project as String?) ?: "", wakeOn = (c.wake_on as String?)?.ifBlank { null } ?: "mentions",
            seq = seq, createdBy = (c.created_by as String?) ?: "", createdAt = iso(c.created_at) ?: "",
            public = isPublic, archived = c.archived == true,
        )
    }

    /**
     * Unread state, Slack-style, at one listener per kind instead of one per channel: two queries over the channel docs
     * (open channels, and DMs I am in) give every channel's latest seq, and my chat_state doc gives what I've read. A
     * Firestore read is billed only when one of those docs changes. [localRead] is what this tab has marked read but the
     * server may not have saved yet, so badges clear at once and never come back while the POST is in flight.
     */
    private val apiChans = LinkedHashMap<String, ChatChannel>()
    private val livePublic = LinkedHashMap<String, ChatChannel>()
    private val liveMember = LinkedHashMap<String, ChatChannel>()
    private var publicLoaded = false
    private var memberLoaded = false
    private val live = LinkedHashMap<String, ChatChannel>()
    private val recentlyDeleted = mutableMapOf<String, Double>()
    private val hiddenDms: MutableSet<String> = runCatching {
        (kotlinx.browser.localStorage.getItem("ds-hidden-dms") ?: "")
            .split(',').filter { it.isNotBlank() }.toMutableSet()
    }.getOrDefault(mutableSetOf())
    private val lastRead = mutableMapOf<String, Long>()
    private val localRead = mutableMapOf<String, Long>()
    private val mentions = mutableMapOf<String, Int>()
    private val chunkOf = mutableMapOf<String, Int>()
    private var sidebarStops = listOf<() -> Unit>()

    private fun pruneRecentlyDeleted() {
        val now = kotlin.js.Date.now()
        recentlyDeleted.entries.removeAll { (_, ts) -> now - ts > 5_000.0 }
    }

    private fun rebuildLiveMap() {
        live.clear()
        livePublic.forEach { (id, c) -> live[id] = c }
        liveMember.forEach { (id, c) -> live[id] = c }
    }

    private fun purgeChannelState(id: String) {
        apiChans.remove(id)
        livePublic.remove(id)
        liveMember.remove(id)
        live.remove(id)
        chunkOf.remove(id)
        lastRead.remove(id)
        localRead.remove(id)
        mentions.remove(id)
        readJobs.remove(id)?.cancel()
        top.remove(id)
        older.remove(id)
        current.remove(id)
        sent.remove(id)
        pending.remove(id)
        threads.keys.filter { it.first == id }.forEach { threads.remove(it) }
        if (holdUnread == id) holdUnread = null
        if (viewed == id) viewed = null
        if (listening == id) {
            stop?.invoke(); stop = null
            stopChunk?.invoke(); stopChunk = null
            listening = null
            chunkN = -1
        }
    }

    private fun withUnread(c: ChatChannel): ChatChannel {
        if (c.archived) return c.copy(unread = 0, mentions = 0)
        val read = maxOf(lastRead[c.id] ?: 0, localRead[c.id] ?: 0)
        // While a read mark is still on its way to the server, its mention count is already cleared.
        val sending = (localRead[c.id] ?: 0) > (lastRead[c.id] ?: 0)
        return c.copy(unread = maxOf(0L, c.seq - read).toInt(), mentions = if (sending) 0 else mentions[c.id] ?: 0)
    }

    private var viewed: String? = null

    override fun viewing(channel: String?) {
        if (viewed == channel) return
        viewed = channel
        if (holdUnread != channel) holdUnread = null
        if (channel != null) markRead(channel)
    }

    private fun rebuildChannels() {
        val byId = LinkedHashMap<String, ChatChannel>()
        apiChans.forEach { (id, c) -> if (id !in hiddenDms) byId[id] = c }
        live.forEach { (id, c) -> if (id !in hiddenDms) byId[id] = c }
        chans = byId.values.sortedWith(compareBy<ChatChannel> { it.kind != "channel" }.thenBy { it.name.lowercase() }).map { withUnread(it) }
        version++
    }

    private fun refresh() {
        // New messages in the channel on screen are read as they land, before the badge could ever render.
        viewed?.takeIf { it != holdUnread }?.let { v -> val s = live[v]?.seq ?: 0; if (s > maxOf(lastRead[v] ?: 0, localRead[v] ?: 0)) { markRead(v); return } }
        rebuildChannels()
    }

    private fun watchSidebar() {
        if (Config.local) return
        val mid = (Session.state as? SessionState.Member)?.mid ?: return
        sidebarStops.forEach { it() }
        livePublic.clear()
        liveMember.clear()
        live.clear()
        publicLoaded = false
        memberLoaded = false
        val fail: (space.ditto.web.fb.FirestoreError) -> Unit = { err -> console.error("chat sidebar listener", err) }
        val col = space.ditto.web.fb.collection(Session.db, "channels")
        fun applyQuerySnapshot(
            bucket: LinkedHashMap<String, ChatChannel>,
            other: LinkedHashMap<String, ChatChannel>,
            isPublic: Boolean,
            qs: space.ditto.web.fb.QuerySnapshot,
        ) {
            pruneRecentlyDeleted()
            val prevIds = bucket.keys.toSet()
            val next = LinkedHashMap<String, ChatChannel>()
            qs.docs.forEach { d ->
                val data = d.data() ?: return@forEach
                if (d.id in recentlyDeleted || d.id in hiddenDms) return@forEach
                next[d.id] = channelOf(d.id, data)
                val n = ((data.chunks as Array<dynamic>?)?.lastOrNull()?.n as Number?)?.toInt()
                if (n != null) chunkOf[d.id] = n
                if (d.id == listening && n != null && n != chunkN) follow(d.id, n)
            }
            bucket.clear()
            bucket.putAll(next)
            if (isPublic) publicLoaded = true else memberLoaded = true
            // Remove channels that disappeared from this query and are not present in the other query.
            val removed = prevIds - next.keys
            removed.forEach { id -> if (id !in other) purgeChannelState(id) }
            // Reconcile initial API rows against authoritative Firestore queries (handles deletes before listener attach).
            apiChans.toList().forEach { (id, c) ->
                val expectsPublic = c.kind == "channel" && c.project.isEmpty() && c.public
                val expectsMember = c.kind != "channel"
                if ((publicLoaded && expectsPublic && id !in livePublic) || (memberLoaded && expectsMember && id !in liveMember)) {
                    purgeChannelState(id)
                }
            }
            rebuildLiveMap()
            refresh()
        }
        sidebarStops = listOf(
            space.ditto.web.fb.onQuerySnapshot(
                space.ditto.web.fb.query(
                    col,
                    space.ditto.web.fb.where("kind", "==", "channel"),
                    space.ditto.web.fb.where("public_visible", "==", true),
                ),
                { qs -> applyQuerySnapshot(livePublic, liveMember, isPublic = true, qs) },
                fail,
            ),
            space.ditto.web.fb.onQuerySnapshot(
                space.ditto.web.fb.query(col, space.ditto.web.fb.where("members", "array-contains", mid)),
                { qs -> applyQuerySnapshot(liveMember, livePublic, isPublic = false, qs) },
                fail,
            ),
            space.ditto.web.fb.onSnapshot(space.ditto.web.fb.doc(Session.db, "chat_state", mid), { snap ->
                val cs = snap.data()?.channels
                if (cs != null) (js("Object").keys(cs) as Array<String>).forEach { id ->
                    lastRead[id] = (cs[id].last_read_seq as Number?)?.toLong() ?: 0
                    mentions[id] = (cs[id].mentions as Number?)?.toInt() ?: 0
                }
                refresh()
            }, fail),
        )
    }

    private fun strs(v: dynamic): List<String> = (v as Array<String>?)?.toList() ?: emptyList()

    /** Firestore Timestamp, epoch number, or ISO string -> ISO string. */
    private fun iso(v: dynamic): String? = when {
        v == null || v == undefined -> null
        jsTypeOf(v) == "string" -> {
            val s = (v as String).trim()
            if (s.isEmpty()) null else {
                val ms = parseTimestampMillis(s)
                if (!ms.isNaN() && s.all { it in '0'..'9' }) kotlin.js.Date(ms).toISOString() else s
            }
        }
        jsTypeOf(v) == "number" -> {
            val raw = (v as Number).toDouble()
            val ms = if (raw > 0 && raw < 100_000_000_000.0) raw * 1000.0 else raw
            kotlin.js.Date(ms).toISOString()
        }
        v.toDate != undefined -> (v.toDate() as kotlin.js.Date).toISOString()
        else -> null
    }

    private fun msg(m: dynamic): ChatMessage {
        val rx = m.reactions
        val reactions: Map<String, List<String>> = if (rx == null) emptyMap()
        else (js("Object").keys(rx) as Array<String>).associateWith { k -> strs(rx[k]) }
        return ChatMessage(
            seq = (m.seq as Number).toLong(), author = (m.author as String?) ?: "", kind = ((m.kind as String?) ?: "member").let { if (it != "agent" && it != "coordinator") it else if (Features.ai) "coordinator" else "member" },
            text = (m.text as String?) ?: "", at = iso(m.at) ?: "", threadOf = (m.thread_of as Number?)?.toLong() ?: 0,
            replyCount = (m.reply_count as Number?)?.toInt() ?: 0, lastReplyAt = iso(m.last_reply_at), reactions = reactions,
            edited = iso(m.edited_at) != null, deleted = m.deleted == true, subscription = parseSubscriptionPost(m.subscription),
        )
    }

    override fun channels() = chans

    override fun messages(channel: String, threadOf: Long): List<ChatMessage> {
        if (threadOf != 0L) {
            val key = channel to threadOf
            if (key !in threads) { threads[key] = emptyList(); loadThread(channel, threadOf) }
            return threads[key].orEmpty()
        }
        if (listening != channel) listen(channel)
        // Saved copies carry the client id of the pending row they replace, so the row is swapped in place (same key).
        val mine = sent[channel].orEmpty().associateBy { it.seq }
        val live = top[channel].orEmpty().map { m -> mine[m.seq]?.let { s -> m.copy(local = s.local) } ?: m }
        val seen = live.mapTo(HashSet()) { it.seq }
        val saved = (live + mine.values.filter { it.seq !in seen }).sortedBy { it.seq }
        // A pending send whose saved copy already arrived (listener before the POST answer) is not shown twice.
        val pend = pending[channel].orEmpty().filter { p -> p.status == "failed" || saved.none { it.author == p.author && it.text == p.text && it.seq > p.threadOf } }
        return saved + pend
    }

    /** Older chunk under the live one, fetched once so a fresh chunk still shows history. */
    private val older = mutableMapOf<String, List<ChatMessage>>()
    private val current = mutableMapOf<String, List<ChatMessage>>()
    private var stopChunk: (() -> Unit)? = null
    private var chunkN = -1

    /**
     * Live view (backend 60688f8): messages live in chunk docs channels/{c}/chunks/{n:06d}, ~200 each. Listen to the
     * channel doc for its `chunks` list and to the newest chunk only; move when a new chunk appears.
     */
    private fun listen(channel: String) {
        stop?.invoke(); stop = null; stopChunk?.invoke(); stopChunk = null; chunkN = -1
        listening = channel
        if (Config.local) {
            loadLocalMessages(channel)
            return
        }
        // The sidebar listeners already carry this channel's doc (and its chunk list), so no extra listener is needed.
        if (sidebarStops.isNotEmpty() && channel in live) { chunkOf[channel]?.let { follow(channel, it) }; return }
        stop = space.ditto.web.fb.onSnapshot(space.ditto.web.fb.doc(Session.db, "channels", channel), { snap ->
            if (!snap.exists()) {
                removeChannel(channel)
                return@onSnapshot
            }
            val n = ((snap.data()?.chunks as Array<dynamic>?)?.lastOrNull()?.n as Number?)?.toInt() ?: return@onSnapshot
            if (n != chunkN) follow(channel, n)
        }, chunkFail(channel))
    }

    override fun reload(channel: String) { if (Config.local) loadLocalMessages(channel) }

    private fun loadLocalMessages(channel: String) {
        scope.launch {
            try {
                val p = api("GET", "/api/chat/channels/$channel/messages?limit=200")
                val list = (p?.messages as Array<dynamic>?).orEmpty().map { msg(it) }
                top[channel] = list.filter { it.threadOf == 0L }.sortedBy { it.seq }
                problem = null
                version++
            } catch (e: Throwable) {
                problem = "Could not load channel: ${e.message ?: "unknown error"}"
                version++
            }
        }
    }

    private fun chunkFail(channel: String): (space.ditto.web.fb.FirestoreError) -> Unit = { err ->
        console.error("chat listener", channel, err)
        problem = "Live updates are off: ${err.message}"
        version++
    }

    /** Listen to chunk [n] of [channel] (its newest) and fetch the one before it once. */
    private fun follow(channel: String, n: Int) {
        val fail = chunkFail(channel)
        run {
            chunkN = n
            stopChunk?.invoke()
            stopChunk = space.ditto.web.fb.onSnapshot(space.ditto.web.fb.doc(Session.db, "channels", channel, "chunks", n.toString().padStart(6, '0')), { cs ->
                val data = cs.data()
                current[channel] = chunkMsgs(data)
                top[channel] = (older[channel].orEmpty() + current[channel].orEmpty()).distinctBy { it.seq }.sortedBy { it.seq }
                syncThreadsFromChunk(channel, allChunkMsgs(data))
                problem = null
                version++
            }, fail)
            if (n > 0) scope.launch {
                try {
                    val od = space.ditto.web.fb.getDoc(space.ditto.web.fb.doc(Session.db, "channels", channel, "chunks", (n - 1).toString().padStart(6, '0'))).await()
                    older[channel] = chunkMsgs(od.data())
                    top[channel] = (older[channel].orEmpty() + current[channel].orEmpty()).distinctBy { it.seq }.sortedBy { it.seq }
                    version++
                } catch (e: Throwable) { console.warn("older chunk", e) }
            } else older.remove(channel)
        }
    }

    private fun chunkMsgs(d: dynamic): List<ChatMessage> =
        if (d == null) emptyList() else (d.msgs as Array<dynamic>?).orEmpty().filter { it.in_channel == true || (it.thread_of == null || it.thread_of == 0) }.map { msg(it) }

    private fun allChunkMsgs(d: dynamic): List<ChatMessage> =
        if (d == null) emptyList() else (d.msgs as Array<dynamic>?).orEmpty().map { msg(it) }

    /** Keep any loaded thread views in sync with edits, deletes, reactions, and replies arriving in the newest chunk. */
    private fun syncThreadsFromChunk(channel: String, chunkAll: List<ChatMessage>) {
        if (chunkAll.isEmpty()) return
        val bySeq = chunkAll.associateBy { it.seq }
        threads.keys.filter { it.first == channel }.forEach { key ->
            val root = key.second
            val existing = threads[key].orEmpty()
            val merged = LinkedHashMap<Long, ChatMessage>()
            existing.forEach { m -> merged[m.seq] = bySeq[m.seq] ?: m }
            chunkAll.forEach { m ->
                if (m.seq == root || m.threadOf == root) merged[m.seq] = m
            }
            threads[key] = merged.values.sortedBy { it.seq }
        }
    }

    private fun loadThread(channel: String, root: Long) {
        scope.launch {
            try {
                val p = api("GET", "/api/chat/channels/$channel/messages?thread=$root")
                threads[channel to root] = (p.messages as Array<dynamic>).map { msg(it) }
                version++
            } catch (e: Throwable) { Ui.toast(e.message ?: "Could not load the thread") }
        }
    }

    /** Local ids of pending messages sent without notifying. */
    private val quiet = mutableSetOf<Int>()

    override fun post(channel: String, me: String, text: String, threadOf: Long, alsoChannel: Boolean, notify: Boolean) {
        // Writing in a channel I marked unread reads it (Slack).
        if (holdUnread == channel) { holdUnread = null; markRead(channel) }
        if (threadOf != 0L) {
            scope.launch {
                try {
                    val body = json("text" to text, "thread_of" to threadOf.toDouble(), "also_channel" to alsoChannel, "notify" to notify)
                    api("POST", "/api/chat/channels/$channel/messages", body)
                    loadThread(channel, threadOf)
                } catch (e: Throwable) { Ui.toast("Reply not sent: ${e.message ?: "unknown error"}") }
            }
            return
        }
        // threadOf holds the channel head seq at send time (pending rows are never thread replies), for the dedupe above.
        val head = (top[channel].orEmpty() + sent[channel].orEmpty()).maxOfOrNull { it.seq } ?: 0L
        val local = ChatMessage(Long.MAX_VALUE - nextLocal, me, "member", text, kotlin.js.Date().toISOString(), threadOf = head, status = "sending", local = nextLocal++)
        pending[channel] = pending[channel].orEmpty() + local
        if (!notify) quiet += local.local
        version++
        send(channel, local)
    }

    private fun send(channel: String, m: ChatMessage) {
        scope.launch {
            try {
                val d = api("POST", "/api/chat/channels/$channel/messages", json("text" to m.text, "notify" to (m.local !in quiet)))
                val saved = msg(d.message ?: d).copy(local = m.local)
                sent[channel] = sent[channel].orEmpty().filter { it.seq != saved.seq } + saved
                pending[channel] = pending[channel].orEmpty().filter { it.local != m.local }
            } catch (e: Throwable) {
                val err = e.message ?: "unknown error"
                pending[channel] = pending[channel].orEmpty().map { if (it.local == m.local) it.copy(status = "failed", error = err) else it }
                Ui.toast("Message not sent: $err")
            }
            version++
        }
    }

    override fun retry(channel: String, local: Int) {
        val m = pending[channel].orEmpty().firstOrNull { it.local == local } ?: return
        pending[channel] = pending[channel].orEmpty().map { if (it.local == local) it.copy(status = "sending", error = null) else it }
        version++
        send(channel, m)
    }

    override fun discard(channel: String, local: Int) {
        pending[channel] = pending[channel].orEmpty().filter { it.local != local }
        version++
    }

    override fun react(channel: String, seq: Long, code: String, me: String) {
        val m = (top[channel].orEmpty() + threads.filterKeys { it.first == channel }.values.flatten()).firstOrNull { it.seq == seq }
        val add = me !in m?.reactions?.get(code).orEmpty()
        scope.launch {
            try {
                api("POST", "/api/chat/channels/$channel/messages/$seq/reactions", json("emoji" to code, "add" to add))
                if (Config.local) loadLocalMessages(channel)
                threads.keys.filter { it.first == channel }.forEach { loadThread(it.first, it.second) }
            } catch (e: Throwable) { Ui.toast(e.message ?: "Could not react") }
        }
    }

    /** PATCH wake_on (backend a868687). Shown at once; the channel-doc listener confirms it, a failure puts it back. */
    override fun setWakeOn(channel: String, mode: String) {
        val before = live[channel] ?: chans.firstOrNull { it.id == channel } ?: return
        live[channel] = before.copy(wakeOn = mode)
        refresh()
        scope.launch {
            try { api("PATCH", "/api/chat/channels/$channel", json("wake_on" to mode)) } catch (e: Throwable) {
                live[channel] = before; refresh()
                Ui.toast("Couldn't change who gets woken: ${e.message ?: "unknown error"}")
            }
        }
    }

    /** PATCH owners (human/coordinator channel admins pinged by @owners). */
    override fun setOwners(channel: String, owners: List<String>) {
        val before = live[channel] ?: chans.firstOrNull { it.id == channel } ?: return
        val next = owners.distinct().sorted()
        live[channel] = before.copy(owners = next)
        refresh()
        scope.launch {
            try { api("PATCH", "/api/chat/channels/$channel", json("owners" to next.toTypedArray())) } catch (e: Throwable) {
                live[channel] = before; refresh()
                Ui.toast("Couldn't update channel owners: ${e.message ?: "unknown error"}")
            }
        }
    }

    /** PATCH topic. Shown at once; a failure puts the old one back. */
    override suspend fun setTopic(channel: String, topic: String) {
        fun show(topic: String) {
            live[channel]?.let { live[channel] = it.copy(topic = topic) }
            apiChans[channel]?.let { apiChans[channel] = it.copy(topic = topic) }
            refresh()
        }
        val before = (live[channel] ?: apiChans[channel])?.topic.orEmpty()
        show(topic)
        try { api("PATCH", "/api/chat/channels/$channel", json("topic" to topic)) } catch (e: Throwable) { show(before); throw e }
    }

    private val readJobs = mutableMapOf<String, kotlinx.coroutines.Job>()

    /**
     * Marks [channel] read up to its latest seq. The badge clears at once (local), and the server write waits a second so
     * a burst of new messages while the channel is open costs one write, not one each.
     */
    override fun markRead(channel: String) {
        if (channel == holdUnread) return
        val c = live[channel] ?: chans.firstOrNull { it.id == channel } ?: return
        val head = maxOf(c.seq, top[channel]?.maxOfOrNull { it.seq } ?: 0)
        val read = maxOf(lastRead[channel] ?: 0, localRead[channel] ?: 0)
        if (read >= head && (mentions[channel] ?: 0) == 0) return
        localRead[channel] = head
        mentions[channel] = 0
        refresh()
        readJobs[channel]?.cancel()
        readJobs[channel] = scope.launch {
            kotlinx.coroutines.delay(1000)
            try { api("POST", "/api/chat/channels/$channel/read", json("seq" to head.toDouble())) } catch (e: Throwable) { console.warn("mark read", channel, e) }
        }
    }
}
