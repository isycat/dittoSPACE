package space.ditto.server.ai

/** Names of apps (runtimes) and the coordinator ids derived from them. */
internal object RobotNames {
    private val KNOWN_APP = Regex("^(mcp|antigravity|codex|codex-local|claude|claude-[0-9]+)$")
    private val COORDINATOR_ID = Regex("^[a-z0-9][a-z0-9-]{1,39}$")
    private val UNSAFE = Regex("[^a-z0-9-]+")

    /** True for the usual app names, which are never coordinators. */
    fun isKnownApp(id: String): Boolean = KNOWN_APP.matches(id)

    fun isValidId(id: String): Boolean = COORDINATOR_ID.matches(id)

    /** `<project>-<app>`, without the app's `-local` suffix (codex-local gives myproject-codex). */
    fun defaultId(project: String, app: String): String =
        "$project-${app.removeSuffix("-local")}".lowercase().replace(UNSAFE, "-").trim('-')

    /** Wakes for these go through the app on a member's PC, which uses the vendor's own program and sign-in there. */
    const val CODEX_LOCAL = "codex-app-server"
    const val CODEX_CLOUD = "codex-cloud"
    const val ANTIGRAVITY_LOCAL = "antigravity-sidecar"
    const val ANTIGRAVITY_CLOUD = "antigravity-cloud"
    val PC_ROUTES = setOf(CODEX_LOCAL, CODEX_CLOUD, ANTIGRAVITY_LOCAL, ANTIGRAVITY_CLOUD)
    val CLOUD_ROUTES = setOf(CODEX_CLOUD, ANTIGRAVITY_CLOUD)

    /** How wakes reach a coordinator on [app] whose thread runs on a PC, or in the vendor's cloud when [cloud]. */
    fun route(app: String, cloud: Boolean = false): String = when {
        app.startsWith("claude") -> "claude-wake-task"
        app.startsWith("codex") -> if (cloud) CODEX_CLOUD else CODEX_LOCAL
        app.startsWith("antigravity") -> if (cloud) ANTIGRAVITY_CLOUD else ANTIGRAVITY_LOCAL
        else -> ""
    }
}
