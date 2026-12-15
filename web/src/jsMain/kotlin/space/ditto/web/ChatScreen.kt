package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.browser.window
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.TextArea
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.Reactions
import space.ditto.web.ui.T
import space.ditto.web.ui.escapeHtml
import kotlin.js.Date

/** Chat UI state that outlives the screen: open channel, open thread, side pane. */
object ChatUi {
    var channel: String by mutableStateOf("dittocad")
    var thread: Long by mutableStateOf(0)
    /** "thread" or "details" in the right pane; null = closed (phones and narrow screens). */
    var side: String? by mutableStateOf(null)
    var rooms: Boolean by mutableStateOf(false)
}

/** Slack-style chat (spec §2.11, mockup "chat"): rooms, stream with threads and reactions, side pane. */
@Composable
fun ChatScreen(s: SessionState.Member) {
    // Real chat API unless this is a demo or the API is not there; then the sample (with its badge).
    if (!Config.demo) ApiChat.start()
    val src: ChatSource = if (Config.demo || ApiChat.available == false) SampleChat else ApiChat
    @Suppress("UNUSED_VARIABLE") val v = src.version // recompose on change
    val me = me(s) ?: s.user.uid
    val chans = src.channels()
    if (src === ApiChat && ApiChat.available == null) { E("div", "card empty") { E("span", "mut") { T("Loading chat…") } }; return }
    val ch = chans.firstOrNull { it.id == ChatUi.channel } ?: chans.firstOrNull { it.kind == "channel" } ?: chans.firstOrNull()
    if (ch == null) { E("div", "card empty") { E("span", "mut") { T("No channels yet.") } }; return }
    DisposableEffect(ch.id) { src.markRead(ch.id); onDispose { } }

    E("div", "pagehead chathead") {
        E("h1", "hide-c") { T("Chat") }
        src.note?.let { E("span", "pill ter", title = "The chat API is not live yet") { Icon("bolt"); T(it) } }
    }
    E("div", "chat" + (if (ChatUi.side != null) " side-open" else "") + (if (ChatUi.rooms) " rooms-open" else "")) {
        Rooms(chans, ch.id)
        E("section", "thread") {
            E("header") {
                E("button", "ib only-c", "margin-left:-8px", title = "Channels and messages", onClick = { ChatUi.rooms = true }) { Icon("arrow_back") }
                E("span", "hide-c", "display:inline-grid") { if (ch.kind == "channel") Icon("tag") else Avatar(ch.members.firstOrNull { it != me } ?: me, "s") }
                E("div", "grow", "min-width:0") {
                    E("h3") { if (ch.kind == "channel") E("span", "only-c", "color:var(--mut)") { T("#") }; T(ch.name) }
                    if (ch.topic.isNotEmpty()) E("div", "topic small mut ell hide-c") { T(ch.topic) }
                }
                E("span", "row", "gap:2px") {
                    E("span", "avs hide-c", "margin-right:4px") { (ch.members + ch.agents).forEach { Avatar(it, "xs") } }
                    E("button", "ib hide-c", title = "Topic, pins and members", onClick = { ChatUi.side = if (ChatUi.side == "details") null else "details" }) { Icon("info") }
                    E("button", "ib", title = "Search", onClick = { Ui.palette = true }) { Icon("search") }
                }
            }
            Stream(src, ch, me)
            SendBox(if (ch.kind == "channel") "Message #${ch.name}" else "Message ${ch.name}") { text -> src.post(ch.id, me, text) }
        }
        if (ChatUi.side != null) E("aside", "people side") {
            if (ChatUi.side == "details") Details(ch) else ThreadPane(src, ch, me)
        }
    }
}

@Composable
private fun Rooms(chans: List<ChatChannel>, current: String) {
    fun open(id: String) { ChatUi.channel = id; ChatUi.thread = 0; ChatUi.rooms = false; if (ChatUi.side == "thread") ChatUi.side = null }
    E("nav", "rooms") {
        E("a", href = "#/chat", onClick = { notYet("Threads you follow") }) { Icon("forum"); E("span") { T("Threads") } }
        E("a", href = "#/chat", onClick = { notYet("Mentions and reactions") }) { Icon("alternate_email"); T("Mentions") }
        E("a", href = "#/chat", onClick = { notYet("Announcements") }) { Icon("campaign"); T("Announcements") }
        E("div", "h") { T("Channels"); E("button", "ib s", title = "New channel", onClick = { notYet("New channel") }) { Icon("add") } }
        chans.filter { it.kind == "channel" }.forEach { c ->
            E("a", href = "#/chat", attrs = if (c.id == current) mapOf("aria-current" to "page") else emptyMap(), onClick = { open(c.id) }) {
                Icon("tag"); E("span", if (c.unread > 0) "unr" else "") { T(c.name) }
                if (c.unread > 0) E("span", "bdg end") { T(c.unread.toString()) }
            }
        }
        E("div", "h") { T("Direct messages"); E("button", "ib s", title = "New message", onClick = { notYet("New message") }) { Icon("add") } }
        val people = LocalPeople.current
        chans.filter { it.kind != "channel" }.forEach { c ->
            val others = c.members.filter { it != "ella" }
            E("a", href = "#/chat", attrs = if (c.id == current) mapOf("aria-current" to "page") else emptyMap(), onClick = { open(c.id) }) {
                if (others.size == 1) Avatar(others[0], "s") else E("span", "avs") { others.forEach { Avatar(it, "xs") } }
                val bot = others.size == 1 && (people[others[0]]?.agent ?: others[0].endsWith("-coord"))
                E("span", listOfNotNull(if (bot) "who bot" else null, if (c.unread > 0) "unr" else null).joinToString(" ")) { T(c.name) }
                if (c.unread > 0) E("span", "bdg end") { T(c.unread.toString()) }
            }
        }
    }
}

