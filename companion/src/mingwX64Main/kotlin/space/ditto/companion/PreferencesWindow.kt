package space.ditto.companion

import kotlin.math.roundToInt
import kotlinx.cinterop.alloc
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeNullPtr
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.wcstr
import platform.windows.COLORREF
import platform.windows.CreateWindowExW
import platform.windows.DefWindowProcW
import platform.windows.DestroyWindow
import platform.windows.DT_CENTER
import platform.windows.DT_LEFT
import platform.windows.DT_NOPREFIX
import platform.windows.DT_WORDBREAK
import platform.windows.GetCursorPos
import platform.windows.GetModuleHandleW
import platform.windows.HFONT
import platform.windows.HICON
import platform.windows.HWND
import platform.windows.ICON_BIG
import platform.windows.ICON_SMALL
import platform.windows.IDC_ARROW
import platform.windows.IDC_HAND
import platform.windows.InvalidateRect
import platform.windows.IsWindowVisible
import platform.windows.KillTimer
import platform.windows.LoadCursorW
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.MINMAXINFO
import platform.windows.POINT
import platform.windows.RECT
import platform.windows.RegisterClassExW
import platform.windows.SendMessageW
import platform.windows.SetCursor
import platform.windows.SetForegroundWindow
import platform.windows.SetTimer
import platform.windows.SetWindowPos
import platform.windows.ShowWindow
import platform.windows.SW_HIDE
import platform.windows.SW_RESTORE
import platform.windows.SW_SHOW
import platform.windows.SWP_NOACTIVATE
import platform.windows.SWP_NOZORDER
import platform.windows.TME_LEAVE
import platform.windows.TrackMouseEvent
import platform.windows.TRACKMOUSEEVENT
import platform.windows.UINT
import platform.windows.VK_DOWN
import platform.windows.VK_END
import platform.windows.VK_ESCAPE
import platform.windows.VK_HOME
import platform.windows.VK_LEFT
import platform.windows.VK_RETURN
import platform.windows.VK_SPACE
import platform.windows.VK_UP
import platform.windows.WM_CHAR
import platform.windows.WM_CLOSE
import platform.windows.WM_DPICHANGED
import platform.windows.WM_ERASEBKGND
import platform.windows.WM_GETMINMAXINFO
import platform.windows.WM_KEYDOWN
import platform.windows.WM_LBUTTONUP
import platform.windows.WM_MOUSELEAVE
import platform.windows.WM_MOUSEMOVE
import platform.windows.WM_PAINT
import platform.windows.WM_SETICON
import platform.windows.WM_SIZE
import platform.windows.WM_TIMER
import platform.windows.WNDCLASSEXW
import platform.windows.WPARAM
import platform.windows.WS_CLIPCHILDREN
import platform.windows.WS_OVERLAPPEDWINDOW
import space.ditto.companion.wake.AntigravitySetup
import space.ditto.companion.wake.AntigravityState

enum class PrefsPage(val id: String, val title: String) {
    GENERAL("general", "General"),
    SERVERS("servers", "Servers"),
    AI("ai", "AI Integration"),
}

interface PreferencesCallbacks {
    fun currentConfig(): CompanionConfig
    fun updateConfig(transform: (CompanionConfig) -> CompanionConfig)
    fun isLocalRunning(): Boolean
    fun localError(): String?
    fun isPaired(): Boolean
    fun openActiveServer()
    fun openServer(server: ServerProfile)
    fun openLogsDir()
    fun unpair()

    /** Whether Google's program is ready. The first call starts looking. */
    fun antigravityState(): AntigravityState
    fun checkAntigravity()
    fun setUpAntigravity()
    fun openAntigravityDownload()
}

/**
 * The companion's settings: a list of pages at the left, and the settings of one page beside it. Each setting has its
 * name in one column and its control right behind it; the explanation shows while the pointer rests on the name.
 */
@OptIn(ExperimentalForeignApi::class)
object PreferencesWindow {
    private const val CLASS_NAME = "DittoSpacePreferencesWindow"
    private const val WIN_W_DP = 1000
    private const val WIN_H_DP = 620
    private const val RAIL_W_DP = 220
    private const val PAD_DP = 28
    private const val COLUMN_W_DP = 640
    private const val NAME_W_DP = 212
    private const val PICKER_W_DP = 280
    private const val ROW_DP = 36
    private const val CONTROL_DP = 32
    private const val TIP_TIMER: ULong = 1u
    private const val TIP_DELAY_MS = 400u

    private var classRegistered = false
    private var hwnd: HWND? = null
    private var callbacks: PreferencesCallbacks? = null
    private var currentPage: PrefsPage = PrefsPage.GENERAL
    private var activeDropdownOpen: Boolean = false
    private var dropdownHighlight: Int = -1
    private var hits: List<RectHit> = emptyList()
    private var hoveredId: String? = null
    private var trackingMouse = false
    private var tipId: String? = null
    private var tipX = 0

    fun show(cb: PreferencesCallbacks, page: PrefsPage = PrefsPage.GENERAL, appIcon: HICON? = null) {
        memScoped {
            callbacks = cb
            currentPage = page
            activeDropdownOpen = false
            ensureWindow(appIcon)
            val h = hwnd ?: return
            ShowWindow(h, SW_RESTORE)
            ShowWindow(h, SW_SHOW)
            SetForegroundWindow(h)
            InvalidateRect(h, null, 0)
        }
    }

