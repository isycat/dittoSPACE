package space.ditto.companion

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeNullPtr
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.wcstr
import platform.windows.BeginPaint
import platform.windows.BitBlt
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
import platform.windows.GetCursorPos
import platform.windows.GetModuleHandleW
import platform.windows.GetWindowTextW
import platform.windows.HBRUSH
import platform.windows.HDC__
import platform.windows.HICON
import platform.windows.HWND
import platform.windows.ICON_BIG
import platform.windows.ICON_SMALL
import platform.windows.IDC_ARROW
import platform.windows.IDC_HAND
import platform.windows.IDYES
import platform.windows.InvalidateRect
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.LoadCursorW
import platform.windows.MB_ICONWARNING
import platform.windows.MB_OK
import platform.windows.MB_YESNO
import platform.windows.MINMAXINFO
import platform.windows.MessageBoxW
import platform.windows.MoveWindow
import platform.windows.PAINTSTRUCT
import platform.windows.POINT
import platform.windows.RECT
import platform.windows.RegisterClassExW
import platform.windows.SRCCOPY
import platform.windows.SWP_NOACTIVATE
import platform.windows.SWP_NOZORDER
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
import platform.windows.SetWindowPos
import platform.windows.SWP_NOMOVE
import platform.windows.SetWindowTextW
import platform.windows.ShowWindow
import platform.windows.TME_LEAVE
import platform.windows.TRACKMOUSEEVENT
import platform.windows.TrackMouseEvent
import platform.windows.UINT
import platform.windows.WCHARVar
import platform.windows.WM_CLOSE
import platform.windows.WM_CTLCOLOREDIT
import platform.windows.WM_DPICHANGED
import platform.windows.WM_ERASEBKGND
import platform.windows.WM_GETMINMAXINFO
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
import kotlin.math.roundToInt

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
 * Per-Monitor V2 DPI-aware, GDI+ anti-aliased native Win32 Material 3 Preferences window:
 * 860x620 logical dp dark window, 178dp left navigation rail with
 * Material Symbols icons, crisp vertical separator, right settings pane with smooth M3 pill
 * switches, dropdowns, segmented buttons, and clean bottom footer.
 */
@OptIn(ExperimentalForeignApi::class)
object PreferencesWindow {
    private const val CLASS_NAME = "DittoSpacePreferencesWindow"
    private const val WIN_W_DP = 860
    private const val WIN_H_DP = 620
    private const val RAIL_W_DP = 178
    private const val FOOTER_H_DP = 36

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
                val dpi = WindowsPlatform.getWindowDpi(h)

                val memDc = CreateCompatibleDC(hdc) ?: return
                val bmp = CreateCompatibleBitmap(hdc, w, height)
                val oldBmp = if (bmp != null) SelectObject(memDc, bmp) else null
                try {
                    val newHits = mutableListOf<RectHit>()
                    val canvas = GfxCanvas(memDc, dpi)
                    try {
                        drawLayout(canvas, w, height, newHits)
                    } finally {
                        canvas.close()
                    }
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

    private fun pageIcon(page: PrefsPage): String = when (page) {
        PrefsPage.GENERAL -> MaterialIcons.TUNE
        PrefsPage.SERVERS -> MaterialIcons.DNS
        PrefsPage.AI -> MaterialIcons.SPARKLE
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
        val footerH = c.s(FOOTER_H_DP)
        val divW = maxOf(1, c.s(1))

        // Rail + Panel backgrounds
        c.fillBox(0, 0, railW, h, GdiTheme.bgRail)
        c.fillBox(railW, 0, w, h, GdiTheme.bgPanel)
        c.fillBox(railW, 0, railW + divW, h, GdiTheme.border)

        // Rail branding header
        c.drawDittoBadge(c.s(14), c.s(14), c.s(26))
        c.drawText("dittoSPACE", c.s(48), c.s(14), railW - c.s(10), c.s(40), GdiTheme.text, GdiTheme.fontSection(dpi))

        // Rail navigation rows (34dp rows, 7dp rounded accent pill, Material icons)
        var ry = c.s(56)
        val rowH = c.s(34)
        val iconSz = c.sf(16f)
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
                c.drawRoundRect(c.s(10), ry, railW - c.s(10), ry + rowH, c.sf(7f), rowBg)
            }
            val fgCol = if (sel) GdiTheme.accent else GdiTheme.text
            val iconCol = if (sel) GdiTheme.accent else GdiTheme.textSecondary
            c.drawIcon(pageIcon(page), c.sf(20f), ry + (rowH - iconSz) / 2f, iconSz, iconCol)
            c.drawText(
                page.title,
                c.s(44),
                ry,
                railW - c.s(12),
                ry + rowH,
                fgCol,
                if (sel) GdiTheme.fontMedium(dpi) else GdiTheme.fontBody(dpi),
            )
            outHits += RectHit(c.s(10), ry, railW - c.s(10), ry + rowH, hid) {
                currentPage = page
                activeDropdownOpen = false
            }
            ry += c.s(38)
        }

