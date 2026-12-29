package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.window
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.TextArea
import org.jetbrains.compose.web.dom.Button
import space.ditto.core.SubscriptionCommands
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.openMenu
import space.ditto.web.ui.openRxPicker
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.Md
import space.ditto.web.ui.Reactions
import space.ditto.web.ui.ScrollHints
import space.ditto.web.ui.T
import space.ditto.web.ui.escapeHtml
import kotlin.js.Date

/** Chat UI state that outlives the screen: open channel, open thread, side pane. */
/** Chat paths that are views, not channels. */
val CHAT_VIEWS = setOf("threads", "mentions", "announcements")

object ChatUi {
    var channel: String by mutableStateOf("general")
    var thread: Long by mutableStateOf(0)
    /** "thread" or "details" in the right pane; null = closed (phones and narrow screens). */
    var side: String? by mutableStateOf(null)
    var rooms: Boolean by mutableStateOf(false)
    /** Text to drop into a composer ("main" or "thread"), e.g. a quote; the box consumes it. */
    var insert: Pair<String, String>? by mutableStateOf(null)
    /** A message to scroll to and flash once it renders (from a link /chat/{channel}/{seq}). */
    var focus: Long by mutableStateOf(0)
    /** "threads", "mentions" or "announcements" (/chat/{view}) instead of a channel; null = the channel. */
    var view: String? by mutableStateOf(null)
    /** The message being edited in place, as "channel:seq"; null = none. */
    var editing: String? by mutableStateOf(null)
    /** Touch-selected message key ("m:ch:seq" or "t:ch:seq") showing message actions. */
    var activeMsg: String? by mutableStateOf(null)
}

/** Runs a chat write from a menu: a failure is shown, never dropped. */
private fun chatTry(what: String, block: suspend () -> Unit) {
    kotlinx.coroutines.MainScope().launch { try { block() } catch (e: Throwable) { Ui.toast("$what failed: ${e.message ?: "the server refused"}") } }
}

private fun newChannel(src: ChatSource, canPublic: Boolean, canPrivate: Boolean) {
    val fields = buildList {
        add(
            Dlg.Field(
                "name",
                "Name",
                placeholder = "e.g. releases",
                hint = if (canPublic) "Lowercase letters, digits and dashes." else "Lowercase letters, digits and dashes. Only people you add can see it.",
            ),
        )
        add(Dlg.Field("topic", "Topic", placeholder = "What it's for", required = false))
        if (canPublic && canPrivate) {
            add(
                Dlg.Field(
                    "public",
                    "Visibility",
                    value = "true",
                    chips = true,
                    options = listOf("true" to "Public", "false" to "Private"),
                ),
            )
        }
    }
    Dlg.form("New channel", fields, "Create") { v ->
        val isPublic = when {
            canPublic && canPrivate -> v["public"] != "false"
            canPublic -> true
            else -> false
        }
        val id = src.createChannel(v["name"]!!.removePrefix("#"), v["topic"].orEmpty(), public = isPublic)
        Ui.navigate("/chat/$id")
    }
}

private fun newMessage(src: ChatSource, people: Map<String, Person>, me: String, canDmHuman: Boolean, canDmRobot: Boolean) {
    val opts = people.filter { (k, p) -> k == p.id && k != me && (if (p.agent) canDmRobot else canDmHuman) }.values
        .sortedWith(compareBy({ it.agent }, { it.name.lowercase() }))
        .map { it.id to (if (it.agent) "🤖 ${it.name}" else it.name) }
    Dlg.form("New message", listOf(Dlg.Field("to", "To", options = opts, multi = true, hint = "Pick one for a direct message, or several for a group.")), "Open", okIcon = "forum") { v ->
        val id = src.openDm(v["to"]!!.split(',').filter { it.isNotBlank() })
        Ui.navigate("/chat/$id")
    }
}