    /** This window while it is on screen, to put a dialog over it. */
    fun visibleHwnd(): HWND? = hwnd?.takeIf { IsWindowVisible(it) != 0 }

    fun refresh() {
        hwnd?.let { InvalidateRect(it, null, 0) }
    }

    fun close() {
        hwnd?.let { DestroyWindow(it) }
        hwnd = null
    }

    internal fun hwndForTest(): HWND? = hwnd
    internal fun pageForTest(): PrefsPage = currentPage
    internal fun hoveredIdForTest(): String? = hoveredId
    internal fun litOptionForTest(): Int = dropdownHighlight
    internal fun isServerListOpenForTest(): Boolean = activeDropdownOpen

    /** What can be pointed at now, drawn afresh. */
    internal fun hitsForTest(): List<RectHit> {
        hwnd?.let { paint(it) }
        return hits
    }

    private fun ensureWindow(appIcon: HICON?) {
        memScoped {
            if (hwnd != null) return
            val hInst = GetModuleHandleW(null)
            if (!classRegistered) {
                val wc = alloc<WNDCLASSEXW>()
                wc.cbSize = sizeOf<WNDCLASSEXW>().toUInt()
                wc.lpfnWndProc = staticCFunction(::prefsWndProc)
                wc.hInstance = hInst
                wc.lpszClassName = CLASS_NAME.wcstr.ptr
                wc.hCursor = LoadCursorW(null, IDC_ARROW)
                wc.hIcon = appIcon
                wc.hIconSm = appIcon
                RegisterClassExW(wc.ptr)
                classRegistered = true
            }
            val pt = alloc<POINT>()
            GetCursorPos(pt.ptr)
            val dpi = WindowsPlatform.getPointDpi(pt.x, pt.y)
            val wa = WindowsPlatform.getMonitorWorkArea(pt.x, pt.y)
            val winW = (WIN_W_DP * dpi / 96f).roundToInt()
            val winH = (WIN_H_DP * dpi / 96f).roundToInt()
            val x = wa.left + maxOf(24, (wa.right - wa.left - winW) / 2)
            val y = wa.top + maxOf(24, (wa.bottom - wa.top - winH) / 2)
            val created = CreateWindowExW(
                0u,
                CLASS_NAME,
                "dittoSPACE — Preferences",
                (WS_OVERLAPPEDWINDOW or WS_CLIPCHILDREN).toUInt(),
                x,
                y,
                winW,
                winH,
                null,
                null,
                hInst,
                null,
            )
            hwnd = created
            if (created != null) {
                WindowsPlatform.enableDarkTitleBar(created, GdiTheme.surfaceContainer)
                if (appIcon != null) {
                    SendMessageW(created, WM_SETICON.toUInt(), ICON_BIG.toULong(), appIcon.rawValue.toLong())
                    SendMessageW(created, WM_SETICON.toUInt(), ICON_SMALL.toULong(), appIcon.rawValue.toLong())
                }
            }
        }
    }

    /** A row of the open picker goes dark when the pointer moves off it to something that is not a row. */
    private fun unlightOption(nextId: String?) {
        if (hoveredId.isOption() && !nextId.isOption()) dropdownHighlight = -1
    }

    private fun String?.isOption(): Boolean = this != null && startsWith("general:dd_opt:")

