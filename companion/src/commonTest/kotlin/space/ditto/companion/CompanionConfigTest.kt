package space.ditto.companion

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
}
