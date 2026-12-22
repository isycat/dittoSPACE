package space.ditto.server.ai

/** Names of apps (runtimes) and the coordinator ids derived from them. */
internal object RobotNames {
    private val KNOWN_APP = Regex("^(mcp|antigravity|codex|codex-local|claude|claude-[0-9]+)$")
    private val COORDINATOR_ID = Regex("^[a-z0-9][a-z0-9-]{1,39}$")
    private val UNSAFE = Regex("[^a-z0-9-]+")

    /** True for the usual app names, which are never coordinators. */
    fun isKnownApp(id: String): Boolean = KNOWN_APP.matches(id)

    fun isValidId(id: String): Boolean = COORDINATOR_ID.matches(id)

    /** `<project>-<app>`, without the app's `-local` suffix (codex-local gives examplecad-codex). */
    fun defaultId(project: String, app: String): String =
        "$project-${app.removeSuffix("-local")}".lowercase().replace(UNSAFE, "-").trim('-')

    /** How wakes reach a coordinator on [app]. */
    fun route(app: String): String = when {
        app.startsWith("claude") -> "claude-wake-task"
        app.startsWith("codex") -> "codex-app-server"
        app.startsWith("antigravity") -> "antigravity-sidecar"
        else -> ""
    }
}
