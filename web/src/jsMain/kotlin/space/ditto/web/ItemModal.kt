package space.ditto.web

import androidx.compose.runtime.Composable
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.T

/**
 * Item quick view (owner 13:49): clicking an item in the list or on the board opens it over the current view, for a
 * quick look or a quick change (state, reactions, comment). "Open full page" goes to /p/{project}/items/{id}.
 * The open item is ?item={id} on the current URL, so it is linkable and Back closes it; the list keeps its scroll.
 * A dialog on larger screens, a full-screen sheet on phones.
 */
@Composable
fun ItemModal(s: SessionState.Member) {
    val id = Ui.modalItem ?: return
    E("div", "itemscrim", onClick = { Ui.closeItem() })
    E("div", "itemmodal", attrs = mapOf("role" to "dialog", "aria-modal" to "true", "aria-label" to id)) {
        E("div", "imbar") {
            E("span", "key") { T(id) }
            E("a", "btn sm tonal end", href = Route.Item(id).path, title = "Open full page") { Icon("open_in_full"); T("Open full page") }
            E("button", "ib", title = "Close  Esc", onClick = { Ui.closeItem() }) { Icon("close") }
        }
        E("div", "imbody") { ItemScreen(id, s, inModal = true) }
    }
}
