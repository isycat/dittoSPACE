package space.ditto.web

import space.ditto.web.ui.tipAttrs
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.dom.Datalist
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.Option
import org.jetbrains.compose.web.dom.TextArea
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.PickField
import space.ditto.web.ui.ScrollHints
import space.ditto.web.ui.T
import space.ditto.web.ui.dialogBehavior

/**
 * One small M3 dialog for confirms and short forms (delete, new channel, edit runtime…), drawn in the top overlay
 * layer. The action runs inside the dialog: it stays open with a busy button while the server works, and a failure is
 * shown in the dialog in plain words, never swallowed. Esc or the scrim cancels.
 */
object Dlg {
    /** [options] set: a dropdown ([multi]: toggle chips, value is the picked keys joined by commas). */
    class Field(
        val key: String, val label: String, val value: String = "", val placeholder: String = "", val hint: String? = null,
        val options: List<Pair<String, String>>? = null, val multi: Boolean = false, val multiline: Boolean = false,
        val required: Boolean = true, val mono: Boolean = false,
        /** With [options]: toggle chips of which one is picked. */
        val chips: Boolean = false,
        /** With [options]: their keys are symbols, shown instead of the labels. */
        val icons: Boolean = false,
        /** Values offered while typing; anything else can be typed too. */
        val suggest: List<String> = emptyList(),
        /** Under its label over the whole width, for a long text. */
        val wide: Boolean = false,
        /** With [multiline]: the text is markdown, edited in the markdown editor. */
        val markdown: Boolean = false,
        /** Optional warning note shown in yellow inside the field description underneath. */
        val warn: String? = null,
        /** A hint that depends on the value, instead of [hint]. */
        val hintFor: ((String) -> String?)? = null,
    )
    class Spec(
        val title: String, val body: String?, val fields: List<Field>, val ok: String, val okIcon: String?, val danger: Boolean,
        /** What the question is about, to look at before answering. Opens in a new tab. */
        val look: String? = null,
        val run: suspend (Map<String, String>) -> Unit,
    )

    var cur: Spec? by mutableStateOf(null)

    fun confirm(title: String, body: String, ok: String, danger: Boolean = true, look: String? = null, run: suspend () -> Unit) {
        cur = Spec(title, body, emptyList(), ok, null, danger, look) { run() }
    }

    fun form(title: String, fields: List<Field>, ok: String, body: String? = null, okIcon: String? = null, danger: Boolean = false, run: suspend (Map<String, String>) -> Unit) {
        cur = Spec(title, body, fields, ok, okIcon, danger, run = run)
    }

    fun close(): Boolean { if (cur == null) return false; cur = null; return true }
}

@Composable
fun DialogLayer() {
    val s = Dlg.cur ?: return
    // One dialog can open the next, which must not keep anything of the first.
    key(s) { DialogBody(s) }
}

