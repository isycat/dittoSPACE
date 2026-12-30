package space.ditto.web

import androidx.compose.runtime.Composable
import org.jetbrains.compose.web.dom.H1
import org.jetbrains.compose.web.dom.H2
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Text
import space.ditto.web.ui.E
import space.ditto.web.ui.Icon
import space.ditto.web.ui.T
import space.ditto.web.ui.tipAttrs

private class PrivacySection(val title: String, val text: List<String>)

/** At the end of the cards that people see before they are let in. */
@Composable
internal fun PrivacyLink() {
    if (Config.privacy) E("a", "privacylink", href = Route.Privacy.path) { T("Privacy") }
}

/** What the server says is stored about people. Works without signing in. */
@Composable
internal fun PrivacyScreen() {
    val notice = useApi("/api/privacy") { d ->
        (d.sections as? Array<dynamic>).orEmpty().map { s ->
            PrivacySection((s.title as? String).orEmpty(), (s.text as? Array<String>).orEmpty().toList())
        }
    }
    E("main", "bare center privacy") {
        E("section", "card signin") {
            Brand()
            E("div", "row", "gap:8px") {
                E(
                    "button", "ib",
                    attrs = mapOf("type" to "button", "aria-label" to "Back") + tipAttrs("Back"),
                    onClick = { Ui.back() },
                ) { Icon("arrow_back") }
                H1 { Text("Privacy") }
            }
            when (notice) {
                is Load.Loading -> P({ classes("mut") }) { Text("Loading…") }
                is Load.Failed -> P({ classes("mut") }) { Text("This could not be loaded: ${notice.message}") }
                is Load.Ready -> notice.value.forEach { s ->
                    H2 { Text(s.title) }
                    s.text.forEach { P { Text(it) } }
                }
            }
        }
    }
}
