package space.ditto.web

import space.ditto.web.ui.tipAttrs
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.jetbrains.compose.web.dom.Div
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.T
import space.ditto.web.ui.dialogBehavior

/**
 * Item quick view: clicking an item in the list or on the board opens it over the current view, for a
 * quick look or a quick change (state, reactions, comment). "Open full page" goes to /p/{project}/items/{id}.
 * The open item is ?item={id} on the current URL, so it is linkable and Back closes it; the list keeps its scroll.
 * A dialog on larger screens, a full-screen sheet on phones.
 */
@Composable
fun ItemModal(s: SessionState.Member) {
    val id = Ui.modalItem ?: return
    var askDiscard by remember(id) { mutableStateOf(false) }
    fun close() { if (Ui.modalEditing || Ui.modalCommentDraft) askDiscard = true else Ui.closeItem() }
    // The first field is the comment, and an item is opened to be read: its keys work at once and no phone keyboard comes up.
    val behavior = dialogBehavior(focusField = false, onEscape = { if (!askDiscard) close() })
    E("div", "itemscrim", onClick = { close() })
    Div({
        classes("itemmodal")
        attr("role", "dialog")
        attr("aria-modal", "true")
        attr("aria-label", id)
        ref(behavior)
    }) {
        E("div", "imbar") {
            E("span", "key") { T(id) }
            E("a", "btn sm tonal end", href = Route.Item(id).path, title = "Open full page") { Icon("open_in_full"); T("Open full page") }
            E("button", "ib", attrs = mapOf("aria-label" to "Close") + tipAttrs("Close", "Esc"), onClick = { Ui.closeItem() }) { Icon("close") }
        }
        E("div", "imbody") { ItemScreen(id, s, inModal = true) }
    }
    DiscardConfirmDialog(
        open = askDiscard,
        onContinue = { askDiscard = false },
        onDiscard = { askDiscard = false; Ui.closeItem() },
    )
}