@Composable
private fun DialogBody(s: Dlg.Spec) {
    val scope = rememberCoroutineScope()
    var vals by remember(s) { mutableStateOf(s.fields.associate { it.key to it.value }) }
    var busy by remember(s) { mutableStateOf(false) }
    var err by remember(s) { mutableStateOf<String?>(null) }
    var askDiscard by remember(s) { mutableStateOf(false) }
    val isForm = s.fields.isNotEmpty()
    // Asked again when Enter is pressed, which can come before what was typed last is drawn.
    fun ready() = !busy && s.fields.all { !it.required || vals[it.key].orEmpty().isNotBlank() }
    fun go() {
        if (!ready()) return
        busy = true; err = null
        scope.launch {
            try { s.run(vals.mapValues { it.value.trim() }); if (Dlg.cur === s) Dlg.cur = null }
            catch (e: Throwable) { err = e.message ?: "The server refused" }
            finally { busy = false }
        }
    }
    val behavior = dialogBehavior(
        onEnter = { if (!askDiscard) go() },
        onEscape = {
            if (!busy && !askDiscard) {
                if (s.fields.any { vals[it.key].orEmpty() != it.value }) askDiscard = true else Dlg.cur = null
            }
        },
    )
    E("div", "itemscrim", onClick = {
        if (!busy) {
            if (isForm) askDiscard = true else Dlg.cur = null
        }
    })
    Div({
        classes("itemmodal", "dsdlg")
        attr("role", if (s.danger) "alertdialog" else "dialog")
        attr("aria-modal", "true")
        attr("aria-label", s.title)
        ref(behavior)
    }) {
        E("div", "imbar") {
            E("h3") { T(s.title) }
            E("button", "ib end", attrs = mapOf("aria-label" to "Close") + tipAttrs("Close", "Esc"), onClick = { if (!busy) Dlg.cur = null }) { Icon("close") }
        }
        E("div", "imbody col") {
            s.body?.split("\n")?.forEach { E("p", "mut") { T(it) } }
            // The one field of a dangerous step asks for a name to be typed, and says so itself.
            val confirms = s.danger && s.fields.size == 1
            if (confirms) s.fields[0].hint?.let { E("p") { T(it) } }
            s.fields.forEachIndexed { i, f ->
                val fullWidth = confirms || f.wide || (f.options != null && f.multi && f.options.size > 6)
                // A label would pass a click on its text on to the first chip or toolbar button.
                E(if (f.chips || f.options != null || f.markdown) "div" else "label", if (fullWidth) "col" else "dlgrow", if (fullWidth) "gap:4px;min-width:0" else "min-width:0") {
                    if (!confirms) E("span", "lab") { T(f.label) }
                    val v = vals[f.key].orEmpty()
                    when {
                        f.options != null && f.multi -> ScrollHints("dlgchips", nav = false) {
                            E("div", "row wrap", "gap:6px;min-width:0") {
                                val picked = v.split(',').filter { it.isNotBlank() }.toSet()
                                if (f.options.isEmpty()) E("span", "small mut") { T("Nobody to pick yet.") }
                                f.options.forEach { (k, label) ->
                                    E("button", "chip", title = label, attrs = mapOf("type" to "button", "aria-pressed" to (k in picked).toString()), onClick = {
                                        val next = if (k in picked) picked - k else picked + k
                                        vals = vals + (f.key to next.joinToString(","))
                                    }) { if (k in picked) Icon("check", "s"); E("span", "ell") { T(label) } }
                                }
                            }
                        }
                        f.options != null && f.icons -> E("div", "iconpick", attrs = mapOf("role" to "group", "aria-label" to f.label)) {
                            f.options.forEach { (k, label) ->
                                E("button", "ib" + if (k == v) " on" else "", attrs = mapOf("type" to "button", "aria-label" to label, "aria-pressed" to (k == v).toString()) + tipAttrs(label), onClick = {
                                    vals = vals + (f.key to k); err = null
                                }) { Icon(k.ifEmpty { "block" }) }
                            }
                        }
                        f.options != null && f.chips -> E("div", "row wrap", "gap:6px;min-width:0", attrs = mapOf("role" to "group", "aria-label" to f.label)) {
                            f.options.forEach { (k, label) ->
                                E("button", "chip", title = label, attrs = mapOf("type" to "button", "aria-pressed" to (k == v).toString()), onClick = {
                                    vals = vals + (f.key to k); err = null
                                }) { if (k == v) Icon("check", "s"); E("span", "ell") { T(label) } }
                            }
                        }
                        f.options != null -> PickField(v, f.options, f.label, autofocus = i == 0) { vals = vals + (f.key to it); err = null }
                        f.multiline && f.markdown -> RichMarkdownEditor(
                            value = v,
                            onValue = { vals = vals + (f.key to it); err = null },
                            placeholderText = f.placeholder,
                            ariaLabel = f.label,
                            minHeight = "96px",
                            autofocus = i == 0,
                            onSubmit = { go() },
                        )
                        f.multiline -> TextArea(v) {
                            classes("inp"); attr("rows", "4"); if (f.placeholder.isNotEmpty()) attr("placeholder", f.placeholder)
                            onInput { vals = vals + (f.key to it.value); err = null }
                            if (i == 0) ref { it.focus(); onDispose { } }
                        }
                        else -> Input(InputType.Text) {
                            classes("inp"); if (f.mono && !confirms) classes("mono"); value(v); attr("autocomplete", "off")
                            val placeholder = if (confirms) f.label else f.placeholder
                            if (placeholder.isNotEmpty()) attr("placeholder", placeholder)
                            if (confirms) attr("aria-label", f.label)
                            onInput { vals = vals + (f.key to it.value); err = null }
                            onKeyDown { e ->
                                when (e.key) {
                                    "Enter" -> { e.preventDefault(); go() }
                                    "Escape" -> if (v != f.value) {
                                        e.preventDefault(); e.stopPropagation()
                                        vals = vals + (f.key to f.value); err = null
                                    }
                                }
                            }
                            if (f.suggest.isNotEmpty()) attr("list", "dlg-${f.key}")
                            if (i == 0) ref { it.focus(); onDispose { } }
                        }
                    }
                    if (f.suggest.isNotEmpty()) Datalist({ attr("id", "dlg-${f.key}") }) { f.suggest.forEach { Option(it) } }
                    val hint = if (f.hintFor != null) f.hintFor.invoke(v) else f.hint
                    if (!confirms && (hint != null || f.warn != null)) {
                        E("span", "help") {
                            hint?.let { T(it) }
                            f.warn?.let {
                                if (hint != null) T(" ")
                                E("span", "help-warn") { T(it) }
                            }
                        }
                    }
                }
            }
            err?.let { E("div", "banner err", attrs = mapOf("role" to "alert")) { Icon("error"); E("span") { T(it) } } }
        }
        E("div", "dlgfoot") {
            s.look?.let { E("a", "btn txt look", attrs = mapOf("href" to it, "target" to "_blank", "rel" to "noopener")) { Icon("open_in_new", "s"); T("Look at it first") } }
            E("button", "btn out", onClick = { if (!busy) Dlg.cur = null }) { T("Cancel") }
            E("button", "btn" + (if (s.danger) " danger" else "") + if (!ready()) " dis" else "",
                title = when {
                    busy -> "Working…"
                    !ready() -> "Fill in the required fields first"
                    else -> null
                },
                attrs = if (!ready()) mapOf("disabled" to "") else emptyMap(), onClick = { go() }) {
                s.okIcon?.let { Icon(it) }; T(if (busy) "Working…" else s.ok)
            }
        }
    }
    DiscardConfirmDialog(
        open = askDiscard,
        onContinue = { askDiscard = false },
        onDiscard = { askDiscard = false; Dlg.cur = null },
    )
}

