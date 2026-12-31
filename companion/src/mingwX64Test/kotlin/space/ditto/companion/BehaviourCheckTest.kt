package space.ditto.companion

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.wcstr
import platform.windows.BITMAPINFO
import platform.windows.BITMAPINFOHEADER
import platform.windows.CREATE_ALWAYS
import platform.windows.CloseHandle
import platform.windows.CreateCompatibleBitmap
import platform.windows.CreateCompatibleDC
import platform.windows.CreateDesktopW
import platform.windows.CreateDirectoryW
import platform.windows.CreateFileW
import platform.windows.DIB_RGB_COLORS
import platform.windows.DeleteDC
import platform.windows.DeleteFileW
import platform.windows.DeleteObject
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.GENERIC_ALL
import platform.windows.GENERIC_WRITE
import platform.windows.GetCurrentProcessId
import platform.windows.GetDC
import platform.windows.GetDIBits
import platform.windows.GetFocus
import platform.windows.GetFullPathNameW
import platform.windows.GetLongPathNameW
import platform.windows.GetTempPathW
import platform.windows.GetWindowRect
import platform.windows.HWND
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.IsWindowVisible
import platform.windows.PrintWindow
import platform.windows.RECT
import platform.windows.ReleaseDC
import platform.windows.RemoveDirectoryW
import platform.windows.SelectObject
import platform.windows.SendMessageW
import platform.windows.SetFocus
import platform.windows.SetThreadDesktop
import platform.windows.SetWindowTextW
import platform.windows.Sleep
import platform.windows.UpdateWindow
import platform.windows.VK_BACK
import platform.windows.VK_DOWN
import platform.windows.VK_ESCAPE
import platform.windows.VK_LEFT
import platform.windows.VK_RETURN
import platform.windows.VK_RIGHT
import platform.windows.VK_TAB
import platform.windows.VK_UP
import platform.windows.WCHARVar
import platform.windows.WM_CHAR
import platform.windows.WM_CLOSE
import platform.windows.WM_KEYDOWN
import platform.windows.WM_LBUTTONUP
import platform.windows.WM_MOUSELEAVE
import platform.windows.WM_MOUSEMOVE
import platform.windows.WM_SYSKEYDOWN
import platform.winui.ds_create_shortcut
import space.ditto.companion.wake.AntigravityState
import space.ditto.server.core.deleteFile
import space.ditto.server.core.ensureDir
import space.ditto.server.core.getEnv
import space.ditto.server.core.writeFileBytes
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The windows open on a desktop that is never shown, so that they take no focus from whoever sits at this computer. */
@OptIn(ExperimentalForeignApi::class)
private val ownDesktop by lazy {
    val desktop = checkNotNull(CreateDesktopW("dittospace-companion-test-${GetCurrentProcessId()}", null, null, 0u, GENERIC_ALL.toUInt(), null))
    check(SetThreadDesktop(desktop) != 0) { "The tests can't leave the visible desktop" }
}

/**
 * Live Win32 behaviour-check verification for the Windows companion.
 * Drives the real native windows and child controls through Win32 messages to prove
 * fields, menus and dialogs work at runtime.
 */
@OptIn(ExperimentalForeignApi::class)
class BehaviourCheckTest {
    init { ownDesktop }

    private fun keyDown(hwnd: platform.windows.HWND, vk: Int) {
        SendMessageW(hwnd, WM_KEYDOWN.toUInt(), vk.toULong(), 0)
    }

    private fun sysKeyDown(hwnd: platform.windows.HWND, vk: Int) {
        // Bit 29 (0x20000000) indicates Alt is held.
        SendMessageW(hwnd, WM_SYSKEYDOWN.toUInt(), vk.toULong(), 0x20000000L)
    }

    private fun charKey(hwnd: platform.windows.HWND, ch: Char) {
        SendMessageW(hwnd, WM_CHAR.toUInt(), ch.code.toULong(), 0)
    }

    @Test
    fun line35_confirmDialogEnterRunsMainAndEscapeCancels() {
        var confirmed = 0
        ConfirmDialog.ask(null, "Confirm test", "Proceed?", "Yes", ButtonKind.MAIN) { confirmed++ }
        val h1 = assertNotNull(ConfirmDialog.hwndForTest(), "ConfirmDialog should open")
        keyDown(h1, VK_ESCAPE)
        assertFalse(ConfirmDialog.isOpenForTest(), "Escape cancels ConfirmDialog")
        assertEquals(0, confirmed, "Escape must not invoke main action")

        ConfirmDialog.ask(null, "Confirm test", "Proceed?", "Yes", ButtonKind.MAIN) { confirmed++ }
        val h2 = assertNotNull(ConfirmDialog.hwndForTest(), "ConfirmDialog should reopen")
        SendMessageW(h2, WM_KEYDOWN.toUInt(), VK_RETURN.toULong(), 0x40000000L)
        assertTrue(ConfirmDialog.isOpenForTest(), "An Enter that is still held down must not answer")
        keyDown(h2, VK_RETURN)
        assertFalse(ConfirmDialog.isOpenForTest(), "Enter closes ConfirmDialog after running main action")
        assertEquals(1, confirmed, "Enter must invoke main action")
    }