/** Slack-style chat (spec §2.11, mockup "chat"): rooms, stream with threads and reactions, side pane. */
@Composable
fun ChatScreen(s: SessionState.Member) {
    // Real chat API; the sample only in the local demo preview (never on the live site).
    if (!Config.demo) ApiChat.start()
    Projects.start()
    val src: ChatSource = if (Config.demo) SampleChat else ApiChat
    @Suppress("UNUSED_VARIABLE") val v = src.version // recompose on change
    val me = me(s) ?: s.user.uid
    val chans = src.channels()
    if (src === ApiChat && ApiChat.available == null) { E("div", "card empty") { E("span", "mut") { T("Loading chat…") } }; return }
    val ch = chans.firstOrNull { it.id == ChatUi.channel }
        ?: chans.firstOrNull { it.id == "general" }
        ?: chans.firstOrNull { it.kind == "channel" }
        ?: chans.firstOrNull()
    if (ch == null) { E("div", "card empty") { E("span", "mut") { T("No channels yet.") } }; return }
    val view = ChatUi.view
    androidx.compose.runtime.LaunchedEffect(ch.id, ChatUi.channel, view) {
        if (view == null && ChatUi.channel != ch.id) {
            ChatUi.thread = 0
            if (ChatUi.side != null) ChatUi.side = null
            Ui.navigate("/chat/${ch.id}")
        }
    }
    // The open channel stays read while the tab is visible: on open, on every new message, and when the tab comes back.
    var shown by remember { mutableStateOf(kotlinx.browser.document.asDynamic().visibilityState != "hidden") }
    DisposableEffect(Unit) {
        val l: (org.w3c.dom.events.Event) -> Unit = { shown = kotlinx.browser.document.asDynamic().visibilityState != "hidden" }
        kotlinx.browser.document.addEventListener("visibilitychange", l)
        onDispose { kotlinx.browser.document.removeEventListener("visibilitychange", l) }
    }
    DisposableEffect(ch.id, shown, view) { src.viewing(if (shown && view == null) ch.id else null); onDispose { src.viewing(null) } }
    androidx.compose.runtime.LaunchedEffect(ch.id, ch.unread, ch.mentions, shown, view) { if (shown && view == null) src.markRead(ch.id) }

    src.note?.let { E("div", "pagehead chathead") { E("span", "pill ter", title = "The chat API is not live yet") { Icon("bolt"); T(it) } } }
    val coordIds = if (Features.ai) useApi("/api/coordinators") { (it.coordinators as Array<dynamic>).map { c -> c.id as String } } else null
    val cands = mentionCands(LocalPeople.current, ch, chans, (coordIds as? Load.Ready)?.value.orEmpty())
    var roomsWidth by remember {
        mutableStateOf(
            kotlinx.browser.localStorage.getItem("ds-chat-rooms-w")?.toDoubleOrNull()?.coerceIn(180.0, 480.0) ?: 256.0,
        )
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalMentionCands provides cands, LocalChannels provides chans.filter { it.kind == "channel" }.mapTo(HashSet()) { it.id }) { E("div", "chat" + (if (ChatUi.side != null) " side-open" else "") + (if (ChatUi.rooms) " rooms-open" else ""), "--rooms-w:${roomsWidth.toInt()}px") {
        Rooms(src, chans, if (view == null) ch.id else "", roomsWidth) { w, save ->
            roomsWidth = w
            if (save) kotlinx.browser.localStorage.setItem("ds-chat-rooms-w", w.toInt().toString())
        }
        if (view == "announcements") AnnounceView(s)
        else if (view != null) InboxView(view, chans) else E("section", "thread") {
            E("header") {
                E("button", "ib only-c", "margin-left:-8px", title = "Leave chat", onClick = { Ui.leaveChat() }) { Icon("arrow_back") }
                E("span", "hide-c", "display:inline-grid") { if (ch.kind == "channel") Icon("tag") else Avatar(ch.members.firstOrNull { it != me } ?: me, "s") }
                E("div", "grow chtitle", "min-width:0", onClick = { ChatUi.rooms = true }) {
                    E("h3") { if (ch.kind == "channel") E("span", "only-c", "color:var(--mut)") { T("#") }; T(ch.name); E("span", "only-c chev") { Icon("expand_more") } }
                    if (ch.project.isNotEmpty()) E("a", "projlink small", href = "/p/${ch.project}/items", title = "Open the project's backlog") {
                        ProjectMark(projectName(ch.project), "xs", ch.project); E("span") { T(projectName(ch.project)) }; E("span", "mut hide-c") { T("· Backlog") }
                    }
                    if (ch.topic.isNotEmpty()) E("div", "topic small mut ell hide-c") { T(ch.topic) }
                }
                E("span", "row", "gap:2px") {
                    E("span", "avs hide-c", "margin-right:4px") { (ch.members + ch.agents).map(CoordDir::canon).distinct().take(8).forEach { Avatar(it, "xs") } }
                    E("button", "ib", title = "Topic, pins and members", attrs = mapOf("aria-pressed" to (ChatUi.side == "details").toString()), onClick = { ChatUi.side = if (ChatUi.side == "details") null else "details" }) { Icon("info") }
                    E("button", "ib", title = "Search", onClick = { Ui.palette = true }) { Icon("search") }
                }
            }
            src.problem?.let { p -> E("div", "banner warn", "margin:0 12px 8px") { Icon("cloud_off"); E("div", "grow") { T(p) } } }
            val canPost = canPostIn(ch)
            Stream(src, ch, me, canPost)
            val ph = if (ch.kind != "channel") "Message ${ch.name}" else "Message #${ch.name}"
            if (canPost) SendBox(ch.id, ph, onCommand = { src.reload(ch.id) }) { text, notify -> src.post(ch.id, me, text, notify = notify) }
        }
        if (view == null && ChatUi.side != null) E("aside", "people side") {
            val canPost = canPostIn(ch)
            if (ChatUi.side == "details") Details(src, ch, me) else ThreadPane(src, ch, me, canPost)
        }
    } }
}

/** Whether I may write in [ch], which includes changing what I wrote there. */
private fun canPostIn(ch: ChatChannel) = Permissions.can(if (ch.public) "CHANNELS_POST_PUBLIC" else "CHANNELS_POST_PRIVATE")

