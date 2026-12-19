package space.ditto.web.ai

import androidx.compose.runtime.Composable
import space.ditto.web.core.WebNavItem
import space.ditto.web.core.WebPlugin

/**
 * Optional AI / Robot / Coordinator frontend module.
 * Mounted only in full builds (:web); completely absent from :web-app-core.
 */
class AiWebPlugin(
    private val renderCoordinators: @Composable () -> Unit = {},
    private val renderLawbook: @Composable () -> Unit = {},
    private val renderDeliveries: @Composable () -> Unit = {},
) : WebPlugin {
    override val name: String = "ai"

    override val navItems: List<WebNavItem> = listOf(
        WebNavItem(id = "coordinators", label = "Robots", route = "/coordinators", icon = "smart_toy", section = "Robots", showInBottomNav = true),
        WebNavItem(id = "lawbook", label = "Lawbook", route = "/lawbook", icon = "gavel", section = "Robots"),
        WebNavItem(id = "deliveries", label = "Deliveries", route = "/deliveries", icon = "send", section = "Robots"),
    )

    @Composable
    override fun RenderRoute(routeId: String) {
        when (routeId) {
            "coordinators" -> renderCoordinators()
            "lawbook" -> renderLawbook()
            "deliveries" -> renderDeliveries()
        }
    }
}
