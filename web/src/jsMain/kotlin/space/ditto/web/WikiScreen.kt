package space.ditto.web

import space.ditto.web.ui.tipAttrs
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.browser.window
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Img
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.TextArea
import org.w3c.dom.HTMLElement
import kotlin.js.json
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.LocalPeople
import space.ditto.web.ui.MenuItem
import space.ditto.web.ui.openMenu
import space.ditto.web.ui.rowMenu
import space.ditto.web.ui.Md
import space.ditto.web.ui.StateIcon
import space.ditto.web.ui.T
import space.ditto.web.ui.TREE_EDGE
import space.ditto.web.ui.TREE_INDENT
import space.ditto.web.ui.TreeDrop
import space.ditto.web.ui.treeByDragging

/*
 * The global wiki: /wiki lists every space (one per project, made automatically, plus Shared);
 * /wiki/{space}/{a}/{b} is page a/b, a child of page a (Confluence-style directory paths). Pages are markdown files in
 * the data repo (wiki/{space}/…), rendered and sanitised on the server. Everything here comes
 * from /api/wiki; an empty space shows an honest empty state, never sample pages.
 */

private const val SHARED = "_shared"

data class WSpace(val id: String, val name: String, val icon: String, val iconImage: String, val shared: Boolean, val pages: Int)
data class WEntry(val path: String, val title: String, val kind: String, val folder: Boolean, val children: Int, val updated: String, val sha: String = "")
data class WCrumb(val space: String, val path: String, val title: String)
data class WItemRef(val project: String, val id: String, val title: String, val state: String)
data class WPage(
    val space: String, val path: String, val title: String, val sha: String, val exists: Boolean,
    val kind: String, val status: String, val tags: List<String>, val authors: List<String>, val updated: String, val created: String,
    val movedTo: String, val body: String,
    val children: List<WEntry>, val crumbs: List<WCrumb>, val backlinks: List<WCrumb>, val invalid: String,
    val itemBacklinks: List<WItemRef> = emptyList(),
)

private fun strs(a: dynamic): List<String> = (a as? Array<dynamic>)?.mapNotNull { it as? String } ?: emptyList()

private fun parseSpace(s: dynamic): WSpace {
    val rawImg = (s.icon_image as String?) ?: ""
    val safeImg = Sanitize.safeImageUrl(rawImg)
    val img = when {
        safeImg == null -> ""
        safeImg.startsWith("/api/") || safeImg.startsWith("/img/") -> withBasePath(safeImg)
        else -> safeImg
    }
    return WSpace(
        s.id as String, (s.name as String?) ?: (s.id as String), (s.icon as String?) ?: "",
        img, s.shared == true, (s.pages as Number?)?.toInt() ?: 0,
    )
}

private fun parseEntry(e: dynamic) = WEntry(
    e.path as String, (e.title as String?) ?: (e.path as String), (e.kind as String?) ?: "", e.folder == true,
    (e.children as Number?)?.toInt() ?: 0, (e.updated as String?) ?: "", (e.sha as String?) ?: "",
)

private fun parseCrumb(c: dynamic) = WCrumb(c.space as String, c.path as String, (c.title as String?) ?: (c.path as String))

private fun parsePage(raw: dynamic): WPage {
    val p: dynamic = if (raw != null && raw != undefined && raw.page != null && raw.page != undefined) raw.page else raw
    if (p == null || p == undefined) {
        return WPage(
            space = "", path = "", title = "", sha = "", exists = false,
            kind = "", status = "", tags = emptyList(), authors = emptyList(), updated = "", created = "",
            movedTo = "", body = "",
            children = emptyList(), crumbs = emptyList(), backlinks = emptyList(), invalid = "",
        )
    }
    val f: dynamic = p.front ?: p
    val exists = if (p.exists != null && p.exists != undefined) p.exists == true
        else (p.body_md != null || p.body != null || p.title != null)
    return WPage(
        (p.space as? String) ?: (f?.space as? String) ?: "",
        (p.path as? String) ?: (f?.path as? String) ?: "",
        (p.title as? String) ?: (f?.title as? String) ?: "",
        (p.sha as? String) ?: "",
        exists,
        (f?.kind as? String) ?: (p.kind as? String) ?: "",
        (f?.status as? String) ?: (p.status as? String) ?: "",
        strs(f?.tags ?: p.tags),
        strs(f?.authors ?: p.authors),
        (f?.updated as? String) ?: (p.updated as? String) ?: "",
        (f?.created as? String) ?: (p.created as? String) ?: "",
        (f?.moved_to as? String) ?: (p.moved_to as? String) ?: "",
        (p.body_md as? String) ?: (p.body as? String) ?: "",
        ((p.children as? Array<dynamic>) ?: emptyArray()).map(::parseEntry),
        ((p.breadcrumbs as? Array<dynamic>) ?: emptyArray()).map(::parseCrumb),
        ((p.backlinks as? Array<dynamic>) ?: emptyArray()).map(::parseCrumb),
        (p.invalid as? String) ?: "",
        ((p.item_backlinks as? Array<dynamic>) ?: emptyArray()).map {
            WItemRef((it.project as? String) ?: "", (it.id as? String) ?: "", (it.title as? String) ?: "", (it.state as? String) ?: "")
        },
    )
}

/** Wiki dates are "2026-12-16 22:00Z" (like items); make them ISO so every browser parses them. */
fun wikiIso(s: String): String = if (Regex("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}Z$").matches(s)) s.replace(" ", "T").removeSuffix("Z") + ":00Z" else s

fun wikiUrl(space: String, path: String = ""): String = withBasePath(
    if (space == SHARED || space == "shared") "/wiki/shared" + (if (path.isEmpty()) "" else "/$path")
    else "/p/$space/wiki" + (if (path.isEmpty()) "" else "/$path")
)

private fun apiSpace(space: String) = if (space == "shared") SHARED else space

/** The page path for a title: lowercase words joined by '-' (same rule as the backend's Slug). */
fun wikiSlug(title: String): String {
    val sb = StringBuilder()
    var dash = false
    for (c in title.lowercase()) {
        if (c in 'a'..'z' || c in '0'..'9') { sb.append(c); dash = false }
        else if (sb.isNotEmpty() && !dash) { sb.append('-'); dash = true }
        if (sb.length >= 48) break
    }
    return sb.toString().trim('-')
}