    @Test
    fun lines1_2_3_35_38_serverEditorFieldsValidationEscapeTabEnter() {
        var saved: ServerProfile? = null
        var cancelled = false
        val init = ServerProfile(
            id = "s1",
            name = "My Vault",
            kind = ServerKind.LOCAL,
            vaultDir = "C:\\",
            port = 18470,
        )
        ServerEditorDialog.open(
            owner = null,
            initial = init,
            isNew = false,
            onCancel = { cancelled = true },
            onSave = { saved = it },
        )
        try {
            val h = assertNotNull(ServerEditorDialog.hwndForTest(), "ServerEditorDialog should open")
            val nameEdit = assertNotNull(ServerEditorDialog.editNameForTest())
            val locEdit = assertNotNull(ServerEditorDialog.editLocationForTest())
            val portEdit = assertNotNull(ServerEditorDialog.editPortForTest())

            // Line 35: first field is focused on open.
            assertEquals(nameEdit, GetFocus(), "First field (name) must be focused on open")

            // Line 2 & 35: Tab cycles inside dialog and wraps back to first field.
            keyDown(nameEdit, VK_TAB)
            assertEquals(locEdit, GetFocus(), "Tab moves from name to location")
            keyDown(locEdit, VK_TAB)
            assertEquals(portEdit, GetFocus(), "Tab moves from location to port")
            keyDown(portEdit, VK_TAB)
            assertEquals(nameEdit, GetFocus(), "Tab wraps from port back to name inside dialog")

            // Line 3: 1st Escape puts old value back and keeps dialog open; 2nd Escape cancels dialog.
            SetWindowTextW(nameEdit, "Temporary Name")
            keyDown(nameEdit, VK_ESCAPE)
            assertTrue(ServerEditorDialog.isOpenForTest(), "First Escape on dirty field must keep dialog open")
            assertEquals("My Vault", ServerEditorDialog.readEditForTest(nameEdit), "First Escape restores old value")
            assertEquals(nameEdit, GetFocus(), "First Escape leaves focus in field")

            // Line 1: refused port stays in field, flagged red with reason.
            SetFocus(portEdit)
            SetWindowTextW(portEdit, "99")
            keyDown(portEdit, VK_RETURN)
            assertTrue(ServerEditorDialog.isOpenForTest(), "Invalid port must keep dialog open")
            assertEquals("99", ServerEditorDialog.readEditForTest(portEdit), "Refused port value stays in field")
            assertEquals("port", ServerEditorDialog.errorFieldForTest(), "Port field must be marked in error")
            assertNotNull(ServerEditorDialog.problemForTest(), "Refused value must display a reason")

            // Escape reverts invalid port, then Enter saves valid form.
            keyDown(portEdit, VK_ESCAPE)
            assertEquals("18470", ServerEditorDialog.readEditForTest(portEdit), "Escape restores original port")
            assertNull(ServerEditorDialog.errorFieldForTest(), "Escape clears error state")

            SetWindowTextW(nameEdit, "Updated Vault")
            SetFocus(nameEdit)
            keyDown(nameEdit, VK_RETURN)
            assertFalse(ServerEditorDialog.isOpenForTest(), "Valid Enter saves and closes dialog")
            assertEquals("Updated Vault", saved?.name)
            assertEquals(18470, saved?.port)
            assertFalse(cancelled)

            // After a switch to the other kind, Escape goes back to that kind's own place.
            ServerEditorDialog.open(null, init, isNew = true, onCancel = {}) {}
            val h3 = assertNotNull(ServerEditorDialog.hwndForTest())
            ServerEditorDialog.switchForTest(ServerKind.REMOTE)
            val url = assertNotNull(ServerEditorDialog.editLocationForTest())
            SetWindowTextW(url, "https://typed")
            keyDown(url, VK_ESCAPE)
            assertEquals("https://", ServerEditorDialog.readEditForTest(url), "Escape must not put a directory in the URL field")
            SendMessageW(h3, WM_CLOSE.toUInt(), 0u, 0)

            // Reopen and verify clean Escape cancels dialog.
            ServerEditorDialog.open(null, init, isNew = false, onCancel = { cancelled = true }) {}
            val name2 = assertNotNull(ServerEditorDialog.editNameForTest())
            keyDown(name2, VK_ESCAPE)
            assertFalse(ServerEditorDialog.isOpenForTest(), "Second/clean Escape cancels dialog")
            assertTrue(cancelled)
        } finally {
            ServerEditorDialog.hwndForTest()?.let { SendMessageW(it, WM_CLOSE.toUInt(), 0u, 0) }
        }
    }

