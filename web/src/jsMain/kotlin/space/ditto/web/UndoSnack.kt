package space.ditto.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.browser.window
import kotlinx.coroutines.launch
import space.ditto.web.ui.E
import space.ditto.web.ui.T

private const val OFFER_MS = 6000

/** Says what was just done and offers to take it back, for a few seconds. Each screen that needs one has its own, with an [UndoSnack]. */
class UndoOffer {
    internal class Notice(val message: String, val onUndo: suspend () -> Unit)

    internal var notice: Notice? by mutableStateOf(null)
    internal var undoing by mutableStateOf(false)

    fun show(message: String, onUndo: suspend () -> Unit) { notice = Notice(message, onUndo) }
}

@Composable
fun UndoSnack(offer: UndoOffer) {
    val scope = rememberCoroutineScope()
    val notice = offer.notice
    DisposableEffect(notice) {
        if (notice == null) return@DisposableEffect onDispose { }
        val timer = window.setTimeout({ if (offer.notice === notice && !offer.undoing) offer.notice = null }, OFFER_MS)
        onDispose { window.clearTimeout(timer) }
    }
    if (notice == null) return
    E("div", "snack on undo-snack", attrs = mapOf("role" to "status", "aria-live" to "polite")) {
        E("span", "undo-msg") { T(notice.message) }
        E(
            "button",
            "undo-btn",
            attrs = buildMap {
                put("type", "button")
                if (offer.undoing) put("disabled", "")
            },
            onClick = {
                if (offer.undoing) return@E
                offer.undoing = true
                scope.launch {
                    try {
                        notice.onUndo()
                        if (offer.notice === notice) offer.notice = null
                    } catch (e: Throwable) {
                        Ui.toast("Could not undo: ${e.message}")
                    } finally {
                        offer.undoing = false
                    }
                }
            },
        ) { T(if (offer.undoing) "Undoing…" else "Undo") }
    }
}
