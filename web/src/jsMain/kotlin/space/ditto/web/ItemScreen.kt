package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.await
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Article
import org.jetbrains.compose.web.dom.Aside
import org.jetbrains.compose.web.dom.B
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.DDescription
import org.jetbrains.compose.web.dom.DList
import org.jetbrains.compose.web.dom.DTerm
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Footer
import org.jetbrains.compose.web.dom.H1
import org.jetbrains.compose.web.dom.H4
import org.jetbrains.compose.web.dom.Header
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Section
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text
import space.ditto.web.fb.doc
import space.ditto.web.fb.getDoc
import space.ditto.web.ui.Avatar
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.Lbl
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.Prio
import space.ditto.web.ui.RawHtml
import space.ditto.web.ui.Reactions
import space.ditto.web.ui.StatePill
import space.ditto.web.ui.Who

private sealed interface ItemLoad {
    data object Loading : ItemLoad
    data object Missing : ItemLoad
    data class Ready(val item: Item) : ItemLoad
    data class Failed(val message: String) : ItemLoad
}

/** Item detail: one read of `items/{id}` when opened (no listener; the board listener carries live changes). */
@Composable
fun ItemScreen(id: String, s: SessionState.Member) {
    var load: ItemLoad by remember(id) { mutableStateOf(ItemLoad.Loading) }
    LaunchedEffect(id) {
        load = try {
            val snap = getDoc(doc(Session.db, "items", id)).await()
            if (snap.exists()) ItemLoad.Ready(parseItem(snap.data())) else ItemLoad.Missing
        } catch (e: Throwable) {
            ItemLoad.Failed(e.message ?: "Could not load $id")
        }
    }
    val ready = load as? ItemLoad.Ready
    DisposableEffect(ready?.item) {
        Hotkeys.item = ready?.item
        onDispose { Hotkeys.item = null }
    }
    when (val l = load) {
        ItemLoad.Loading -> Div({ classes("card", "empty") }) { Span({ classes("mut") }) { Text("Loading $id…") } }
        ItemLoad.Missing -> Div({ classes("card", "empty") }) { P { Text("$id does not exist or was removed.") } }
        is ItemLoad.Failed -> Div({ classes("banner", "err"); attr("role", "alert") }) { Icon("error", fill = true); Span { Text(l.message) } }
        is ItemLoad.Ready -> ItemDetail(l.item, me(s))
    }
}

/** The signed-in user's id in the people directory, for "mine" reactions. Spike: matched by name or email. */
@Composable
private fun me(s: SessionState.Member): String? {
    val people = LocalPeople.current
    val keys = listOfNotNull(s.user.displayName, s.user.email?.substringBefore('@'))
    return people.values.firstOrNull { p -> keys.any { it.equals(p.id, true) || it.equals(p.name, true) } }?.id
}

@Composable
private fun ItemDetail(item: Item, me: String?) {
    val people = LocalPeople.current
    Div({ style { property("margin", "4px 4px 18px") } }) {
        H1({ style { property("margin-bottom", "12px") } }) { Text(item.title) }
        Div({ classes("row", "wrap"); style { property("gap", "8px 10px") } }) {
            StatePill(item.state, big = true)
            KindBadge(item.kind)
            Span({ classes("mut") }) {
                Text("opened by ")
                B({ style { property("color", "var(--ink)"); property("font-weight", "600") } }) { Text(people[item.reporter]?.name ?: item.reporter) }
                val n = item.log.count { it.bodyHtml != null }
                Text(" on ${shortDate(item.created)} · updated ${ago(item.updated)} · $n comment${if (n == 1) "" else "s"}")
            }
        }
    }
    Div({ classes("detail") }) {
        Div({ classes("col"); style { property("gap", "14px") } }) {
            Div({ classes("tl") }) {
                Comment(item.reporter, shortDate(item.created), item.bodyHtml, item.reactions["body"].orEmpty(), "c0", null, me, isAuthor = true)
                // Log is stored newest first (spec §2.3); the timeline reads oldest first, like GitHub.
                item.log.reversed().filter { it.id != "c0" }.forEach { e ->
                    if (e.bodyHtml != null) Comment(e.actor, clock(e.at), e.bodyHtml, item.reactions[e.id].orEmpty(), e.id, e.via, me)
                    else Event(e)
                }
            }
        }
        Sidebar(item)
    }
}