    @Test
    fun line34_trayMenuArrowsFirstLettersSubmenuLeftEscape() {
        var dispatched: TrayAction? = null
        val sub = listOf(
            TrayEntry.Row("Quiet off", action = TrayAction.SetQuietOff),
            TrayEntry.Row("1 hour", action = TrayAction.QuietForHours(1)),
            TrayEntry.Row("2 hours", action = TrayAction.QuietForHours(2)),
        )
        val menu = listOf(
            TrayEntry.Header("Local Vault", "127.0.0.1:18470", TrayDotTone.GREEN, clickable = true, action = TrayAction.OpenActiveServer),
            TrayEntry.Separator,
            TrayEntry.Row("Quiet mode", icon = TrayIcon.QUIET, hasSubmenu = true, submenu = sub),
            TrayEntry.Row("Preferences…", action = TrayAction.OpenPreferences),
            TrayEntry.Separator,
            TrayEntry.Row("Quit", danger = true, action = TrayAction.Quit),
        )
        TrayPopupWindow.show(menu) { dispatched = it }
        try {
            val h = assertNotNull(TrayPopupWindow.mainHwndForTest(), "TrayPopupWindow should open")
            // Down skips separator
            keyDown(h, VK_DOWN)
            assertEquals(0, TrayPopupWindow.hoveredIndexForTest(), "First Down highlights Header (0)")
            keyDown(h, VK_DOWN)
            assertEquals(2, TrayPopupWindow.hoveredIndexForTest(), "Second Down skips Separator (1) -> Quiet mode (2)")

            // Right enters submenu and highlights first entry
            keyDown(h, VK_RIGHT)
            assertEquals(2, TrayPopupWindow.flyParentIndexForTest(), "Right opens submenu for Quiet mode")
            assertEquals(0, TrayPopupWindow.flyHoveredIndexForTest(), "Submenu highlights first row")

            // Down inside submenu
            keyDown(h, VK_DOWN)
            assertEquals(1, TrayPopupWindow.flyHoveredIndexForTest(), "Down moves inside submenu")

            // First letter inside submenu ('2' -> "2 hours")
            charKey(h, '2')
            assertEquals(2, TrayPopupWindow.flyHoveredIndexForTest(), "First-letter jump works in submenu")

            // Left closes submenu back to parent
            keyDown(h, VK_LEFT)
            assertEquals(-1, TrayPopupWindow.flyParentIndexForTest(), "Left closes submenu")
            assertEquals(2, TrayPopupWindow.hoveredIndexForTest(), "Left keeps parent row highlighted")

            // First letter in main menu ('p' -> "Preferences…")
            charKey(h, 'p')
            assertEquals(3, TrayPopupWindow.hoveredIndexForTest(), "First-letter 'p' jumps to Preferences")

            // Up moves back to Quiet mode; Right opens submenu; Escape closes submenu first, 2nd Escape closes popup
            keyDown(h, VK_UP)
            assertEquals(2, TrayPopupWindow.hoveredIndexForTest())
            keyDown(h, VK_RIGHT)
            assertEquals(2, TrayPopupWindow.flyParentIndexForTest())
            keyDown(h, VK_ESCAPE)
            assertEquals(-1, TrayPopupWindow.flyParentIndexForTest(), "1st Escape closes submenu only")
            assertTrue(TrayPopupWindow.isVisible(), "Popup stays open after closing submenu")
            keyDown(h, VK_ESCAPE)
            assertFalse(TrayPopupWindow.isVisible(), "2nd Escape closes tray popup")
            assertNull(dispatched)

            // Reopen, jump with 'q' to Quiet mode, 'q' again cycles to Quit, Enter dispatches Quit
            TrayPopupWindow.show(menu) { dispatched = it }
            charKey(h, 'q')
            assertEquals(2, TrayPopupWindow.hoveredIndexForTest())
            charKey(h, 'q')
            assertEquals(5, TrayPopupWindow.hoveredIndexForTest())
            keyDown(h, VK_RETURN)
            assertEquals(TrayAction.Quit, dispatched, "Enter activates highlighted menu item")
            assertFalse(TrayPopupWindow.isVisible())
        } finally {
            TrayPopupWindow.hide()
        }
    }

