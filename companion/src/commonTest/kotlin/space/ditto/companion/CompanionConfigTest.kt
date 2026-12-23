package space.ditto.companion

import space.ditto.server.core.CoreJson
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.ensureDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompanionConfigTest {
    @Test
    fun migratesLegacyYamlAndPreservesAiSettingsAcrossToggle() {
        val legacyYaml = """
            backend: https://dittospace.example.test
            device: pc-testbox
            firebase:
              project_id: proj-1
              database: dittospace
              api_key: pub-key-123
            quiet:
              auto_steam: true
              cooldown: 15m0s
              afk_after: 45m0s
            codex:
              exe: C:\Tools\codex.exe
            claude_dirs:
              C:\Users\demo\.claude: claude-1
        """.trimIndent()

        val migrated = CompanionConfigStore.migrateLegacyYaml(legacyYaml)
        assertEquals(1, migrated.servers.size)
        assertEquals(ServerKind.REMOTE, migrated.servers[0].kind)
        assertEquals("https://dittospace.example.test", migrated.servers[0].url)
        assertEquals(migrated.servers[0].id, migrated.activeServerId)
        assertTrue(migrated.aiEnabled)
        assertFalse(migrated.launchOnStartup, "launch_on_startup must default to OFF")
        assertFalse(migrated.takesActivity())
        assertEquals("pc-testbox", migrated.ai.device)
        assertEquals(15, migrated.ai.quiet.cooldownMinutes)
        assertEquals(45, migrated.ai.quiet.afkAfterMinutes)
        assertEquals("C:\\Tools\\codex.exe", migrated.ai.codex.exe)
        assertEquals("claude-1", migrated.ai.claudeDirs["C:\\Users\\demo\\.claude"])

        // Toggle AI off, add local server, switch to local, switch to none, toggle AI back on -> zero loss!
        val localSrv = ServerProfile(
            id = "local-vault",
            name = "Local Vault",
            kind = ServerKind.LOCAL,
            vaultDir = "D:\\vault",
            port = 18471,
        )
        val tmpDir = "build/tmp/companion-cfg-test-${currentEpochMillis()}"
        ensureDir(tmpDir)
        val cfgPath = "$tmpDir/companion.json"

        val disabled = migrated.copy(
            aiEnabled = false,
            servers = migrated.servers + localSrv,
            activeServerId = "", // NO active server!
        )
        assertTrue(CompanionConfigStore.save(disabled, cfgPath))
        val reloaded = CompanionConfigStore.load(jsonPath = cfgPath, legacyYamlPath = "$tmpDir/missing.yaml")
        assertFalse(reloaded.aiEnabled)
        assertNull(reloaded.activeServer())
        assertEquals(2, reloaded.servers.size)
        // Saved AI settings are 100% preserved even while disabled!
        assertEquals("pc-testbox", reloaded.ai.device)
        assertEquals("C:\\Tools\\codex.exe", reloaded.ai.codex.exe)
        assertEquals("claude-1", reloaded.ai.claudeDirs["C:\\Users\\demo\\.claude"])
    }

    @Test
    fun trayMenuHidesAllAiItemsWhenDisabledAndHasZeroRobotList() {
        val srv = ServerProfile(
            id = "remote-1",
            name = "Main Space",
            kind = ServerKind.REMOTE,
            url = "https://space.example.test",
        )
        val base = CompanionConfig(
            activeServerId = srv.id,
            servers = listOf(srv),
            aiEnabled = false,
        )

        val offEntries = TrayMenuBuilder.build(
            config = base,
            localServerRunning = false,
            localServerError = null,
            paired = true,
            nowEpochMs = 0L,
            formatClock = { "15:04" },
        )
        val offLabels = offEntries.filterIsInstance<TrayEntry.Row>().map { it.label }
        assertFalse(offLabels.any { it.contains("Quiet", ignoreCase = true) })
        assertFalse(offLabels.any { it.contains("wake", ignoreCase = true) })
        assertFalse(offLabels.any { it == "Apps" })
        assertFalse(offLabels.any { it.contains("Unpair", ignoreCase = true) })
        assertTrue(offLabels.contains("Preferences…"))
        assertTrue(offLabels.contains("No active server"))

        val header = offEntries.filterIsInstance<TrayEntry.Header>().single()
        assertEquals("Main Space", header.title)
        assertTrue(header.clickable)
        assertEquals(TrayAction.OpenActiveServer, header.action)

        // When AI is enabled, Quiet mode / Pause local wakes / Apps / Unpair appear (still no robots list!)
        val onEntries = TrayMenuBuilder.build(
            config = base.copy(aiEnabled = true),
            localServerRunning = false,
            localServerError = null,
            paired = true,
            nowEpochMs = 0L,
            formatClock = { "15:04" },
        )
        val onRows = onEntries.filterIsInstance<TrayEntry.Row>()
        val onLabels = onRows.map { it.label }
        assertTrue(onLabels.contains("Quiet mode"))
        assertTrue(onLabels.contains("Pause local wakes"))
        assertTrue(onLabels.contains("Apps"))
        assertTrue(onLabels.contains("Unpair…"))

        val quietRow = onRows.first { it.label == "Quiet mode" }
        assertEquals(TrayIcon.QUIET, quietRow.icon)
        assertTrue(quietRow.hasSubmenu)
        assertTrue(quietRow.submenu.filterIsInstance<TrayEntry.Row>().any { it.label == "On for 1 hour" })

        val appsRow = onRows.first { it.label == "Apps" }
        assertEquals(TrayIcon.APPS, appsRow.icon)
        assertTrue(appsRow.hasSubmenu)
        assertTrue(appsRow.submenu.isNotEmpty())
    }

    @Test
    fun modulesOfALocalVaultAreOffUntilTurnedOnForThatVault() {
        // The companion-wide ActivityWatch switch of older versions does not turn it on for a vault.
        val old = CoreJson.decodeFromString<CompanionConfig>(
            """{"servers":[{"id":"v","name":"V","kind":"LOCAL","vault_dir":"C:\\\\v"}],"ai_enabled":true,"activity_plugin_enabled":true}""",
        )
        assertFalse(old.servers.single().aiEnabled)
        assertFalse(old.servers.single().activityWatchEnabled)
        assertFalse(old.takesActivity())
        assertTrue(old.aiEnabled, "waking robot apps for a remote server is a setting of its own")

        val on = old.copy(servers = old.servers.map { it.copy(aiEnabled = true, activityWatchEnabled = true) })
        val again = CoreJson.decodeFromString<CompanionConfig>(CoreJson.encodeToString(CompanionConfig.serializer(), on))
        assertEquals(on, again)
        assertTrue(again.takesActivity())
        assertFalse(again.copy(servers = again.servers.map { it.copy(kind = ServerKind.REMOTE) }).takesActivity())
    }

    private fun aiMenu(quiet: QuietConfig, paused: Boolean = false, now: Long = 1_000L): List<TrayEntry> =
        TrayMenuBuilder.build(
            config = CompanionConfig(
                activeServerId = "r",
                servers = listOf(ServerProfile(id = "r", name = "Remote", url = "https://example.com")),
                aiEnabled = true,
                ai = AiIntegrationConfig(quiet = quiet, paused = paused),
            ),
            localServerRunning = false,
            localServerError = null,
            paired = false,
            nowEpochMs = now,
            formatClock = { "15:04" },
        )

    private fun List<TrayEntry>.badge() = filterIsInstance<TrayEntry.Header>().single().badge

    private fun List<TrayEntry>.quietRow() = filterIsInstance<TrayEntry.Row>().first { it.label == "Quiet mode" }

    @Test
    fun timedQuietShowsItsEndAndStopsShowingAsOnWhenItIsOver() {
        val timed = QuietConfig(manualOn = true, manualUntilEpochMs = 5_000L)
        val during = aiMenu(timed)
        assertEquals("On until 15:04", during.quietRow().right)
        assertEquals(TrayBadge.QUIET, during.badge())
        assertTrue(during.quietRow().submenu.filterIsInstance<TrayEntry.Row>().take(4).none { it.checked })

        val after = aiMenu(timed, now = 6_000L)
        assertEquals("Auto", after.quietRow().right)
        assertEquals(TrayBadge.NONE, after.badge())
        assertTrue((after.quietRow().submenu.first() as TrayEntry.Row).checked)
    }

    @Test
    fun pausedBadgeWinsOverQuiet() {
        assertEquals(TrayBadge.PAUSED, aiMenu(QuietConfig(manualOn = true), paused = true).badge())
    }
}
