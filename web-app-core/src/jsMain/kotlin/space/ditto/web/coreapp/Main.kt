package space.ditto.web.coreapp

import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.H1
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Text
import org.jetbrains.compose.web.renderComposable
import space.ditto.web.core.WebPluginRegistry

/**
 * Core-only dittoSPACE web entrypoint.
 * Contains ZERO AI / coordinator / MCP / lawbook modules.
 */
fun main() {
    val registry = WebPluginRegistry(emptyList())
    renderComposable(rootElementId = "root") {
        Div {
            H1 { Text("dittoSPACE Core") }
            P { Text("Core-only build (plugins: ${registry.plugins.size}).") }
        }
    }
}