@Composable
private fun Rooms(src: ChatSource, chans: List<ChatChannel>, current: String, roomsWidth: Double, onResizeRooms: (Double, Boolean) -> Unit) {
    @Suppress("UNUSED_VARIABLE") val v = ChatUi.channel
    val ppl = LocalPeople.current
    val canDeleteChannel = Permissions.can("CHANNELS_DELETE")
    val canCreatePublic = Permissions.can("CHANNELS_CREATE_PUBLIC")
    val canCreatePrivate = Permissions.can("CHANNELS_CREATE_PRIVATE")
    val canDmHuman = Permissions.can("CHAT_DM_HUMAN")
    val canDmRobot = Permissions.can("CHAT_DM_ROBOT")
    fun open(id: String) { ChatUi.view = null; ChatUi.channel = id; ChatUi.thread = 0; ChatUi.rooms = false; ChatUi.activeMsg = null; if (ChatUi.side == "thread") ChatUi.side = null }
    fun leaveIfCurrent(id: String) {
        if (current == id || ChatUi.channel == id) {
            ChatUi.thread = 0
            if (ChatUi.side != null) ChatUi.side = null
            val fallback = src.channels().firstOrNull { it.id == "general" }?.id
                ?: src.channels().firstOrNull { it.kind == "channel" }?.id
            if (fallback != null) {
                if (ChatUi.view == null) Ui.navigate("/chat/$fallback") else ChatUi.channel = fallback
            }
        }
    }
    fun hideDm(id: String) {
        src.hideChannel(id)
        leaveIfCurrent(id)
        Ui.toast("Direct message hidden")
    }
    fun deleteChannel(c: ChatChannel) {
        Dlg.form(
            "Delete #${c.name}?",
            listOf(
                Dlg.Field(
                    "confirm",
                    "Type ${c.name} to confirm",
                    placeholder = c.name,
                    mono = true,
                    hint = "Permanently removes #${c.name} from the channel list.",
                ),
            ),
            "Delete channel",
            danger = true,
        ) { vals ->
            if (vals["confirm"].orEmpty().trim() != c.name) error("Type ${c.name} exactly to confirm")
            try {
                src.deleteChannel(c.id)
            } catch (e: Throwable) {
                Ui.toast("Could not delete #${c.name}: ${e.message ?: "the server refused"}")
                throw e
            }
            leaveIfCurrent(c.id)
            Ui.toast("Deleted #${c.name}")
        }
    }
    fun channelMenu(c: ChatChannel) = buildList {
        add(MenuItem("tune", "Channel settings") { open(c.id); ChatUi.side = "details" })
        if (canDeleteChannel && c.id != "general") add(MenuItem("delete", "Delete channel…", danger = true) { deleteChannel(c) })
    }
    fun dmMenu(c: ChatChannel) = listOf(MenuItem("close", "Hide conversation") { hideDm(c.id) })
    val resizeHandle: @Composable () -> Unit = {
        org.jetbrains.compose.web.dom.Div({
            classes("rooms-resize")
            attr("aria-hidden", "true")
            ref { el ->
                var dragging = false
                var pointerId = -1
                var startX = 0.0
                var startW = roomsWidth
                var latestW = roomsWidth
                val maxW = { kotlin.math.min(480.0, (window.innerWidth * 0.45).coerceAtLeast(220.0)) }
                val onDown: (org.w3c.dom.events.Event) -> Unit = { ev ->
                    val pe = ev.asDynamic()
                    if ((pe.button as? Int ?: 0) == 0) {
                        dragging = true
                        pointerId = pe.pointerId as Int
                        startX = (pe.clientX as Number).toDouble()
                        startW = (el.parentElement?.getBoundingClientRect()?.width ?: roomsWidth)
                        latestW = startW
                        runCatching { el.asDynamic().setPointerCapture(pointerId) }
                        kotlinx.browser.document.body?.style?.setProperty("user-select", "none")
                        ev.preventDefault()
                    }
                }
                val onMove: (org.w3c.dom.events.Event) -> Unit = { ev ->
                    if (dragging) {
                        val pe = ev.asDynamic()
                        if ((pe.pointerId as Int) == pointerId) {
                            val dx = (pe.clientX as Number).toDouble() - startX
                            latestW = (startW + dx).coerceIn(180.0, maxW())
                            onResizeRooms(latestW, false)
                        }
                    }
                }
                val finish: (org.w3c.dom.events.Event) -> Unit = { ev ->
                    if (dragging) {
                        val pe = ev.asDynamic()
                        if ((pe.pointerId as Int) == pointerId) {
                            dragging = false
                            runCatching { el.asDynamic().releasePointerCapture(pointerId) }
                            kotlinx.browser.document.body?.style?.removeProperty("user-select")
                            onResizeRooms(latestW, true)
                        }
                    }
                }
                val onDbl: (org.w3c.dom.events.Event) -> Unit = { onResizeRooms(256.0, true) }
                el.addEventListener("pointerdown", onDown)
                el.addEventListener("pointermove", onMove)
                el.addEventListener("pointerup", finish)
                el.addEventListener("pointercancel", finish)
                el.addEventListener("dblclick", onDbl)
                onDispose {
                    el.removeEventListener("pointerdown", onDown)
                    el.removeEventListener("pointermove", onMove)
                    el.removeEventListener("pointerup", finish)
                    el.removeEventListener("pointercancel", finish)
                    el.removeEventListener("dblclick", onDbl)
                    kotlinx.browser.document.body?.style?.removeProperty("user-select")
                }
            }
        })
    }
    ScrollHints("rooms", overlay = resizeHandle) {
        listOf(Triple("threads", "forum", "Threads"), Triple("mentions", "alternate_email", "Mentions"), Triple("announcements", "campaign", "Announcements")).forEach { (v, icon, label) ->
            E("a", href = "/chat/$v", attrs = if (ChatUi.view == v) mapOf("aria-current" to "page") else emptyMap(), onClick = { ChatUi.rooms = false }) { Icon(icon); E("span") { T(label) } }
        }
        E("div", "h") {
            T("Channels")
            if (canCreatePublic || canCreatePrivate) E("button", "ib s", title = "New channel", onClick = { newChannel(src, canCreatePublic, canCreatePrivate) }) { Icon("add") }
        }
        // #general always sits at the top; nobody is subscribed to #general so it only badges on @mentions/@all.
        chans.filter { it.kind == "channel" && it.project.isEmpty() }.sortedBy { it.id != "general" }.forEach { c ->
            val badge = if (c.id == "general") c.mentions else c.unread
            E("a", href = "/chat/${c.id}", attrs = if (c.id == current) mapOf("aria-current" to "page") else emptyMap(), onClick = { open(c.id) }, menu = { channelMenu(c) }) {
                Icon("tag"); E("span", if (badge > 0) "unr grow ell" else "grow ell") { T(c.name) }
                if (badge > 0) E("span", "bdg") { T(badge.toString()) }
            }
        }
        // Each project's main channel, under the project's own tile and name.
        val projChans = chans.filter { it.kind == "channel" && it.project.isNotEmpty() }
        if (projChans.isNotEmpty()) {
            E("div", "h") { T("Projects") }
            projChans.map { it to projectName(it.project) }.sortedBy { it.second.lowercase() }.forEach { (c, pname) ->
                E("a", "projroom", href = "/chat/${c.id}", title = "#${c.id}", attrs = if (c.id == current) mapOf("aria-current" to "page") else emptyMap(), onClick = { open(c.id) }, menu = { channelMenu(c) }) {
                    ProjectMark(pname, "xs", c.project); E("span", if (c.unread > 0) "unr grow ell" else "grow ell") { T(pname) }
                    if (c.unread > 0) E("span", "bdg") { T(c.unread.toString()) }
                }
            }
        }
        E("div", "h") {
            T("Direct messages")
            if (canDmHuman || canDmRobot) E("button", "ib s", title = "New message", onClick = { newMessage(src, ppl, (Session.state as? SessionState.Member)?.mid ?: Profile.me?.id ?: "", canDmHuman, canDmRobot) }) { Icon("add") }
        }
        val people = LocalPeople.current
        chans.filter { it.kind != "channel" }.forEach { c ->
            val myId = (Session.state as? SessionState.Member)?.mid ?: Profile.me?.id
            val others = c.members.filter { it != myId }.map(CoordDir::canon).distinct()
            E("a", href = "/chat/${c.id}", attrs = if (c.id == current) mapOf("aria-current" to "page") else emptyMap(), onClick = { open(c.id) }, menu = { dmMenu(c) }) {
                if (others.size == 1) Avatar(others[0], "xs") else E("span", "avs") { others.forEach { Avatar(it, "xs") } }
                E("span", if (c.unread > 0) "unr grow ell" else "grow ell") { T(if (others.size == 1) (people[others[0]]?.name ?: others[0]) else c.name) }
                if (c.unread > 0) E("span", "bdg") { T(c.unread.toString()) }
            }
        }
    }
}