    internal fun handleMessage(h: HWND, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
        when (msg.toInt()) {
            WM_ERASEBKGND -> return 1
            WM_CLOSE -> {
                ShowWindow(h, SW_HIDE)
                activeDropdownOpen = false
                return 0
            }
            WM_GETMINMAXINFO -> {
                // The rows are single-line: below this size their text would be cut off.
                val info = interpretCPointer<MINMAXINFO>(nativeNullPtr + lParam.toLong())
                if (info != null) {
                    val dpi = WindowsPlatform.getWindowDpi(h)
                    info.pointed.ptMinTrackSize.x = (WIN_W_DP * dpi / 96f).roundToInt()
                    info.pointed.ptMinTrackSize.y = (WIN_H_DP * dpi / 96f).roundToInt()
                }
                return 0
            }
            WM_DPICHANGED -> {
                val suggested = interpretCPointer<RECT>(nativeNullPtr + lParam.toLong())
                if (suggested != null) {
                    val r = suggested.pointed
                    SetWindowPos(
                        h,
                        null,
                        r.left,
                        r.top,
                        r.right - r.left,
                        r.bottom - r.top,
                        (SWP_NOZORDER or SWP_NOACTIVATE).toUInt(),
                    )
                }
                InvalidateRect(h, null, 0)
                return 0
            }
            WM_SIZE -> {
                InvalidateRect(h, null, 0)
                return 0
            }
            WM_MOUSEMOVE -> {
                if (!trackingMouse) {
                    memScoped {
                        val tme = alloc<TRACKMOUSEEVENT>()
                        tme.cbSize = sizeOf<TRACKMOUSEEVENT>().toUInt()
                        tme.dwFlags = TME_LEAVE.toUInt()
                        tme.hwndTrack = h
                        TrackMouseEvent(tme.ptr)
                    }
                    trackingMouse = true
                }
                val x = (lParam.toInt() and 0xFFFF).toShort().toInt()
                val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                val hit = hits.lastOrNull { it.contains(x, y) }
                val nextId = hit?.id
                if (activeDropdownOpen && nextId != null && nextId.isOption()) {
                    val opts = dropdownOptions()
                    val sid = nextId.removePrefix("general:dd_opt:")
                    dropdownHighlight = opts.indexOfFirst { it.first == sid }
                }
                if (nextId != hoveredId) {
                    unlightOption(nextId)
                    hoveredId = nextId
                    tipId = null
                    if (hit?.tip != null) SetTimer(h, TIP_TIMER, TIP_DELAY_MS, null) else KillTimer(h, TIP_TIMER)
                    InvalidateRect(h, null, 0)
                }
                if (tipId == null) tipX = x
                SetCursor(LoadCursorW(null, if (hit?.onClick != null) IDC_HAND else IDC_ARROW))
                return 0
            }
            WM_KEYDOWN -> {
                if (activeDropdownOpen) {
                    val opts = dropdownOptions()
                    when (wParam.toInt()) {
                        VK_ESCAPE, VK_LEFT -> {
                            activeDropdownOpen = false
                            dropdownHighlight = -1
                            InvalidateRect(h, null, 0)
                            return 0
                        }
                        VK_DOWN -> {
                            if (opts.isNotEmpty()) {
                                dropdownHighlight = if (dropdownHighlight < 0) 0 else (dropdownHighlight + 1) % opts.size
                                InvalidateRect(h, null, 0)
                            }
                            return 0
                        }
                        VK_UP -> {
                            if (opts.isNotEmpty()) {
                                dropdownHighlight = if (dropdownHighlight < 0) opts.lastIndex else (dropdownHighlight - 1 + opts.size) % opts.size
                                InvalidateRect(h, null, 0)
                            }
                            return 0
                        }
                        VK_HOME -> {
                            if (opts.isNotEmpty()) {
                                dropdownHighlight = 0
                                InvalidateRect(h, null, 0)
                            }
                            return 0
                        }
                        VK_END -> {
                            if (opts.isNotEmpty()) {
                                dropdownHighlight = opts.lastIndex
                                InvalidateRect(h, null, 0)
                            }
                            return 0
                        }
                        VK_RETURN, VK_SPACE -> {
                            val chosen = opts.getOrNull(dropdownHighlight)
                            if (chosen != null) {
                                activeDropdownOpen = false
                                dropdownHighlight = -1
                                callbacks?.updateConfig { it.copy(activeServerId = chosen.first) }
                                InvalidateRect(h, null, 0)
                            }
                            return 0
                        }
                    }
                }
            }
            WM_CHAR -> {
                if (activeDropdownOpen) {
                    val code = wParam.toInt()
                    if (code >= 33 && code != 127) {
                        val target = code.toChar().lowercaseChar()
                        val opts = dropdownOptions()
                        if (opts.isNotEmpty()) {
                            val start = if (dropdownHighlight < 0) 0 else (dropdownHighlight + 1) % opts.size
                            for (offset in opts.indices) {
                                val idx = (start + offset) % opts.size
                                val first = opts[idx].second.trimStart().firstOrNull { it.isLetterOrDigit() }?.lowercaseChar()
                                if (first == target) {
                                    dropdownHighlight = idx
                                    InvalidateRect(h, null, 0)
                                    break
                                }
                            }
                        }
                        return 0
                    }
                }
            }
            WM_TIMER -> {
                KillTimer(h, TIP_TIMER)
                tipId = hoveredId
                InvalidateRect(h, null, 0)
                return 0
            }
            WM_MOUSELEAVE -> {
                trackingMouse = false
                KillTimer(h, TIP_TIMER)
                tipId = null
                if (hoveredId != null) {
                    unlightOption(null)
                    hoveredId = null
                    InvalidateRect(h, null, 0)
                }
                return 0
            }
            WM_LBUTTONUP -> {
                val x = (lParam.toInt() and 0xFFFF).toShort().toInt()
                val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                val hit = hits.lastOrNull { it.contains(x, y) }
                tipId = null
                val press = hit?.onClick
                if (press != null) {
                    press()
                    InvalidateRect(h, null, 0)
                } else if (activeDropdownOpen) {
                    activeDropdownOpen = false
                    InvalidateRect(h, null, 0)
                }
                return 0
            }
            WM_PAINT -> {
                paint(h)
                return 0
            }
        }
        return DefWindowProcW(h, msg, wParam, lParam)
    }

    private fun paint(h: HWND) = paintBuffered(h, WindowsPlatform.getWindowDpi(h)) { c, w, height ->
        val next = mutableListOf<RectHit>()
        drawLayout(c, w, height, next)
        hits = next
    }

    private fun pageIcon(page: PrefsPage): String = when (page) {
        PrefsPage.GENERAL -> MaterialIcons.TUNE
        PrefsPage.SERVERS -> MaterialIcons.DNS
        PrefsPage.AI -> MaterialIcons.SMART_TOY
    }

    /** Draws [page] into [c] without a window, for the preview renders. */
    internal fun drawPreview(c: GfxCanvas, w: Int, h: Int, cb: PreferencesCallbacks, page: PrefsPage, dropdownOpen: Boolean) {
        val before = Triple(callbacks, currentPage, activeDropdownOpen)
        callbacks = cb
        currentPage = page
        activeDropdownOpen = dropdownOpen
        try {
            drawLayout(c, w, h, mutableListOf())
        } finally {
            callbacks = before.first
            currentPage = before.second
            activeDropdownOpen = before.third
        }
    }

