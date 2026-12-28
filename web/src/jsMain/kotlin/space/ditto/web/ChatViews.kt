package space.ditto.web

import androidx.compose.runtime.Composable
import space.ditto.web.ui.*

/** One row in a chat view: who, where, when, what, and where a click goes. */
private class InboxRow(
    val author: String, val channel: String, val at: String, val text: String,
    val href: String, val thread: Long = 0, val extra: String = "", val item: String = "",
)

/**
 * /chat/threads, /chat/mentions and /chat/announcements: lists read from the backend's
 * in-memory index (no extra database reads). Each row links to the message.
 */
@Composable
fun InboxView(view: String, chans: List<ChatChannel>) {
    val title = when (view) { "threads" -> "Threads"; "mentions" -> "Mentions"; else -> "Announcements" }
    val icon = when (view) { "threads" -> "forum"; "mentions" -> "alternate_email"; else -> "campaign" }
    fun where(c: String): String {
        val ch = chans.firstOrNull { it.id == c } ?: return "#$c"
        return when {
            ch.project.isNotEmpty() -> projectName(ch.project)
            ch.kind == "channel" -> "#${ch.name}"
            else -> ch.name
        }
    }
    val chansKey = chans.map { it.id }.joinToString(",")
    val load: Load<List<InboxRow>> = when (view) {
        "mentions" -> useApi("/api/chat/mentions?limit=50", key = chansKey) { r ->
            (r.hits as? Array<dynamic>).orEmpty().map { h ->
                val c = h.channel as String; val seq = (h.seq as Number).toLong(); val of = (h.thread_of as? Number)?.toLong() ?: 0
                InboxRow(h.author as String, c, h.at as String, h.snippet as String,
                    "/chat/$c/${if (of > 0) of else seq}", thread = of)
            }
        }
        "threads" -> useApi("/api/chat/threads?limit=50", key = chansKey) { r ->
            (r.threads as? Array<dynamic>).orEmpty().map { t ->
                val c = t.channel as String; val seq = (t.seq as Number).toLong(); val n = (t.replies as Number).toInt()
                InboxRow(t.author as String, c, t.last_reply_at as String, t.snippet as String, "/chat/$c/$seq", thread = seq,
                    extra = "$n ${if (n == 1) "reply" else "replies"}, last by @${t.last_author}")
            }
        }
        else -> useApi("/api/announcements?limit=30") { r ->
            (r.announcements as? Array<dynamic>).orEmpty().map { a ->
                val item = a.item as? String
                InboxRow(a.author as String, "", a.at as String, a.text as String,
"", item = item.orEmpty(),
                    extra = listOfNotNull(a.kind as? String, if (a.ack_required == true) "ack needed" else null).joinToString(" · "))
            }
        }
    }
    E("section", "thread inbox") {
        E("header") {
            E("button", "ib wnarrow-chat", "margin-left:-8px", title = "Channels and messages", onClick = { ChatUi.rooms = true }) { Icon("arrow_back") }
            E("span", "hide-c", "display:inline-grid") { Icon(icon) }
            E("div", "grow", "min-width:0") { E("h3") { T(title) } }
        }
        E("div", "stream") {
            when (load) {
                is Load.Loading -> E("div", "empty mut", "padding:24px") { T("Loading…") }
                is Load.Failed -> E("div", "banner warn", "margin:12px") { Icon("cloud_off"); E("div", "grow") { T("Could not load $title (${load.message}).") } }
                is Load.Ready -> if (load.value.isEmpty()) E("div", "empty mut", "padding:24px") { T("Nothing yet.") } else load.value.forEach { row ->
                    val body: @Composable () -> Unit = {
                        Avatar(row.author, "")
                        E("div", "grow", "min-width:0") {
                            E("div", "meta small") {
                                E("b") { T(row.author) }
                                if (row.channel.isNotEmpty()) E("span", "mut") { T(" in ${where(row.channel)}") }
                                ago(row.at).takeIf { it.isNotEmpty() }?.let { E("span", "mut") { T(" · $it") } }
                            }
                            E("div", "txt") { T(row.text) }
                            if (row.extra.isNotEmpty()) E("div", "small mut") { T(row.extra) }
                        }
                    }
                    if (row.href.isEmpty()) E("div", "msg inboxrow" + if (row.item.isNotEmpty()) " link" else "", onClick = { if (row.item.isNotEmpty()) Ui.openItem(row.item) }) { body() }
                    else E("a", "msg inboxrow", href = row.href, onClick = {
                        if (row.thread > 0) { ChatUi.thread = row.thread; ChatUi.side = "thread" }
                    }) { body() }
                }
            }
        }
    }
}
