package space.ditto.companion

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.wcstr
import platform.windows.BeginPaint
import platform.windows.BitBlt
import platform.windows.COLORREF
import platform.windows.CreateCompatibleBitmap
import platform.windows.CreateCompatibleDC
import platform.windows.CreateSolidBrush
import platform.windows.CreateWindowExW
import platform.windows.DT_CENTER
import platform.windows.DT_END_ELLIPSIS
import platform.windows.DT_LEFT
import platform.windows.DT_NOPREFIX
import platform.windows.DT_RIGHT
import platform.windows.DT_SINGLELINE
import platform.windows.DT_VCENTER
import platform.windows.DefWindowProcW
import platform.windows.DeleteDC
import platform.windows.DeleteObject
import platform.windows.DestroyWindow
import platform.windows.ES_AUTOHSCROLL
import platform.windows.EnableWindow
import platform.windows.EndPaint
import platform.windows.GetClientRect
import platform.windows.GetModuleHandleW
import platform.windows.GetSystemMetrics
import platform.windows.GetWindowTextW
import platform.windows.HBRUSH
import platform.windows.HDC
import platform.windows.HICON
import platform.windows.HWND
import platform.windows.ICON_BIG
import platform.windows.ICON_SMALL
import platform.windows.IDC_ARROW
import platform.windows.IDC_HAND
import platform.windows.InvalidateRect
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.LoadCursorW
import platform.windows.MB_ICONWARNING
import platform.windows.MB_OK
import platform.windows.MB_YESNO
import platform.windows.IDYES
import platform.windows.MessageBoxW
import platform.windows.PAINTSTRUCT
import platform.windows.RECT
import platform.windows.RegisterClassExW
import platform.windows.SM_CXSCREEN
import platform.windows.SM_CYSCREEN
import platform.windows.SRCCOPY
import platform.windows.SW_HIDE
import platform.windows.SW_RESTORE
import platform.windows.SW_SHOW
import platform.windows.SelectObject
import platform.windows.SendMessageW
import platform.windows.SetBkColor
import platform.windows.SetCursor
import platform.windows.SetFocus
import platform.windows.SetForegroundWindow
import platform.windows.SetTextColor
import platform.windows.SetWindowTextW
import platform.windows.ShowWindow
import platform.windows.TME_LEAVE
import platform.windows.TRACKMOUSEEVENT
import platform.windows.TrackMouseEvent
import platform.windows.UINT
import platform.windows.WCHARVar
import platform.windows.WM_CLOSE
import platform.windows.WM_CTLCOLOREDIT
import platform.windows.WM_ERASEBKGND
import platform.windows.WM_LBUTTONUP
import platform.windows.WM_MOUSELEAVE
import platform.windows.WM_MOUSEMOVE
import platform.windows.WM_PAINT
import platform.windows.WM_SETFONT
import platform.windows.WM_SETICON
import platform.windows.WM_SIZE
import platform.windows.WNDCLASSEXW
import platform.windows.WPARAM
import platform.windows.WS_BORDER
import platform.windows.WS_CAPTION
import platform.windows.WS_CHILD
import platform.windows.WS_CLIPCHILDREN
import platform.windows.WS_OVERLAPPEDWINDOW
import platform.windows.WS_SYSMENU
import platform.windows.WS_TABSTOP
import platform.windows.WS_VISIBLE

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
}

/**
 * Native Win32 Material 3 Preferences window modeled directly after `example3D`:
 * 820x600 dark window, 168px left navigation rail, vertical separator, right settings pane
 * with M3 pill switches, dropdowns, segmented buttons, and clean bottom footer.
 */
@OptIn(ExperimentalForeignApi::class)
object PreferencesWindow {
    private const val CLASS_NAME = "DittoSpacePreferencesWindow"
    private const val RAIL_W = 168
    private const val FOOTER_H = 34

    private var classRegistered = false
    private var hwnd: HWND? = null
    private var callbacks: PreferencesCallbacks? = null
    private var currentPage: PrefsPage = PrefsPage.GENERAL
    private var activeDropdownOpen: Boolean = false
    private var hits: List<RectHit> = emptyList()
    private var hoveredId: String? = null
    private var trackingMouse = false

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

    fun refresh() {
        hwnd?.let { InvalidateRect(it, null, 0) }
    }