    private fun drawLayout(c: GfxCanvas, w: Int, h: Int, outHits: MutableList<RectHit>) {
        val dpi = c.dpi
        val railW = c.s(RAIL_W_DP)
        c.fillBox(0, 0, railW, h, GdiTheme.surfaceLow)
        c.fillBox(railW, 0, w, h, GdiTheme.surface)

        var ry = c.s(16)
        val rowH = c.s(32)
        for (page in PrefsPage.entries) {
            val sel = page == currentPage
            val hid = "rail:${page.id}"
            if (sel || hoveredId == hid) {
                c.drawRoundRect(c.s(12), ry, railW - c.s(12), ry + rowH, c.sf(8f), if (sel) GdiTheme.selected else GdiTheme.hover)
            }
            c.drawIcon(pageIcon(page), c.sf(21f), ry + (rowH - c.sf(18f)) / 2f, c.sf(18f), GdiTheme.onSurfaceVariant)
            c.drawText(page.title, c.s(48), ry, railW - c.s(16), ry + rowH, if (sel) GdiTheme.onSelected else GdiTheme.onSurface, GdiTheme.fontMedium(dpi))
            outHits += RectHit(c.s(12), ry, railW - c.s(12), ry + rowH, hid) {
                currentPage = page
                activeDropdownOpen = false
            }
            ry += c.s(34)
        }

        val note = "Saved for you on this computer, not in any project."
        val noteL = c.s(22)
        val noteR = railW - c.s(16)
        val noteFont = GdiTheme.fontMicro(dpi)
        val noteH = c.measureHeight(note, noteFont, noteR - noteL)
        val versionT = h - c.s(12) - c.s(16)
        c.drawText(note, noteL, versionT - c.s(4) - noteH, noteR, versionT, GdiTheme.onSurfaceVariant, noteFont, DT_LEFT or DT_WORDBREAK or DT_NOPREFIX)
        c.drawText(COMPANION_VERSION, noteL, versionT, noteR, versionT + c.s(16), GdiTheme.onSurfaceVariant, noteFont)

        val cb = callbacks ?: return
        val l = railW + c.s(PAD_DP)
        val r = minOf(w - c.s(PAD_DP), l + c.s(COLUMN_W_DP))
        when (currentPage) {
            PrefsPage.GENERAL -> drawGeneralPage(c, l, r, h, cb, outHits)
            PrefsPage.SERVERS -> drawServersPage(c, l, r, h, cb, outHits)
            PrefsPage.AI -> drawAiPage(c, l, r, cb, outHits)
        }

        outHits.firstOrNull { it.id == tipId }?.let { hit ->
            hit.tip?.let { c.drawTooltip(it, maxOf(hit.left, tipX), hit.bottom + c.s(2), w - c.s(8), h - c.s(8)) }
        }
    }

    /** A section's heading. Returns where its first row starts. */
    private fun drawHeading(c: GfxCanvas, l: Int, y: Int, r: Int, title: String): Int {
        c.drawText(title, l, y, r, y + c.s(28), GdiTheme.onSurface, GdiTheme.fontTitle(c.dpi))
        return y + c.s(40)
    }

    /** A setting's name. Returns where its control starts. */
    private fun drawName(c: GfxCanvas, l: Int, y: Int, name: String, tip: String?, outHits: MutableList<RectHit>): Int {
        val ctl = l + c.s(NAME_W_DP)
        c.drawText(name, l, y, ctl - c.s(12), y + c.s(CONTROL_DP), GdiTheme.onSurface, GdiTheme.fontBody(c.dpi))
        val shown = tip ?: c.tipIfCut(name, GdiTheme.fontBody(c.dpi), ctl - c.s(12) - l)
        if (shown != null) outHits += RectHit(l, y, ctl - c.s(12), y + c.s(CONTROL_DP), "name:$name", shown)
        return ctl
    }

    /** Text that gets a tooltip with all of it when it doesn't fit. */
    private fun drawCut(c: GfxCanvas, id: String, text: String, l: Int, t: Int, r: Int, b: Int, color: COLORREF, font: HFONT?, outHits: MutableList<RectHit>) {
        c.drawText(text, l, t, r, b, color, font)
        c.tipIfCut(text, font, r - l)?.let { outHits += RectHit(l, t, r, b, id, it) }
    }

    private fun drawSwitchRow(
        c: GfxCanvas,
        l: Int,
        y: Int,
        id: String,
        name: String,
        tip: String,
        on: Boolean,
        outHits: MutableList<RectHit>,
        toggle: () -> Unit,
    ): Int {
        val x = drawName(c, l, y, name, tip, outHits) + c.s(8)
        val top = y + c.s((CONTROL_DP - SWITCH_H) / 2)
        c.drawSwitch(x, top, on, hoveredId == id)
        outHits += RectHit(x, top, x + c.s(SWITCH_W), top + c.s(SWITCH_H), id, onClick = toggle)
        return y + c.s(ROW_DP)
    }

    /** A button in a row, as wide as its label. Returns its right edge. */
    private fun drawButton(
        c: GfxCanvas,
        l: Int,
        y: Int,
        id: String,
        label: String,
        outHits: MutableList<RectHit>,
        kind: ButtonKind = ButtonKind.PLAIN,
        icon: String? = null,
        onClick: () -> Unit,
    ): Int {
        val r = l + c.buttonWidth(label, icon != null)
        c.drawButton(l, y, r, y + c.s(BUTTON_DP), label, hoveredId == id, kind, icon)
        outHits += RectHit(l, y, r, y + c.s(BUTTON_DP), id, onClick = onClick)
        return r
    }

    private fun serverLabel(server: ServerProfile): String =
        "${server.name.ifBlank { server.id }} (${if (server.kind == ServerKind.LOCAL) "Local" else "Remote"})"