    @Test
    fun lines38_39_fileDialogBackBackspaceEnterAltLeftEscapeAndTooltips() {
        val startRoot = "C:\\Windows"
        val subTarget = "C:\\Windows\\System32"
        var picked: String? = null
        DirectoryPickerDialog.open(null, startRoot) { picked = it }
        try {
            val h = assertNotNull(DirectoryPickerDialog.hwndForTest(), "DirectoryPickerDialog should open")
            DirectoryPickerDialog.refreshHitsForTest()

            // Line 38: Every toolbar icon button has a tooltip (including disabled ones explaining why).
            assertEquals("No previous directory", DirectoryPickerDialog.hitTipForTest("fp:back"))
            assertEquals("No next directory", DirectoryPickerDialog.hitTipForTest("fp:fwd"))
            assertEquals("Up (Backspace)", DirectoryPickerDialog.hitTipForTest("fp:up"))
            assertEquals("New directory", DirectoryPickerDialog.hitTipForTest("fp:newdir"))
            assertEquals("Show hidden files", DirectoryPickerDialog.hitTipForTest("fp:hidden"))
            assertEquals("Refresh", DirectoryPickerDialog.hitTipForTest("fp:refresh"))

            // Navigate into a subdirectory so Back is enabled, then focus an edit control before clicking Back
            DirectoryPickerDialog.navigateForTest(subTarget)
            assertEquals(subTarget, DirectoryPickerDialog.currentDirForTest())
            DirectoryPickerDialog.refreshHitsForTest()
            assertEquals("Back", DirectoryPickerDialog.hitTipForTest("fp:back"))

            // Focus path edit, then press toolbar Back button (reproduces Line 39's focus trap!)
            val pathEdit = assertNotNull(DirectoryPickerDialog.editPathForTest())
            SetFocus(pathEdit)
            assertTrue(DirectoryPickerDialog.clickHitForTest("fp:back"), "Back toolbar button should be clickable")
            assertEquals(startRoot, DirectoryPickerDialog.currentDirForTest(), "Back returns to C:\\Windows")

            // Line 39 step 2: Backspace goes up to C:\ immediately after clicking Back!
            keyDown(h, VK_BACK)
            assertEquals("C:\\", DirectoryPickerDialog.currentDirForTest(), "Backspace goes up to C:\\")

            // Line 39 step 3: choose a directory (e.g. Windows) and press Enter to enter it
            val windowsDir = DirectoryPickerDialog.visibleDirPathsForTest()
                .firstOrNull { it.equals(startRoot, ignoreCase = true) }
            assertNotNull(windowsDir, "C:\\Windows should be listed under C:\\")
            DirectoryPickerDialog.selectForTest(windowsDir)
            keyDown(h, VK_RETURN)
            assertEquals(startRoot, DirectoryPickerDialog.currentDirForTest(), "Enter opens chosen directory")

            // Line 39 step 4: Alt+Left goes back (even if an EDIT has focus!)
            SetFocus(pathEdit)
            sysKeyDown(pathEdit, VK_LEFT)
            assertEquals("C:\\", DirectoryPickerDialog.currentDirForTest(), "Alt+Left goes back from path edit")

            // Line 39 step 5: Escape clears dirty field -> leaves field -> clears selection -> closes dialog
            SetFocus(pathEdit)
            SetWindowTextW(pathEdit, "C:\\NotRealPath")
            keyDown(pathEdit, VK_ESCAPE)
            assertTrue(DirectoryPickerDialog.isOpenForTest(), "1st Escape reverts dirty path")
            keyDown(pathEdit, VK_ESCAPE)
            assertTrue(DirectoryPickerDialog.isOpenForTest(), "2nd Escape leaves path edit to dialog")
            assertEquals(h, GetFocus(), "2nd Escape focuses dialog list")
            DirectoryPickerDialog.selectForTest(windowsDir)
            keyDown(h, VK_ESCAPE)
            assertFalse(DirectoryPickerDialog.isOpenForTest(), "Escape cancels at once with the files focused, also with one chosen")
            assertNull(picked)
        } finally {
            DirectoryPickerDialog.hwndForTest()?.let { SendMessageW(it, WM_CLOSE.toUInt(), 0u, 0) }
        }
    }