    fun close() {
        hwnd?.let { DestroyWindow(it) }
        hwnd = null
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
            val winW = 820
            val winH = 600
            val screenW = GetSystemMetrics(SM_CXSCREEN)
            val screenH = GetSystemMetrics(SM_CYSCREEN)
            val x = maxOf(40, (screenW - winW) / 2)
            val y = maxOf(40, (screenH - winH) / 2)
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
                WindowsPlatform.enableDarkTitleBar(created)
                if (appIcon != null) {
                    SendMessageW(created, WM_SETICON.toUInt(), ICON_BIG.toULong(), appIcon.rawValue.toLong())
                    SendMessageW(created, WM_SETICON.toUInt(), ICON_SMALL.toULong(), appIcon.rawValue.toLong())
                }
            }
        }
    }

    internal fun handleMessage(h: HWND, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
        when (msg.toInt()) {
            WM_ERASEBKGND -> return 1
            WM_CLOSE -> {
                ShowWindow(h, SW_HIDE)
                activeDropdownOpen = false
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
                if (nextId != hoveredId) {
                    hoveredId = nextId
                    InvalidateRect(h, null, 0)
                }
                SetCursor(LoadCursorW(null, if (nextId != null) IDC_HAND else IDC_ARROW))
                return 0
            }
            WM_MOUSELEAVE -> {
                trackingMouse = false
                if (hoveredId != null) {
                    hoveredId = null
                    InvalidateRect(h, null, 0)
                }
                return 0
            }
            WM_LBUTTONUP -> {
                val x = (lParam.toInt() and 0xFFFF).toShort().toInt()
                val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                val hit = hits.lastOrNull { it.contains(x, y) }
                if (hit != null) {
                    hit.onClick()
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

    private fun paint(h: HWND) {
        memScoped {
            val ps = alloc<PAINTSTRUCT>()
            val hdc = BeginPaint(h, ps.ptr) ?: return
            try {
                val rc = alloc<RECT>()
                GetClientRect(h, rc.ptr)
                val w = maxOf(1, rc.right - rc.left)
                val height = maxOf(1, rc.bottom - rc.top)

                val memDc = CreateCompatibleDC(hdc) ?: return
                val bmp = CreateCompatibleBitmap(hdc, w, height)
                val oldBmp = if (bmp != null) SelectObject(memDc, bmp) else null
                try {
                    val newHits = mutableListOf<RectHit>()
                    drawLayout(memDc, w, height, newHits)
                    hits = newHits
                    BitBlt(hdc, 0, 0, w, height, memDc, 0, 0, SRCCOPY)
                } finally {
                    if (oldBmp != null) SelectObject(memDc, oldBmp)
                    if (bmp != null) DeleteObject(bmp)
                    DeleteDC(memDc)
                }
            } finally {
                EndPaint(h, ps.ptr)
            }
        }
    }

    private fun drawLayout(hdc: HDC, w: Int, h: Int, outHits: MutableList<RectHit>) {
        // Rail + Panel backgrounds
        GdiTheme.fillBox(hdc, 0, 0, RAIL_W, h, GdiTheme.bgRail)
        GdiTheme.fillBox(hdc, RAIL_W, 0, w, h, GdiTheme.bgPanel)
        GdiTheme.fillBox(hdc, RAIL_W, 0, RAIL_W + 1, h, GdiTheme.border)

        // Rail branding header
        GdiTheme.drawDittoBadge(hdc, 14, 14, 24)
        GdiTheme.drawText(hdc, "dittoSPACE", 46, 14, RAIL_W - 10, 38, GdiTheme.text, GdiTheme.fontSection)

        // Rail navigation rows (example3D 32px rows, 6px rounded accent pill)
        var ry = 52
        for (page in PrefsPage.entries) {
            val sel = page == currentPage
            val hid = "rail:${page.id}"
            val hov = hoveredId == hid
            val rowBg = when {
                sel -> GdiTheme.bgSelection
                hov -> GdiTheme.bgHover
                else -> GdiTheme.bgRail
            }
            if (sel || hov) {
                GdiTheme.drawRoundRect(hdc, 8, ry, RAIL_W - 8, ry + 32, 6, rowBg)
            }
            val dotCol = if (sel) GdiTheme.accent else GdiTheme.textMuted
            GdiTheme.drawCircle(hdc, 22, ry + 16, 3, dotCol)
            GdiTheme.drawText(
                hdc,
                page.title,
                34,
                ry,
                RAIL_W - 12,
                ry + 32,
                if (sel) GdiTheme.accent else GdiTheme.text,
                if (sel) GdiTheme.fontMedium else GdiTheme.fontBody,
            )
            outHits += RectHit(8, ry, RAIL_W - 8, ry + 32, hid) {
                currentPage = page
                activeDropdownOpen = false
            }
            ry += 36
        }

        // Right pane content area
        val contentL = RAIL_W + 22
        val contentR = w - 22
        val contentBottom = h - FOOTER_H

        val cb = callbacks
        if (cb != null) {
            when (currentPage) {
                PrefsPage.GENERAL -> drawGeneralPage(hdc, contentL, 20, contentR, contentBottom, cb, outHits)
                PrefsPage.SERVERS -> drawServersPage(hdc, contentL, 20, contentR, contentBottom, cb, outHits)
                PrefsPage.AI -> drawAiPage(hdc, contentL, 20, contentR, contentBottom, cb, outHits)
            }
        }

        // Bottom footer matching example3D verbatim
        GdiTheme.fillBox(hdc, RAIL_W + 1, contentBottom, w, contentBottom + 1, GdiTheme.border)
        GdiTheme.drawText(
            hdc,
            "Saved for you on this computer, not in any project.",
            RAIL_W + 14,
            contentBottom + 1,
            w - 110,
            h,
            GdiTheme.textMuted,
            GdiTheme.fontSmall,
        )
        GdiTheme.drawText(
            hdc,
            COMPANION_VERSION,
            w - 110,
            contentBottom + 1,
            w - 14,
            h,
            GdiTheme.textMuted,
            GdiTheme.fontSmall,
            DT_RIGHT or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX,
        )
    }

    private fun drawSettingRow(
        hdc: HDC,
        l: Int,
        y: Int,
        r: Int,
        label: String,
        description: String,
        controlW: Int = 200,
    ): Int {
        val textR = r - controlW - 16
        GdiTheme.drawText(hdc, label, l, y, textR, y + 20, GdiTheme.text, GdiTheme.fontMedium)
        GdiTheme.drawText(hdc, description, l, y + 20, textR, y + 38, GdiTheme.textMuted, GdiTheme.fontSmall)
        return y + 52
    }

    private fun drawGeneralPage(
        hdc: HDC,
        l: Int,
        top: Int,
        r: Int,
        bottom: Int,
        cb: PreferencesCallbacks,
        outHits: MutableList<RectHit>,
    ) {
        val cfg = cb.currentConfig()
        val active = cfg.activeServer()
        var y = top

        GdiTheme.drawText(hdc, "General", l, y, r, y + 26, GdiTheme.text, GdiTheme.fontTitle)
        y += 40

        // Row 1: Active server pill dropdown
        val ddW = 240
        val ddL = r - ddW
        val ddT = y + 4
        val ddB = ddT + 30
        val ddId = "general:active_dd"
        val ddLabel = active?.let {
            val tag = if (it.kind == ServerKind.LOCAL) "Local" else "Remote"
            "${it.name.ifBlank { it.id }} ($tag)"
        } ?: "None (no active server)"

        GdiTheme.drawRoundRect(
            hdc,
            ddL,
            ddT,
            r,
            ddB,
            15,
            if (hoveredId == ddId || activeDropdownOpen) GdiTheme.bgHover else GdiTheme.bgField,
            if (activeDropdownOpen) GdiTheme.accent else GdiTheme.borderStrong,
            1,
        )
        GdiTheme.drawText(hdc, ddLabel, ddL + 14, ddT, r - 28, ddB, GdiTheme.accent, GdiTheme.fontSmallBold)
        GdiTheme.drawText(hdc, "▾", r - 24, ddT, r - 10, ddB, GdiTheme.accent, GdiTheme.fontSmallBold, DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX)
        outHits += RectHit(ddL, ddT, r, ddB, ddId) {
            activeDropdownOpen = !activeDropdownOpen
        }

        val ddAnchorBottom = ddB
        y = drawSettingRow(
            hdc,
            l,
            y,
            r,
            "Active server",
            "Server opened by tray click/double-click. Select None to stay disconnected.",
            controlW = ddW,
        )
        y += 6

        // Row 2: Launch on startup switch (default OFF)
        val swX = r - 44
        val swY = y + 6
        val swId = "general:startup"
        GdiTheme.drawSwitch(hdc, swX, swY, cfg.launchOnStartup, hoveredId == swId)
        outHits += RectHit(swX, swY, swX + 44, swY + 26, swId) {
            cb.updateConfig { it.copy(launchOnStartup = !it.launchOnStartup) }
        }
        y = drawSettingRow(
            hdc,
            l,
            y,
            r,
            "Launch on startup",
            "Start dittoSPACE on sign-in, including the active server if local (default off).",
            controlW = 60,
        )
        y += 4

        // Row 3: ActivityWatch local plugin switch (private ~/.dittospace/activity, MCP on 127.0.0.1)
        val awY = y + 6
        val awId = "general:activity_plugin"
        GdiTheme.drawSwitch(hdc, swX, awY, cfg.activityPluginEnabled, hoveredId == awId)
        outHits += RectHit(swX, awY, swX + 44, awY + 26, awId) {
            cb.updateConfig { it.copy(activityPluginEnabled = !it.activityPluginEnabled) }
        }
        y = drawSettingRow(
            hdc,
            l,
            y,
            r,
            "ActivityWatch local plugin",
            "Private local MCP at http://127.0.0.1:${cfg.activityPluginPort}/mcp  ·  Saved in ~/.dittospace/activity",
            controlW = 60,
        )
        y += 10

        // Active server status card
        val cardH = 104
        GdiTheme.drawRoundRect(hdc, l, y, r, y + cardH, 10, GdiTheme.bgCard, GdiTheme.border, 1)
        val statusDot = when {
            active == null -> GdiTheme.textMuted
            active.kind == ServerKind.LOCAL && !cb.localError().isNullOrBlank() -> GdiTheme.red
            active.kind == ServerKind.LOCAL && cb.isLocalRunning() -> GdiTheme.green
            active.kind == ServerKind.LOCAL -> GdiTheme.amber
            else -> GdiTheme.green
        }
        GdiTheme.drawCircle(hdc, l + 20, y + 26, 5, statusDot)
        val statusTitle = when {
            active == null -> "No active server selected"
            active.kind == ServerKind.LOCAL -> "${active.name} · Local vault (127.0.0.1 only, no auth)"
            else -> "${active.name} · Remote server"
        }
        GdiTheme.drawText(hdc, statusTitle, l + 34, y + 14, r - 16, y + 36, GdiTheme.text, GdiTheme.fontSection)

        val statusDetail = when {
            active == null -> "Pick a server above or add a local vault / remote server in Servers."
            active.kind == ServerKind.LOCAL && !cb.localError().isNullOrBlank() -> "Error: ${cb.localError()}"
            active.kind == ServerKind.LOCAL -> "${active.browserUrl()}  ·  Vault: ${active.vaultDir}"
            else -> "${active.browserUrl()}  ·  Zero background polling (cloud scales to zero when idle)"
        }
        GdiTheme.drawText(hdc, statusDetail, l + 16, y + 40, r - 16, y + 58, GdiTheme.textSecondary, GdiTheme.fontSmall)

        if (active != null) {
            val openId = "general:open_browser"
            GdiTheme.drawPillButton(hdc, l + 16, y + 66, l + 156, y + 94, "Open in browser", hoveredId == openId, primary = true)
            outHits += RectHit(l + 16, y + 66, l + 156, y + 94, openId) { cb.openActiveServer() }
        }
        val manageId = "general:manage_servers"
        val manL = if (active != null) l + 166 else l + 16
        GdiTheme.drawPillButton(hdc, manL, y + 66, manL + 134, y + 94, "Manage servers", hoveredId == manageId)
        outHits += RectHit(manL, y + 66, manL + 134, y + 94, manageId) {
            currentPage = PrefsPage.SERVERS
            activeDropdownOpen = false
        }

        y += cardH + 22

        // Local storage & logs info row
        val logId = "general:open_logs"
        GdiTheme.drawPillButton(hdc, r - 120, y + 4, r, y + 34, "Open logs dir", hoveredId == logId)
        outHits += RectHit(r - 120, y + 4, r, y + 34, logId) { cb.openLogsDir() }
        drawSettingRow(
            hdc,
            l,
            y,
            r,
            "Settings & logs directory",
            CompanionPaths.rootDir(),
            controlW = 132,
        )

        // Overlay dropdown menu on top of everything when open
        if (activeDropdownOpen) {
            val opts = listOf("" to "None (no active server)") + cfg.servers.map { srv ->
                val tag = if (srv.kind == ServerKind.LOCAL) "Local" else "Remote"
                srv.id to "${srv.name.ifBlank { srv.id }} ($tag)"
            }
            val itemH = 30
            val menuH = opts.size * itemH + 8
            val menuT = ddAnchorBottom + 4
            val menuB = minOf(bottom - 6, menuT + menuH)
            GdiTheme.drawRoundRect(hdc, ddL, menuT, r, menuB, 8, GdiTheme.bgPopup, GdiTheme.borderStrong, 1)
            var oy = menuT + 4
            for ((sid, label) in opts) {
                if (oy + itemH > menuB) break
                val oid = "general:dd_opt:$sid"
                val sel = cfg.activeServerId == sid
                if (hoveredId == oid || sel) {
                    GdiTheme.drawRoundRect(
                        hdc,
                        ddL + 4,
                        oy,
                        r - 4,
                        oy + itemH,
                        5,
                        if (hoveredId == oid) GdiTheme.bgHover else GdiTheme.bgSelection,
                    )
                }
                GdiTheme.drawText(
                    hdc,
                    if (sel) "✓ $label" else "   $label",
                    ddL + 10,
                    oy,
                    r - 10,
                    oy + itemH,
                    if (sel) GdiTheme.accent else GdiTheme.text,
                    GdiTheme.fontSmall,
                )
                outHits += RectHit(ddL + 4, oy, r - 4, oy + itemH, oid) {
                    activeDropdownOpen = false
                    cb.updateConfig { it.copy(activeServerId = sid) }
                }
                oy += itemH
            }
        }
    }

    private fun drawServersPage(
        hdc: HDC,
        l: Int,
        top: Int,
        r: Int,
        bottom: Int,
        cb: PreferencesCallbacks,
        outHits: MutableList<RectHit>,
    ) {
        val cfg = cb.currentConfig()
        var y = top

        GdiTheme.drawText(hdc, "Servers", l, y, r - 280, y + 26, GdiTheme.text, GdiTheme.fontTitle)

        val addLocalId = "servers:add_local"
        val addRemoteId = "servers:add_remote"
        GdiTheme.drawPillButton(hdc, r - 266, y, r - 126, y + 30, "+ Local vault", hoveredId == addLocalId, primary = true)
        outHits += RectHit(r - 266, y, r - 126, y + 30, addLocalId) {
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
        GdiTheme.drawPillButton(hdc, r - 118, y, r, y + 30, "+ Remote", hoveredId == addRemoteId)
        outHits += RectHit(r - 118, y, r, y + 30, addRemoteId) {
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

        y += 42
        GdiTheme.drawText(
            hdc,
            "Switch between remote servers, local vault directories (localhost-only, no auth), or no active server.",
            l,
            y,
            r,
            y + 18,
            GdiTheme.textMuted,
            GdiTheme.fontSmall,
        )
        y += 28

        if (cfg.servers.isEmpty()) {
            GdiTheme.drawRoundRect(hdc, l, y, r, y + 72, 10, GdiTheme.bgCard, GdiTheme.border, 1)
            GdiTheme.drawText(
                hdc,
                "No servers configured yet. Click '+ Local vault' or '+ Remote' above to add one.",
                l + 16,
                y,
                r - 16,
                y + 72,
                GdiTheme.textSecondary,
                GdiTheme.fontBody,
            )
            return
        }

        for (srv in cfg.servers) {
            if (y + 76 > bottom - 8) break
            val isActive = cfg.activeServerId == srv.id
            val cardH = 74
            GdiTheme.drawRoundRect(
                hdc,
                l,
                y,
                r,
                y + cardH,
                10,
                if (isActive) GdiTheme.bgSelection else GdiTheme.bgCard,
                if (isActive) GdiTheme.accent else GdiTheme.border,
                1,
            )

            // Kind badge pill
            val isLocal = srv.kind == ServerKind.LOCAL
            GdiTheme.drawRoundRect(
                hdc,
                l + 14,
                y + 13,
                l + 70,
                y + 33,
                10,
                if (isLocal) GdiTheme.accentBg else GdiTheme.tealBg,
            )
            GdiTheme.drawText(
                hdc,
                if (isLocal) "LOCAL" else "REMOTE",
                l + 14,
                y + 13,
                l + 70,
                y + 33,
                if (isLocal) GdiTheme.accent else GdiTheme.teal,
                GdiTheme.fontMicro,
                DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX,
            )

            GdiTheme.drawText(
                hdc,
                srv.name.ifBlank { srv.id },
                l + 80,
                y + 11,
                r - 250,
                y + 34,
                GdiTheme.text,
                GdiTheme.fontSection,
            )

            val sub = if (isLocal) {
                "127.0.0.1:${srv.port}  ·  ${srv.vaultDir}"
            } else {
                srv.url
            }
            GdiTheme.drawText(hdc, sub, l + 14, y + 42, r - 250, y + 62, GdiTheme.textSecondary, GdiTheme.fontSmall)

            // Action pills on the right
            val btnTop = y + 22
            val btnBot = y + 50
            val actId = "srv:act:${srv.id}"
            val editId = "srv:edit:${srv.id}"
            val delId = "srv:del:${srv.id}"

            GdiTheme.drawPillButton(
                hdc,
                r - 240,
                btnTop,
                r - 152,
                btnBot,
                if (isActive) "Active ✓" else "Use",
                hoveredId == actId,
                primary = isActive,
            )
            outHits += RectHit(r - 240, btnTop, r - 152, btnBot, actId) {
                cb.updateConfig { it.copy(activeServerId = if (isActive) "" else srv.id) }
            }

            GdiTheme.drawPillButton(hdc, r - 144, btnTop, r - 82, btnBot, "Edit", hoveredId == editId)
            outHits += RectHit(r - 144, btnTop, r - 82, btnBot, editId) {
                openServerEditor(initial = srv, isNew = false, cb = cb)
            }

            GdiTheme.drawPillButton(hdc, r - 74, btnTop, r - 12, btnBot, "Del", hoveredId == delId, danger = true)
            outHits += RectHit(r - 74, btnTop, r - 12, btnBot, delId) {
                val ok = MessageBoxW(
                    hwnd,
                    "Remove server '${srv.name}' from companion settings? Local vault files on disk are never deleted.",
                    "Remove server",
                    (MB_YESNO or MB_ICONWARNING).toUInt(),
                )
                if (ok == IDYES) {
                    cb.updateConfig { cur ->
                        val nextServers = cur.servers.filterNot { it.id == srv.id }
                        val nextActive = if (cur.activeServerId == srv.id) "" else cur.activeServerId
                        cur.copy(servers = nextServers, activeServerId = nextActive)
                    }
                }
            }

            y += cardH + 10
        }
    }

    private fun drawAiPage(
        hdc: HDC,
        l: Int,
        top: Int,
        r: Int,
        bottom: Int,
        cb: PreferencesCallbacks,
        outHits: MutableList<RectHit>,
    ) {
        val cfg = cb.currentConfig()
        var y = top

        GdiTheme.drawText(hdc, "AI Integration", l, y, r, y + 26, GdiTheme.text, GdiTheme.fontTitle)
        y += 40

        // Master AI toggle
        val aiSwX = r - 44
        val aiSwId = "ai:master"
        GdiTheme.drawSwitch(hdc, aiSwX, y + 6, cfg.aiEnabled, hoveredId == aiSwId)
        outHits += RectHit(aiSwX, y + 6, aiSwX + 44, y + 32, aiSwId) {
            cb.updateConfig { it.copy(aiEnabled = !it.aiEnabled) }
        }
        y = drawSettingRow(
            hdc,
            l,
            y,
            r,
            "Enable AI integration",
            "Show Quiet mode, Pause wakes, Apps, and Unpair in the tray. Disabling keeps all settings.",
            controlW = 60,
        )
        y += 4

        // Quiet mode: Auto Steam switch
        val steamId = "ai:auto_steam"
        GdiTheme.drawSwitch(hdc, aiSwX, y + 6, cfg.ai.quiet.autoSteam, hoveredId == steamId)
        outHits += RectHit(aiSwX, y + 6, aiSwX + 44, y + 32, steamId) {
            cb.updateConfig { it.copy(ai = it.ai.copy(quiet = it.ai.quiet.copy(autoSteam = !it.ai.quiet.autoSteam))) }
        }
        y = drawSettingRow(
            hdc,
            l,
            y,
            r,
            "Auto quiet for Steam games",
            "Automatically suppress AI wakes while a Steam game is running.",
            controlW = 60,
        )
        y += 4

        // Pause local wakes switch
        val pauseId = "ai:pause"
        GdiTheme.drawSwitch(hdc, aiSwX, y + 6, cfg.ai.paused, hoveredId == pauseId)
        outHits += RectHit(aiSwX, y + 6, aiSwX + 44, y + 32, pauseId) {
            cb.updateConfig { it.copy(ai = it.ai.copy(paused = !it.ai.paused)) }
        }
        y = drawSettingRow(
            hdc,
            l,
            y,
            r,
            "Pause local wakes",
            "Temporarily hold local AI wake delivery without changing server settings.",
            controlW = 60,
        )
        y += 4

        // Cooldown segmented pill (5 | 10 | 15 | 30)
        val cooldownOpts = listOf(5, 10, 15, 30)
        drawSegmented(
            hdc = hdc,
            l = r - 188,
            t = y + 4,
            r = r,
            b = y + 34,
            prefix = "ai:cool",
            labels = cooldownOpts.map { "${it}m" },
            selectedIdx = cooldownOpts.indexOf(cfg.ai.quiet.cooldownMinutes).let { if (it < 0) 1 else it },
            outHits = outHits,
        ) { idx ->
            cb.updateConfig { it.copy(ai = it.ai.copy(quiet = it.ai.quiet.copy(cooldownMinutes = cooldownOpts[idx]))) }
        }
        y = drawSettingRow(
            hdc,
            l,
            y,
            r,
            "Quiet cooldown",
            "Minutes to stay quiet after exiting a game.",
            controlW = 200,
        )
        y += 10

        // Preserved AI settings summary card
        val cardH = 148
        if (y + cardH <= bottom) {
            GdiTheme.drawRoundRect(hdc, l, y, r, y + cardH, 10, GdiTheme.bgCard, GdiTheme.border, 1)
            val paired = cb.isPaired()
            GdiTheme.drawText(
                hdc,
                "Saved AI configuration (preserved when disabled)",
                l + 16,
                y + 12,
                r - 120,
                y + 32,
                GdiTheme.text,
                GdiTheme.fontSection,
            )
            GdiTheme.drawText(
                hdc,
                "Device: ${cfg.ai.device.ifBlank { "not set" }}   ·   Pairing: ${if (paired) "Paired (Windows Credential Manager)" else "Not paired"}",
                l + 16,
                y + 38,
                r - 16,
                y + 56,
                GdiTheme.textSecondary,
                GdiTheme.fontSmall,
            )
            GdiTheme.drawText(
                hdc,
                "Codex CLI: ${cfg.ai.codex.exe.ifBlank { "default on PATH" }}   ·   Claude dirs: ${cfg.ai.claudeDirs.size}",
                l + 16,
                y + 60,
                r - 16,
                y + 78,
                GdiTheme.textSecondary,
                GdiTheme.fontSmall,
            )
            GdiTheme.drawText(
                hdc,
                "Zero background phone-home: companion never pings remote servers when idle so Cloud Run scales to zero.",
                l + 16,
                y + 84,
                r - 16,
                y + 102,
                GdiTheme.green,
                GdiTheme.fontSmall,
            )
            if (paired) {
                val unpairId = "ai:unpair"
                GdiTheme.drawPillButton(hdc, l + 16, y + 110, l + 120, y + 138, "Unpair…", hoveredId == unpairId, danger = true)
                outHits += RectHit(l + 16, y + 110, l + 120, y + 138, unpairId) { cb.unpair() }
            }
        }
    }

    private fun drawSegmented(
        hdc: HDC,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        prefix: String,
        labels: List<String>,
        selectedIdx: Int,
        outHits: MutableList<RectHit>,
        onSelect: (Int) -> Unit,
    ) {
        val h = b - t
        GdiTheme.drawRoundRect(hdc, l, t, r, b, h / 2, GdiTheme.bgField, GdiTheme.borderStrong, 1)
        val segW = (r - l) / maxOf(1, labels.size)
        for (i in labels.indices) {
            val sl = l + i * segW
            val sr = if (i == labels.lastIndex) r else sl + segW
            val id = "$prefix:$i"
            val sel = i == selectedIdx
            val hov = hoveredId == id
            if (sel || hov) {
                GdiTheme.drawRoundRect(
                    hdc,
                    sl + 2,
                    t + 2,
                    sr - 2,
                    b - 2,
                    (h - 4) / 2,
                    if (sel) GdiTheme.bgSelection else GdiTheme.bgHover,
                )
            }
            GdiTheme.drawText(
                hdc,
                labels[i],
                sl,
                t,
                sr,
                b,
                if (sel) GdiTheme.accent else GdiTheme.text,
                GdiTheme.fontSmallBold,
                DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX,
            )
            outHits += RectHit(sl, t, sr, b, id) { onSelect(i) }
        }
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

/**
 * Clean native dark Win32 dialog for adding or editing a Local Vault or Remote server profile.
 */
@OptIn(ExperimentalForeignApi::class)
object ServerEditorDialog {
    private const val CLASS_NAME = "DittoSpaceServerEditor"

    private var classRegistered = false
    private var dialogHwnd: HWND? = null
    private var ownerHwnd: HWND? = null
    private var editName: HWND? = null
    private var editLocation: HWND? = null
    private var editPort: HWND? = null
    private var editBrush: HBRUSH? = null

    private var editingId: String = ""
    private var isNewMode: Boolean = true
    private var kind: ServerKind = ServerKind.LOCAL
    private var onSaveCallback: ((ServerProfile) -> Unit)? = null
    private var hits: List<RectHit> = emptyList()
    private var hoveredId: String? = null

    fun open(owner: HWND?, initial: ServerProfile, isNew: Boolean, onSave: (ServerProfile) -> Unit) {
        memScoped {
            if (dialogHwnd != null) {
                SetForegroundWindow(dialogHwnd)
                return
            }
            ownerHwnd = owner
            editingId = initial.id
            isNewMode = isNew
            kind = initial.kind
            onSaveCallback = onSave
            hoveredId = null

            val hInst = GetModuleHandleW(null)
            if (!classRegistered) {
                val wc = alloc<WNDCLASSEXW>()
                wc.cbSize = sizeOf<WNDCLASSEXW>().toUInt()
                wc.lpfnWndProc = staticCFunction(::serverEditorWndProc)
                wc.hInstance = hInst
                wc.lpszClassName = CLASS_NAME.wcstr.ptr
                wc.hCursor = LoadCursorW(null, IDC_ARROW)
                RegisterClassExW(wc.ptr)
                classRegistered = true
            }
            if (editBrush == null) {
                editBrush = CreateSolidBrush(GdiTheme.bgField)
            }

            val w = 500
            val h = 340
            val sw = GetSystemMetrics(SM_CXSCREEN)
            val sh = GetSystemMetrics(SM_CYSCREEN)
            val hwnd = CreateWindowExW(
                0u,
                CLASS_NAME,
                if (isNew) "Add server" else "Edit server",
                (WS_CAPTION or WS_SYSMENU or WS_CLIPCHILDREN).toUInt(),
                maxOf(40, (sw - w) / 2),
                maxOf(40, (sh - h) / 2),
                w,
                h,
                owner,
                null,
                hInst,
                null,
            ) ?: return
            dialogHwnd = hwnd
            WindowsPlatform.enableDarkTitleBar(hwnd)
            if (owner != null) EnableWindow(owner, 0)

            fun makeEdit(x: Int, y: Int, ew: Int, eh: Int, text: String): HWND? {
                val e = CreateWindowExW(
                    0u,
                    "EDIT",
                    text,
                    (WS_CHILD or WS_VISIBLE or WS_BORDER or WS_TABSTOP or ES_AUTOHSCROLL).toUInt(),
                    x,
                    y,
                    ew,
                    eh,
                    hwnd,
                    null,
                    hInst,
                    null,
                )
                if (e != null && GdiTheme.fontBody != null) {
                    SendMessageW(e, WM_SETFONT.toUInt(), GdiTheme.fontBody!!.rawValue.toLong().toULong(), 1)
                }
                return e
            }

            editName = makeEdit(20, 96, 444, 26, initial.name)
            editLocation = makeEdit(
                20,
                160,
                if (kind == ServerKind.LOCAL) 348 else 444,
                26,
                if (kind == ServerKind.LOCAL) initial.vaultDir else initial.url,
            )
            editPort = makeEdit(20, 224, 110, 26, initial.port.toString())
            syncFieldVisibility()

            ShowWindow(hwnd, SW_SHOW)
            SetForegroundWindow(hwnd)
            editName?.let { SetFocus(it) }
            InvalidateRect(hwnd, null, 0)
        }
    }

    private fun syncFieldVisibility() {
        val loc = editLocation
        val port = editPort
        if (loc != null) {
            platform.windows.MoveWindow(loc, 20, 160, if (kind == ServerKind.LOCAL) 348 else 444, 26, 1)
        }
        if (port != null) {
            ShowWindow(port, if (kind == ServerKind.LOCAL) SW_SHOW else SW_HIDE)
        }
    }

    private fun readEdit(e: HWND?): String = memScoped {
        if (e == null) return ""
        val buf = allocArray<WCHARVar>(1024)
        GetWindowTextW(e, buf, 1024)
        buf.toKString().trim()
    }

    private fun closeDialog() {
        val h = dialogHwnd
        dialogHwnd = null
        editName = null
        editLocation = null
        editPort = null
        val owner = ownerHwnd
        ownerHwnd = null
        if (owner != null) {
            EnableWindow(owner, 1)
            SetForegroundWindow(owner)
        }
        if (h != null) DestroyWindow(h)
    }

    private fun submit() {
        val name = readEdit(editName).ifBlank { if (kind == ServerKind.LOCAL) "Local Vault" else "Remote Server" }
        val loc = readEdit(editLocation)
        if (kind == ServerKind.LOCAL) {
            if (loc.isBlank()) {
                MessageBoxW(dialogHwnd, "Choose a local vault directory.", "Local vault", MB_OK.toUInt())
                return
            }
            val port = readEdit(editPort).toIntOrNull()?.takeIf { it in 1024..65535 } ?: DEFAULT_LOCAL_PORT
            val profile = ServerProfile(
                id = editingId,
                name = name,
                kind = ServerKind.LOCAL,
                vaultDir = loc,
                port = port,
            )
            val cb = onSaveCallback
            closeDialog()
            cb?.invoke(profile)
        } else {
            val cleanUrl = loc.trimEnd('/')
            if (!cleanUrl.startsWith("https://", ignoreCase = true) && !cleanUrl.startsWith("http://", ignoreCase = true)) {
                MessageBoxW(dialogHwnd, "Enter a valid https:// or http:// server URL.", "Remote server", MB_OK.toUInt())
                return
            }
            val profile = ServerProfile(
                id = editingId,
                name = name,
                kind = ServerKind.REMOTE,
                url = cleanUrl,
            )
            val cb = onSaveCallback
            closeDialog()
            cb?.invoke(profile)
        }
    }

    internal fun handleMessage(h: HWND, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
        when (msg.toInt()) {
            WM_ERASEBKGND -> return 1
            WM_CLOSE -> {
                closeDialog()
                return 0
            }
            WM_CTLCOLOREDIT -> {
                val hdc = wParam.toLong().let { kotlinx.cinterop.interpretCPointer<kotlinx.cinterop.COpaque>(kotlinx.cinterop.nativeNullPtr + it) }
                    ?.reinterpret<platform.windows.HDC__>()
                if (hdc != null) {
                    SetTextColor(hdc, GdiTheme.text)
                    SetBkColor(hdc, GdiTheme.bgField)
                }
                return editBrush?.rawValue?.toLong() ?: 0
            }
            WM_MOUSEMOVE -> {
                val x = (lParam.toInt() and 0xFFFF).toShort().toInt()
                val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                val nextId = hits.lastOrNull { it.contains(x, y) }?.id
                if (nextId != hoveredId) {
                    hoveredId = nextId
                    InvalidateRect(h, null, 0)
                }
                SetCursor(LoadCursorW(null, if (nextId != null) IDC_HAND else IDC_ARROW))
                return 0
            }
            WM_LBUTTONUP -> {
                val x = (lParam.toInt() and 0xFFFF).toShort().toInt()
                val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                hits.lastOrNull { it.contains(x, y) }?.onClick()
                return 0
            }
            WM_PAINT -> {
                paint(h)
                return 0
            }
        }
        return DefWindowProcW(h, msg, wParam, lParam)
    }

    private fun paint(h: HWND) {
        memScoped {
            val ps = alloc<PAINTSTRUCT>()
            val hdc = BeginPaint(h, ps.ptr) ?: return
            try {
                val rc = alloc<RECT>()
                GetClientRect(h, rc.ptr)
                val w = rc.right - rc.left
                val height = rc.bottom - rc.top
                GdiTheme.fillBox(hdc, 0, 0, w, height, GdiTheme.bgPanel)

                val newHits = mutableListOf<RectHit>()

                // Mode segmented control: Local vault | Remote server
                GdiTheme.drawText(hdc, "Server type", 20, 14, 160, 34, GdiTheme.textSecondary, GdiTheme.fontSmallBold)
                val segL = 20
                val segT = 36
                val segR = 260
                val segB = 66
                GdiTheme.drawRoundRect(hdc, segL, segT, segR, segB, 15, GdiTheme.bgField, GdiTheme.borderStrong, 1)
                val mid = (segL + segR) / 2
                val localSel = kind == ServerKind.LOCAL
                GdiTheme.drawRoundRect(
                    hdc,
                    if (localSel) segL + 2 else mid + 2,
                    segT + 2,
                    if (localSel) mid - 2 else segR - 2,
                    segB - 2,
                    13,
                    GdiTheme.bgSelection,
                )
                GdiTheme.drawText(hdc, "Local vault", segL, segT, mid, segB, if (localSel) GdiTheme.accent else GdiTheme.text, GdiTheme.fontSmallBold, DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX)
                GdiTheme.drawText(hdc, "Remote server", mid, segT, segR, segB, if (!localSel) GdiTheme.accent else GdiTheme.text, GdiTheme.fontSmallBold, DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX)
                newHits += RectHit(segL, segT, mid, segB, "ed:local") {
                    if (kind != ServerKind.LOCAL) {
                        kind = ServerKind.LOCAL
                        editLocation?.let { SetWindowTextW(it, CompanionPaths.defaultVaultDir()) }
                        syncFieldVisibility()
                        InvalidateRect(h, null, 0)
                    }
                }
                newHits += RectHit(mid, segT, segR, segB, "ed:remote") {
                    if (kind != ServerKind.REMOTE) {
                        kind = ServerKind.REMOTE
                        editLocation?.let { SetWindowTextW(it, "https://") }
                        syncFieldVisibility()
                        InvalidateRect(h, null, 0)
                    }
                }

                // Field labels
                GdiTheme.drawText(hdc, "Display name", 20, 74, w - 20, 94, GdiTheme.textSecondary, GdiTheme.fontSmallBold)
                GdiTheme.drawText(
                    hdc,
                    if (kind == ServerKind.LOCAL) "Local vault directory" else "Server URL",
                    20,
                    138,
                    w - 20,
                    158,
                    GdiTheme.textSecondary,
                    GdiTheme.fontSmallBold,
                )

                if (kind == ServerKind.LOCAL) {
                    val browseId = "ed:browse"
                    GdiTheme.drawPillButton(hdc, 376, 158, 464, 188, "Browse…", hoveredId == browseId)
                    newHits += RectHit(376, 158, 464, 188, browseId) {
                        val cur = readEdit(editLocation).ifBlank { CompanionPaths.homeDir() }
                        val picked = WindowsPlatform.pickDirectory(cur)
                        if (!picked.isNullOrBlank()) {
                            editLocation?.let { SetWindowTextW(it, picked) }
                        }
                    }
                    GdiTheme.drawText(hdc, "Localhost port (127.0.0.1 only)", 20, 202, 260, 222, GdiTheme.textSecondary, GdiTheme.fontSmallBold)
                    GdiTheme.drawText(hdc, "No auth · never exposed outside localhost", 142, 224, w - 20, 250, GdiTheme.green, GdiTheme.fontSmall)
                } else {
                    GdiTheme.drawText(hdc, "Zero background phone-home — connects only when you open it.", 20, 202, w - 20, 224, GdiTheme.textMuted, GdiTheme.fontSmall)
                }

                // Bottom buttons
                GdiTheme.fillBox(hdc, 0, height - 54, w, height - 53, GdiTheme.border)
                val cancelId = "ed:cancel"
                val saveId = "ed:save"
                GdiTheme.drawPillButton(hdc, w - 204, height - 42, w - 116, height - 12, "Cancel", hoveredId == cancelId)
                GdiTheme.drawPillButton(hdc, w - 106, height - 42, w - 20, height - 12, "Save", hoveredId == saveId, primary = true)
                newHits += RectHit(w - 204, height - 42, w - 116, height - 12, cancelId) { closeDialog() }
                newHits += RectHit(w - 106, height - 42, w - 20, height - 12, saveId) { submit() }

                hits = newHits
            } finally {
                EndPaint(h, ps.ptr)
            }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun serverEditorWndProc(hwnd: HWND?, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
    if (hwnd == null) return 0
    return ServerEditorDialog.handleMessage(hwnd, msg, wParam, lParam)
}