private val KIND_LABEL = linkedMapOf("" to "Page", "design" to "Design", "decision" to "Decision", "process" to "Process", "note" to "Note")
private val KIND_ICON_W = mapOf("" to "article", "design" to "architecture", "decision" to "gavel", "process" to "account_tree", "note" to "sticky_note_2")

/** What a version can change besides the text. */
private val DETAIL_LABEL = mapOf("title" to "Title", "path" to "Address", "kind" to "Type", "status" to "Status", "tags" to "Tags")

/** UI state of the wiki that outlives one composition (editor open, draft title from "New page"). */
object WikiUi {
    var editing: Boolean by mutableStateOf(false)
    var draftTitle: String? by mutableStateOf(null)
    var history: Boolean by mutableStateOf(false)
    var reload: Int by mutableStateOf(0)
    var spaces: List<WSpace> by mutableStateOf(emptyList())
}

private sealed interface PageLoad {
    data object Loading : PageLoad
    data class Ready(val page: WPage) : PageLoad
    data object Missing : PageLoad
    data class Failed(val message: String) : PageLoad
}

@Composable
fun WikiScreen(r: Route.Wiki) {
    LaunchedEffect(WikiUi.reload) {
        try { WikiUi.spaces = (api("GET", "/api/wiki/spaces").spaces as Array<dynamic>).map(::parseSpace) } catch (_: Throwable) { }
    }
    WikiSpaceView(apiSpace(r.space ?: Config.project), r.page)
}

// ---------------------------------------------------------------- /wiki: spaces and recent changes

@Composable
private fun WikiHome() {
    var q by remember { mutableStateOf("") }
    val recent = useApi("/api/wiki/recent?limit=12", WikiUi.reload) { (it.pages as Array<dynamic>).map { h -> h } }
    E("div", "row wrap whead", "align-items:center;justify-content:space-between;gap:12px 20px;margin:0 0 18px") {
        E("div", "pagehead", "margin:0") {
            E("h1") { T("Wiki") }
        }
        E("div", style = "flex:1 1 260px;max-width:360px;margin-left:auto") {
            WikiSearchBox(q, null) { q = it }
        }
    }
    if (q.isNotBlank()) { WikiSearchResults(q, null); return }
    val spaces = WikiUi.spaces
    E("div", "wspaces") {
        spaces.forEach { s ->
            E("a", "card wspace", href = wikiUrl(s.id)) {
                SpaceMark(s, "md")
                E("div", "col", "gap:2px;min-width:0") {
                    E("b", "ell") { SpaceName(s) }
                    E("span", "small mut") { T(if (s.pages == 0) "No pages yet" else "${s.pages} page${if (s.pages == 1) "" else "s"}") }
                }
            }
        }
    }
    E("h3", "wsub") { T("Recently changed") }
    when (recent) {
        Load.Loading -> E("div", "card empty") { E("span", "mut") { T("Loading…") } }
        is Load.Failed -> E("div", "banner err") { Icon("error"); E("span") { T(recent.message) } }
        is Load.Ready -> if (recent.value.isEmpty()) E("div", "card empty") {
            E("span", "kind spec big-kind") { Icon("menu_book", "l") }
            E("p", "mut") { T("No wiki pages yet. Open a space and write its first page.") }
        } else E("div", "wlist") {
            recent.value.forEach { h ->
                val sp = h.space as String
                E("a", "wrow", href = wikiUrl(sp, h.path as String)) {
                    Icon(KIND_ICON_W[(h.kind as String?) ?: ""] ?: "article")
                    E("span", "grow ell") { T(h.title as String) }
                    E("span", "small mut hide-c") { SpaceName(WikiUi.spaces.firstOrNull { it.id == sp }, sp) }
                    E("span", "small faint") { T(ago(wikiIso((h.updated as String?) ?: ""))) }
                }
            }
        }
    }
}

private fun WSpace.displayName(): String = if (id == SHARED) "Shared" else name

@Composable
private fun SpaceName(s: WSpace?, fallback: String = "") {
    T(s?.displayName() ?: if (fallback == SHARED || fallback == "shared") "Shared" else fallback)
}

@Composable
private fun SpaceMark(s: WSpace?, size: String = "sm") {
    val safeImg = s?.iconImage?.let { Sanitize.safeImageUrl(it) }
    when {
        s == null -> E("span", "mark $size") { Icon("menu_book", "s") }
        safeImg != null -> E("span", "mark $size pic") { Img(safeImg, alt = "") { attr("draggable", "false"); attr("referrerpolicy", "no-referrer") } }
        s.icon.isNotEmpty() -> E("span", "mark $size emo") { T(s.icon) }
        s.id == SHARED -> E("span", "mark $size emo") { T("🌐") }
        else -> E("span", "mark $size") { E("b") { T(s.name.take(1).uppercase()) } }
    }
}

@Composable
private fun WikiSearchBox(q: String, space: WSpace?, compact: Boolean = false, onQ: (String) -> Unit) {
    E("label", "inp wsearch", if (compact) "margin:0" else null) {
        Icon("search")
        Input(InputType.Search) {
            classes("grow"); value(q); attr("autocomplete", "off")
            attr("placeholder", if (space == null) "Search all wiki pages" else "Search ${space.displayName()}")
            onInput { onQ(it.value) }
            onKeyDown { if (it.key == "Escape") onQ("") }
        }
    }
}