    /** With no servers the list is short, so that a switch below it stays uncovered. With two it covers both switches. */
    @Test
    fun openServerListKeepsPressesAndHoverFromEverythingBesideIt() {
        val servers = listOf(
            ServerProfile(id = "team", name = "Team space", url = "https://space.example.com"),
            ServerProfile(id = "vault", name = "Local Vault", kind = ServerKind.LOCAL, vaultDir = "C:\\vault"),
        )
        val checked = mutableSetOf<String>()
        for (cfg in listOf(CompanionConfig(), CompanionConfig(activeServerId = "team", servers = servers))) {
            var actions = 0
            val cb = object : PreferencesCallbacks {
                override fun currentConfig() = cfg
                override fun updateConfig(transform: (CompanionConfig) -> CompanionConfig) { actions++ }
                override fun isLocalRunning() = false
                override fun localError(): String? = null
                override fun isPaired() = false
                override fun openActiveServer() { actions++ }
                override fun openServer(server: ServerProfile) { actions++ }
                override fun openLogsDir() { actions++ }
                override fun unpair() { actions++ }
                override fun antigravityState() = AntigravityState.READY
                override fun checkAntigravity() { actions++ }
                override fun setUpAntigravity() { actions++ }
                override fun openAntigravityDownload() { actions++ }
            }
            PreferencesWindow.show(cb)
            try {
                val h = assertNotNull(PreferencesWindow.hwndForTest(), "Preferences should open")
                fun send(msg: Int, hit: RectHit) {
                    val x = (hit.left + hit.right) / 2
                    val y = (hit.top + hit.bottom) / 2
                    SendMessageW(h, msg.toUInt(), 0u, ((y shl 16) or x).toLong())
                }
                val closed = PreferencesWindow.hitsForTest()
                val picker = closed.single { it.id == "general:active_dd" }

                send(WM_LBUTTONUP, picker)
                assertTrue(PreferencesWindow.isServerListOpenForTest(), "A press on the picker opens its list")
                val list = PreferencesWindow.hitsForTest().single { it.id == "general:dd" }
                send(WM_LBUTTONUP, picker)
                assertFalse(PreferencesWindow.isServerListOpenForTest(), "A second press on the picker closes it")

                val beside = closed.filter { it.id != picker.id && !list.contains((it.left + it.right) / 2, (it.top + it.bottom) / 2) }
                for (hit in beside) {
                    PreferencesWindow.hitsForTest()
                    send(WM_MOUSEMOVE, hit)
                    assertEquals(hit.id, PreferencesWindow.hoveredIdForTest(), "${hit.id} lights up while the list is closed")

                    send(WM_LBUTTONUP, picker)
                    PreferencesWindow.hitsForTest()
                    send(WM_MOUSEMOVE, hit)
                    assertNull(PreferencesWindow.hoveredIdForTest(), "${hit.id} must not light up beside the open list")
                    send(WM_LBUTTONUP, hit)
                    assertFalse(PreferencesWindow.isServerListOpenForTest(), "A press on ${hit.id} closes the list")
                    assertEquals(0, actions, "A press on ${hit.id} must do nothing else")
                    assertEquals(PrefsPage.GENERAL, PreferencesWindow.pageForTest(), "A press on ${hit.id} must not change the page")
                    checked += hit.id
                }

                // A row lights up under the pointer, and goes dark when the pointer moves off the rows or out of the window.
                for (leave in listOf<() -> Unit>({ send(WM_MOUSEMOVE, picker) }, { SendMessageW(h, WM_MOUSELEAVE.toUInt(), 0u, 0) })) {
                    PreferencesWindow.hitsForTest()
                    send(WM_LBUTTONUP, picker)
                    send(WM_MOUSEMOVE, PreferencesWindow.hitsForTest().last { it.id.startsWith("general:dd_opt:") })
                    assertEquals(cfg.servers.size, PreferencesWindow.litOptionForTest(), "The row under the pointer lights up")
                    leave()
                    assertEquals(-1, PreferencesWindow.litOptionForTest(), "No row stays lit after the pointer left it")
                    send(WM_LBUTTONUP, picker)
                }

                // The list's own rows still work.
                PreferencesWindow.hitsForTest()
                send(WM_LBUTTONUP, picker)
                send(WM_LBUTTONUP, PreferencesWindow.hitsForTest().first { it.id.startsWith("general:dd_opt:") })
                assertFalse(PreferencesWindow.isServerListOpenForTest(), "A choice closes the list")
                assertEquals(1, actions, "A choice is saved once")
            } finally {
                PreferencesWindow.close()
            }
        }
        val expected = setOf("general:tray_servers", "general:manage_servers", "general:open_logs", "rail:servers")
        assertEquals(emptySet(), expected - checked, "These were never beside the open list")
    }

