package space.ditto.companion

import space.ditto.server.core.CoreJson
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.deleteFile
import space.ditto.server.core.ensureDir
import space.ditto.server.core.writeFileBytes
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
        assertFalse(offLabels.contains("No active server"), "server switcher in tray must default to OFF")
        assertFalse(offLabels.contains("Main Space"))

        val withServersEntries = TrayMenuBuilder.build(
            config = base.copy(showServersInTray = true),
            localServerRunning = false,
            localServerError = null,
            paired = true,
            nowEpochMs = 0L,
            formatClock = { "15:04" },
        )
        val withServersLabels = withServersEntries.filterIsInstance<TrayEntry.Row>().map { it.label }
        assertTrue(withServersLabels.contains("No active server"))
        assertTrue(withServersLabels.contains("Main Space"))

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
        assertTrue(appsRow.hasSubmenu)
        assertTrue(appsRow.submenu.isNotEmpty())
    }

    @Test
    fun serversSavedBeforeMcpHadItsOwnSwitchKeepWhatTheyHad() {
        val path = "build/tmp/companion-mcp-test-${currentEpochMillis()}.json"
        ensureDir("build/tmp")
        fun load(servers: String) = CompanionConfigStore.run {
            writeFileBytes(path, """{"servers":[$servers]}""".encodeToByteArray())
            load(jsonPath = path, legacyYamlPath = "$path.missing").servers
        }
        val old = load("""{"id":"a","name":"A","kind":"LOCAL"},{"id":"b","name":"B","kind":"LOCAL","ai_enabled":true}""")
        assertEquals(listOf(false, true), old.map { it.mcpEnabled })
        assertEquals(listOf(false, true), old.map { it.aiEnabled })

        // Saved with the switch, or made now: what it says, and on.
        assertEquals(listOf(true), load("""{"id":"a","name":"A","kind":"LOCAL","mcp_enabled":true}""").map { it.mcpEnabled })
        assertTrue(CompanionConfigStore.save(CompanionConfig(servers = old), path))
        assertEquals(old, CompanionConfigStore.load(jsonPath = path, legacyYamlPath = "$path.missing").servers)
        assertTrue(ServerProfile(id = "new", name = "New", kind = ServerKind.LOCAL).mcpEnabled)
        deleteFile(path)
    }

    @Test
    fun modulesOfALocalVaultDefaultToMcpOnAndAiOff() {
        // The companion-wide ActivityWatch switch of older versions does not turn it on for a vault.
        // Local vaults default to MCP on and AI management modules off (DS-70).
        val old = CoreJson.decodeFromString<CompanionConfig>(
            """{"servers":[{"id":"v","name":"V","kind":"LOCAL","vault_dir":"C:\\\\v"}],"ai_enabled":true,"activity_plugin_enabled":true}""",
        )
        assertTrue(old.servers.single().mcpEnabled, "MCP must default to ON for local vaults")
        assertFalse(old.servers.single().aiEnabled, "AI management modules must default to OFF for local vaults")
        assertFalse(old.servers.single().activityWatchEnabled)
        assertFalse(old.takesActivity())
        assertTrue(old.aiEnabled, "waking robot apps for a remote server is a setting of its own")

        val custom = old.copy(servers = old.servers.map { it.copy(mcpEnabled = false, aiEnabled = true, activityWatchEnabled = true) })
        val again = CoreJson.decodeFromString<CompanionConfig>(CoreJson.encodeToString(CompanionConfig.serializer(), custom))
        assertEquals(custom, again)
        assertFalse(again.servers.single().mcpEnabled)
        assertTrue(again.servers.single().aiEnabled)
        assertTrue(again.takesActivity())
        assertFalse(again.copy(servers = again.servers.map { it.copy(kind = ServerKind.REMOTE) }).takesActivity())
    }

    private fun aiConfig(quiet: QuietConfig, paused: Boolean = false) = CompanionConfig(
        activeServerId = "r",
        servers = listOf(ServerProfile(id = "r", name = "Remote", url = "https://example.com")),
        aiEnabled = true,
        ai = AiIntegrationConfig(quiet = quiet, paused = paused),
    )

    private fun aiMenu(quiet: QuietConfig, now: Long = 1_000L): List<TrayEntry> =
        TrayMenuBuilder.build(
            config = aiConfig(quiet),
            localServerRunning = false,
            localServerError = null,
            paired = false,
            nowEpochMs = now,
            formatClock = { "15:04" },
        )

    private fun badge(quiet: QuietConfig, paused: Boolean = false, now: Long = 1_000L) = TrayMenuBuilder.badge(aiConfig(quiet, paused), null, now)

    private fun List<TrayEntry>.quietRow() = filterIsInstance<TrayEntry.Row>().first { it.label == "Quiet mode" }

    @Test
    fun timedQuietShowsItsEndAndStopsShowingAsOnWhenItIsOver() {
        val timed = QuietConfig(manualOn = true, manualUntilEpochMs = 5_000L)
        val during = aiMenu(timed)
        assertEquals("On until 15:04", during.quietRow().right)
        assertEquals(TrayBadge.QUIET, badge(timed))
        assertTrue(during.quietRow().submenu.filterIsInstance<TrayEntry.Row>().take(4).none { it.checked })

        val after = aiMenu(timed, now = 6_000L)
        assertEquals("Auto", after.quietRow().right)
        assertEquals(TrayBadge.NONE, badge(timed, now = 6_000L))
        assertTrue((after.quietRow().submenu.first() as TrayEntry.Row).checked)
    }

    @Test
    fun theIconTellsOffFromAProblem() {
        val vault = ServerProfile(id = "v", name = "Vault", kind = ServerKind.LOCAL)
        assertEquals(TrayBadge.OFFLINE, TrayMenuBuilder.badge(CompanionConfig(servers = listOf(vault)), null, 0L))
        val on = CompanionConfig(activeServerId = "v", servers = listOf(vault))
        assertEquals(TrayBadge.NONE, TrayMenuBuilder.badge(on, null, 0L))
        assertEquals(TrayBadge.PROBLEM, TrayMenuBuilder.badge(on, "port in use", 0L))
    }

    @Test
    fun pausedBadgeWinsOverQuiet() {
        assertEquals(TrayBadge.PAUSED, badge(QuietConfig(manualOn = true), paused = true))
    }
}