    private fun dropdownOptions(): List<Pair<String, String>> {
        val cfg = callbacks?.currentConfig() ?: return emptyList()
        return listOf("" to "None (no active server)") + cfg.servers.map { it.id to serverLabel(it) }
    }

    private fun drawGeneralPage(c: GfxCanvas, l: Int, r: Int, bottom: Int, cb: PreferencesCallbacks, outHits: MutableList<RectHit>) {
        val dpi = c.dpi
        val cfg = cb.currentConfig()
        val active = cfg.activeServer()
        var y = drawHeading(c, l, c.s(20), r, "General")

        val none = "None (no active server)"
        val ctl = drawName(c, l, y, "Active server", "The server that dittoSPACE opens. Pick None to stay offline.", outHits)
        val pickR = minOf(r, ctl + c.s(PICKER_W_DP))
        val pickB = y + c.s(CONTROL_DP)
        val pickId = "general:active_dd"
        c.drawField(ctl, y, pickR, pickB, GdiTheme.field, focused = activeDropdownOpen)
        val picked = active?.let(::serverLabel) ?: none
        c.drawText(picked, ctl + c.s(8), y, pickR - c.s(28), pickB, GdiTheme.onSurface, GdiTheme.fontBody(dpi))
        c.drawChevronDown(pickR - c.sf(15f), (y + pickB) / 2f, c.sf(10f), GdiTheme.onSurfaceVariant)
        val pickTip = c.tipIfCut(picked, GdiTheme.fontBody(dpi), pickR - c.s(28) - ctl - c.s(8))
        outHits += RectHit(ctl, y, pickR, pickB, pickId, tip = pickTip) {
            activeDropdownOpen = !activeDropdownOpen
            dropdownHighlight = if (activeDropdownOpen) {
                dropdownOptions().indexOfFirst { it.first == cfg.activeServerId }
            } else -1
        }
        y += c.s(ROW_DP)

        y = drawSwitchRow(
            c, l, y, "general:startup", "Launch on startup",
            "Start dittoSPACE on sign-in, including the active server if local (default off).",
            cfg.launchOnStartup, outHits,
        ) { cb.updateConfig { it.copy(launchOnStartup = !it.launchOnStartup) } }

        y = drawSwitchRow(
            c, l, y, "general:tray_servers", "Servers in tray menu",
            "Show the server switcher directly in the tray popup menu (default off).",
            cfg.showServersInTray, outHits,
        ) { cb.updateConfig { it.copy(showServersInTray = !it.showServersInTray) } }

        // The active server and where it runs. The buttons keep their place, and a long address is cut before them.
        val text = ctl + c.s(8)
        val local = active?.kind == ServerKind.LOCAL
        val error = cb.localError()?.takeIf { local && it.isNotBlank() }
        val rowT = y + c.s((BUTTON_DP - CONTROL_DP) / 2)
        drawName(
            c, l, rowT,
            when {
                active == null -> "No active server selected"
                local -> "${active.name} · Local vault"
                else -> "${active.name} · Remote server"
            },
            if (local) "127.0.0.1 only, no auth" else null,
            outHits,
        )
        val openW = if (active != null) c.buttonWidth("Open in browser", icon = true) + c.s(8) else 0
        val manageW = c.buttonWidth("Manage servers")
        var x = text
        if (active != null) {
            val dot = when {
                error != null -> GdiTheme.error
                local && !cb.isLocalRunning() -> GdiTheme.warning
                else -> GdiTheme.success
            }
            c.fillCircle(text + c.sf(4f), y + c.s(BUTTON_DP) / 2f, c.sf(4f), dot)
            val urlL = text + c.s(16)
            val url = active.browserUrl()
            val urlR = minOf(urlL + c.measureText(url, GdiTheme.fontBody(dpi)) + c.s(2), r - openW - manageW - c.s(8))
            drawCut(c, "cut:url", url, urlL, y, urlR, y + c.s(BUTTON_DP), GdiTheme.onSurfaceVariant, GdiTheme.fontBody(dpi), outHits)
            x = drawButton(c, urlR + c.s(8), y, "general:open_browser", "Open in browser", outHits, icon = MaterialIcons.OPEN_IN_NEW) { cb.openActiveServer() } + c.s(8)
        }
        drawButton(c, x, y, "general:manage_servers", "Manage servers", outHits) {
            currentPage = PrefsPage.SERVERS
            activeDropdownOpen = false
        }
        y += c.s(BUTTON_DP)
        val detail = when {
            active == null -> "Pick a server above or add one in Servers."
            error != null -> "Error: $error"
            local -> "Vault: ${active.vaultDir}"
            else -> null
        }
        if (detail != null) {
            drawCut(c, "cut:detail", detail, text, y, r, y + c.s(18), if (error != null) GdiTheme.error else GdiTheme.onSurfaceVariant, GdiTheme.fontMicro(dpi), outHits)
            y += c.s(20)
        } else {
            y += c.s(12)
        }

        drawName(c, l, y + c.s((BUTTON_DP - CONTROL_DP) / 2), "Settings & logs directory", null, outHits)
        val dir = CompanionPaths.rootDir()
        val dirR = minOf(text + c.measureText(dir, GdiTheme.fontBody(dpi)) + c.s(2), r - c.buttonWidth("Open logs dir", icon = true) - c.s(8))
        drawCut(c, "cut:dir", dir, text, y, dirR, y + c.s(BUTTON_DP), GdiTheme.onSurfaceVariant, GdiTheme.fontBody(dpi), outHits)
        drawButton(c, dirR + c.s(8), y, "general:open_logs", "Open logs dir", outHits, icon = MaterialIcons.FOLDER_OPEN) { cb.openLogsDir() }

        if (!activeDropdownOpen) return
        // The open picker lies on top of everything: nothing beside it lights up, and a press there only closes it.
        outHits.removeAll { it.id != pickId }
        val itemH = c.s(32)
        val pad = c.s(4)
        val opts = listOf("" to none) + cfg.servers.map { it.id to serverLabel(it) }
        val menuT = pickB + c.s(4)
        val menuB = minOf(bottom - c.s(8), menuT + opts.size * itemH + pad * 2)
        c.drawRoundRect(ctl, menuT, pickR, menuB, c.sf(16f), GdiTheme.surfaceLow, GdiTheme.popupBorder, maxOf(1f, c.sf(1f)))
        // A press beside the rows only closes the picker.
        outHits += RectHit(ctl, menuT, pickR, menuB, "general:dd")
        var oy = menuT + pad
        opts.forEachIndexed { idx, (sid, label) ->
            if (oy + itemH > menuB) return@forEachIndexed
            val oid = "general:dd_opt:$sid"
            val sel = cfg.activeServerId == sid
            // The pointer moves the highlight too, so only one row is lit.
            val lit = dropdownHighlight == idx
            if (sel || lit) {
                c.drawRoundRect(ctl + pad, oy, pickR - pad, oy + itemH, c.sf(12f), if (sel && !lit) GdiTheme.selected else if (lit && !sel) GdiTheme.hover else GdiTheme.selected)
            }
            val labelL = ctl + pad + c.s(12)
            val labelR = if (sel) pickR - pad - c.s(36) else pickR - pad - c.s(12)
            c.drawText(label, labelL, oy, labelR, oy + itemH, if (sel) GdiTheme.onSelected else GdiTheme.onSurface, GdiTheme.fontBody(dpi))
            if (sel) {
                c.drawCheckmark(pickR - pad - c.s(18) + c.sf(0f), oy + itemH / 2f, c.sf(12f), GdiTheme.onSelected)
            }
            outHits += RectHit(ctl + pad, oy, pickR - pad, oy + itemH, oid, tip = c.tipIfCut(label, GdiTheme.fontBody(dpi), labelR - labelL)) {
                activeDropdownOpen = false
                dropdownHighlight = -1
                cb.updateConfig { it.copy(activeServerId = sid) }
            }
            oy += itemH
        }
    }