    /** Writes a picture of the real window, its fields and its title bar when `DS_PREVIEW_DIR` is set. */
    private fun picture(h: HWND, name: String): Unit = memScoped {
        val dir = getEnv("DS_PREVIEW_DIR")?.takeIf { it.isNotBlank() } ?: return
        UpdateWindow(h)
        Sleep(200u) // until Windows has put the new content on the window
        val rc = alloc<RECT>()
        GetWindowRect(h, rc.ptr)
        val w = rc.right - rc.left
        val height = rc.bottom - rc.top
        val screen = GetDC(null)
        val dc = CreateCompatibleDC(screen)
        val bmp = CreateCompatibleBitmap(screen, w, height)
        val old = SelectObject(dc, bmp)
        PrintWindow(h, dc, 2u) // PW_RENDERFULLCONTENT
        SelectObject(dc, old)
        val info = alloc<BITMAPINFO>()
        info.bmiHeader.biSize = sizeOf<BITMAPINFOHEADER>().toUInt()
        info.bmiHeader.biWidth = w
        info.bmiHeader.biHeight = -height
        info.bmiHeader.biPlanes = 1u
        info.bmiHeader.biBitCount = 32u
        val pixels = IntArray(w * height)
        pixels.usePinned { GetDIBits(dc, bmp, 0u, height.toUInt(), it.addressOf(0), info.ptr, DIB_RGB_COLORS.toUInt()) }
        DeleteObject(bmp)
        DeleteDC(dc)
        ReleaseDC(null, screen)
        ensureDir(dir)
        writeFileBytes("$dir\\$name.bmp", bmpFile(pixels, w, height))
    }

    @Test
    fun directoryPickerHasTheSizesOfTheDesign() {
        val root = "build/tmp/ds-picker-${GetCurrentProcessId()}"
        val names = listOf("archive", "notes", "recipes")
        val long = "a file with a very long name ".repeat(5).trim() + ".txt"
        ensureDir(root)
        names.forEach { ensureDir("$root/$it") }
        writeFileBytes("$root/readme.md", ByteArray(2000))
        writeFileBytes("$root/$long", ByteArray(10))
        val full = memScoped {
            val buf = allocArray<WCHARVar>(1024)
            GetFullPathNameW(root, 1024u, buf, null)
            buf.toKString()
        }
        DirectoryPickerDialog.open(null, full) {}
        try {
            val h = assertNotNull(DirectoryPickerDialog.hwndForTest())
            DirectoryPickerDialog.selectForTest("$full\\notes")
            DirectoryPickerDialog.refreshHitsForTest()
            picture(h, "window-picker")
            val scale = WindowsPlatform.getWindowDpi(h) / 96f
            val hits = DirectoryPickerDialog.hitsForTest()
            fun height(id: String) = hits.single { it.id == id }.let { it.bottom - it.top }
            for (id in listOf("fp:back", "fp:newdir", "fp:cancel", "fp:choose")) assertEquals((40 * scale).roundToInt(), height(id), id)
            assertEquals((32 * scale).roundToInt(), height("fp:row:0"), "A row is 32 high")
            assertEquals((34 * scale).roundToInt(), hits.single { it.id == "fp:row:1" }.top - hits.single { it.id == "fp:row:0" }.top, "Rows are 2 apart")
            val cut = hits.single { it.tip == long }
            assertNull(cut.onClick, "A file can't be chosen")
        } finally {
            DirectoryPickerDialog.hwndForTest()?.let { SendMessageW(it, WM_CLOSE.toUInt(), 0u, 0) }
            deleteFile("$root/readme.md")
            deleteFile("$root/$long")
            names.forEach { RemoveDirectoryW("$root/$it") }
            RemoveDirectoryW(root)
        }
    }

