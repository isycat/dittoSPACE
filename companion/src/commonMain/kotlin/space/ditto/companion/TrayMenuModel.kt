package space.ditto.companion

sealed interface TrayAction {
    data object OpenActiveServer : TrayAction
    data class SelectServer(val serverId: String) : TrayAction
    data object OpenPreferences : TrayAction
    data object ToggleQuiet : TrayAction
    data object SetQuietOff : TrayAction
    data object SetQuietOn : TrayAction
    data class QuietForHours(val hours: Int) : TrayAction
    data object ToggleAutoSteam : TrayAction
    data object TogglePauseWakes : TrayAction
    data object OpenAppsSettings : TrayAction
    data object OpenWebApps : TrayAction
    data object OpenLogs : TrayAction
    data object Restart : TrayAction
    data object Unpair : TrayAction
    data object Quit : TrayAction
}

enum class TrayDotTone {
    NONE,
    GREEN,
    AMBER,
    RED,
    GREY,
}

/** The state that the icon in the taskbar shows on its corner. */
enum class TrayBadge {
    NONE,
    QUIET,
    PAUSED,
    PROBLEM,
    OFFLINE,
}

enum class TrayIcon {
    NONE,
    QUIET,
    PAUSE,
    PLAY,
    OPEN_IN_NEW,
}

sealed interface TrayEntry {
    data class Header(
        val title: String,
        val subtitle: String,
        val dot: TrayDotTone,
        val clickable: Boolean,
        val action: TrayAction,
    ) : TrayEntry

    data object Separator : TrayEntry

    data class Row(
        val label: String,
        val right: String = "",
        val icon: TrayIcon = TrayIcon.NONE,
        val checked: Boolean = false,
        val dot: TrayDotTone = TrayDotTone.NONE,
        val danger: Boolean = false,
        val hasSubmenu: Boolean = false,
        val submenu: List<TrayEntry> = emptyList(),
        val action: TrayAction? = null,
    ) : TrayEntry
}

/**
 * Pure builder for the system tray popup menu and its hover flyouts.
 * - Zero background phone-home / no robots list.
 * - Clicking the server name header opens that server in the default browser.
 * - AI controls (`Quiet mode`, `Pause local wakes`, `Apps`, and `Unpair…`) appear ONLY when `config.aiEnabled` is true.
 */
object TrayMenuBuilder {
    fun badge(config: CompanionConfig, localServerError: String?, nowEpochMs: Long): TrayBadge {
        val active = config.activeServer()
        return when {
            active == null -> TrayBadge.OFFLINE
            active.kind == ServerKind.LOCAL && !localServerError.isNullOrBlank() -> TrayBadge.PROBLEM
            config.aiEnabled && config.ai.paused -> TrayBadge.PAUSED
            config.aiEnabled && config.ai.quiet.isManuallyOn(nowEpochMs) -> TrayBadge.QUIET
            else -> TrayBadge.NONE
        }
    }