    private fun drawServersPage(c: GfxCanvas, l: Int, r: Int, bottom: Int, cb: PreferencesCallbacks, outHits: MutableList<RectHit>) {
        val dpi = c.dpi
        val cfg = cb.currentConfig()
        val top = c.s(20)
        val remoteL = r - c.buttonWidth("Remote", icon = true)
        val localL = remoteL - c.s(12) - c.buttonWidth("Local vault", icon = true)
        var y = drawHeading(c, l, top, localL, "Servers") + c.s(4)
        outHits += RectHit(
            l, top, l + c.measureText("Servers", GdiTheme.fontTitle(dpi)), top + c.s(28), "servers:about",
            tip = "Switch between remote servers, local vault directories (localhost-only, no auth), or no active server.",
        )
        drawButton(c, localL, top, "servers:add_local", "Local vault", outHits, icon = MaterialIcons.ADD) {
            openServerEditor(
                initial = ServerProfile(
                    id = "",
                    name = "Local Vault",
                    kind = ServerKind.LOCAL,
                    vaultDir = CompanionPaths.defaultVaultDir(),
                    port = DEFAULT_LOCAL_PORT,
                ),
                isNew = true,
                cb = cb,
            )
        }
        drawButton(c, remoteL, top, "servers:add_remote", "Remote", outHits, icon = MaterialIcons.ADD) {
            openServerEditor(
                initial = ServerProfile(
                    id = "",
                    name = "Remote Server",
                    kind = ServerKind.REMOTE,
                    url = "https://",
                ),
                isNew = true,
                cb = cb,
            )
        }

        if (cfg.servers.isEmpty()) {
            c.drawText(
                "No servers configured yet. Click '+ Local vault' or '+ Remote' above to add one.",
                l + c.s(24), y + c.s(32), r - c.s(24), y + c.s(80), GdiTheme.onSurfaceVariant, GdiTheme.fontBody(dpi),
                DT_CENTER or DT_WORDBREAK or DT_NOPREFIX,
            )
            return
        }

        val cardH = c.s(56)
        for (srv in cfg.servers) {
            if (y + cardH > bottom - c.s(8)) break
            val isActive = cfg.activeServerId == srv.id
            val isLocal = srv.kind == ServerKind.LOCAL
            c.drawRoundRect(l, y, r, y + cardH, c.sf(12f), GdiTheme.surfaceContainer)
            c.drawIcon(if (isLocal) MaterialIcons.HARD_DRIVE else MaterialIcons.CLOUD, l + c.sf(12f), y + c.sf(19f), c.sf(18f), GdiTheme.onSurfaceVariant)

            // From the right: remove, edit, and use or the mark of the active one.
            val btnT = y + (cardH - c.s(BUTTON_DP)) / 2
            val delId = "srv:del:${srv.id}"
            val delL = r - c.s(10 + BUTTON_DP)
            if (hoveredId == delId) c.drawRoundRect(delL, btnT, delL + c.s(BUTTON_DP), btnT + c.s(BUTTON_DP), c.sf(8f), GdiTheme.surfaceHighest)
            c.drawIcon(MaterialIcons.DELETE, delL + c.sf(7f), btnT + c.sf(7f), c.sf(18f), GdiTheme.onSurfaceVariant)
            outHits += RectHit(delL, btnT, delL + c.s(BUTTON_DP), btnT + c.s(BUTTON_DP), delId, tip = "Remove server") { removeServer(srv, cb) }

            val editL = delL - c.s(8) - c.buttonWidth("Edit")
            drawButton(c, editL, btnT, "srv:edit:${srv.id}", "Edit", outHits) { openServerEditor(initial = srv, isNew = false, cb = cb) }

            val actId = "srv:act:${srv.id}"
            val use: () -> Unit = { cb.updateConfig { it.copy(activeServerId = if (isActive) "" else srv.id) } }
            val useL: Int
            if (isActive) {
                val chipW = c.measureText("Active", GdiTheme.fontChip(dpi)) + c.s(16)
                useL = editL - c.s(10) - chipW
                val chipT = y + (cardH - c.s(20)) / 2
                c.drawChip(useL, chipT, "Active", if (hoveredId == actId) GdiTheme.surfaceHighest else GdiTheme.selected, GdiTheme.onSelected)
                outHits += RectHit(useL, chipT, useL + chipW, chipT + c.s(20), actId, tip = "Click to have no active server", onClick = use)
            } else {
                useL = editL - c.s(10) - c.buttonWidth("Use")
                drawButton(c, useL, btnT, actId, "Use", outHits, onClick = use)
            }

            val textL = l + c.s(40)
            val textR = useL - c.s(12)
            val kindLabel = if (isLocal) "Local" else "Remote"
            val chipW = c.measureText(kindLabel, GdiTheme.fontChip(dpi)) + c.s(16)
            val name = srv.name.ifBlank { srv.id }
            val nameR = minOf(textL + c.measureText(name, GdiTheme.fontBold(dpi)) + c.s(2), textR - chipW - c.s(8))
            drawCut(c, "cut:name:${srv.id}", name, textL, y + c.s(9), nameR, y + c.s(29), GdiTheme.onSurface, GdiTheme.fontBold(dpi), outHits)
            c.drawChip(nameR + c.s(6), y + c.s(9), kindLabel, GdiTheme.surfaceHighest, GdiTheme.onSurfaceVariant)
            val sub = if (isLocal) {
                val on = listOfNotNull(
                    "MCP".takeIf { srv.mcpEnabled },
                    "AI".takeIf { srv.aiEnabled },
                    "ActivityWatch".takeIf { srv.activityWatchEnabled },
                )
                (listOf("127.0.0.1:${srv.port}") + on + srv.vaultDir).joinToString(" · ")
            } else {
                srv.url
            }
            drawCut(c, "cut:sub:${srv.id}", sub, textL, y + c.s(30), textR, y + c.s(47), GdiTheme.onSurfaceVariant, GdiTheme.fontMicro(dpi), outHits)

            y += cardH + c.s(8)
        }
    }

