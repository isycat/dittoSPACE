package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.T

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
    E("div", "itemscrim", onClick = {
        if (Ui.modalEditing || Ui.modalCommentDraft) askDiscard = true else Ui.closeItem()
    })
    E("div", "itemmodal", attrs = mapOf("role" to "dialog", "aria-modal" to "true", "aria-label" to id)) {
        E("div", "imbar") {
            E("span", "key") { T(id) }
            E("a", "btn sm tonal end", href = Route.Item(id).path, title = "Open full page") { Icon("open_in_full"); T("Open full page") }
            E("button", "ib", title = "Close  Esc", onClick = { Ui.closeItem() }) { Icon("close") }
        }
        E("div", "imbody") { ItemScreen(id, s, inModal = true) }
    }
    DiscardConfirmDialog(
        open = askDiscard,
        onContinue = { askDiscard = false },
        onDiscard = { askDiscard = false; Ui.closeItem() },
    )
}