    fun build(
        config: CompanionConfig,
        localServerRunning: Boolean,
        localServerError: String?,
        paired: Boolean,
        nowEpochMs: Long,
        formatClock: (Long) -> String,
    ): List<TrayEntry> {
        val entries = mutableListOf<TrayEntry>()
        val active = config.activeServer()

        val headerTitle = active?.name?.ifBlank { "dittoSPACE" } ?: "dittoSPACE"
        val (headerSub, headerDot) = when {
            active == null -> "No active server" to TrayDotTone.GREY
            active.kind == ServerKind.LOCAL && !localServerError.isNullOrBlank() ->
                "Local error · ${localServerError.take(28)}" to TrayDotTone.RED
            active.kind == ServerKind.LOCAL && localServerRunning ->
                active.subtitle() to TrayDotTone.GREEN
            active.kind == ServerKind.LOCAL ->
                "Starting local server…" to TrayDotTone.AMBER
            else -> active.subtitle() to TrayDotTone.GREEN
        }

        val quiet = config.ai.quiet
        val timed = quiet.manualOn && quiet.manualUntilEpochMs > nowEpochMs
        val quietOn = quiet.isManuallyOn(nowEpochMs)

        entries += TrayEntry.Header(
            title = headerTitle,
            subtitle = headerSub,
            dot = headerDot,
            clickable = active != null,
            action = if (active != null) TrayAction.OpenActiveServer else TrayAction.OpenPreferences,
        )

        if (config.showServersInTray) {
            entries += TrayEntry.Separator
            entries += TrayEntry.Row(
                label = "No active server",
                checked = active == null,
                action = TrayAction.SelectServer(""),
            )
            for (srv in config.servers) {
                val badge = if (srv.kind == ServerKind.LOCAL) "Local" else "Remote"
                entries += TrayEntry.Row(
                    label = srv.name.ifBlank { srv.id },
                    right = badge,
                    checked = active?.id == srv.id,
                    action = TrayAction.SelectServer(srv.id),
                )
            }
        }

        // AI-gated section: ONLY shown when AI integration is enabled in companion settings.
        if (config.aiEnabled) {
            entries += TrayEntry.Separator
            val quietRight = when {
                timed -> "On until ${formatClock(quiet.manualUntilEpochMs)}"
                quietOn -> "On"
                quiet.autoSteam -> "Auto"
                else -> "Off"
            }
            val quietSubmenu = listOf(
                TrayEntry.Row(
                    label = "Off",
                    checked = !quietOn,
                    action = TrayAction.SetQuietOff,
                ),
                TrayEntry.Row(
                    label = "On until I turn it off",
                    checked = quietOn && !timed,
                    action = TrayAction.SetQuietOn,
                ),
                TrayEntry.Row(
                    label = "On for 1 hour",
                    action = TrayAction.QuietForHours(1),
                ),
                TrayEntry.Row(
                    label = "On for 3 hours",
                    action = TrayAction.QuietForHours(3),
                ),
                TrayEntry.Separator,
                TrayEntry.Row(
                    label = "When a Steam game runs",
                    checked = quiet.autoSteam,
                    action = TrayAction.ToggleAutoSteam,
                ),
                TrayEntry.Row(
                    label = "Configure quiet mode…",
                    action = TrayAction.OpenAppsSettings,
                ),
            )
            entries += TrayEntry.Row(
                label = "Quiet mode",
                right = quietRight,
                icon = TrayIcon.QUIET,
                hasSubmenu = true,
                submenu = quietSubmenu,
                action = TrayAction.ToggleQuiet,
            )
            entries += TrayEntry.Row(
                label = if (config.ai.paused) "Resume local wakes" else "Pause local wakes",
                icon = if (config.ai.paused) TrayIcon.PLAY else TrayIcon.PAUSE,
                action = TrayAction.TogglePauseWakes,
            )

            val appsSubmenu = buildList {
                if (active != null) {
                    add(
                        TrayEntry.Row(
                            label = "Connect apps in browser…",
                            icon = TrayIcon.OPEN_IN_NEW,
                            action = TrayAction.OpenWebApps,
                        )
                    )
                }
                add(
                    TrayEntry.Row(
                        label = "AI Integration settings…",
                        action = TrayAction.OpenAppsSettings,
                    )
                )
            }
            entries += TrayEntry.Row(
                label = "Apps",
                hasSubmenu = true,
                submenu = appsSubmenu,
                action = TrayAction.OpenAppsSettings,
            )
        }

        entries += TrayEntry.Separator
        entries += TrayEntry.Row(
            label = "Preferences…",
            action = TrayAction.OpenPreferences,
        )
        entries += TrayEntry.Row(
            label = "Open logs",
            action = TrayAction.OpenLogs,
        )
        entries += TrayEntry.Row(
            label = "Restart",
            action = TrayAction.Restart,
        )
        if (config.aiEnabled && paired) {
            entries += TrayEntry.Row(
                label = "Unpair…",
                danger = true,
                action = TrayAction.Unpair,
            )
        }
        entries += TrayEntry.Row(
            label = "Quit",
            action = TrayAction.Quit,
        )
        return entries
    }
}