    private fun removeServer(srv: ServerProfile, cb: PreferencesCallbacks) = ConfirmDialog.ask(
        owner = hwnd,
        title = "Remove server",
        text = "Remove server '${srv.name}' from companion settings? Local vault files on disk are never deleted.",
        action = "Remove",
    ) {
        cb.updateConfig { cur ->
            cur.copy(
                servers = cur.servers.filterNot { it.id == srv.id },
                activeServerId = if (cur.activeServerId == srv.id) "" else cur.activeServerId,
            )
        }
    }

    private fun drawAiPage(c: GfxCanvas, l: Int, r: Int, cb: PreferencesCallbacks, outHits: MutableList<RectHit>) {
        val dpi = c.dpi
        val cfg = cb.currentConfig()
        fun ai(change: (AiIntegrationConfig) -> AiIntegrationConfig) = cb.updateConfig { it.copy(ai = change(it.ai)) }
        var y = drawHeading(c, l, c.s(20), r, "AI Integration")

        y = drawSwitchRow(
            c, l, y, "ai:master", "Wake robot apps on this PC",
            "For Codex and Antigravity, from a remote server. Turning it off keeps the settings.",
            cfg.aiEnabled, outHits,
        ) { cb.updateConfig { it.copy(aiEnabled = !it.aiEnabled) } }
        if (!cfg.aiEnabled) return
        y = drawSwitchRow(
            c, l, y, "ai:auto_steam", "Auto quiet for Steam games",
            "Automatically suppress AI wakes while a Steam game is running.",
            cfg.ai.quiet.autoSteam, outHits,
        ) { ai { it.copy(quiet = it.quiet.copy(autoSteam = !it.quiet.autoSteam)) } }
        y = drawSwitchRow(
            c, l, y, "ai:pause", "Pause local wakes",
            "Temporarily hold local AI wake delivery without changing server settings.",
            cfg.ai.paused, outHits,
        ) { ai { it.copy(paused = !it.paused) } }
        // Hidden until the wake itself is built and it is known how agy shows that it is ready.
        if (AntigravitySetup.READY.isNotEmpty()) {
            y = drawSwitchRow(
                c, l, y, "ai:antigravity_cloud", "Antigravity cloud wakes",
                "Wake robots whose conversations run in Google's cloud, through Google's own program on this PC.",
                cfg.ai.antigravityCloud, outHits,
            ) { ai { it.copy(antigravityCloud = !it.antigravityCloud) } }
            if (cfg.ai.antigravityCloud) y = drawAntigravitySetup(c, l, y, r, cb, outHits)
        }

        val cooldowns = listOf(5, 10, 15, 30)
        val ctl = drawName(c, l, y, "Quiet cooldown", "Minutes to stay quiet after exiting a game.", outHits)
        val segB = y + c.s(CONTROL_DP)
        c.drawSegments(
            ctl, y, minOf(r, ctl + c.s(PICKER_W_DP)), segB,
            cooldowns.map { "$it min" },
            selected = cooldowns.indexOf(cfg.ai.quiet.cooldownMinutes).let { if (it < 0) 1 else it },
            hovered = cooldowns.indices.indexOfFirst { hoveredId == "ai:cool:$it" },
        ).forEachIndexed { i, span ->
            outHits += RectHit(span.first, y, span.last + 1, segB, "ai:cool:$i") { ai { it.copy(quiet = it.quiet.copy(cooldownMinutes = cooldowns[i])) } }
        }
        y += c.s(ROW_DP + 20)

        y = drawHeading(c, l, y, r, "This PC")
        fun value(name: String, text: String): Int {
            val at = drawName(c, l, y, name, null, outHits)
            c.drawText(text, at, y, r, y + c.s(CONTROL_DP), GdiTheme.onSurfaceVariant, GdiTheme.fontBody(dpi))
            return at + c.measureText(text, GdiTheme.fontBody(dpi))
        }
        value("Device", cfg.ai.device.ifBlank { "not set" })
        y += c.s(ROW_DP)
        val paired = cb.isPaired()
        val end = value("Pairing", if (paired) "Paired (Windows Credential Manager)" else "Not paired")
        if (paired) {
            drawButton(c, end + c.s(12), y - c.s((BUTTON_DP - CONTROL_DP) / 2), "ai:unpair", "Unpair…", outHits, ButtonKind.DANGER) { cb.unpair() }
        }
        y += c.s(ROW_DP + 4)
        value("Codex CLI", cfg.ai.codex.exe.ifBlank { "default on PATH" })
        y += c.s(ROW_DP)
        value("Claude dirs", cfg.ai.claudeDirs.size.toString())
    }