@Composable
private fun WikiSearchResults(q: String, space: String?) {
    var hits by remember { mutableStateOf<List<dynamic>?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(q, space) {
        delay(250)
        try {
            val sp = if (space != null) "&space=$space" else ""
            hits = (api("GET", "/api/wiki/search?q=" + js("encodeURIComponent")(q.trim()) + sp).hits as Array<dynamic>).toList(); err = null
        } catch (e: Throwable) { err = e.message }
    }
    err?.let { E("div", "banner err") { Icon("error"); E("span") { T(it) } }; return }
    val hs = hits ?: run { E("div", "mut small") { T("Searching…") }; return }
    if (hs.isEmpty()) { E("div", "card empty") { E("p", "mut") { T("No page matches “${q.trim()}”.") } }; return }
    E("div", "wlist") {
        hs.forEach { h ->
            val sp = h.space as String
            E("a", "wrow col", href = wikiUrl(sp, h.path as String), style = "align-items:stretch;gap:2px") {
                E("span", "row", "gap:8px") {
                    Icon(KIND_ICON_W[(h.kind as String?) ?: ""] ?: "article")
                    E("b", "grow ell") { T(h.title as String) }
                    if (space == null) E("span", "small mut") { SpaceName(WikiUi.spaces.firstOrNull { it.id == sp }, sp) }
                }
                (h.snippet as String?)?.takeIf { it.isNotBlank() }?.let { E("span", "small mut snip") { T(it) } }
            }
        }
    }
}

// ---------------------------------------------------------------- a space: tree + page

@Composable
private fun WikiSpaceView(space: String, path: String) {
    val sp = WikiUi.spaces.firstOrNull { it.id == space }
    val canWrite = Permissions.can("WIKI_WRITE", space)
    val canMove = Permissions.can("WIKI_MOVE", space)
    val canDelete = Permissions.can("WIKI_DELETE", space)
    var treeOpen by remember { mutableStateOf(false) }
    var q by remember(space) { mutableStateOf("") }
    val tree = useApi("/api/wiki/$space/tree", WikiUi.reload) { (it.pages as Array<dynamic>).map(::parseEntry) }
    var load: PageLoad by remember(space, path) { mutableStateOf(PageLoad.Loading) }
    LaunchedEffect(space, path, WikiUi.reload) {
        load = try { PageLoad.Ready(parsePage(api("GET", "/api/wiki/$space/pages/$path"))) }
        catch (e: ApiError) { if (e.status == 404) PageLoad.Missing else PageLoad.Failed(e.message ?: "Could not load") }
        catch (e: Throwable) { PageLoad.Failed(e.message ?: "Could not load") }
    }
    // A moved page's old path redirects to where it went.
    (load as? PageLoad.Ready)?.page?.takeIf { it.movedTo.isNotEmpty() }?.let { p ->
        LaunchedEffect(p.movedTo) { window.history.replaceState(null, "", wikiUrl(space, p.movedTo)); Ui.navigate(wikiUrl(space, p.movedTo)) }
    }
    LaunchedEffect(space, path) { WikiUi.history = false }

    E("div", "row wtools", "gap:8px") {
        E("button", "ib wnarrow", title = "Pages", onClick = { treeOpen = true }) { Icon("account_tree") }
        E("a", "row wcrumbs", href = "/wiki") { Icon("menu_book", "s"); E("span", "hide-c") { T("Wiki") } }
        E("span", "faint") { T("/") }
        E("a", "row wcrumbs", href = wikiUrl(space)) { SpaceMark(sp, "xs"); E("span") { SpaceName(sp, space) } }
        (load as? PageLoad.Ready)?.page?.crumbs?.forEach { c ->
            E("span", "faint") { T("/") }
            E("a", "wcrumbs ell", href = wikiUrl(space, c.path)) { T(c.title) }
        }
        E("span", "grow")
        E("div", "hide-c", "width:260px") { WikiSearchBox(q, sp, compact = true) { q = it } }
    }
    E("div", "wiki" + if (treeOpen) " tree-on" else "") {
        E("aside", "wside") {
            E("div", "row wnarrow", "justify-content:flex-end;padding:0 0 6px") {
                E("button", "ib", title = "Close", onClick = { treeOpen = false }) { Icon("close") }
            }
            E("a", "wnode" + if (path.isEmpty()) " on" else "", href = wikiUrl(space), onClick = { treeOpen = false }) {
                Icon("home"); E("span", "ell") { T("Home") }
            }
            when (tree) {
                Load.Loading -> E("div", "small mut", "padding:8px 12px") { T("Loading pages…") }
                is Load.Failed -> E("div", "small", "padding:8px 12px;color:var(--err)") { T(tree.message) }
                is Load.Ready -> WikiTree(space, tree.value, path, canWrite, canMove, canDelete) { treeOpen = false }
            }
            if (canWrite) E("button", "btn wnew", onClick = { newPage(space, path, (tree as? Load.Ready)?.value.orEmpty()) }) { Icon("add"); T("New page") }
        }
        E("div", "scrim wscrim", onClick = { treeOpen = false })
        E("div", "wmain") {
            E("div", "only-c", "margin-bottom:10px") { WikiSearchBox(q, sp, compact = true) { q = it } }
            if (q.isNotBlank()) { WikiSearchResults(q, space); return@E }
            val treeList = (tree as? Load.Ready)?.value.orEmpty()
            when (val l = load) {
                PageLoad.Loading -> E("div", "card empty") { E("span", "mut") { T("Loading…") } }
                is PageLoad.Failed -> E("div", "banner err", attrs = mapOf("role" to "alert")) { Icon("error"); E("span") { T(l.message) } }
                PageLoad.Missing -> if (canWrite && WikiUi.editing) WikiEditor(space, path, null, treeList) else MissingPage(space, path, canWrite)
                is PageLoad.Ready -> if (canWrite && WikiUi.editing) WikiEditor(space, path, l.page, treeList) else WikiPageView(sp, l.page, canWrite, canMove, canDelete)
            }
        }
    }
}

@Composable
private fun WikiTree(space: String, entries: List<WEntry>, current: String, canWrite: Boolean, canMove: Boolean, canDelete: Boolean, onPick: () -> Unit) {
    // Ancestors of the open page start expanded; the rest remember their own state.
    var open by remember(space) { mutableStateOf(emptySet<String>()) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(current) {
        val anc = mutableSetOf<String>()
        var p = current
        while (p.contains('/')) { p = p.substringBeforeLast('/'); anc += p }
        if (current.isNotEmpty()) anc += current
        open = open + anc
    }
    /** The pages as they were just placed, until the server's list with them arrives. */
    var placed by remember(entries) { mutableStateOf<List<WEntry>?>(null) }
    val shown = placed ?: entries
    /** The page that was just moved with keys. Its row loses the focus when it changes place. */
    var moved by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(moved, placed) {
        val row = moved?.takeIf { placed != null } ?: return@LaunchedEffect
        val links = kotlinx.browser.document.querySelectorAll(".wtree [data-wpath]")
        (0 until links.length).map { links.item(it) as HTMLElement }.firstOrNull { it.getAttribute("data-wpath") == row }?.focus()
        moved = null
    }
    if (shown.isEmpty()) { E("div", "small mut", "padding:8px 12px") { T("No pages yet.") }; return }
    fun visible(e: WEntry): Boolean {
        var p = e.path
        while (p.contains('/')) { p = p.substringBeforeLast('/'); if (p !in open) return false }
        return true
    }
    fun openRename(entry: WEntry) = movePage(space, entry.path, entry.title, entry.sha)

    /** Puts a page in its new place, and the pages under it with it. */
    fun place(drop: TreeDrop) {
        val name = drop.moved.substringAfterLast('/')
        val oldParent = drop.moved.substringBeforeLast('/', "")
        val siblings = shown.map { it.path }.filter { it != drop.moved && it.substringBeforeLast('/', "") == drop.parent }
        val at = when (drop.after) { null -> siblings.size; "" -> 0; else -> siblings.indexOf(drop.after) + 1 }
        val names = siblings.map { it.substringAfterLast('/') }.toMutableList().apply { add(at.coerceIn(0, size), name) }
        val to = if (drop.parent.isEmpty()) name else "${drop.parent}/$name"
        if (to == drop.moved) {
            if (names == shown.map { it.path }.filter { it.substringBeforeLast('/', "") == drop.parent }.map { it.substringAfterLast('/') }) return
        } else if (shown.any { it.path == to }) {
            Ui.toast("There is already a page called $name there")
            return
        }
        fun send() {
            placed = placeEntries(shown, drop, to)
            open = open + drop.parent
            scope.launch {
                try {
                    if (to == drop.moved) api("PUT", "/api/wiki/$space/order", json("parent" to drop.parent, "names" to names.toTypedArray()))
                    else {
                        api("POST", "/api/wiki/$space/move", json("path" to drop.moved, "new_path" to to, "order" to names.toTypedArray()))
                        val parentTitle = shown.firstOrNull { it.path == drop.parent }?.title
                        Ui.toast(if (parentTitle == null) "Moved to the top level" else "Moved under $parentTitle")
                        if (current == drop.moved || current.startsWith("${drop.moved}/")) Ui.navigate(wikiUrl(space, to + current.removePrefix(drop.moved)))
                    }
                } catch (e: Throwable) {
                    placed = null
                    Ui.toast(e.message ?: "Could not move the page")
                }
                WikiUi.reload++
            }
        }
        if (isPublicPath(to) && !isPublicPath(oldParent)) confirmPublic(shown.firstOrNull { it.path == drop.moved }?.title ?: name) { send() } else send()
    }

    /** Swaps a page with the one above or below it on its level. */
    fun step(entry: WEntry, down: Boolean) {
        val parent = entry.path.substringBeforeLast('/', "")
        val siblings = shown.map { it.path }.filter { it.substringBeforeLast('/', "") == parent }
        val i = siblings.indexOf(entry.path)
        if (down) siblings.getOrNull(i + 1)?.let { place(TreeDrop(entry.path, parent, it)) }
        else if (i > 0) place(TreeDrop(entry.path, parent, siblings.getOrNull(i - 2).orEmpty()))
    }
    val drop by rememberUpdatedState(::place)
    fun openDelete(entry: WEntry) {
        scope.launch {
            try {
                val p = parsePage(api("GET", "/api/wiki/$space/pages/${entry.path}"))
                deletePage(p)
            } catch (err: Throwable) {
                Ui.toast(err.message ?: "Could not open delete dialog")
            }
        }
    }
    val visEntries = shown.filter(::visible)
    org.jetbrains.compose.web.dom.Nav({
        classes("wtree")
        attr("aria-label", "Pages")
        attr("role", "tree")
        ref { el ->
            val end = treeByDragging(el) { drop(it) }
            onDispose { end() }
        }
        onKeyDown { e ->
            val nav = e.currentTarget as? HTMLElement ?: return@onKeyDown
            val links = nav.querySelectorAll("a[data-wpath]")
            val list = (0 until links.length).mapNotNull { links.item(it) as? HTMLElement }
            if (list.isEmpty()) return@onKeyDown
            val curEl = (kotlinx.browser.document.activeElement as? HTMLElement)?.closest("[data-wpath]") as? HTMLElement
            val idx = list.indexOf(curEl)
            val entry = visEntries.getOrNull(idx)
            when (e.key) {
                "ArrowDown" -> {
                    e.preventDefault(); e.stopPropagation()
                    if (e.altKey) { if (entry != null && canMove) { step(entry, down = true); if (placed != null) moved = entry.path }; return@onKeyDown }
                    val next = if (idx < 0) 0 else (idx + 1).coerceAtMost(list.lastIndex)
                    list[next].focus()
                }
                "ArrowUp" -> {
                    e.preventDefault(); e.stopPropagation()
                    if (e.altKey) { if (entry != null && canMove) { step(entry, down = false); if (placed != null) moved = entry.path }; return@onKeyDown }
                    val prev = if (idx < 0) list.lastIndex else (idx - 1).coerceAtLeast(0)
                    list[prev].focus()
                }
                "ArrowRight" -> if (entry != null && entry.children > 0) {
                    e.preventDefault(); e.stopPropagation()
                    if (entry.path !in open) open = open + entry.path
                    else list.getOrNull(idx + 1)?.focus()
                }
                "ArrowLeft" -> if (entry != null) {
                    e.preventDefault(); e.stopPropagation()
                    if (entry.children > 0 && entry.path in open) {
                        open = open - entry.path
                    } else if (entry.path.contains('/')) {
                        val parentPath = entry.path.substringBeforeLast('/')
                        val parentIdx = visEntries.indexOfFirst { it.path == parentPath }
                        if (parentIdx >= 0) list[parentIdx].focus()
                    }
                }
                "F2" -> if (entry != null && canMove) {
                    e.preventDefault(); e.stopPropagation()
                    openRename(entry)
                }
            }
        }
    }) {
        visEntries.forEach { e -> key(e.path) {
            val depth = e.path.count { it == '/' }
            val isOpen = e.path in open
            Div({
                classes("wnode")
                if (e.path == current) classes("on")
                if (e.folder) classes("folder")
                attr("role", "treeitem")
                if (e.children > 0) attr("aria-expanded", isOpen.toString())
                style { property("padding-left", "${TREE_EDGE + depth * TREE_INDENT}px") }
                // The public pages stay at the address that makes them public.
                if (canMove) attr(if (e.path == "public") "data-drop" else "data-drag", e.path)
                rowMenu {
                    buildList {
                        add(MenuItem("open_in_new", "Open") { onPick(); Ui.navigate(wikiUrl(space, e.path)) })
                        if (canWrite) add(MenuItem("add", "New child page") { newPage(space, e.path, entries) })
                        if (canMove) {
                            add(MenuItem("drive_file_move", "Rename / Move", keys = listOf("F2")) { openRename(e) })
                            val siblings = shown.filter { it.path.substringBeforeLast('/', "") == e.path.substringBeforeLast('/', "") }
                            if (siblings.first().path != e.path) add(MenuItem("keyboard_arrow_up", "Move up", keys = listOf("Alt", "↑")) { step(e, down = false) })
                            if (siblings.last().path != e.path) add(MenuItem("keyboard_arrow_down", "Move down", keys = listOf("Alt", "↓")) { step(e, down = true) })
                        }
                        if (canDelete && !e.folder) add(MenuItem("delete", "Delete", danger = true, dividerBefore = true) { openDelete(e) })
                    }
                }
            }) {
                if (e.children > 0) {
                    E("button", "wtw" + if (isOpen) " open" else "", title = if (isOpen) "Collapse" else "Expand",
                        attrs = mapOf("aria-expanded" to isOpen.toString(), "tabindex" to "-1"),
                        onClick = { open = if (isOpen) open - e.path else open + e.path }) { Icon("chevron_right", "s") }
                } else E("span", "wtw none")
                Icon(if (e.children > 0) "folder" else "description", "s")
                E("a", "grow ell", href = wikiUrl(space, e.path), attrs = mapOf("data-wpath" to e.path), onClick = onPick) { T(e.title) }
            }
        } }
    }
}

private fun isPublicPath(path: String) = path == "public" || path.startsWith("public/")

/** Visitors can read what is under `public`, so a page never goes there by a slip of the hand. */
private fun confirmPublic(title: String, onYes: suspend () -> Unit) {
    Dlg.confirm("Make $title public?", "Everyone who can open this site can read the pages under public.", "Make public") { onYes() }
}

/** [entries] with a page and those under it in their new place, at [to]. */
private fun placeEntries(entries: List<WEntry>, drop: TreeDrop, to: String): List<WEntry> {
    fun under(path: String, parent: String) = path == parent || path.startsWith("$parent/")
    val (moving, rest) = entries.partition { under(it.path, drop.moved) }
    val at = when (val after = drop.after ?: drop.parent) {
        "" -> if (drop.after == null) rest.size else rest.indexOfFirst { it.path == drop.parent } + 1
        else -> rest.indexOfLast { under(it.path, after) } + 1
    }
    val all = rest.take(at) + moving.map { it.copy(path = to + it.path.removePrefix(drop.moved)) } + rest.drop(at)
    return all.map { e -> e.copy(children = all.count { it.path.substringBeforeLast('/', "") == e.path }) }.filter { !it.folder || it.children > 0 }
}

private fun newPage(space: String, current: String, tree: List<WEntry>) {
    val parents = listOf("" to "Top level of the space") + (if (current.isNotEmpty() && tree.none { it.path == current }) listOf(current to current) else emptyList()) +
        tree.map { it.path to ("  ".repeat(it.path.count { c -> c == '/' }) + it.title) }
    Dlg.form("New page", listOf(
        Dlg.Field("title", "Title", placeholder = "Constraint solver design"),
        Dlg.Field("parent", "Put it under", value = current, options = parents, required = false,
            hint = "Pages nest like directories: a page under Design gets the path design/…"),
    ), "Next") { v ->
        val title = v["title"].orEmpty()
        val slug = wikiSlug(title).ifEmpty { error("Use some letters or digits in the title") }
        val parent = v["parent"].orEmpty()
        val path = if (parent.isEmpty()) slug else "$parent/$slug"
        if (tree.any { it.path == path && !it.folder }) error("A page already has the path $path")
        WikiUi.draftTitle = title
        Ui.navigate(wikiUrl(space, path))
        WikiUi.editing = true
    }
}

@Composable
private fun MissingPage(space: String, path: String, canWrite: Boolean) {
    val people = LocalPeople.current
    val history = useApi("/api/wiki/$space/history/$path", WikiUi.reload) { (it.commits as Array<dynamic>).toList() }
    val versions = (history as? Load.Ready)?.value.orEmpty()
    val last = versions.firstOrNull { it.exists == true }
    val scope = rememberCoroutineScope()
    E("div", "card empty") {
        E("span", "kind spec big-kind") { Icon(if (last != null) "delete" else "note_add", "l") }
        if (last != null) {
            val who = (versions.first().author as String?).orEmpty()
            val by = if (who.isEmpty()) "" else " by ${people[who]?.name ?: who}"
            E("p", "mut") { T("This page was deleted$by, ${ago(wikiIso((versions.first().date as String?) ?: ""))}.") }
            if (canWrite) E("button", "btn", onClick = { scope.launch { restorePage(space, path, last.sha as String, "") } }) { Icon("undo"); T("Restore the page") }
        } else E("p", "mut") { T(if (path.isEmpty()) "This space has no home page yet." else "There's no page at $path yet.") }
        if (canWrite && last == null) E("button", "btn", onClick = { WikiUi.draftTitle = null; WikiUi.editing = true }) { Icon("edit"); T(if (path.isEmpty()) "Write the home page" else "Create this page") }
    }
}

@Composable
private fun WikiPageView(sp: WSpace?, p: WPage, canWrite: Boolean, canMove: Boolean, canDelete: Boolean) {
    val people = LocalPeople.current
    if (!p.exists) {
        // A directory: child pages but no page of its own, or a space without a home page.
        E("div", "wpage") {
            E("h1", "wtitle") { if (p.path.isEmpty()) SpaceName(sp, p.space) else T(p.title) }
            E("div", "card empty", "margin-top:12px") {
                E("p", "mut") { T(if (p.path.isEmpty()) "This space has no home page yet." else "This page only holds child pages so far.") }
                if (canWrite) E("button", "btn", onClick = { WikiUi.draftTitle = null; WikiUi.editing = true }) { Icon("edit"); T(if (p.path.isEmpty()) "Write the home page" else "Write this page") }
            }
            ChildPages(p)
        }
        return
    }
    val rendered = Markdown.render(p.body, wiki = Markdown.WikiPage(p.space, p.path))
    val toc = rendered.headings
    E("div", "wcols") {
        E("article", "wpage") {
            E("div", "row wrap", "gap:8px;align-items:flex-start") {
                E("h1", "wtitle grow") { if (p.path.isEmpty() && p.title == "Home") SpaceName(sp, p.space) else T(p.title) }
                E("div", "row", "gap:4px") {
                    if (canWrite) E("button", "btn tonal", attrs = tipAttrs("Edit", "E"), onClick = { WikiUi.draftTitle = null; WikiUi.editing = true }) { Icon("edit"); T("Edit") }
                    E("button", "ib", title = "History", attrs = mapOf("aria-pressed" to WikiUi.history.toString()), onClick = { WikiUi.history = !WikiUi.history }) { Icon("history") }
                    Button({ classes("ib"); attr("title", "More"); attr("aria-haspopup", "menu"); onClick { e ->
                        openMenu(e.nativeEvent, buildList {
                            add(MenuItem("link", "Copy link") {
                                window.navigator.clipboard.writeText(window.location.origin + wikiUrl(p.space, p.path)); Ui.toast("Link copied")
                            })
                            if (canWrite) add(MenuItem("add", "New child page") { newPage(p.space, p.path, emptyList()) })
                            if (canMove && p.path.isNotEmpty()) add(MenuItem("drive_file_move", "Move") { movePage(p.space, p.path, p.title, p.sha) })
                            add(MenuItem("open_in_new", "View the file in git") { openRaw(p) })
                            if (canDelete) add(MenuItem("delete", "Delete", danger = true) { deletePage(p) })
                        })
                    } }) { Icon("more_vert") }
                }
            }
            E("div", "row wrap wmeta", "gap:6px 10px") {
                if (p.kind.isNotEmpty()) E("span", "chip static") { Icon(KIND_ICON_W[p.kind] ?: "article", "s"); T(KIND_LABEL[p.kind] ?: p.kind) }
                if (p.status.isNotEmpty()) E("span", "chip static wst-${p.status}") { T(p.status.replaceFirstChar { it.uppercase() }) }
                p.tags.forEach { E("span", "chip static") { T("#$it") } }
                val who = p.authors.lastOrNull()?.let { people[it]?.name ?: it }
                E("span", "small mut") { T(listOfNotNull(who?.let { "Edited by $it" }, p.updated.takeIf { it.isNotEmpty() }?.let { ago(wikiIso(it)) }).joinToString(", ")) }
            }
            if (p.invalid.isNotEmpty()) E("div", "banner warn", "margin:8px 0") { Icon("warning"); E("span") { T("This file's front matter doesn't parse (${p.invalid}); it is shown as is.") } }
            if (p.body.isBlank()) E("p", "mut", "margin-top:16px") { T("This page is empty.") }
            else Md(rendered.html, "wbody")
            ChildPages(p)
            if (p.backlinks.isNotEmpty() || p.itemBacklinks.isNotEmpty()) {
                E("h3", "wsub") { T("Linked from") }
                val allLinks = buildList<Pair<String, @Composable () -> Unit>> {
                    p.backlinks.forEach { b ->
                        val label = b.title + if (b.space != p.space) " · " + (WikiUi.spaces.firstOrNull { it.id == b.space }?.name ?: b.space) else ""
                        add(wikiUrl(b.space, b.path) to {
                            Icon("link", "s")
                            E("span", "grow ell") { T(label) }
                        })
                    }
                    p.itemBacklinks.forEach { it ->
                        add("/p/${it.project}/items/${it.id}" to {
                            StateIcon(it.state)
                            E("span", "grow ell") { T(it.title.ifEmpty { it.id }) }
                            if (it.title.isNotEmpty()) E("span", "mono wback-id") { T(it.id) }
                        })
                    }
                }
                LinkedFromList(allLinks)
            }
        }
        if (WikiUi.history) WikiHistory(p, canWrite)
        else if (toc.size >= 2) E("nav", "wtoc hide-c", attrs = mapOf("aria-label" to "On this page")) {
            E("div", "lab") { T("On this page") }
            toc.forEach { h -> E("a", "wtoc-l${h.level}", href = "#${h.id}", onClick = {
                window.asDynamic().event?.preventDefault()
                kotlinx.browser.document.getElementById(h.id)?.asDynamic()?.scrollIntoView(json("behavior" to "smooth", "block" to "start"))
            }) { T(h.text) } }
        }
    }
}

@Composable
private fun LinkedFromList(allLinks: List<Pair<String, @Composable () -> Unit>>) {
    if (allLinks.isEmpty()) return
    var maxCols by remember { mutableStateOf(1) }
    val cols = maxCols.coerceIn(1, allLinks.size)
    val base = allLinks.size / cols
    val rem = allLinks.size % cols
    var pos = 0
    val chunks = (0 until cols).map { i ->
        val len = base + if (i < rem) 1 else 0
        allLinks.subList(pos, pos + len).also { pos += len }
    }.filter { it.isNotEmpty() }
    Div({
        classes("wback-cols")
        style { property("grid-template-columns", "repeat($cols, minmax(0, 1fr))") }
        ref { el: HTMLElement ->
            val update = {
                val w = el.clientWidth.toDouble()
                if (w > 0.0) maxCols = maxOf(1, ((w + 16.0) / 216.0).toInt())
            }
            update()
            val ctor: dynamic = window.asDynamic().ResizeObserver
            val obs: dynamic = if (ctor != null) {
                val make: dynamic = js("(function(C, cb) { return new C(cb); })")
                val o: dynamic = make(ctor, update)
                o.observe(el)
                o
            } else null
            onDispose { obs?.disconnect() }
        }
    }) {
        chunks.forEach { col ->
            E("div", "set-list") {
                col.forEach { (href, content) ->
                    E("a", "set-piece wback-row", href = href) { content() }
                }
            }
        }
    }
}

@Composable
private fun ChildPages(p: WPage) {
    if (p.children.isEmpty()) return
    E("h3", "wsub") { T("Child pages") }
    E("div", "wchildren") {
        p.children.forEach { c ->
            E("a", "card wchild", href = wikiUrl(p.space, c.path)) {
                Icon(if (c.folder) "folder" else KIND_ICON_W[c.kind] ?: "article")
                E("span", "grow ell") { T(c.title) }
                if (c.updated.isNotEmpty()) E("span", "small faint") { T(ago(wikiIso(c.updated))) }
            }
        }
    }
}

private fun openRaw(p: WPage) {
    // The data repo is private; the backend serves the page file only through the API. Show the markdown instead.
    Dlg.form("${p.title}: markdown", listOf(Dlg.Field("md", "wiki/${p.space}/${p.path.ifEmpty { "_home" }}.md", value = p.body, multiline = true, wide = true, required = false, mono = true)),
        "Close", okIcon = null) { }
}

private fun movePage(space: String, path: String, title: String, sha: String) {
    Dlg.form("Move $title", listOf(
        Dlg.Field("to", "New path", value = path, mono = true, hint = "Child pages move with it. The old address keeps working (it redirects)."),
    ), "Move") { v ->
        val to = v["to"].orEmpty().trim()
        val send: suspend () -> Unit = {
            val d = api("POST", "/api/wiki/$space/move", json("path" to path, "new_path" to to, "base_sha" to sha))
            WikiUi.reload++
            Ui.navigate(wikiUrl(space, d.path as String))
            Ui.toast("Moved")
        }
        if (isPublicPath(to) && !isPublicPath(path)) window.setTimeout({ confirmPublic(title, send) }, 0) else send()
    }
}

private fun deletePage(p: WPage) {
    Dlg.confirm("Delete ${p.title}?", "The page is removed from the wiki. Its address offers to restore it.", "Delete") {
        api("DELETE", "/api/wiki/${p.space}/pages/${p.path}?base_sha=${p.sha}")
        WikiUi.reload++
        Ui.navigate(wikiUrl(p.space, p.path.substringBeforeLast('/', "")))
        Ui.toast("Deleted")
    }
}

// ---------------------------------------------------------------- history

/** Makes an older version the newest one. Nothing is lost: the versions after it stay in the history. */
private suspend fun restorePage(space: String, path: String, version: String, baseSha: String) {
    try {
        api("POST", "/api/wiki/$space/restore", json("path" to path, "commit" to version, "base_sha" to baseSha))
        WikiUi.reload++
        Ui.toast("Restored")
    } catch (e: Throwable) { Ui.toast(e.message ?: "Could not restore the page") }
}

@Composable
private fun WikiHistory(p: WPage, canWrite: Boolean) {
    val people = LocalPeople.current
    val commits = useApi("/api/wiki/${p.space}/history/${p.path}", "${p.sha}") { (it.commits as Array<dynamic>).toList() }
    var open by remember(p.path) { mutableStateOf<String?>(null) }
    E("aside", "card whist") {
        E("div", "row", "gap:8px;margin-bottom:8px") {
            Icon("history"); E("b", "grow") { T("History") }
            E("button", "ib", title = "Close", onClick = { WikiUi.history = false }) { Icon("close") }
        }
        when (commits) {
            Load.Loading -> E("div", "small mut") { T("Loading…") }
            is Load.Failed -> E("div", "small", "color:var(--err)") { T(commits.message) }
            is Load.Ready -> commits.value.forEachIndexed { i, c ->
                val sha = c.sha as String
                val who = (c.author as String?) ?: ""
                E("button", "whc" + if (open == sha) " on" else "", onClick = { open = if (open == sha) null else sha }) {
                    E("span", "row", "gap:6px") {
                        E("b", "grow ell") { T(if (who.isEmpty()) "Unknown" else people[who]?.name ?: who) }
                        E("span", "small faint") { T(ago((c.date as String?) ?: "")) }
                    }
                    E("span", "small mut ell") { T((c.message as String?) ?: "") }
                }
                if (open == sha) WikiDiff(p, sha, canRestore = canWrite && i > 0 && c.exists == true)
            }
        }
    }
}

@Composable
private fun WikiDiff(p: WPage, commit: String, canRestore: Boolean) {
    val scope = rememberCoroutineScope()
    val d = useApi("/api/wiki/${p.space}/version/${p.path}?commit=$commit") { it }
    when (d) {
        Load.Loading -> E("div", "small mut") { T("Loading changes…") }
        is Load.Failed -> E("div", "small", "color:var(--err)") { T(d.message) }
        is Load.Ready -> {
        val lines = (d.value.diff as Array<dynamic>).toList()
        val details = (d.value.details as? Array<dynamic>).orEmpty()
        details.forEach { c ->
            E("div", "small whd") {
                E("span", "mut") { T(DETAIL_LABEL[c.field as String] ?: c.field as String) }
                E("span") { T("${(c.from as String).ifEmpty { "none" }} → ${(c.to as String).ifEmpty { "none" }}") }
            }
        }
        if (lines.none { it.op != "=" }) { if (details.isEmpty()) E("div", "small mut whd") { T("The text didn't change.") } }
        else E("pre", "wdiff") {
            // Unchanged runs are folded to 2 lines of context around each change.
            val keep = BooleanArray(lines.size)
            lines.forEachIndexed { i, l -> if (l.op != "=") for (j in (i - 2)..(i + 2)) if (j in lines.indices) keep[j] = true }
            var skipped = false
            lines.forEachIndexed { i, l ->
                if (!keep[i]) { if (!skipped) { E("span", "wd-skip") { T("⋯\n") }; skipped = true }; return@forEachIndexed }
                skipped = false
                val op = l.op as String
                E("span", when (op) { "+" -> "wd-add"; "-" -> "wd-del"; else -> "wd-eq" }) { T("${if (op == "=") " " else op} ${l.text}\n") }
            }
        }
        if (canRestore) E("button", "btn tonal whr", onClick = { scope.launch { restorePage(p.space, p.path, commit, p.sha) } }) { Icon("undo"); T("Restore this version") }
        }
    }
}

// ---------------------------------------------------------------- editor

@Composable
private fun WikiEditor(space: String, path: String, page: WPage?, tree: List<WEntry> = emptyList()) {
    val creating = page == null || !page.exists
    var title by remember(space, path) { mutableStateOf(WikiUi.draftTitle ?: page?.title?.takeIf { page.exists } ?: titleFromPath(path)) }
    var kind by remember(space, path) { mutableStateOf(page?.kind ?: "") }
    var status by remember(space, path) { mutableStateOf(page?.status ?: "") }
    var tags by remember(space, path) { mutableStateOf(page?.tags?.joinToString(" ") ?: "") }
    var body by remember(space, path) { mutableStateOf(page?.body ?: "") }
    var base by remember(space, path) { mutableStateOf(if (page?.exists == true) page.sha else "") }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    var theirs by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun save() {
        if (busy) return
        busy = true; err = null
        scope.launch {
            try {
                val tagList = tags.split(' ', ',').map { it.trim().removePrefix("#") }.filter { it.isNotEmpty() }
                api("PUT", "/api/wiki/$space/pages/$path", json(
                    "base_sha" to base, "title" to title.trim(), "kind" to kind, "status" to (if (kind == "decision") status else ""),
                    "tags" to tagList.toTypedArray(), "body_md" to body,
                ))
                WikiUi.editing = false; WikiUi.draftTitle = null; theirs = null
                WikiUi.reload++
                Ui.toast(if (creating) "Page created" else "Saved")
            } catch (e: ApiError) {
                if (e.status == 409 && base.isNotEmpty()) {
                    // Someone else saved first: show both versions instead of overwriting.
                    try {
                        val cur = parsePage(api("GET", "/api/wiki/$space/pages/$path"))
                        theirs = cur.body; base = cur.sha
                        err = "Someone else changed this page while you were editing. Their version is below; your text is kept. Save again to replace theirs with yours."
                    } catch (_: Throwable) { err = e.message }
                } else err = e.message
            } catch (e: Throwable) { err = e.message ?: "Could not save" }
            finally { busy = false }
        }
    }
    E("div", "wedit", attrs = mapOf("role" to "form", "aria-label" to "Edit page")) {
        E("div", "row wrap", "gap:8px;margin-bottom:12px") {
            Input(InputType.Text) {
                classes("inp", "wtitle-in", "grow"); value(title); attr("placeholder", "Page title"); attr("aria-label", "Title")
                onInput { title = it.value }
            }
            E("button", "btn txt", onClick = { WikiUi.editing = false; WikiUi.draftTitle = null }) { T("Cancel") }
            E("button", "btn" + if (busy) " dis" else "", attrs = tipAttrs("Save", "Ctrl", "S"), onClick = { save() }) { Icon("check"); T(if (busy) "Saving…" else if (creating) "Create page" else "Save") }
        }
        E("div", "row wrap", "gap:8px;margin-bottom:12px") {
            E("div", "seg sm", attrs = mapOf("role" to "radiogroup", "aria-label" to "Type")) {
                KIND_LABEL.forEach { (k, label) ->
                    E("button", "", attrs = mapOf("role" to "radio", "aria-pressed" to (k == kind).toString()), onClick = { kind = k }) { Icon(KIND_ICON_W[k] ?: "article", "s"); E("span", "hide-c") { T(label) } }
                }
            }
            if (kind == "decision") E("div", "seg sm", attrs = mapOf("role" to "radiogroup", "aria-label" to "Status")) {
                listOf("proposed", "accepted", "superseded").forEach { s ->
                    E("button", "", attrs = mapOf("role" to "radio", "aria-pressed" to (s == status).toString()), onClick = { status = s }) { T(s.replaceFirstChar { it.uppercase() }) }
                }
            }
            Input(InputType.Text) {
                classes("inp", "wtags-in"); value(tags); attr("placeholder", "Tags, separated by spaces"); attr("aria-label", "Tags")
                onInput { tags = it.value }
            }
        }
        if (creating) E("div", "small mut", "margin-bottom:8px") { T("New page at ${wikiUrl(space, path)}") }
        err?.let { E("div", "banner err", "margin-bottom:10px", attrs = mapOf("role" to "alert")) { Icon("error"); E("span") { T(it) } } }
        theirs?.let { t ->
            E("details", "card wtheirs", attrs = mapOf("open" to "")) {
                E("summary") { T("Their version") }
                E("pre", "wdiff") { T(t) }
                E("button", "btn txt", onClick = { body = t; theirs = null; err = null }) { Icon("undo"); T("Use theirs instead") }
            }
        }
        RichMarkdownEditor(
            value = body,
            onValue = { body = it },
            placeholderText = "Type [[ to link a page, WEB-142 an item, @id a person${if (Features.ai) " or coordinator" else ""}, or paste or drop an image.",
            ariaLabel = "Page text",
            minHeight = "60vh",
            asDocument = true,
            pages = remember(tree) { tree.filter { !it.folder }.map { PageRef(it.path, it.title, KIND_ICON_W[it.kind] ?: "article") } },
            uploadImage = { ChatImages.uploadGeneral(it, space = space, wikiPath = path) },
            onSave = { save() },
            onSubmit = { save() },
            onEscape = { if (body == (page?.body ?: "")) WikiUi.editing = false },
        )
    }
}

private fun titleFromPath(path: String): String =
    if (path.isEmpty()) "Home" else path.substringAfterLast('/').replace('-', ' ').replace('_', ' ').replaceFirstChar { it.uppercase() }