@Composable
private fun Stream(src: ChatSource, ch: ChatChannel, me: String) {
    val list = src.messages(ch.id)
    DisposableEffect(ch.id, list.size) {
        window.setTimeout({ kotlinx.browser.document.querySelector(".thread > .stream")?.let { it.scrollTop = it.scrollHeight.toDouble() } }, 0)
        onDispose { }
    }
    E("div", "stream") {
        E("div", "chan-intro") {
            E("span", "ci") { Icon(if (ch.kind == "channel") "tag" else "forum", "l") }
            E("div") { E("h2") { T(ch.name) }; E("p", "mut small") { T("Created by ${ch.createdBy}. History is kept for good.") } }
        }
        var lastDay = ""
        list.forEach { m ->
            val d = dayLabel(m.at)
            if (d != lastDay) { lastDay = d; E("div", "day") { E("span") { T(d) } } }
            Msg(src, ch, m, me, inThread = false)
        }
    }
}

private fun dayLabel(iso: String): String {
    val d = Date(iso)
    val today = Date()
    if (d.toDateString() == today.toDateString()) return "Today"
    if (d.toDateString() == Date(today.getTime() - 86_400_000.0).toDateString()) return "Yesterday"
    return d.toLocaleDateString("en-GB", js("({weekday:'long', day:'numeric', month:'long'})"))
}

private fun hm(iso: String): String {
    val d = Date(iso)
    return "${d.getHours().toString().padStart(2, '0')}:${d.getMinutes().toString().padStart(2, '0')}"
}

private val ITEM_REF = Regex("\\b([A-Z]{2,6}-\\d+)\\b")
private val REPO_REF = Regex("\\b([A-Za-z0-9]+#\\d+|[a-z]+@[0-9a-f]{4,})\\b")
private val MENTION = Regex("@([a-z0-9][a-z0-9-]*)")

/** Plain text (markdown subset later) to safe HTML: item refs link, repo refs mono, @mentions chips. */
private fun render(text: String, me: String, agents: (String) -> Boolean): String {
    var h = escapeHtml(text)
    h = MENTION.replace(h) { m ->
        val id = m.groupValues[1]
        val cls = if (id == me) "at me" else "at"
        "<span class=\"$cls\">@${if (agents(id)) "🤖 " else ""}$id</span>"
    }
    h = ITEM_REF.replace(h) { m -> "<a class=\"ref\" href=\"#/item/${m.groupValues[1]}\">${m.groupValues[1]}</a>" }
    h = REPO_REF.replace(h) { m -> "<span class=\"mono\">${m.groupValues[1]}</span>" }
    return h
}