/** Confirmation shown when clicking or tapping the background of an edit or create dialog (DS-74). */
@Composable
fun DiscardConfirmDialog(open: Boolean, onContinue: () -> Unit, onDiscard: () -> Unit) {
    if (!open) return
    val behavior = dialogBehavior(onEnter = onDiscard, onEscape = onContinue)
    E("div", "itemscrim discard-scrim", onClick = { onContinue() })
    Div({
        classes("itemmodal", "dsdlg", "discard-dlg")
        attr("role", "alertdialog")
        attr("aria-modal", "true")
        attr("aria-label", "Discard changes?")
        ref(behavior)
    }) {
        E("div", "imbar") {
            E("h3") { T("Discard changes?") }
            E("button", "ib end", attrs = mapOf("aria-label" to "Close") + tipAttrs("Close", "Esc"), onClick = { onContinue() }) { Icon("close") }
        }
        E("div", "imbody col") {
            E("p", "mut") { T("Keep editing, or discard what you entered?") }
        }
        E("div", "dlgfoot") {
            E("button", "btn out", onClick = { onContinue() }) { T("Continue") }
            E("button", "btn danger", onClick = { onDiscard() }) { T("Discard") }
        }
    }
}

/**
 * After a member or runtime change the server restarts to load the config (backend configapi). Wait until it answers
 * again, then reload the page so every screen shows the new config. Says what is happening the whole time.
 */
fun afterConfigRestart(what: String) {
    Ui.toast("$what saved. dittoSPACE is restarting to load it; this page reloads when it's back.")
    kotlinx.coroutines.MainScope().launch {
        kotlinx.coroutines.delay(2500)
        repeat(40) {
            try { api("GET", "/api/members"); kotlinx.browser.window.location.reload(); return@launch } catch (_: Throwable) { }
            kotlinx.coroutines.delay(1500)
        }
        Ui.toast("dittoSPACE hasn't come back after a minute. Reload the page to check.")
    }
}

/** Text the confirm of a config change shows: the restart takes the site away for a few seconds (owner: warn first). */
const val RESTART_NOTE = "Saving commits it to the data repo and restarts dittoSPACE so it takes effect: the site is offline for a few seconds."