    @Test
    fun firstRunWaitsForTheVaultAndShowsWhyItDidNotStart() {
        val vault = ServerProfile(id = "", name = "Local Vault", kind = ServerKind.LOCAL, vaultDir = "C:\\vault", port = 18470)
        val saved = mutableListOf<ServerProfile>()
        var cancelled = false
        ServerEditorDialog.open(null, vault, isNew = true, firstRun = true, onCancel = { cancelled = true }) { saved += it }
        try {
            val h = assertNotNull(ServerEditorDialog.hwndForTest())
            val name = assertNotNull(ServerEditorDialog.editNameForTest())
            picture(h, "window-first-run")
            keyDown(name, VK_RETURN)
            assertEquals(listOf(true to false), saved.map { it.mcpEnabled to it.aiEnabled }, "MCP is on and AI management off at first")
            assertTrue(ServerEditorDialog.isOpenForTest(), "The window waits for the server")
            assertEquals(0, IsWindowVisible(name), "The fields give way to the spinner")
            picture(h, "window-first-run-waiting")
            keyDown(h, VK_RETURN)
            assertEquals(1, saved.size, "Enter does nothing while it waits")

            ServerEditorDialog.startFailed("No answer on port 18470. Try another port.")
            assertTrue(IsWindowVisible(name) != 0, "The fields are back")
            picture(h, "window-first-run-failed")
            keyDown(name, VK_RETURN)
            assertEquals(2, saved.size)
            ServerEditorDialog.finish()
            assertFalse(ServerEditorDialog.isOpenForTest(), "The window closes when the server answers")
            assertFalse(cancelled)
        } finally {
            ServerEditorDialog.hwndForTest()?.let { SendMessageW(it, WM_CLOSE.toUInt(), 0u, 0) }
        }
    }

