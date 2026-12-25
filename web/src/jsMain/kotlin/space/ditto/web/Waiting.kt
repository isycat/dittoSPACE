package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import space.ditto.core.HiddenText
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.T

/** Who may do what in a project, asked once and again after a reload. The server checks every action itself. */
private object ReviewAccess {
    private val permissions = mutableStateMapOf<String, List<String>>()
    private val asked = mutableSetOf<String>()

    fun of(project: String): List<String> = permissions[project].orEmpty()

    suspend fun load(project: String) {
        if (!asked.add(project)) return
        try {
            permissions[project] = parseAccessPolicy(api("GET", "/api/access?project=$project")).permissions
        } catch (_: Throwable) {
            asked -= project
        }
    }
}

/** Whether to show the review buttons: the person may read and approve unapproved items in [project]. */
@Composable
fun canReview(project: String): Boolean {
    if (Config.demo && !Config.demoApi) return (Session.state as? SessionState.Member)?.role == "owner"
    LaunchedEffect(project) { ReviewAccess.load(project) }
    val granted = ReviewAccess.of(project)
    return "ITEMS_APPROVE" in granted && "ITEMS_READ_UNAPPROVED" in granted
}

/** A waiting report as the server had it at one moment: [fields] is all a robot would get, [version] names it. */
class ReviewCopy(val item: Item, val fields: List<Pair<String, String>>, val version: String)

suspend fun fetchReview(project: String, id: String): ReviewCopy {
    val d = api("GET", "/api/items/$project/$id/review")
    val fields = mutableListOf<Pair<String, String>>()
    flatten(d.item, "", fields)
    return ReviewCopy(parseApiItem(d.item), fields.sortedBy { REVIEW_ORDER.indexOf(it.first).let { i -> if (i < 0) REVIEW_ORDER.size else i } }, d.version as String)
}

private val REVIEW_ORDER = listOf("title", "body_md")

/** Every value in [v] with its path, so a field added later is shown without a change here. Empty ones are left out. */
private fun flatten(v: dynamic, path: String, out: MutableList<Pair<String, String>>) {
    if (v == null || v == undefined) return
    if (jsTypeOf(v) != "object") {
        val s = v.toString() as String
        if (s.isNotEmpty()) out += path to s
        return
    }
    val names = js("Object").keys(v).unsafeCast<Array<String>>()
    names.forEach { k -> flatten(v[k], if (path.isEmpty()) k else "$path.$k", out) }
}

/** The copy on screen while someone reviews [live], and what happens to it. */
class Review(val live: Item, private val data: DataSource, private val scope: CoroutineScope) {
    val project = live.project.ifBlank { Config.project }
    var copy: ReviewCopy? by mutableStateOf(null)
        private set
    var error: String? by mutableStateOf(null)
        private set
    /** Set when the server refused because the report changed. */
    var changed: Boolean by mutableStateOf(false)
        private set
    var busy: Boolean by mutableStateOf(false)
        private set

    suspend fun load() {
        try {
            copy = data.loadReview(project, live.id)
            error = null
        } catch (e: Throwable) {
            error = e.message ?: "Could not load the report"
        }
    }

    fun approve() {
        val read = copy ?: return
        if (busy) return
        busy = true
        scope.launch {
            try {
                data.review(project, live.id, true, read.version)
                Ui.toast("Approved. ${live.id} is in Backlog.")
            } catch (e: Throwable) {
                if ((e as? ApiError)?.status == 409) {
                    changed = true
                    load()
                } else Ui.toast(e.message ?: "Could not save")
            } finally {
                busy = false
            }
        }
    }
}

@Composable
fun rememberReview(live: Item): Review {
    val data = LocalData.current
    val scope = rememberCoroutineScope()
    // A change made here (an edit, a comment) reloads the item, and the copy with it.
    val review = remember(live) { Review(live, data, scope) }
    LaunchedEffect(review) { review.load() }
    return review
}

