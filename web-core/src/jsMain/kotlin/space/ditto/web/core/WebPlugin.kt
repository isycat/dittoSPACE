package space.ditto.web.core

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf

/**
 * Navigation item contributed by an optional frontend plugin (e.g. :web-ai).
 * Core UI knows nothing about any specific plugin — it only renders registered hooks.
 */
data class WebNavItem(
    val id: String,
    val label: String,
    val route: String,
    val icon: String,
    val section: String = "Add-ons",
    val showInBottomNav: Boolean = false,
    /** The permission its page needs. Without it the entry is not shown. */
    val permission: String? = null,
)

/** Item enum-tag definition contributed by core or an optional plugin (e.g. :web-ai contributes "model"). */
data class EnumTagSpec(
    val key: String,
    val label: String,
    val values: List<String>,
)

/** Optional column contributed to the Overview Projects table by an installed plugin (e.g. :web-ai contributes "Robots"). */
data class OverviewProjectColumn(
    val id: String,
    val label: String,
    val icon: String = "smart_toy",
    val alignCenter: Boolean = true,
    val hideCompact: Boolean = true,
    val renderCell: @Composable (projectId: String) -> Unit,
)

/**
 * Extension point for optional dittoSPACE web modules.
 * A core-only frontend (:web-app-core) ships with an empty plugin list and never
 * compiles or bundles any AI/coordinator/MCP/lawbook code.
 */
interface WebPlugin {
    val name: String
    val navItems: List<WebNavItem> get() = emptyList()
    val itemEnumTags: List<EnumTagSpec> get() = emptyList()
    val overviewProjectColumns: List<OverviewProjectColumn> get() = emptyList()

    /**
     * Optional section of a waiting item's page, after the report and before the comment box. [fields] is everything in
     * the version that is up for approval, as name and value.
     */
    @Composable
    fun RenderReviewSection(fields: List<Pair<String, String>>) {}

    /** Returns true if this plugin owns [routeId] (e.g. "coordinators", "lawbook", "deliveries"). */
    fun matchesRoute(routeId: String): Boolean = navItems.any { it.id == routeId }

    /** Renders the screen for [routeId] when [matchesRoute] returned true. */
    @Composable
    fun RenderRoute(routeId: String) {}

    /** True when this plugin injects a local daily-activity widget (e.g. ActivityWatch) into the Time-in-Phase screen. */
    val hasDailyActivitySlot: Boolean get() = false

    /**
     * Optional daily-activity widget injected into the Time-in-Phase screen (local-only plugins).
     * Intentionally takes only [range] (never project), since local activity trackers do not know project boundaries.
     */
    @Composable
    fun RenderDailyActivitySlot(range: String) {}
}

/**
 * Optional directory canonicalizer / actor-type hook. Core defaults to identity
 * (human-only); optional plugins (e.g. :web-ai) can register alias/brand resolution.
 */
interface DirectoryHook {
    fun canon(id: String): String = id
    fun canonText(text: String): String = text
    fun isExternalActor(id: String): Boolean = false
    fun brandKey(id: String): String? = null
}

object DefaultDirectoryHook : DirectoryHook

class WebPluginRegistry(
    val plugins: List<WebPlugin> = emptyList(),
    val directory: DirectoryHook = DefaultDirectoryHook,
) {
    val navItems: List<WebNavItem> = plugins.flatMap { it.navItems }
    val itemEnumTags: List<EnumTagSpec> = plugins.flatMap { it.itemEnumTags }
    val overviewProjectColumns: List<OverviewProjectColumn> = plugins.flatMap { it.overviewProjectColumns }
    val dailyActivityPlugins: List<WebPlugin> = plugins.filter { it.hasDailyActivitySlot }

    fun findOwner(routeId: String): WebPlugin? = plugins.firstOrNull { it.matchesRoute(routeId) }
}

val LocalWebPlugins = compositionLocalOf { WebPluginRegistry(emptyList()) }