        // Right pane content area
        val contentL = railW + c.s(26)
        val contentR = w - c.s(26)
        val contentBottom = h - footerH

        val cb = callbacks
        if (cb != null) {
            when (currentPage) {
                PrefsPage.GENERAL -> drawGeneralPage(c, contentL, c.s(22), contentR, contentBottom, cb, outHits)
                PrefsPage.SERVERS -> drawServersPage(c, contentL, c.s(22), contentR, contentBottom, cb, outHits)
                PrefsPage.AI -> drawAiPage(c, contentL, c.s(22), contentR, contentBottom, cb, outHits)
            }
        }

        // Bottom footer
        c.fillBox(railW + divW, contentBottom, w, contentBottom + divW, GdiTheme.border)
        c.drawText(
            "Saved for you on this computer, not in any project.",
            railW + c.s(16),
            contentBottom + divW,
            w - c.s(120),
            h,
            GdiTheme.textMuted,
            GdiTheme.fontSmall(dpi),
        )
        c.drawText(
            COMPANION_VERSION,
            w - c.s(120),
            contentBottom + divW,
            w - c.s(16),
            h,
            GdiTheme.textMuted,
            GdiTheme.fontSmall(dpi),
            DT_RIGHT or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX,
        )
    }

    private fun drawSettingRow(
        c: GfxCanvas,
        l: Int,
        y: Int,
        r: Int,
        label: String,
        description: String,
        controlW: Int = c.s(200),
    ): Int {
        val dpi = c.dpi
        val textR = r - controlW - c.s(16)
        c.drawText(label, l, y, textR, y + c.s(21), GdiTheme.text, GdiTheme.fontMedium(dpi))
        c.drawText(description, l, y + c.s(21), textR, y + c.s(40), GdiTheme.textMuted, GdiTheme.fontSmall(dpi))
        return y + c.s(56)
    }

    private fun drawGeneralPage(
        c: GfxCanvas,
        l: Int,
        top: Int,
        r: Int,
        bottom: Int,
        cb: PreferencesCallbacks,
        outHits: MutableList<RectHit>,
    ) {
        val dpi = c.dpi
        val cfg = cb.currentConfig()
        val active = cfg.activeServer()
        var y = top

        c.drawText("General", l, y, r, y + c.s(28), GdiTheme.text, GdiTheme.fontTitle(dpi))
        y += c.s(44)

        // Row 1: Active server pill dropdown
        val ddW = c.s(244)
        val ddL = r - ddW
        val ddT = y + c.s(4)
        val ddB = ddT + c.s(32)
        val ddId = "general:active_dd"
        val ddLabel = active?.let {
            val tag = if (it.kind == ServerKind.LOCAL) "Local" else "Remote"
            "${it.name.ifBlank { it.id }} ($tag)"
        } ?: "None (no active server)"

        c.drawRoundRect(
            ddL,
            ddT,
            r,
            ddB,
            (ddB - ddT) / 2f,
            if (hoveredId == ddId || activeDropdownOpen) GdiTheme.bgHover else GdiTheme.bgField,
            if (activeDropdownOpen) GdiTheme.accent else GdiTheme.borderStrong,
            maxOf(1f, c.sf(1f)),
        )
        c.drawText(ddLabel, ddL + c.s(14), ddT, r - c.s(30), ddB, GdiTheme.accent, GdiTheme.fontSmallBold(dpi))
        c.drawChevronDown(r - c.sf(17f), (ddT + ddB) / 2f, c.sf(10f), GdiTheme.accent)
        outHits += RectHit(ddL, ddT, r, ddB, ddId) {
            activeDropdownOpen = !activeDropdownOpen
        }

        val ddAnchorBottom = ddB
        y = drawSettingRow(
            c,
            l,
            y,
            r,
            "Active server",
            "Double-click the tray icon to open it. Pick None to stay offline.",
            controlW = ddW,
        )
        y += c.s(4)

        // Row 2: Launch on startup switch (default OFF)
        val swW = c.s(44)
        val swH = c.s(26)
        val swX = r - swW
        val swY = y + c.s(6)
        val swId = "general:startup"
        c.drawSwitch(swX, swY, cfg.launchOnStartup, hoveredId == swId)
        outHits += RectHit(swX, swY, swX + swW, swY + swH, swId) {
            cb.updateConfig { it.copy(launchOnStartup = !it.launchOnStartup) }
        }
        y = drawSettingRow(
            c,
            l,
            y,
            r,
            "Launch on startup",
            "Start dittoSPACE on sign-in, including the active server if local (default off).",
            controlW = c.s(64),
        )
        y += c.s(4)

        y += c.s(6)

        // Active server status card
        val cardH = c.s(110)
        c.drawRoundRect(l, y, r, y + cardH, c.sf(12f), GdiTheme.bgCard, GdiTheme.border, maxOf(1f, c.sf(1f)))
        val statusDot = when {
            active == null -> GdiTheme.textMuted
            active.kind == ServerKind.LOCAL && !cb.localError().isNullOrBlank() -> GdiTheme.red
            active.kind == ServerKind.LOCAL && cb.isLocalRunning() -> GdiTheme.green
            active.kind == ServerKind.LOCAL -> GdiTheme.amber
            else -> GdiTheme.green
        }
        c.fillCircle(l + c.sf(22f), y + c.sf(26f), c.sf(4.5f), statusDot)
        val statusTitle = when {
            active == null -> "No active server selected"
            active.kind == ServerKind.LOCAL -> "${active.name} · Local vault (127.0.0.1 only, no auth)"
            else -> "${active.name} · Remote server"
        }
        c.drawText(statusTitle, l + c.s(36), y + c.s(14), r - c.s(18), y + c.s(37), GdiTheme.text, GdiTheme.fontSection(dpi))

        val statusDetail = when {
            active == null -> "Pick a server above or add a local vault / remote server in Servers."
            active.kind == ServerKind.LOCAL && !cb.localError().isNullOrBlank() -> "Error: ${cb.localError()}"
            active.kind == ServerKind.LOCAL -> "${active.browserUrl()}  ·  Vault: ${active.vaultDir}"
            else -> "${active.browserUrl()}  ·  Zero background polling (cloud scales to zero when idle)"
        }
        c.drawText(statusDetail, l + c.s(18), y + c.s(42), r - c.s(18), y + c.s(60), GdiTheme.textSecondary, GdiTheme.fontSmall(dpi))

        val btnT = y + c.s(68)
        val btnB = y + c.s(98)
        if (active != null) {
            val openId = "general:open_browser"
            c.drawPillButton(l + c.s(18), btnT, l + c.s(162), btnB, "Open in browser", hoveredId == openId, primary = true)
            outHits += RectHit(l + c.s(18), btnT, l + c.s(162), btnB, openId) { cb.openActiveServer() }
        }
        val manageId = "general:manage_servers"
        val manL = if (active != null) l + c.s(172) else l + c.s(18)
        c.drawPillButton(manL, btnT, manL + c.s(140), btnB, "Manage servers", hoveredId == manageId)
        outHits += RectHit(manL, btnT, manL + c.s(140), btnB, manageId) {
            currentPage = PrefsPage.SERVERS
            activeDropdownOpen = false
        }

        y += cardH + c.s(22)

        // Local storage & logs info row
        val logId = "general:open_logs"
        c.drawPillButton(r - c.s(128), y + c.s(4), r, y + c.s(36), "Open logs dir", hoveredId == logId)
        outHits += RectHit(r - c.s(128), y + c.s(4), r, y + c.s(36), logId) { cb.openLogsDir() }
        drawSettingRow(
            c,
            l,
            y,
            r,
            "Settings & logs directory",
            CompanionPaths.rootDir(),
            controlW = c.s(140),
        )

        // Overlay dropdown menu on top of everything when open
        if (activeDropdownOpen) {
            val opts = listOf("" to "None (no active server)") + cfg.servers.map { srv ->
                val tag = if (srv.kind == ServerKind.LOCAL) "Local" else "Remote"
                srv.id to "${srv.name.ifBlank { srv.id }} ($tag)"
            }
            val itemH = c.s(32)
            val pad = c.s(5)
            val menuH = opts.size * itemH + pad * 2
            val menuT = ddAnchorBottom + c.s(5)
            val menuB = minOf(bottom - c.s(6), menuT + menuH)
            c.drawRoundRect(ddL, menuT, r, menuB, c.sf(10f), GdiTheme.bgPopup, GdiTheme.borderStrong, maxOf(1f, c.sf(1f)))
            var oy = menuT + pad
            for ((sid, label) in opts) {
                if (oy + itemH > menuB) break
                val oid = "general:dd_opt:$sid"
                val sel = cfg.activeServerId == sid
                if (hoveredId == oid || sel) {
                    c.drawRoundRect(
                        ddL + c.s(5),
                        oy,
                        r - c.s(5),
                        oy + itemH,
                        c.sf(6f),
                        if (hoveredId == oid) GdiTheme.bgHover else GdiTheme.bgSelection,
                    )
                }
                if (sel) {
                    c.drawCheckmark(ddL + c.sf(18f), oy + itemH / 2f, c.sf(12f), GdiTheme.accent)
                }
                c.drawText(
                    label,
                    ddL + c.s(32),
                    oy,
                    r - c.s(12),
                    oy + itemH,
                    if (sel) GdiTheme.accent else GdiTheme.text,
                    GdiTheme.fontSmall(dpi),
                )
                outHits += RectHit(ddL + c.s(5), oy, r - c.s(5), oy + itemH, oid) {
                    activeDropdownOpen = false
                    cb.updateConfig { it.copy(activeServerId = sid) }
                }
                oy += itemH
            }
        }
    }

    private fun drawServersPage(
        c: GfxCanvas,
        l: Int,
        top: Int,
        r: Int,
        bottom: Int,
        cb: PreferencesCallbacks,
        outHits: MutableList<RectHit>,
    ) {
        val dpi = c.dpi
        val cfg = cb.currentConfig()
        var y = top

        c.drawText("Servers", l, y, r - c.s(280), y + c.s(28), GdiTheme.text, GdiTheme.fontTitle(dpi))

        val addLocalId = "servers:add_local"
        val addRemoteId = "servers:add_remote"
        c.drawPillButton(r - c.s(272), y, r - c.s(130), y + c.s(32), "+ Local vault", hoveredId == addLocalId, primary = true)
        outHits += RectHit(r - c.s(272), y, r - c.s(130), y + c.s(32), addLocalId) {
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
        c.drawPillButton(r - c.s(120), y, r, y + c.s(32), "+ Remote", hoveredId == addRemoteId)
        outHits += RectHit(r - c.s(120), y, r, y + c.s(32), addRemoteId) {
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

        y += c.s(44)
        c.drawText(
            "Switch between remote servers, local vault directories (localhost-only, no auth), or no active server.",
            l,
            y,
            r,
            y + c.s(20),
            GdiTheme.textMuted,
            GdiTheme.fontSmall(dpi),
        )
        y += c.s(30)

        if (cfg.servers.isEmpty()) {
            c.drawRoundRect(l, y, r, y + c.s(76), c.sf(12f), GdiTheme.bgCard, GdiTheme.border, maxOf(1f, c.sf(1f)))
            c.drawText(
                "No servers configured yet. Click '+ Local vault' or '+ Remote' above to add one.",
                l + c.s(18),
                y,
                r - c.s(18),
                y + c.s(76),
                GdiTheme.textSecondary,
                GdiTheme.fontBody(dpi),
            )
            return
        }

        val cardH = c.s(78)
        for (srv in cfg.servers) {
            if (y + cardH > bottom - c.s(8)) break
            val isActive = cfg.activeServerId == srv.id
            c.drawRoundRect(
                l,
                y,
                r,
                y + cardH,
                c.sf(12f),
                if (isActive) GdiTheme.bgSelection else GdiTheme.bgCard,
                if (isActive) GdiTheme.accent else GdiTheme.border,
                maxOf(1f, c.sf(1f)),
            )

            // Kind badge pill
            val isLocal = srv.kind == ServerKind.LOCAL
            val pillT = y + c.s(14)
            val pillB = y + c.s(35)
            c.drawRoundRect(
                l + c.s(16),
                pillT,
                l + c.s(76),
                pillB,
                (pillB - pillT) / 2f,
                if (isLocal) GdiTheme.accentBg else GdiTheme.tealBg,
            )
            c.drawText(
                if (isLocal) "LOCAL" else "REMOTE",
                l + c.s(16),
                pillT,
                l + c.s(76),
                pillB,
                if (isLocal) GdiTheme.accent else GdiTheme.teal,
                GdiTheme.fontMicro(dpi),
                DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX,
            )

            c.drawText(
                srv.name.ifBlank { srv.id },
                l + c.s(86),
                y + c.s(12),
                r - c.s(258),
                y + c.s(36),
                GdiTheme.text,
                GdiTheme.fontSection(dpi),
            )

            val sub = if (isLocal) {
                val on = listOfNotNull("AI".takeIf { srv.aiEnabled }, "ActivityWatch".takeIf { srv.activityWatchEnabled })
                (listOf("127.0.0.1:${srv.port}") + on + srv.vaultDir).joinToString("  ·  ")
            } else {
                srv.url
            }
            c.drawText(sub, l + c.s(16), y + c.s(44), r - c.s(258), y + c.s(64), GdiTheme.textSecondary, GdiTheme.fontSmall(dpi))

            // Action pills on the right
            val btnTop = y + c.s(23)
            val btnBot = y + c.s(53)
            val actId = "srv:act:${srv.id}"
            val editId = "srv:edit:${srv.id}"
            val delId = "srv:del:${srv.id}"

            c.drawPillButton(
                r - c.s(248),
                btnTop,
                r - c.s(158),
                btnBot,
                if (isActive) "Active" else "Use",
                hoveredId == actId,
                primary = isActive,
            )
            outHits += RectHit(r - c.s(248), btnTop, r - c.s(158), btnBot, actId) {
                cb.updateConfig { it.copy(activeServerId = if (isActive) "" else srv.id) }
            }

            c.drawPillButton(r - c.s(150), btnTop, r - c.s(86), btnBot, "Edit", hoveredId == editId)
            outHits += RectHit(r - c.s(150), btnTop, r - c.s(86), btnBot, editId) {
                openServerEditor(initial = srv, isNew = false, cb = cb)
            }

            c.drawPillButton(r - c.s(78), btnTop, r - c.s(14), btnBot, "Del", hoveredId == delId, danger = true)
            outHits += RectHit(r - c.s(78), btnTop, r - c.s(14), btnBot, delId) {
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

            y += cardH + c.s(10)
        }
    }

    private fun drawAiPage(
        c: GfxCanvas,
        l: Int,
        top: Int,
        r: Int,
        bottom: Int,
        cb: PreferencesCallbacks,
        outHits: MutableList<RectHit>,
    ) {
        val dpi = c.dpi
        val cfg = cb.currentConfig()
        var y = top

        c.drawText("AI Integration", l, y, r, y + c.s(28), GdiTheme.text, GdiTheme.fontTitle(dpi))
        y += c.s(44)

        val swW = c.s(44)
        val swH = c.s(26)
        val aiSwX = r - swW

        // Master AI toggle
        val aiSwId = "ai:master"
        c.drawSwitch(aiSwX, y + c.s(6), cfg.aiEnabled, hoveredId == aiSwId)
        outHits += RectHit(aiSwX, y + c.s(6), aiSwX + swW, y + c.s(6) + swH, aiSwId) {
            cb.updateConfig { it.copy(aiEnabled = !it.aiEnabled) }
        }
        y = drawSettingRow(
            c,
            l,
            y,
            r,
            "Wake robot apps on this PC",
            "For Codex and Antigravity, from a remote server. Turning it off keeps the settings.",
            controlW = c.s(64),
        )
        if (!cfg.aiEnabled) return
        y += c.s(4)

        // Quiet mode: Auto Steam switch
        val steamId = "ai:auto_steam"
        c.drawSwitch(aiSwX, y + c.s(6), cfg.ai.quiet.autoSteam, hoveredId == steamId)
        outHits += RectHit(aiSwX, y + c.s(6), aiSwX + swW, y + c.s(6) + swH, steamId) {
            cb.updateConfig { it.copy(ai = it.ai.copy(quiet = it.ai.quiet.copy(autoSteam = !it.ai.quiet.autoSteam))) }
        }
        y = drawSettingRow(
            c,
            l,
            y,
            r,
            "Auto quiet for Steam games",
            "Automatically suppress AI wakes while a Steam game is running.",
            controlW = c.s(64),
        )
        y += c.s(4)

        // Pause local wakes switch
        val pauseId = "ai:pause"
        c.drawSwitch(aiSwX, y + c.s(6), cfg.ai.paused, hoveredId == pauseId)
        outHits += RectHit(aiSwX, y + c.s(6), aiSwX + swW, y + c.s(6) + swH, pauseId) {
            cb.updateConfig { it.copy(ai = it.ai.copy(paused = !it.ai.paused)) }
        }
        y = drawSettingRow(
            c,
            l,
            y,
            r,
            "Pause local wakes",
            "Temporarily hold local AI wake delivery without changing server settings.",
            controlW = c.s(64),
        )
        y += c.s(4)

        // Cooldown segmented pill (5 | 10 | 15 | 30)
        val cooldownOpts = listOf(5, 10, 15, 30)
        drawSegmented(
            c = c,
            l = r - c.s(196),
            t = y + c.s(4),
            r = r,
            b = y + c.s(36),
            prefix = "ai:cool",
            labels = cooldownOpts.map { "${it}m" },
            selectedIdx = cooldownOpts.indexOf(cfg.ai.quiet.cooldownMinutes).let { if (it < 0) 1 else it },
            outHits = outHits,
        ) { idx ->
            cb.updateConfig { it.copy(ai = it.ai.copy(quiet = it.ai.quiet.copy(cooldownMinutes = cooldownOpts[idx]))) }
        }
        y = drawSettingRow(
            c,
            l,
            y,
            r,
            "Quiet cooldown",
            "Minutes to stay quiet after exiting a game.",
            controlW = c.s(210),
        )
        y += c.s(10)

        // Preserved AI settings summary card
        val cardH = c.s(154)
        if (y + cardH <= bottom) {
            c.drawRoundRect(l, y, r, y + cardH, c.sf(12f), GdiTheme.bgCard, GdiTheme.border, maxOf(1f, c.sf(1f)))
            val paired = cb.isPaired()
            c.drawText(
                "This PC",
                l + c.s(18),
                y + c.s(14),
                r - c.s(18),
                y + c.s(35),
                GdiTheme.text,
                GdiTheme.fontSection(dpi),
            )
            c.drawText(
                "Device: ${cfg.ai.device.ifBlank { "not set" }}   ·   Pairing: ${if (paired) "Paired (Windows Credential Manager)" else "Not paired"}",
                l + c.s(18),
                y + c.s(40),
                r - c.s(18),
                y + c.s(59),
                GdiTheme.textSecondary,
                GdiTheme.fontSmall(dpi),
            )
            c.drawText(
                "Codex CLI: ${cfg.ai.codex.exe.ifBlank { "default on PATH" }}   ·   Claude dirs: ${cfg.ai.claudeDirs.size}",
                l + c.s(18),
                y + c.s(63),
                r - c.s(18),
                y + c.s(82),
                GdiTheme.textSecondary,
                GdiTheme.fontSmall(dpi),
            )
            c.drawText(
                "No background phone-home: the companion never contacts remote servers when idle.",
                l + c.s(18),
                y + c.s(87),
                r - c.s(18),
                y + c.s(106),
                GdiTheme.green,
                GdiTheme.fontSmall(dpi),
            )
            if (paired) {
                val unpairId = "ai:unpair"
                c.drawPillButton(l + c.s(18), y + c.s(114), l + c.s(126), y + c.s(144), "Unpair…", hoveredId == unpairId, danger = true)
                outHits += RectHit(l + c.s(18), y + c.s(114), l + c.s(126), y + c.s(144), unpairId) { cb.unpair() }
            }
        }
    }

    private fun drawSegmented(
        c: GfxCanvas,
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
        c.drawRoundRect(l, t, r, b, h / 2f, GdiTheme.bgField, GdiTheme.borderStrong, maxOf(1f, c.sf(1f)))
        val segW = (r - l) / maxOf(1, labels.size)
        val inset = c.s(3)
        for (i in labels.indices) {
            val sl = l + i * segW
            val sr = if (i == labels.lastIndex) r else sl + segW
            val id = "$prefix:$i"
            val sel = i == selectedIdx
            val hov = hoveredId == id
            if (sel || hov) {
                c.drawRoundRect(
                    sl + inset,
                    t + inset,
                    sr - inset,
                    b - inset,
                    (h - inset * 2) / 2f,
                    if (sel) GdiTheme.bgSelection else GdiTheme.bgHover,
                )
            }
            c.drawText(
                labels[i],
                sl,
                t,
                sr,
                b,
                if (sel) GdiTheme.accent else GdiTheme.text,
                GdiTheme.fontSmallBold(c.dpi),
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
 * DPI-aware, GDI+ anti-aliased native dark Win32 dialog for adding or editing a Local Vault or Remote server profile.
 */
@OptIn(ExperimentalForeignApi::class)
object ServerEditorDialog {
    private const val CLASS_NAME = "DittoSpaceServerEditor"
    private const val DLG_W_DP = 520
    private const val DLG_H_DP = 356

    /** The two module switches of a local vault. */
    private const val MODULES_H_DP = 126

    private var classRegistered = false
    private var dialogHwnd: HWND? = null
    private var ownerHwnd: HWND? = null
    private var editName: HWND? = null
    private var editLocation: HWND? = null
    private var editPort: HWND? = null
    private var editBrush: HBRUSH? = null
    private var currentDpi: Int = 96

    private var editingId: String = ""
    private var isNewMode: Boolean = true
    private var kind: ServerKind = ServerKind.LOCAL
    private var aiEnabled = false
    private var activityWatchEnabled = false
    private var onSaveCallback: ((ServerProfile) -> Unit)? = null
    private var hits: List<RectHit> = emptyList()
    private var hoveredId: String? = null

    private fun s(dp: Int, dpi: Int = currentDpi): Int = (dp * dpi / 96f).roundToInt()

    private fun heightDp(): Int = DLG_H_DP + if (kind == ServerKind.LOCAL) MODULES_H_DP else 0

    private fun setFields(initial: ServerProfile) {
        editingId = initial.id
        kind = initial.kind
        aiEnabled = initial.aiEnabled
        activityWatchEnabled = initial.activityWatchEnabled
    }

    fun open(owner: HWND?, initial: ServerProfile, isNew: Boolean, onSave: (ServerProfile) -> Unit) {
        memScoped {
            if (dialogHwnd != null) {
                SetForegroundWindow(dialogHwnd)
                return
            }
            ownerHwnd = owner
            setFields(initial)
            isNewMode = isNew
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

            val pt = alloc<POINT>()
            GetCursorPos(pt.ptr)
            val dpi = if (owner != null) WindowsPlatform.getWindowDpi(owner) else WindowsPlatform.getPointDpi(pt.x, pt.y)
            currentDpi = dpi
            val wa = WindowsPlatform.getMonitorWorkArea(pt.x, pt.y)
            val w = s(DLG_W_DP, dpi)
            val h = s(heightDp(), dpi)
            val hwnd = CreateWindowExW(
                0u,
                CLASS_NAME,
                if (isNew) "Add server" else "Edit server",
                (WS_CAPTION or WS_SYSMENU or WS_CLIPCHILDREN).toUInt(),
                wa.left + maxOf(24, (wa.right - wa.left - w) / 2),
                wa.top + maxOf(24, (wa.bottom - wa.top - h) / 2),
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

            val editFont = GdiTheme.fontBody(dpi)
            fun makeEdit(xDp: Int, yDp: Int, ewDp: Int, ehDp: Int, text: String): HWND? {
                val e = CreateWindowExW(
                    0u,
                    "EDIT",
                    text,
                    (WS_CHILD or WS_VISIBLE or WS_BORDER or WS_TABSTOP or ES_AUTOHSCROLL).toUInt(),
                    s(xDp, dpi),
                    s(yDp, dpi),
                    s(ewDp, dpi),
                    s(ehDp, dpi),
                    hwnd,
                    null,
                    hInst,
                    null,
                )
                if (e != null && editFont != null) {
                    SendMessageW(e, WM_SETFONT.toUInt(), editFont.rawValue.toLong().toULong(), 1)
                }
                return e
            }

            editName = makeEdit(22, 98, 460, 28, initial.name)
            editLocation = makeEdit(
                22,
                164,
                if (kind == ServerKind.LOCAL) 356 else 460,
                28,
                if (kind == ServerKind.LOCAL) initial.vaultDir else initial.url,
            )
            editPort = makeEdit(22, 230, 114, 28, initial.port.toString())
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
        SetWindowPos(dialogHwnd, null, 0, 0, s(DLG_W_DP), s(heightDp()), (SWP_NOMOVE or SWP_NOZORDER or SWP_NOACTIVATE).toUInt())
        if (loc != null) {
            MoveWindow(loc, s(22), s(164), s(if (kind == ServerKind.LOCAL) 356 else 460), s(28), 1)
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
                aiEnabled = aiEnabled,
                activityWatchEnabled = activityWatchEnabled,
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
                val hdc = wParam.toLong().let { interpretCPointer<kotlinx.cinterop.COpaque>(nativeNullPtr + it) }
                    ?.reinterpret<HDC__>()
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

    /** Draws the dialog without a window. */
    internal fun drawPreview(c: GfxCanvas, w: Int, height: Int, profile: ServerProfile) {
        setFields(profile)
        draw(c, w, height)
    }

    private fun drawModule(
        c: GfxCanvas,
        w: Int,
        topDp: Int,
        id: String,
        label: String,
        description: String,
        on: Boolean,
        outHits: MutableList<RectHit>,
        toggle: () -> Unit,
    ) {
        val textR = w - c.s(82)
        val swL = w - c.s(66)
        val swT = c.s(topDp + 7)
        c.drawText(label, c.s(22), c.s(topDp), textR, c.s(topDp + 21), GdiTheme.text, GdiTheme.fontMedium(c.dpi))
        c.drawText(description, c.s(22), c.s(topDp + 21), textR, c.s(topDp + 40), GdiTheme.textMuted, GdiTheme.fontSmall(c.dpi))
        c.drawSwitch(swL, swT, on, hoveredId == id)
        outHits += RectHit(swL, swT, swL + c.s(44), swT + c.s(26), id) {
            toggle()
            InvalidateRect(dialogHwnd, null, 0)
        }
    }

    private fun draw(c: GfxCanvas, w: Int, height: Int): List<RectHit> {
        val dpi = c.dpi
        c.fillBox(0, 0, w, height, GdiTheme.bgPanel)
        val newHits = mutableListOf<RectHit>()

        // Mode segmented control: Local vault | Remote server
        c.drawText("Server type", c.s(22), c.s(14), c.s(180), c.s(34), GdiTheme.textSecondary, GdiTheme.fontSmallBold(dpi))
        val segL = c.s(22)
        val segT = c.s(36)
        val segR = c.s(274)
        val segB = c.s(68)
        val segH = segB - segT
        c.drawRoundRect(segL, segT, segR, segB, segH / 2f, GdiTheme.bgField, GdiTheme.borderStrong, maxOf(1f, c.sf(1f)))
        val mid = (segL + segR) / 2
        val inset = c.s(3)
        val localSel = kind == ServerKind.LOCAL
        c.drawRoundRect(
            if (localSel) segL + inset else mid + inset,
            segT + inset,
            if (localSel) mid - inset else segR - inset,
            segB - inset,
            (segH - inset * 2) / 2f,
            GdiTheme.bgSelection,
        )
        c.drawText("Local vault", segL, segT, mid, segB, if (localSel) GdiTheme.accent else GdiTheme.text, GdiTheme.fontSmallBold(dpi), DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX)
        c.drawText("Remote server", mid, segT, segR, segB, if (!localSel) GdiTheme.accent else GdiTheme.text, GdiTheme.fontSmallBold(dpi), DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX)
        newHits += RectHit(segL, segT, mid, segB, "ed:local") {
            if (kind != ServerKind.LOCAL) {
                kind = ServerKind.LOCAL
                editLocation?.let { SetWindowTextW(it, CompanionPaths.defaultVaultDir()) }
                syncFieldVisibility()
                InvalidateRect(dialogHwnd, null, 0)
            }
        }
        newHits += RectHit(mid, segT, segR, segB, "ed:remote") {
            if (kind != ServerKind.REMOTE) {
                kind = ServerKind.REMOTE
                editLocation?.let { SetWindowTextW(it, "https://") }
                syncFieldVisibility()
                InvalidateRect(dialogHwnd, null, 0)
            }
        }

        // Field labels
        c.drawText("Display name", c.s(22), c.s(76), w - c.s(22), c.s(96), GdiTheme.textSecondary, GdiTheme.fontSmallBold(dpi))
        c.drawText(
            if (kind == ServerKind.LOCAL) "Local vault directory" else "Server URL",
            c.s(22),
            c.s(142),
            w - c.s(22),
            c.s(162),
            GdiTheme.textSecondary,
            GdiTheme.fontSmallBold(dpi),
        )

        if (kind == ServerKind.LOCAL) {
            val browseId = "ed:browse"
            c.drawPillButton(c.s(388), c.s(162), c.s(482), c.s(194), "Browse…", hoveredId == browseId)
            newHits += RectHit(c.s(388), c.s(162), c.s(482), c.s(194), browseId) {
                val cur = readEdit(editLocation).ifBlank { CompanionPaths.homeDir() }
                val picked = WindowsPlatform.pickDirectory(cur)
                if (!picked.isNullOrBlank()) {
                    editLocation?.let { SetWindowTextW(it, picked) }
                }
            }
            c.drawText("Localhost port (127.0.0.1 only)", c.s(22), c.s(208), c.s(280), c.s(228), GdiTheme.textSecondary, GdiTheme.fontSmallBold(dpi))
            c.drawText("No auth · never exposed outside localhost", c.s(148), c.s(230), w - c.s(22), c.s(258), GdiTheme.green, GdiTheme.fontSmall(dpi))

            c.fillBox(c.s(22), c.s(274), w - c.s(22), c.s(274) + maxOf(1, c.s(1)), GdiTheme.border)
            drawModule(c, w, 286, "ed:ai", "AI", "Robots, with their tab, settings and MCP.", aiEnabled, newHits) { aiEnabled = !aiEnabled }
            val pushUrl = "http://127.0.0.1:${CompanionApp.currentConfig().activityPluginPort}/mcp"
            drawModule(c, w, 336, "ed:aw", "ActivityWatch", "Shows ActivityWatch time sent to $pushUrl", activityWatchEnabled, newHits) {
                activityWatchEnabled = !activityWatchEnabled
            }
        } else {
            c.drawText("Zero background phone-home — connects only when you open it.", c.s(22), c.s(208), w - c.s(22), c.s(230), GdiTheme.textMuted, GdiTheme.fontSmall(dpi))
        }

        // Bottom buttons
        val divH = maxOf(1, c.s(1))
        c.fillBox(0, height - c.s(56), w, height - c.s(56) + divH, GdiTheme.border)
        val cancelId = "ed:cancel"
        val saveId = "ed:save"
        c.drawPillButton(w - c.s(212), height - c.s(44), w - c.s(120), height - c.s(12), "Cancel", hoveredId == cancelId)
        c.drawPillButton(w - c.s(110), height - c.s(44), w - c.s(22), height - c.s(12), "Save", hoveredId == saveId, primary = true)
        newHits += RectHit(w - c.s(212), height - c.s(44), w - c.s(120), height - c.s(12), cancelId) { closeDialog() }
        newHits += RectHit(w - c.s(110), height - c.s(44), w - c.s(22), height - c.s(12), saveId) { submit() }
        return newHits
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
                val dpi = WindowsPlatform.getWindowDpi(h)
                currentDpi = dpi

                val c = GfxCanvas(hdc, dpi)
                try {
                    hits = draw(c, w, height)
                } finally {
                    c.close()
                }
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