/** At the top of a waiting item: that it waits, who sent it and, for those who may decide, the two buttons. */
@Composable
fun WaitingNotice(item: Item, review: Review?) {
    E("div", "notice warn", attrs = mapOf("role" to "status")) {
        Icon("schedule")
        E("span", "grow") { T(if (item.reporter.isBlank()) "Waiting for approval." else "Waiting for approval, sent by ${item.reporter}.") }
        if (review != null) E("div", "row acts") {
            DismissButton(review.project, review.live.id)
            val ready = review.copy != null && !review.busy
            E("button", "btn", attrs = if (ready) emptyMap() else mapOf("disabled" to ""), onClick = { review.approve() }) {
                T(if (review.busy) "Approving…" else "Approve this version")
            }
        }
    }
    if (review?.changed == true) E("div", "notice warn", attrs = mapOf("role" to "alert")) {
        Icon("warning")
        E("span", "grow") { T("The report changed after you opened it, so it was not approved. This is the new version. Read it again.") }
    }
    review?.error?.let { E("div", "notice err", attrs = mapOf("role" to "alert")) { Icon("error"); E("span", "grow") { T(it) } } }
}

/** What approval hands to robots: all the text in [fields], with nothing hidden. Drawn by the AI module only. */
@Composable
fun RobotsWillGet(fields: List<Pair<String, String>>) {
    E("section", "card") {
        E("h3", style = "margin-bottom:4px") { T("What robots will get") }
        E("p", "mut", "margin:0 0 12px") {
            T("The complete text, unformatted. Invisible characters are marked ")
            HiddenMark("like this")
        }
        fields.forEach { (name, value) ->
            E("div", "", "margin-bottom:10px") {
                E("div", "small mut mono") { Revealed(name) }
                E("div", "mono", "white-space:pre-wrap;overflow-wrap:anywhere;font-size:13px;line-height:20px;font-variant-ligatures:none") { Revealed(value) }
            }
        }
    }
}

@Composable
private fun Revealed(text: String) = HiddenText.parts(text).forEach { if (it.hidden) HiddenMark(it.text) else T(it.text) }

@Composable
private fun HiddenMark(text: String) =
    E("span", "", "border:1px solid currentColor;border-radius:4px;padding:0 4px;font-weight:600") { T(text) }

@Composable
fun DismissButton(project: String, id: String, onDone: () -> Unit = {}) {
    val data = LocalData.current
    val scope = rememberCoroutineScope()
    var busy by remember(project, id) { mutableStateOf(false) }
    E("button", "btn txt", onClick = {
        if (!busy) {
            busy = true
            scope.launch {
                try {
                    data.review(project, id, approve = false)
                    Ui.toast("Dismissed. $id is in Dropped.")
                    onDone()
                } catch (e: Throwable) {
                    Ui.toast(e.message ?: "Could not save")
                } finally {
                    busy = false
                }
            }
        }
    }) { T("Dismiss") }
}

/** One waiting report in a list. It has no Approve: that is only on the item itself, where the report can be read ([WaitingNotice]). */
@Composable
fun WaitingRow(project: String, id: String, kind: String, title: String, reporter: String, updated: String, projectName: String? = null, onDone: () -> Unit = {}) {
    E("div", "hov", "align-items:flex-start;flex-wrap:wrap") {
        E("span", "kind $kind", "margin-top:2px") { Icon(KIND_ICON[kind] ?: "assignment", fill = kind == "bug") }
        E("div", "grow", "flex-basis:240px;min-width:0") {
            E("a", "t", "color:inherit;text-decoration:none;overflow-wrap:anywhere", href = "/p/$project/items/$id") { T(title) }
            E("div", "sub") {
                E("span", "mono") { T(id) }
                T(listOfNotNull(projectName, reporter.ifBlank { null }?.let { "by $it" }, ago(updated).ifEmpty { null }).joinToString("") { " · $it" })
            }
        }
        if (canReview(project)) E("div", "row acts", "gap:4px") {
            DismissButton(project, id, onDone)
            E("a", "btn tonal", href = "/p/$project/items/$id") { T("Read") }
        }
    }
}

/** The waiting reports of one project, above its backlog list or board. */
@Composable
fun WaitingCard(project: String, rows: List<BoardRow>) {
    if (rows.isEmpty()) return
    E("section", "card", "margin-bottom:16px") {
        E("div", "ch") {
            Icon("schedule", "warnt")
            E("h3") { T("Waiting for approval"); E("span", "bdg warn") { T("${rows.size}") } }
        }
        E("div", "rows", "margin:0 -12px -8px") {
            rows.forEach { WaitingRow(project, it.id, it.kind, it.title, it.reporter, it.updated) }
        }
    }
}