    @Test
    fun directoryPickerShortcutsToDirFileAndMissingTarget() {
        val tempBase = memScoped {
            val buf = allocArray<WCHARVar>(512)
            GetTempPathW(512u, buf)
            // The temporary directory can have a short name (RUNNER~1), and a shortcut always gives the long one.
            val long = allocArray<WCHARVar>(512)
            val n = GetLongPathNameW(buf.toKString(), long, 512u)
            DirectoryPickerModel.normalizeDir((if (n in 1u..511u) long else buf).toKString())
        }
        val root = DirectoryPickerModel.joinPath(tempBase, "ds-lnk-test-${GetCurrentProcessId()}")
        val browseDir = DirectoryPickerModel.joinPath(root, "browse")
        val realSubDir = DirectoryPickerModel.joinPath(browseDir, "alpha")
        val targetDir = DirectoryPickerModel.joinPath(root, "real-target-dir")
        val targetFile = DirectoryPickerModel.joinPath(root, "real-target-file.txt")
        val deletedDir = DirectoryPickerModel.joinPath(root, "deleted-target-dir")
        val dirLnk = DirectoryPickerModel.joinPath(browseDir, "beta-dir.lnk")
        val fileLnk = DirectoryPickerModel.joinPath(browseDir, "gamma-file.lnk")
        val goneLnk = DirectoryPickerModel.joinPath(browseDir, "delta-gone.lnk")
        val deletedFile = DirectoryPickerModel.joinPath(root, "deleted-target-file.txt")
        val goneFileLnk = DirectoryPickerModel.joinPath(browseDir, "epsilon-gone-file.lnk")
        val shareDir = "\\\\127.0.0.1\\ds-no-such-share\\dir"
        val shareLnk = DirectoryPickerModel.joinPath(browseDir, "zeta-share.lnk")

        fun createEmptyFile(path: String) {
            val fh = CreateFileW(path, GENERIC_WRITE.toUInt(), 0u, null, CREATE_ALWAYS.toUInt(), FILE_ATTRIBUTE_NORMAL.toUInt(), null)
            assertTrue(fh != INVALID_HANDLE_VALUE, "Should create test file $path")
            CloseHandle(fh)
        }

        fun makeShortcut(lnk: String, target: String) {
            val ok = memScoped { ds_create_shortcut(lnk.wcstr.ptr, target.wcstr.ptr) }
            assertEquals(1, ok, "Should create .lnk $lnk -> $target")
        }

        CreateDirectoryW(root, null)
        CreateDirectoryW(browseDir, null)
        CreateDirectoryW(realSubDir, null)
        CreateDirectoryW(targetDir, null)
        CreateDirectoryW(deletedDir, null)
        createEmptyFile(targetFile)
        createEmptyFile(deletedFile)

        makeShortcut(dirLnk, targetDir)
        makeShortcut(fileLnk, targetFile)
        makeShortcut(goneLnk, deletedDir)
        makeShortcut(goneFileLnk, deletedFile)
        makeShortcut(shareLnk, shareDir)
        assertTrue(DeleteFileW(deletedFile) != 0, "Should delete target file")
        // Remove the target directory so delta-gone.lnk points to a target that is gone.
        assertTrue(RemoveDirectoryW(deletedDir) != 0, "Should delete target directory to create broken shortcut")

        try {
            // Direct resolver checks
            assertEquals(ShortcutTarget.Directory(targetDir), DirectoryPickerDialog.resolveShortcut(dirLnk))
            assertEquals(ShortcutTarget.File(targetFile), DirectoryPickerDialog.resolveShortcut(fileLnk))
            assertEquals(ShortcutTarget.Missing(deletedDir), DirectoryPickerDialog.resolveShortcut(goneLnk))
            assertEquals(ShortcutTarget.File(deletedFile), DirectoryPickerDialog.resolveShortcut(goneFileLnk))
            // Listing a directory doesn't wait for the network; opening the shortcut does.
            assertEquals(ShortcutTarget.Directory(shareDir), DirectoryPickerDialog.resolveShortcut(shareLnk, askNetwork = false))
            assertEquals(ShortcutTarget.Missing(shareDir), DirectoryPickerDialog.resolveShortcut(shareLnk))

            var picked: String? = null
            DirectoryPickerDialog.open(null, browseDir) { picked = it }
            val h = assertNotNull(DirectoryPickerDialog.hwndForTest(), "DirectoryPickerDialog should open")
            DirectoryPickerDialog.refreshHitsForTest()

            val entries = DirectoryPickerDialog.visibleEntriesForTest()
            val dirEntries = entries.filter { it.isDir }
            // Shortcut to directory and broken shortcut stand with directories (display name without .lnk);
            // shortcut to file does NOT show at all.
            assertEquals(listOf("alpha", "beta-dir", "delta-gone", "zeta-share"), dirEntries.map { it.name })
            assertTrue(entries.none { it.name.contains("gamma-file", ignoreCase = true) || it.fullPath.equals(fileLnk, ignoreCase = true) }, "Shortcut to file must not show")

            // 1. Opening a shortcut whose target is gone reports an error and stays in browseDir.
            DirectoryPickerDialog.selectForTest(goneLnk)
            keyDown(h, VK_RETURN)
            assertEquals(browseDir, DirectoryPickerDialog.currentDirForTest(), "Opening broken shortcut must keep picker in current dir")
            val openErr = assertNotNull(DirectoryPickerDialog.errorTextForTest(), "Opening broken shortcut must show error")
            assertTrue(openErr.contains("Shortcut target", ignoreCase = true), "Error should mention shortcut target, got: $openErr")
            assertTrue(DirectoryPickerDialog.isOpenForTest(), "Dialog must remain open when broken shortcut is opened")

            // Choosing a broken shortcut also reports an error and does not close/pick.
            DirectoryPickerDialog.selectForTest(goneLnk)
            assertTrue(DirectoryPickerDialog.clickHitForTest("fp:choose"))
            assertTrue(DirectoryPickerDialog.isOpenForTest(), "Choosing broken shortcut must keep dialog open")
            assertNull(picked, "Choosing broken shortcut must not return a path")
            assertNotNull(DirectoryPickerDialog.errorTextForTest())

            // 2. Opening a shortcut to a directory navigates into the target directory (not the .lnk path).
            DirectoryPickerDialog.selectForTest(dirLnk)
            keyDown(h, VK_RETURN)
            assertEquals(targetDir, DirectoryPickerDialog.currentDirForTest(), "Opening directory shortcut must navigate to target directory")
            assertNull(DirectoryPickerDialog.errorTextForTest(), "Navigating to valid shortcut clears error")

            // Back returns to browseDir, then selecting the directory shortcut and clicking Choose directory returns targetDir.
            DirectoryPickerDialog.refreshHitsForTest()
            assertTrue(DirectoryPickerDialog.clickHitForTest("fp:back"))
            assertEquals(browseDir, DirectoryPickerDialog.currentDirForTest())
            DirectoryPickerDialog.selectForTest(dirLnk)
            DirectoryPickerDialog.refreshHitsForTest()
            assertTrue(DirectoryPickerDialog.clickHitForTest("fp:choose"))
            assertFalse(DirectoryPickerDialog.isOpenForTest(), "Choosing valid directory shortcut closes dialog")
            assertEquals(targetDir, picked, "Choosing directory shortcut must return target directory, not .lnk path")
        } finally {
            DirectoryPickerDialog.hwndForTest()?.let { SendMessageW(it, WM_CLOSE.toUInt(), 0u, 0) }
            DeleteFileW(dirLnk)
            DeleteFileW(fileLnk)
            DeleteFileW(goneLnk)
            DeleteFileW(goneFileLnk)
            DeleteFileW(shareLnk)
            DeleteFileW(targetFile)
            RemoveDirectoryW(realSubDir)
            RemoveDirectoryW(browseDir)
            RemoveDirectoryW(targetDir)
            RemoveDirectoryW(deletedDir)
            RemoveDirectoryW(root)
        }
    }
}
