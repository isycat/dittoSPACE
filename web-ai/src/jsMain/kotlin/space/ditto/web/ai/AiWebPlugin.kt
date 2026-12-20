package space.ditto.web.ai

import androidx.compose.runtime.Composable
import space.ditto.web.core.EnumTagSpec
import space.ditto.web.core.WebNavItem
import space.ditto.web.core.WebPlugin

/**
 * Optional AI / Robot / Coordinator frontend module.
 * Mounted only in full builds (:web); completely absent from :web-app-core.
 * Lawbook lives inside the Robots page (DS-26) rather than as a top-level nav item.
 */
class AiWebPlugin(
    private val renderCoordinators: @Composable (initialTab: String) -> Unit = {},
    private val renderDeliveries: @Composable () -> Unit = {},
) : WebPlugin {
    override val name: String = "ai"

    override val navItems: List<WebNavItem> = listOf(
        WebNavItem(id = "coordinators", label = "Robots", route = "/coordinators", icon = "smart_toy", section = "Robots", showInBottomNav = true),
        WebNavItem(id = "deliveries", label = "Deliveries", route = "/deliveries", icon = "send", section = "Robots"),
    )

    override val itemEnumTags: List<EnumTagSpec> = listOf(
        EnumTagSpec("model", "Model", listOf("haiku", "sonnet", "opus", "gpt", "gemini")),
    )

    override fun matchesRoute(routeId: String): Boolean =
        routeId == "coordinators" || routeId == "lawbook" || routeId == "deliveries"

    @Composable
    override fun RenderRoute(routeId: String) {
        when (routeId) {
            "coordinators" -> renderCoordinators("coordinators")
            "lawbook" -> renderCoordinators("lawbook")
            "deliveries" -> renderDeliveries()
        }
    }
}
