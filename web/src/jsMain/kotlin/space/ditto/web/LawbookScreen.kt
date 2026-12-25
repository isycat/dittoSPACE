package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import kotlin.js.json
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.dom.TextArea
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.Md
import space.ditto.web.ui.T

/** lawbook.md in the data repo, as GET /api/lawbook serves it (backend/internal/lawbook). */
private data class Laws(val text: String, val version: String, val updated: String, val updatedBy: String, val canEdit: Boolean, val rejected: String = "")

private fun parseLaws(d: dynamic) = Laws(
    (d.text as? String).orEmpty(), (d.version as? String).orEmpty(), (d.updated as? String).orEmpty(),
    (d.updated_by as? String).orEmpty(), d.can_edit == true, (d.rejected as? String).orEmpty(),
)

private const val MAX_BYTES = 16 * 1024

/**
 * The lawbook: the most important rules every robot must know and obey always. Everyone
 * reads it; only the owner writes it (the server checks the owner's own signed-in session and signs each saved version;
 * a version changed in git instead is refused and shown here as a warning). Every coordinator gets it
 * from the server when it connects and with every wake, so a save here reaches them all.
 */
@Composable
fun LawbookScreen(tabs: @Composable () -> Unit = {}) {
    val scope = rememberCoroutineScope()
    var reload by remember { mutableStateOf(0) }
    var laws by remember { mutableStateOf<Laws?>(null) }
    var loadErr by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var saveErr by remember { mutableStateOf<String?>(null) }
    var stale by remember { mutableStateOf(false) }

    LaunchedEffect(reload) {
        if (Config.demo && !Config.demoApi) { laws = Laws("", "", "", "", true); return@LaunchedEffect }
        try { laws = parseLaws(api("GET", "/api/lawbook")); loadErr = null } catch (e: Throwable) { loadErr = e.message ?: "unknown error" }
    }
    val l = laws
    fun startEdit() { draft = l?.text.orEmpty(); saveErr = null; stale = false; editing = true }
    fun save() {
        val cur = l ?: return
        if (saving) return
        saving = true; saveErr = null
        scope.launch {
            try {
                laws = parseLaws(api("PUT", "/api/lawbook", json("text" to draft, "version" to cur.version)))
                editing = false
                Ui.toast("Lawbook saved. Every robot gets it on its next connect or wake.")
            } catch (e: ApiError) {
                saveErr = e.message; stale = e.status == 409
            } catch (e: Throwable) {
                saveErr = e.message ?: "the server didn't answer"
            } finally { saving = false }
        }
    }

    E("div", "pagehead") {
        E("div", "row wrap", "gap:12px;margin-right:auto") { E("h1", style = "margin-right:0") { T("Lawbook") }; tabs() }
        if (l != null && l.canEdit && !editing) {
            E("button", "btn tonal", onClick = { startEdit() }) { Icon("edit"); T(if (l.text.isBlank()) "Write laws" else "Edit laws") }
        }
    }
    E("p", "mut", "margin:-8px 0 16px;max-width:760px") {
        T("The most important rules. Every robot gets them from the server when it connects and with every wake, and must obey them always.")
    }
    if (l == null) {
        if (loadErr != null) E("div", "banner err", attrs = mapOf("role" to "alert")) {
            Icon("error", fill = true); E("div", "grow") { T("Could not load the lawbook ($loadErr).") }
            E("button", "btn sm", onClick = { loadErr = null; reload++ }) { T("Retry") }
        } else E("div", "card empty") { E("span", "mut") { T("Loading the lawbook…") } }
        return
    }
    // lawbook.md was changed outside the website: the server refuses it and keeps serving the last version saved here.
    if (l.rejected.isNotEmpty()) E("div", "banner err", "margin-bottom:16px;max-width:860px", attrs = mapOf("role" to "alert")) {
        Icon("warning", fill = true); E("div", "grow") { T(l.rejected) }
    }
    if (editing) {
        val bytes = js("new TextEncoder()").encode(draft).length as Int
        E("section", "card lawbook edit") {
            TextArea(draft) {
                classes("inp", "lawtext"); attr("aria-label", "Laws"); attr("spellcheck", "true")
                placeholder("1. The first law.\n2. The second law.")
                onInput { draft = it.value }
                onKeyDown { e ->
                    if (MarkdownShortcuts.handle(e, draft) { draft = it }) return@onKeyDown
                    if (e.key == "Enter" && (e.ctrlKey || e.metaKey)) { e.preventDefault(); save() }
                    if (e.key == "Escape" && !saving) { e.preventDefault(); editing = false }
                }
                ref { it.focus(); onDispose { } }
            }
            if (saveErr != null) E("div", "banner err", "margin-top:12px", attrs = mapOf("role" to "alert")) {
                Icon("error", fill = true)
                E("div", "grow") { T(if (stale) "The lawbook was changed somewhere else since you opened it. Copy your text, reload, and edit again." else "Not saved: $saveErr") }
                if (stale) E("button", "btn sm", onClick = { editing = false; laws = null; reload++ }) { T("Reload") }
            }
            E("div", "row lawbar") {
                E("span", "small " + if (bytes > MAX_BYTES) "err" else "faint") {
                    T(if (bytes > MAX_BYTES) "Too long: ${bytes / 1024} KB of 16 KB" else "Markdown. Numbered lists work. Ctrl+Enter saves.")
                }
                E("span", "grow")
                E("button", "btn out", onClick = { if (!saving) editing = false }) { T("Cancel") }
                E("button", "btn" + if (saving || bytes > MAX_BYTES || draft.trim() == l.text.trim()) " dis" else "",
                    attrs = if (saving || bytes > MAX_BYTES || draft.trim() == l.text.trim()) mapOf("disabled" to "") else emptyMap(),
                    onClick = { save() }) { Icon("check"); T(if (saving) "Saving…" else "Save") }
            }
        }
        return
    }
    if (l.text.isBlank()) {
        E("section", "card empty lawbook") {
            E("span", "kind spec big-kind") { Icon("gavel", "l") }
            E("p", "mut") { T(if (l.canEdit) "No laws yet. Write the rules every robot must obey." else "No laws yet. Only the owner can write them.") }
            if (l.canEdit) E("button", "btn", onClick = { startEdit() }) { Icon("edit"); T("Write laws") }
        }
        return
    }
    E("section", "card lawbook") {
        E("div", "lawbody") { Md(Markdown.toHtml(l.text)) }
        val updAgo = ago(l.updated)
        if (updAgo.isNotEmpty()) E("div", "small faint", "margin-top:16px") {
            T("Updated " + (if (l.updatedBy.isNotEmpty()) "by @${l.updatedBy} " else "") + updAgo)
        }
    }
}