@Composable
private fun Msg(src: ChatSource, ch: ChatChannel, m: ChatMessage, me: String, inThread: Boolean) {
    val people = LocalPeople.current
    val isAgent = { id: String -> people[id]?.agent ?: id.endsWith("-coord") }
    if (m.deleted) {
        E("div", "msg del") { E("span", "av sys") { Icon("block", "s") }; E("div") { E("div", "tx mut") { E("i") { T("This message was deleted.") } } } }
        return
    }
    val pinged = MENTION.findAll(m.text).any { it.groupValues[1] == me }
    val approvers = m.reactions["+1"].orEmpty().filter { !isAgent(it) }
    val cls = when {
        m.kind == "system" -> "msg sys"
        pinged && m.kind == "coordinator" -> "msg ping"
        !inThread && ChatUi.thread == m.seq && ChatUi.side == "thread" -> "msg open"
        else -> "msg"
    }
    E("div", cls) {
        if (m.kind == "system") E("span", "av sys") { Icon("shield", "s") } else Avatar(m.author)
        E("div") {
            E("div", "hd") {
                if (m.kind == "system") E("b") { T("dittoSPACE") }
                else E("b", if (isAgent(m.author)) "who bot" else "") { T(people[m.author]?.name ?: m.author) }
                E("time") { T(hm(m.at)) }
                m.via?.let { E("span", "via hide-c") { T(it) } }
                if (pinged && m.kind == "coordinator" && approvers.isNotEmpty()) E("span", "verdict") {
                    Icon("check_circle", fill = true); E("span") { T(if (me in approvers) "Approved by you" else "Approved by ${approvers.joinToString()}") }
                }
            }
            E("div", "tx") {
                RawHtml(render(m.text, me, isAgent))
                if (m.edited) E("span", "edited") { T(" (edited)") }
            }
            if (m.reactions.isNotEmpty()) E("div", "rxrow") { Reactions(m.reactions, me, compact = true) { code -> src.react(ch.id, m.seq, code, me) } }
            if (!inThread && m.replyCount > 0) {
                E("button", "replies", onClick = { ChatUi.thread = m.seq; ChatUi.side = "thread" }) {
                    val who = src.messages(ch.id, m.seq).filter { it.seq != m.seq }.map { it.author }.distinct()
                    E("span", "avs") { who.forEach { Avatar(it, "xs") } }
                    E("b") { T("${m.replyCount} ${if (m.replyCount == 1) "reply" else "replies"}") }
                    m.lastReplyAt?.let { E("span", "time") { T("Last reply ${hm(it)}") } }
                    Icon("chevron_right", "s")
                }
            }
        }
        if (m.kind != "system") E("div", "rx hoverbar") {
            if (!inThread) E("button", "z", title = "Reply in thread", onClick = { ChatUi.thread = m.seq; ChatUi.side = "thread" }) { Icon("forum", "s") }
            listOf("+1" to "👍", "eyes" to "👀").forEach { (code, e) -> E("button", "z", title = e, onClick = { src.react(ch.id, m.seq, code, me) }) { E("span", "e") { T(e) } } }
            org.jetbrains.compose.web.dom.Button({ classes("z"); attr("title", "Add reaction"); onClick { ev -> space.ditto.web.ui.openRxPicker(ev.nativeEvent) { code -> src.react(ch.id, m.seq, code, me) } } }) { Icon("add_reaction", "s") }
        }
    }
}

@Composable
private fun SendBox(ph: String, extra: String = "", onSend: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    fun send() { if (text.isNotBlank()) { onSend(text.trim()); text = "" } }
    E("div", "send anchor $extra") {
        E("button", "ib", title = "Attach image", onClick = { notYet("Images in chat") }) { Icon("attach_file") }
        TextArea(text) {
            classes("input"); attr("rows", "1"); attr("aria-label", ph); placeholder(ph)
            onInput { text = it.value }
            onKeyDown { e -> if (e.key == "Enter" && !e.shiftKey) { e.preventDefault(); send() } }
        }
        E("button", "btn", title = "Send", onClick = { send() }) { Icon("send", fill = true) }
    }
}

@Composable
private fun ThreadPane(src: ChatSource, ch: ChatChannel, me: String) {
    val root = ChatUi.thread
    var also by remember(root) { mutableStateOf(false) }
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
                Msg(src, ch, m, me, inThread = true)
                if (i == 0) E("div", "day") { E("span") { T("${list.size - 1} ${if (list.size == 2) "reply" else "replies"}") } }
            }
        }
        SendBox("Reply…", "tsend") { text -> src.post(ch.id, me, text, threadOf = root, alsoChannel = also) }
        E("label", "also small mut") {
            Input(InputType.Checkbox) { classes("cb"); checked(also); onChange { also = it.value } }
            T("Also send to #${ch.name}")
        }
    }
}

@Composable
private fun Details(ch: ChatChannel) {
    val people = LocalPeople.current
    E("div", "pane") {
        E("header", "ph") {
            Icon("info"); E("h3") { T(ch.name) }
            E("button", "ib end", title = "Close", onClick = { ChatUi.side = null }) { Icon("close") }
        }
        E("div", style = "overflow:auto;padding:4px 16px 16px") {
            if (ch.topic.isNotEmpty()) {
                E("div", "lab", "margin-bottom:6px") { T("Topic") }
                E("p", "small", "margin-bottom:16px") { T(ch.topic) }
            }
            if (ch.pins.isNotEmpty()) {
                E("div", "lab", "margin-bottom:6px") { T("Pinned") }
                E("div", "col small", "gap:8px;margin-bottom:16px") {
                    E("span") { ItemKey("CAD-142"); T(" "); E("span", "mut") { T("Fillet fails on coplanar faces") } }
                }
            }
            E("div", "lab", "margin-bottom:4px") { T("Members") }
            E("div", "rows") {
                (ch.members + ch.agents).forEach { id ->
                    val p = people[id]
                    E("div", style = "padding:8px 4px") {
                        Avatar(id)
                        E("div", "grow") {
                            E("div", if (p?.agent == true) "who bot" else "", "font-weight:600") { T(p?.name ?: id) }
                            E("div", "sub") { T(if (p?.agent == true) (if (id == "cad-coord") "Coordinator" else "Participant") else (p?.role ?: "").replaceFirstChar { it.uppercase() }) }
                        }
                    }
                }
            }
        }
    }
}