@Composable
private fun Comment(author: String, whenText: String, html: String, rx: Map<String, List<String>>, cid: String, via: String?, me: String?, isAuthor: Boolean = false) {
    Article({ classes("cmt"); attr("id", cid) }) {
        Span({ classes("tav") }) { Avatar(author) }
        Header {
            Who(author, avatar = false)
            if (isAuthor) Span({ classes("pill", "line"); style { property("height", "20px") } }) { Text("Author") }
            Span({ classes("time") }) { Text(whenText) }
            via?.let { Span({ classes("via", "hide-c") }) { Text(it) } }
            Span({ classes("mono", "faint", "small", "end") }) { Text(cid) }
        }
        Div({ classes("body") }) { RawHtml(html) }
        Footer { Reactions(rx, me) }
    }
}

private fun eventIcon(what: String): Pair<String, String> = when {
    what.startsWith("approved") -> "thumb_up" to "ok"
    what.startsWith("state") -> "pending" to "pri"
    what.startsWith("assigned") -> "person" to ""
    what.startsWith("claimed") -> "lock" to "pri"
    what.startsWith("linked") -> "link" to ""
    what.startsWith("created") -> "add" to ""
    else -> "history" to ""
}

@Composable
private fun Event(e: LogEntry) {
    val (icon, tone) = eventIcon(e.what)
    Div({ classes("ev") }) {
        Span({ classes("evi"); if (tone.isNotEmpty()) classes(tone) }) { Icon(icon) }
        Who(e.actor, avatar = false)
        Span { Text(e.what) }
        e.via?.let { Span({ classes("via", "hide-c") }) { Text(it) } }
        Span({ classes("time") }) { Text(clock(e.at)) }
    }
}

@Composable
private fun Sidebar(item: Item) {
    val people = LocalPeople.current
    Aside({ classes("card", "r20", "sb"); style { property("padding", "4px 16px") } }) {
        Section {
            H4 { Text("Assignees") }
            Div({ classes("col"); style { property("gap", "10px") } }) {
                if (item.assignees.isEmpty()) Span({ classes("mut", "small") }) { Text("Nobody yet") }
                item.assignees.forEach { a ->
                    Div({ classes("row") }) {
                        Avatar(a, "s")
                        Span({ classes("grow", "who"); if (people[a]?.agent ?: a.endsWith("-coord")) classes("bot") }) { Text(people[a]?.name ?: a) }
                    }
                }
            }
        }
        Section {
            H4 { Text("Details") }
            DList({ classes("kv") }) {
                DTerm { Text("Priority") }; DDescription { Prio(item.priority); Text(" "); Span({ classes("mut") }) { Text(PRIO_NAME[item.priority]) } }
                DTerm { Text("Kind") }; DDescription({ classes("row") }) { KindBadge(item.kind); Text(item.kind.replaceFirstChar { it.uppercase() }) }
                if (item.area.isNotEmpty()) { DTerm { Text("Area") }; DDescription { Lbl(item.area) } }
                item.goal?.let { DTerm { Text("Goal") }; DDescription { Text(it) } }
            }
        }
        item.doneWhen?.let { Section { H4 { Text("Done when") }; P({ style { property("font-size", "13.5px") } }) { Text(it) } } }
        if (item.links.isNotEmpty()) Section {
            H4 { Text("Development") }
            item.links.forEach { l ->
                A(l.url, { classes("dev"); attr("target", "_blank"); attr("rel", "noopener"); style { property("color", "inherit"); property("text-decoration", "none") } }) {
                    Span({ style { property("color", if (l.type == "code") "var(--mut)" else "var(--ok)") } }) {
                        Icon(when (l.type) { "pr" -> "merge"; "issue" -> "adjust"; "commit" -> "commit"; "code" -> "description"; else -> "link" })
                    }
                    Div({ classes("grow") }) {
                        Div({ style { property("font-weight", "500") } }) { Text(l.label ?: githubShort(l.url)) }
                        Div({ classes("small", "mut", "mono") }) { Text(l.type) }
                    }
                }
            }
        }
        Section {
            Div({ classes("row") }) {
                // Raw markdown for robots and agents (spec §11). Served by the backend, not by this spike.
                A("/items/${item.id}.md", { classes("btn", "sm", "txt"); style { property("margin-left", "-12px") } }) { Icon("description"); Text("Raw markdown") }
                Button({ classes("btn", "sm", "txt"); attr("title", "Copy item link  Y"); onClick { Hotkeys.copyLink(item.id) } }) { Icon("link"); Text("Copy link") }
            }
        }
    }
}

/** https://github.com/example-org/CAD/pull/318 -> exampleCAD#318 */
private fun githubShort(url: String): String {
    val m = Regex("github\\.com/[^/]+/([^/]+)/(?:pull|issues)/(\\d+)").find(url) ?: return url.substringAfter("://")
    return "${m.groupValues[1]}#${m.groupValues[2]}"
}
