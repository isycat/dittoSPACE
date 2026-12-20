package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.placeholder
import org.jetbrains.compose.web.attributes.rows
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.TextArea
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.KindBadge
import space.ditto.web.ui.Kbd
import space.ditto.web.ui.Prio
import space.ditto.web.ui.T

/** New item dialog (FAB, `c`): kind, title, description, priority. Creates through the data source and opens the new item. */
@Composable
fun NewItemDialog(s: SessionState.Member) {
    if (!Ui.newItem) return
    val data = LocalData.current
    val me = me(s) ?: s.user.uid
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("task") }
    var prio by remember { mutableStateOf(2) }
    var busy by remember { mutableStateOf(false) }
    fun create() {
        if (title.isBlank() || busy) return
        busy = true
        scope.launch {
            try {
                val id = data.create(kind, title.trim(), prio, me, body.trim())
                Ui.newItem = false
                Ui.go(Route.Item(id))
                Ui.toast("$id created")
            } catch (e: Throwable) { Ui.toast(e.message ?: "Could not create the item") } finally { busy = false }
        }
    }
    E("div", "cmdk", attrs = mapOf("role" to "dialog", "aria-modal" to "true", "aria-label" to "New item")) {
        E("div", "cmdk-box newitem") {
            E("div", "cmdk-in") {
                Icon("add")
                Input(InputType.Text) {
                    placeholder("Title"); attr("aria-label", "Title"); attr("autocomplete", "off")
                    value(title); onInput { title = it.value }
                    onKeyDown { e -> if (e.key == "Enter" && (e.ctrlKey || e.metaKey)) { e.preventDefault(); create() } }
                    ref { it.focus(); onDispose { } }
                }
                Kbd("Esc")
            }
            E("div", "col", "gap:14px;padding:16px 20px 20px") {
                TextArea(body) {
                    classes("in")
                    rows(5)
                    placeholder("Description (Markdown, optional)")
                    attr("aria-label", "Description")
                    style {
                        property("width", "100%")
                        property("resize", "vertical")
                        property("min-height", "96px")
                        property("padding", "10px 12px")
                        property("font-family", "inherit")
                    }
                    onInput { body = it.value }
                    onKeyDown { e -> if (e.key == "Enter" && (e.ctrlKey || e.metaKey)) { e.preventDefault(); create() } }
                }
                E("div", "row wrap", "gap:6px") {
                    listOf("task", "bug", "feature", "spec").forEach { k ->
                        E("button", "chip", attrs = mapOf("aria-pressed" to (kind == k).toString()), onClick = { kind = k }) { KindBadge(k); T(k.replaceFirstChar { it.uppercase() }) }
                    }
                }
                E("div", "seg sm pstrip", attrs = mapOf("role" to "group", "aria-label" to "Priority")) {
                    (0..4).forEach { p -> E("button", attrs = mapOf("aria-pressed" to (prio == p).toString()), onClick = { prio = p }) { Prio(p) } }
                }
                E("div", "row") {
                    E("span", "small mut") { T(Config.projectName + " · goes to Inbox") }
                    E("button", "btn txt end", onClick = { Ui.newItem = false }) { T("Cancel") }
                    E("button", "btn", attrs = if (title.isBlank() || busy) mapOf("disabled" to "") else emptyMap(), onClick = { create() }) { T(if (busy) "Creating…" else "Create") }
                }
            }
        }
    }
}