    /** Whether Google's program can send wakes, and the buttons that get it there. */
    private fun drawAntigravitySetup(c: GfxCanvas, l: Int, y: Int, r: Int, cb: PreferencesCallbacks, outHits: MutableList<RectHit>): Int {
        val state = cb.antigravityState()
        val at = drawName(
            c, l, y, "Antigravity CLI",
            "Google asks a few questions once, in its own window. Close that window when it waits for a message.", outHits,
        )
        val (text, dot) = when (state) {
            AntigravityState.UNKNOWN, AntigravityState.CHECKING -> "Checking…" to null
            AntigravityState.MISSING -> "Not installed" to GdiTheme.warning
            AntigravityState.UNFINISHED -> "Not set up" to GdiTheme.warning
            AntigravityState.UNCLEAR -> "Couldn't check" to GdiTheme.warning
            AntigravityState.READY -> "Ready" to GdiTheme.success
        }
        var x = at
        if (dot != null) {
            c.fillCircle(x + c.sf(4f), y + c.s(CONTROL_DP) / 2f, c.sf(4f), dot)
            x += c.s(16)
        }
        c.drawText(text, x, y, r, y + c.s(CONTROL_DP), GdiTheme.onSurfaceVariant, GdiTheme.fontBody(c.dpi))
        x += c.measureText(text, GdiTheme.fontBody(c.dpi)) + c.s(12)
        val top = y - c.s((BUTTON_DP - CONTROL_DP) / 2)
        if (state == AntigravityState.MISSING) {
            x = drawButton(c, x, top, "ai:agy_get", "Get it from Google", outHits, icon = MaterialIcons.OPEN_IN_NEW) { cb.openAntigravityDownload() } + c.s(8)
        }
        if (state == AntigravityState.UNFINISHED || state == AntigravityState.UNCLEAR) {
            x = drawButton(c, x, top, "ai:agy_setup", "Set up Antigravity", outHits) { cb.setUpAntigravity() } + c.s(8)
        }
        if (state == AntigravityState.MISSING || state == AntigravityState.UNCLEAR) {
            drawButton(c, x, top, "ai:agy_check", "Check again", outHits) { cb.checkAntigravity() }
        }
        return y + c.s(ROW_DP + 4)
    }

    private fun openServerEditor(initial: ServerProfile, isNew: Boolean, cb: PreferencesCallbacks) {
        ServerEditorDialog.open(
            owner = hwnd,
            initial = initial,
            isNew = isNew,
        ) { saved ->
            cb.updateConfig { cur ->
                if (isNew) {
                    val newId = CompanionConfigStore.slugifyServerId(saved.name, cur.servers)
                    val entry = saved.copy(id = newId)
                    cur.copy(
                        servers = cur.servers + entry,
                        activeServerId = if (cur.activeServerId.isBlank()) newId else cur.activeServerId,
                    )
                } else {
                    cur.copy(
                        servers = cur.servers.map { if (it.id == saved.id) saved else it },
                    )
                }
            }
            refresh()
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun prefsWndProc(hwnd: HWND?, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
    if (hwnd == null) return 0
    return PreferencesWindow.handleMessage(hwnd, msg, wParam, lParam)
}