@Composable
private fun Stream(src: ChatSource, ch: ChatChannel, me: String, canPost: Boolean) {
    @Suppress("UNUSED_VARIABLE") val v = src.version // the parent read alone does not recompose a skipped child
    val list = src.messages(ch.id)
    DisposableEffect(ch.id, list.size) {
        window.setTimeout({ kotlinx.browser.document.querySelector(".thread > .stream")?.let { it.scrollTop = it.scrollHeight.toDouble() } }, 0)
        onDispose { }
    }
    E("div", "stream") {
        if (list.isEmpty()) E("p", "mut small", "padding:8px 10px") { T("No messages yet.") }
        var lastDay = ""
        var prev: ChatMessage? = null
        list.forEach { m ->
            val d = dayLabel(m.at)
            val newDay = d.isNotEmpty() && d != lastDay
            if (newDay) lastDay = d
            val cont = !newDay && grouped(prev, m)
            androidx.compose.runtime.key(if (m.local > 0) "l${m.local}" else "s${m.seq}") {
                if (newDay) E("div", "day") { E("span") { T(d) } }
                Msg(src, ch, m, me, inThread = false, cont = cont, canPost = canPost)
            }
            prev = m
        }
    }
}

/** Slack-style grouping: same author and kind, within 5 minutes, and the earlier one has no thread under it. */
private fun grouped(prev: ChatMessage?, m: ChatMessage): Boolean {
    if (prev == null || prev.deleted || m.deleted || prev.kind == "system" || m.kind == "system") return false
    if (prev.author != m.author || prev.kind != m.kind || prev.replyCount > 0) return false
    val gap = parseTimestampMillis(m.at) - parseTimestampMillis(prev.at)
    return !gap.isNaN() && gap in 0.0..300_000.0
}

private fun dayLabel(iso: String): String {
    val t = parseTimestampMillis(iso)
    if (t.isNaN()) return ""
    val d = Date(t)
    val today = Date()
    if (d.toDateString() == today.toDateString()) return "Today"
    if (d.toDateString() == Date(today.getTime() - 86_400_000.0).toDateString()) return "Yesterday"
    return d.toLocaleDateString("en-GB", js("({weekday:'long', day:'numeric', month:'long'})"))
}

private fun hm(iso: String): String {
    val t = parseTimestampMillis(iso)
    if (t.isNaN()) return ""
    val d = Date(t)
    return "${d.getHours().toString().padStart(2, '0')}:${d.getMinutes().toString().padStart(2, '0')}"
}

private val MENTION = Regex("@([a-z0-9][a-z0-9-]*)")

@Composable
private fun Msg(src: ChatSource, ch: ChatChannel, raw: ChatMessage, me: String, inThread: Boolean, cont: Boolean = false, canPost: Boolean = true) {
    // A renamed coordinator's old messages and @mentions show under its current id, name and avatar.
    val m = if (CoordDir.renamed.isEmpty()) raw else raw.copy(author = CoordDir.canon(raw.author), text = CoordDir.canonText(raw.text))
    val people = LocalPeople.current
    val isAgent = { id: String -> people[id]?.agent ?: CoordDir.looksLikeCoordinator(id) }
    if (m.deleted) {
        E("div", "msg del") { E("span", "av sys") { Icon("block", "s") }; E("div") { E("div", "tx mut") { E("i") { T("This message was deleted.") } } } }
        return
    }
    val said = m.subscription
    val pinged = said?.mentions(me, ch.owners.map(CoordDir::canon)) ?: MENTION.findAll(m.text).any { it.groupValues[1] == me }
    val approvers = m.reactions["+1"].orEmpty().filter { !isAgent(it) }
    val cls = when {
        m.kind == "system" -> "msg sys"
        pinged && (m.kind == "coordinator" || m.kind == "app") -> "msg ping"
        !inThread && ChatUi.thread == m.seq && ChatUi.side == "thread" -> "msg open"
        else -> "msg"
    } + (if (cont) " cont" else "") + (m.status?.let { " $it" } ?: "")
    if (!inThread && ChatUi.focus == m.seq) androidx.compose.runtime.LaunchedEffect(m.seq) {
        // Opened from a link to this message (notification, activity): bring it into view and flash it.
        kotlinx.browser.document.getElementById("m-${m.seq}")?.let { el ->
            el.asDynamic().scrollIntoView(kotlin.js.json("block" to "center"))
            el.classList.add("flash"); kotlinx.coroutines.delay(2000); el.classList.remove("flash")
        }
        ChatUi.focus = 0
    }
    val msgKey = "${if (inThread) "t" else "m"}:${ch.id}:${m.seq}"
    val fullCls = cls + (if (ChatUi.activeMsg == msgKey) " hov" else "")
    org.jetbrains.compose.web.dom.Div({
        classes(*fullCls.split(' ').filter { it.isNotEmpty() }.toTypedArray())
        attr("tabindex", "-1")
        if (!inThread) attr("id", "m-${m.seq}")
        if (m.kind != "system" && m.status == null) {
            onClick { e ->
                val touchLike = e.nativeEvent.asDynamic().pointerType == "touch" || window.innerWidth <= 839
                if (!touchLike || ChatUi.editing == "${ch.id}:${m.seq}") return@onClick
                val sel = window.asDynamic().getSelection()?.toString()
                if (!sel.isNullOrEmpty()) return@onClick
                val rawTarget = e.nativeEvent.target
                val targetEl = (rawTarget as? org.w3c.dom.Element) ?: (rawTarget as? org.w3c.dom.Node)?.parentElement
                if (targetEl?.closest("a, button, input, textarea, [data-pid], .msgtools, .rxrow, .replies, .editbox") != null) return@onClick
                ChatUi.activeMsg = if (ChatUi.activeMsg == msgKey) null else msgKey
            }
        }
    }) {
        if (cont) E("time", "gut") { T(hm(m.at)) }
        else if (m.kind == "system") E("span", "av sys") { Icon(if (said != null) "notifications" else "shield", "s") }
        else if (m.kind == "app") E("span", "av srcav", title = m.author) { Icon("apps") }
        else Avatar(m.author)
        E("div") {
            if (!cont) E("div", "hd") {
                if (m.kind == "system") E("b") { T("dittoSPACE") }
                else if (m.kind == "app") { E("b", "mono") { T(m.author) }; E("span", "pill apppill") { T("App") } }
                else E("b", if (isAgent(m.author)) "who bot" else "", attrs = mapOf("data-pid" to m.author)) { T(people[m.author]?.name ?: m.author) }
                E("time") { T(hm(m.at)) }
                m.via?.let { E("span", "via hide-c") { T(it) } }
                if (pinged && m.kind == "coordinator" && approvers.isNotEmpty()) E("span", "verdict") {
                    Icon("check_circle"); E("span") { T(if (me in approvers) "Approved by you" else "Approved by ${approvers.joinToString()}") }
                }
            }
            if (ChatUi.editing == "${ch.id}:${m.seq}") EditBox(src, ch, m) else if (said != null) E("div", "tx") { SubscriptionPostBody(said, pinged) } else E("div", "tx") {
                Md(Markdown.toHtml(m.text))
                if (m.edited) E("span", "edited") { T(" (edited)") }
                if (m.status == "sending") E("span", "edited sendst") { T(" sending…") }
            }
            if (m.status == "failed") E("div", "sendfail small") {
                Icon("error"); E("span") { T("Not sent: ${m.error ?: "error"}") }
                E("button", "btn sm tonal", onClick = { src.retry(ch.id, m.local) }) { T("Retry") }
                E("button", "btn sm txt", onClick = { src.discard(ch.id, m.local) }) { T("Discard") }
            }
            if (m.reactions.isNotEmpty()) E("div", "rxrow") { Reactions(m.reactions, me, compact = true, canReact = Permissions.can("REACTIONS_WRITE")) { code -> src.react(ch.id, m.seq, code, me) } }
            if (!inThread && m.replyCount > 0) {
                E("button", "replies", onClick = { ChatUi.thread = m.seq; ChatUi.side = "thread" }) {
                    val who = src.messages(ch.id, m.seq).filter { it.seq != m.seq }.map { it.author }.distinct()
                    E("span", "avs") { who.forEach { Avatar(it, "xs") } }
                    E("b") { T("${m.replyCount} ${if (m.replyCount == 1) "reply" else "replies"}") }
                    m.lastReplyAt?.let { t -> hm(t).takeIf { it.isNotEmpty() }?.let { E("span", "time") { T("Last reply $it") } } }
                    Icon("chevron_right", "s")
                }
            }
        }
        if (m.kind != "system" && m.status == null) MsgTools(src, ch, m, me, inThread, canPost)
    }
}

