package space.ditto.web.ai

import androidx.compose.runtime.Composable
import space.ditto.web.core.EnumTagSpec
import space.ditto.web.core.OverviewProjectColumn
import space.ditto.web.core.WebNavItem
import space.ditto.web.core.WebPlugin

/**
 * Optional AI / Robot / Coordinator frontend module.
 * Mounted only in full builds (:web); completely absent from :web-app-core.
 * Lawbook lives inside the Robots page rather than as a top-level nav item.
 */
class AiWebPlugin(
    private val renderCoordinators: @Composable (initialTab: String) -> Unit = {},
    private val renderDeliveries: @Composable () -> Unit = {},
    private val renderOverviewRobotsCell: (@Composable (projectId: String) -> Unit)? = null,
    private val renderReviewSection: @Composable (fields: List<Pair<String, String>>) -> Unit = {},
) : WebPlugin {
    override val name: String = "ai"

    override val navItems: List<WebNavItem> = listOf(
        WebNavItem(id = "coordinators", label = "Robots", route = "/coordinators", icon = "smart_toy", section = "Robots", showInBottomNav = true, permission = "ROBOTS_READ"),
        WebNavItem(id = "deliveries", label = "Deliveries", route = "/deliveries", icon = "send", section = "Robots", permission = "DELIVERIES_READ"),
    )

    override val itemEnumTags: List<EnumTagSpec> = listOf(
        EnumTagSpec("model", "Model", listOf("haiku", "sonnet", "opus", "gpt", "gemini")),
    )

    override val overviewProjectColumns: List<OverviewProjectColumn> =
        if (renderOverviewRobotsCell != null) {
            listOf(
                OverviewProjectColumn(
                    id = "robots",
                    label = "Robots",
                    icon = "smart_toy",
                    alignCenter = true,
                    hideCompact = true,
                    renderCell = renderOverviewRobotsCell,
                ),
            )
        } else {
            emptyList()
        }

    @Composable
    override fun RenderReviewSection(fields: List<Pair<String, String>>) = renderReviewSection(fields)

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