/** Edit my message in place (Slack): Enter saves, Shift+Enter is a new line, Esc cancels. */
@Composable
private fun EditBox(src: ChatSource, ch: ChatChannel, m: ChatMessage) {
    var text by remember(m.seq) { mutableStateOf(m.text) }
    var busy by remember(m.seq) { mutableStateOf(false) }
    var err by remember(m.seq) { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    fun save() {
        if (busy) return
        if (text.isBlank()) { err = "A message can't be empty. Delete it instead."; return }
        if (text.trim() == m.text) { ChatUi.editing = null; return }
        busy = true; err = null
        scope.launch {
            try { src.edit(ch.id, m.seq, text.trim()); ChatUi.editing = null }
            catch (e: Throwable) { err = "Not saved: ${e.message ?: "the server refused"}" }
            finally { busy = false }
        }
    }
    E("div", "editbox col", "gap:6px") {
        TextArea(text) {
            classes("inp"); attr("rows", "2"); attr("aria-label", "Edit message")
            onInput { text = it.value; err = null }
            onKeyDown { e ->
                if (e.key == "Enter" && !e.shiftKey) { e.preventDefault(); save() }
                if (e.key == "Escape") { e.preventDefault(); e.stopPropagation(); ChatUi.editing = null }
            }
            ref { it.focus(); it.setSelectionRange(it.value.length, it.value.length); onDispose { } }
        }
        err?.let { E("div", "small", "color:var(--err)", attrs = mapOf("role" to "alert")) { T(it) } }
        E("div", "row small", "gap:8px") {
            E("span", "mut") { T("Enter to save · Esc to cancel") }
            E("button", "btn sm txt end", onClick = { ChatUi.editing = null }) { T("Cancel") }
            E("button", "btn sm", onClick = { save() }) { T(if (busy) "Saving…" else "Save") }
        }
    }
}

/** Slack-style hover toolbar: small icon buttons at the message's top-right, inside its own box. */
@Composable
private fun MsgTools(src: ChatSource, ch: ChatChannel, m: ChatMessage, me: String, inThread: Boolean, canPost: Boolean) {
    val target = if (inThread) "thread" else "main"
    val canDelete = m.author == me && canPost || Permissions.can("MESSAGES_DELETE_OTHERS")
    fun quote() { ChatUi.insert = target to m.text.lines().joinToString("\n") { "> $it" } + "\n" }
    fun copy() { window.navigator.clipboard.writeText(m.text); Ui.toast("Copied") }
    fun link() = window.location.origin + withBasePath("/chat/" + ch.id + "/" + m.seq)
    E("div", "msgtools", attrs = mapOf("role" to "toolbar", "aria-label" to "Message actions")) {
        if (Permissions.can("REACTIONS_WRITE")) Button({ classes("ib", "s"); attr("title", "Add reaction"); onClick { ev -> ChatUi.activeMsg = null; openRxPicker(ev.nativeEvent) { code -> src.react(ch.id, m.seq, code, me) } } }) { Icon("add_reaction") }
        if (canPost && !inThread) E("button", "ib s", title = "Reply in thread", onClick = { ChatUi.activeMsg = null; ChatUi.thread = m.seq; ChatUi.side = "thread" }) { Icon("forum") }
        if (canPost) E("button", "ib s", title = "Quote", onClick = { ChatUi.activeMsg = null; quote() }) { Icon("format_quote") }
        E("button", "ib s", title = "Copy text", onClick = { ChatUi.activeMsg = null; copy() }) { Icon("content_copy") }
        Button({ classes("ib", "s"); attr("title", "More"); onClick { ev ->
            ChatUi.activeMsg = null
            val own = m.author == me && canPost
            openMenu(ev.nativeEvent, listOfNotNull(
                if (own) MenuItem("edit", "Edit message") { ChatUi.editing = "${ch.id}:${m.seq}" } else null,
                MenuItem("link", "Copy link") { window.navigator.clipboard.writeText(link()); Ui.toast("Link copied") },
                if (!inThread) MenuItem("mark_chat_unread", "Mark unread") { chatTry("Mark unread") { src.markUnread(ch.id, m.seq); Ui.toast("Marked unread from here") } } else null,
                if (canDelete) MenuItem("delete", "Delete message…", danger = true) {
                    Dlg.confirm("Delete this message?", "It's replaced by \"This message was deleted.\" for everyone. This can't be undone.", "Delete") { src.delete(ch.id, m.seq) }
                } else null,
            ))
        } }) { Icon("more_horiz") }
    }
}

@Composable
private fun SendBox(channel: String, ph: String, extra: String = "", target: String = "main", onCommand: () -> Unit = {}, onSend: (String, Boolean) -> Unit) {
    var text by remember { mutableStateOf("") }
    // Pictures attached to the next message: uploaded at once, sent as image lines with the text.
    var pics by remember(channel) { mutableStateOf(listOf<Pair<Int, String?>>()) } // local id -> URL (null while uploading)
    var picPreviews by remember(channel) { mutableStateOf(mapOf<Int, String>()) }
    var nextPic by remember { mutableStateOf(1) }
    val picScope = androidx.compose.runtime.rememberCoroutineScope()
    fun attach(files: List<dynamic>) {
        files.filter { Sanitize.isAllowedUploadMime(it?.type as? String) }.forEach { f ->
            val k = nextPic++
            pics = pics + (k to null)
            picPreviews = picPreviews + (k to (js("URL").createObjectURL(f) as String))
            picScope.launch {
                try { val url = ChatImages.upload(channel, f); pics = pics.map { if (it.first == k) k to url else it } }
                catch (e: Throwable) { pics = pics.filter { it.first != k }; Ui.toast("Picture not attached: ${e.message ?: "upload failed"}") }
            }
        }
    }
    fun pickFiles() {
        val inp = kotlinx.browser.document.createElement("input").asDynamic()
        inp.type = "file"; inp.accept = "image/png,image/jpeg,image/webp,image/gif"; inp.multiple = true
        inp.onchange = { attach((js("Array").from(inp.files) as Array<dynamic>).toList()) }
        inp.click()
    }
    var caret by remember { mutableStateOf(0) }
    var pickIdx by remember { mutableStateOf(0) }
    var pickOff by remember { mutableStateOf(false) }
    val cands = LocalMentionCands.current
    // @ or # token right before the caret (start of text or after whitespace/punctuation).
    val tok = Regex("(^|[\\s(\\[{,;:])([@#])([A-Za-z0-9._-]*)\$").find(text.take(caret))
    val sigil = tok?.groupValues?.get(2)
    val q = tok?.groupValues?.get(3)?.lowercase() ?: ""
    val matches = if (tok == null || pickOff) emptyList() else cands.filter { it.sigil == sigil && (it.id.lowercase().startsWith(q) || it.label.lowercase().split(' ').any { w -> w.startsWith(q) } || (q.length >= 2 && it.id.lowercase().contains(q))) }.take(8)
    fun accept(c: MentionCand) {
        val m = tok ?: return
        val start = m.range.first + m.groupValues[1].length
        val before = text.substring(0, start); val after = text.substring(caret)
        val ins = "${c.sigil}${c.id} "
        text = before + ins + after.trimStart()
        val pos = before.length + ins.length
        caret = pos; pickIdx = 0
        window.setTimeout({ (kotlinx.browser.document.querySelector(".send.${if (target == "thread") "tsend" else "main"} textarea") as? org.w3c.dom.HTMLTextAreaElement)?.let { it.focus(); it.setSelectionRange(pos, pos) } }, 0)
    }
    val inChannel = channel in LocalChannels.current
    var running by remember { mutableStateOf(false) }
    val commands = if (inChannel) subscriptionSuggestions(channel, text)?.takeIf { !pickOff && caret >= text.length } else null
    fun take(s: SubscriptionCommands.Suggestion) {
        text = text.dropLast(commands?.word?.length ?: 0) + s.insert
        val pos = text.length
        caret = pos; pickIdx = 0
        window.setTimeout({ (kotlinx.browser.document.querySelector(".send.${if (target == "thread") "tsend" else "main"} textarea") as? org.w3c.dom.HTMLTextAreaElement)?.let { it.focus(); it.setSelectionRange(pos, pos) } }, 0)
    }
    val ins = ChatUi.insert
    if (ins != null && ins.first == target) {
        text = if (text.isBlank()) ins.second else text.trimEnd() + "\n" + ins.second
        ChatUi.insert = null
        window.setTimeout({ (kotlinx.browser.document.querySelector(".send.${if (target == "thread") "tsend" else "main"} textarea") as? org.w3c.dom.HTMLElement)?.focus() }, 0)
    }
    fun send() {
        if (pics.any { it.second == null }) { Ui.toast("Wait for the picture to finish uploading"); return }
        val lines = pics.mapNotNull { it.second }.map { ChatImages.markdown(it) }
        val body = (listOf(text.trim()).filter { it.isNotEmpty() } + lines).joinToString("\n")
        if (inChannel && pics.isEmpty() && SubscriptionCommands.parse(text) != null) {
            if (running) return
            running = true
            picScope.launch {
                // What was typed stays in the box when the command fails.
                try { runSubscriptionCommand(channel, text); text = ""; onCommand() }
                catch (e: Throwable) { Ui.toast(e.message ?: "The server refused") } finally { running = false }
            }
            return
        }
        if (body.isNotBlank()) { onSend(body, false); text = ""; pics = emptyList(); picPreviews = emptyMap() }
    }
    E("div", "send anchor ${extra.ifEmpty { "main" }}") {
        E("button", "ib", title = "Attach a picture (or paste one)", onClick = { pickFiles() }) { Icon("attach_file") }
        if (pics.isNotEmpty()) E("div", "picstrip") {
            pics.forEach { (k, url) ->
                E("span", "pic" + if (url == null) " up" else "", title = if (url == null) "Uploading…" else "Attached") {
                    picPreviews[k]?.let { E("img", attrs = mapOf("src" to it, "alt" to "")) }
                    E("button", "ib s", title = "Remove", onClick = { pics = pics.filter { it.first != k } }) { Icon("close") }
                }
            }
        }
        TextArea(text) {
            classes("input"); attr("rows", "1"); attr("aria-label", ph); placeholder(ph)
            onInput { text = it.value; caret = (it.target.selectionStart ?: it.value.length); pickOff = false; pickIdx = 0 }
            onPaste { e ->
                val files = (js("Array").from(e.nativeEvent.asDynamic().clipboardData?.files ?: js("[]")) as Array<dynamic>).filter { Sanitize.isAllowedUploadMime(it?.type as? String) }
                if (files.isNotEmpty()) { e.preventDefault(); attach(files) }
            }
            onKeyUp { e -> if (e.key == "ArrowLeft" || e.key == "ArrowRight" || e.key == "Home" || e.key == "End") caret = (e.target as org.w3c.dom.HTMLTextAreaElement).selectionStart ?: caret }
            onClick { e -> caret = (e.target as org.w3c.dom.HTMLTextAreaElement).selectionStart ?: caret }
            onKeyDown { e ->
                if (commands != null) {
                    val n = commands.list.size
                    val picked = commands.list[pickIdx.coerceIn(0, n - 1)]
                    when {
                        e.key == "ArrowDown" -> { e.preventDefault(); pickIdx = (pickIdx + 1) % n; return@onKeyDown }
                        e.key == "ArrowUp" -> { e.preventDefault(); pickIdx = (pickIdx - 1 + n) % n; return@onKeyDown }
                        e.key == "Escape" -> { e.preventDefault(); e.stopPropagation(); pickOff = true; return@onKeyDown }
                        // Enter sends once the command is whole; until then it completes the word like Tab.
                        e.key == "Tab" || e.key == "Enter" && !e.shiftKey && picked.insert != commands.word && !SubscriptionCommands.isComplete(text) -> {
                            e.preventDefault(); take(picked); return@onKeyDown
                        }
                    }
                }
                if (matches.isNotEmpty()) when (e.key) {
                    "ArrowDown" -> { e.preventDefault(); pickIdx = (pickIdx + 1) % matches.size; return@onKeyDown }
                    "ArrowUp" -> { e.preventDefault(); pickIdx = (pickIdx - 1 + matches.size) % matches.size; return@onKeyDown }
                    "Enter", "Tab" -> { e.preventDefault(); accept(matches[pickIdx.coerceIn(0, matches.size - 1)]); return@onKeyDown }
                    "Escape" -> { e.preventDefault(); e.stopPropagation(); pickOff = true; return@onKeyDown }
                }
                if (e.key == "Enter" && !e.shiftKey) { e.preventDefault(); send() }
            }
        }
        if (commands != null) E("div", "mentionpick", attrs = mapOf("data-nopop" to "", "role" to "listbox", "aria-label" to commands.heading)) {
            E("div", "pickh") { T(commands.heading) }
            val on = pickIdx.coerceIn(0, commands.list.size - 1)
            commands.list.forEachIndexed { i, s ->
                E("div", "mi" + if (i == on) " on" else "", attrs = mapOf("role" to "option", "aria-selected" to (i == on).toString()), onClick = { take(s) }) {
                    E("span", "cmdname") { T(s.name) }
                    E("span", "small mut cmdnote") { T(s.note) }
                }
            }
        }
        if (matches.isNotEmpty()) E("div", "mentionpick", attrs = mapOf("data-nopop" to "", "role" to "listbox", "aria-label" to if (sigil == "#") "Channels" else Features.people().replaceFirstChar { it.uppercase() })) {
            matches.forEachIndexed { i, c ->
                E("div", "mi" + if (i == pickIdx.coerceIn(0, matches.size - 1)) " on" else "", attrs = mapOf("role" to "option"), onClick = { accept(c) }) {
                    if (c.sigil == "#") Icon("tag") else Avatar(c.id, "s")
                    E("span", if (c.bot) "who bot" else "who") { T(c.label) }
                    if (c.label != c.id) E("span", "small mut mono") { T("${c.sigil}${c.id}") }
                    if (c.bot) E("span", "small mut end") { T("Coordinator") }
                }
            }
        }
        Button({ classes("ib"); attr("title", "Emoji"); attr("aria-label", "Emoji"); onClick { ev ->
            openRxPicker(ev.nativeEvent, full = true) { code ->
                val emoji = REACTIONS.firstOrNull { it.first == code }?.second ?: code
                val at = caret.coerceIn(0, text.length)
                text = text.take(at) + emoji + text.drop(at)
                caret = at + emoji.length
                val pos = caret
                window.setTimeout({ (kotlinx.browser.document.querySelector(".send.${if (target == "thread") "tsend" else "main"} textarea") as? org.w3c.dom.HTMLTextAreaElement)?.let { it.focus(); it.setSelectionRange(pos, pos) } }, 0)
            }
        } }) { Icon("mood") }
        E("button", "btn", title = "Send", onClick = { send() }) { Icon("send") }
    }
}

@Composable
private fun ThreadPane(src: ChatSource, ch: ChatChannel, me: String, canPost: Boolean) {
    @Suppress("UNUSED_VARIABLE") val v = src.version
    val root = ChatUi.thread
    E("div", "pane") {
        E("header", "ph") {
            Icon("forum"); E("h3") { T("Thread") }; E("span", "small mut") { T("#${ch.name}") }
            E("button", "ib end", title = "Close thread", onClick = { ChatUi.side = null }) { Icon("close") }
        }
        if (root == 0L || src.messages(ch.id).none { it.seq == root }) {
            E("div", "stream tstream") { E("p", "mut small", "padding:12px") { T("Open a thread with the reply button on a message.") } }
            return@E
        }
        val list = src.messages(ch.id, root)
        E("div", "stream tstream") {
            list.forEachIndexed { i, m ->
                Msg(src, ch, m, me, inThread = true, cont = i > 1 && grouped(list[i - 1], m), canPost = canPost)
                if (i == 0) E("div", "day") { E("span") { T("${list.size - 1} ${if (list.size == 2) "reply" else "replies"}") } }
            }
        }
        if (canPost) SendBox(ch.id, "Reply…", "tsend", "thread", onCommand = { src.reload(ch.id) }) { text, notify -> src.post(ch.id, me, text, threadOf = root, notify = notify) }
    }
}

@Composable
private fun Details(src: ChatSource, ch: ChatChannel, me: String) {
    val people = LocalPeople.current
    E("div", "pane") {
        E("header", "ph") {
            Icon("info"); E("h3") { T(ch.name) }
            E("button", "ib end", title = "Close", onClick = { ChatUi.side = null }) { Icon("close") }
        }
        E("div", "details") {
            if (ch.kind == "channel") {
                E("div", "lab") { T("Alerts") }
                E("p", "note") { T((if (Features.ai) "Plain messages are info-only and never wake anyone." else "Plain messages notify no one.") + " Tag @owners, @name, or @all to notify.") }
                var pickingOwner by remember(ch.id) { mutableStateOf(false) }
                val explicitOwners = ch.owners.map(CoordDir::canon).distinct()
                val isChannelOwner = me in explicitOwners
                val canManageOwners = isChannelOwner && canPostIn(ch) || Permissions.can("CHANNELS_OWNERS_WRITE")
                // As on the server: the project's robots, unless robots are set as owners. Ones that only joined are not owners.
                val projOwn = if (ch.project.isNotEmpty() && explicitOwners.none { people[it]?.agent == true }) {
                    people.values.filter { it.id == CoordDir.canon(it.id) && it.agent && (it.project.equals(ch.project, ignoreCase = true) || it.role == ch.project) }.map { it.id }
                } else emptyList()
                E("div", "lab") { T("Owners (@owners)") }
                E("div", "row wrap follows") {
                    projOwn.filter { it !in explicitOwners }.forEach { id ->
                        val p = people[id]
                        E("span", "chip fixed", title = "Robot of this project") {
                            Avatar(id, "xs"); E("span") { T(p?.name ?: id) }
                        }
                    }
                    explicitOwners.forEach { id ->
                        val p = people[id]
                        E("span", "chip", title = "Channel owner (admin)") {
                            Avatar(id, "xs"); E("span") { T(p?.name ?: id) }
                            if (canManageOwners) E("button", "x", title = "Remove owner", attrs = mapOf("aria-label" to "Remove $id"), onClick = {
                                src.setOwners(ch.id, explicitOwners.filter { it != id })
                            }) { Icon("close", "s") }
                        }
                    }
                    if (canManageOwners) E("button", "chip add", title = if (Features.ai) "Add a human or coordinator owner" else "Add an owner", onClick = { pickingOwner = !pickingOwner }) {
                        Icon("add", "s"); T("Add owner")
                    }
                }
                if (canManageOwners && pickingOwner) {
                    val cands = people.values.filter { it.id == CoordDir.canon(it.id) && it.id !in explicitOwners }
                        .sortedWith(compareBy({ it.agent }, { it.name.lowercase() }))
                    E("div", "card r20", "padding:6px;margin-top:6px;max-height:220px;overflow:auto") {
                        if (cands.isEmpty()) {
                            E("p", "small mut", "padding:6px 8px") { T("Everyone is already a channel owner.") }
                        } else cands.forEach { p ->
                            E("button", "mi", "width:100%;text-align:left", onClick = {
                                src.setOwners(ch.id, explicitOwners + p.id)
                                pickingOwner = false
                            }) {
                                Avatar(p.id, "xs")
                                E("span", if (p.agent) "who bot grow" else "grow") { T(p.name) }
                                E("span", "small mut") { T(if (p.agent) "Coordinator" else "Member") }
                            }
                        }
                    }
                }
            }
            if (ch.topic.isNotEmpty()) {
                E("div", "lab") { T("Topic") }
                E("p") { T(ch.topic) }
            }
            if (ch.pins.isNotEmpty()) {
                E("div", "lab") { T("Pinned") }
                E("p", "mut") { T("${ch.pins.size} pinned message${if (ch.pins.size == 1) "" else "s"}") }
            }
            if (ch.kind == "channel") ChannelSubscriptions(ch)
            if (ch.createdBy.isNotEmpty()) {
                E("div", "lab") { T("Created by") }
                E("p") { T(people[ch.createdBy]?.name ?: ch.createdBy) }
            }
            E("div", "lab") { T("Members") }
            E("div", "chmembers") {
                (ch.members + ch.agents).map(CoordDir::canon).distinct().forEach { id ->
                    val p = people[id]
                    E("div") {
                        Avatar(id)
                        E("div", "grow") {
                            E("div", if (p?.agent == true) "who bot" else "", "font-weight:600") { T(p?.name ?: id) }
                            E("div", "sub") { T(if (p?.agent == true) (if (p.project.equals(ch.project, ignoreCase = true) || p.role == ch.project) "Coordinator" else "Participant") else (p?.role ?: "").replaceFirstChar { it.uppercase() }) }
                        }
                    }
                }
            }
        }
    }
}


/** One @mention or #channel suggestion. The id is what goes into the text: the backend wakes on plain @id. */
data class MentionCand(val sigil: String, val id: String, val label: String, val bot: Boolean = false)

/** Ids of the open channels, without direct messages. */
private val LocalChannels = androidx.compose.runtime.compositionLocalOf<Set<String>> { emptySet() }

val LocalMentionCands = androidx.compose.runtime.compositionLocalOf { emptyList<MentionCand>() }

/** People and coordinators (directory, channel members, project coordinators) plus open channels. */
private fun mentionCands(people: Map<String, Person>, ch: ChatChannel, chans: List<ChatChannel>, extraCoords: List<String>): List<MentionCand> {
    // Only canonical entries (former coordinator aliases stay in people for lookups, never as duplicate @suggestions).
    val canonicalPeople = people.filter { (k, p) -> k == p.id }
    val members = ch.members.map(CoordDir::canon).toSet()
    val agents = ch.agents.map(CoordDir::canon).toSet()
    val ids = (canonicalPeople.keys + members + agents + extraCoords.map(CoordDir::canon)).distinct()
    val ppl = ids.map { id ->
        val p = people[id]
        MentionCand("@", id, p?.name?.takeIf { it.isNotBlank() } ?: id, p?.agent ?: CoordDir.looksLikeCoordinator(id))
    }.sortedWith(compareBy({ it.id !in members && it.id !in agents }, { it.bot }, { it.label.lowercase() }))
    val hashes = chans.filter { it.kind == "channel" }.map { MentionCand("#", it.id, it.name) }
    // Group mentions (backend groups.go), channels only.
    val groups = if (ch.kind != "channel") emptyList() else listOfNotNull(
        MentionCand("@", "owners", if (ch.project.isNotEmpty()) "Project & channel owners" else "Channel owners (admins)", bot = false),
        MentionCand("@", "all", if (ch.id == "general") (if (Features.ai) "Everyone (all members and coordinators)" else "Everyone (all members)") else "Everyone in this channel", bot = false),
        MentionCand("@", "all-coordinators", "All coordinators", bot = true).takeIf { Features.ai },
        MentionCand("@", "all-runtimes", "All runtimes (starts a thread where a runtime has none)", bot = true).takeIf { Features.ai },
    )
    return ppl + groups + hashes
}

/** A project's display name from /api/projects (its id until that has loaded). */
internal fun projectName(id: String): String = Projects.list.firstOrNull { it.id == id }?.name ?: id

/** \@owners, \@all, \@all-coordinators (alias \@all-agents) and \@all-runtimes. */
internal val GROUP_MENTIONS = setOf("owners", "all", "all-coordinators", "all-agents", "all-runtimes")
