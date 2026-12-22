package space.ditto.companion

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.wcstr
import platform.windows.BeginPaint
import platform.windows.BitBlt
import platform.windows.CreateCompatibleBitmap
import platform.windows.CreateCompatibleDC
import platform.windows.CreateWindowExW
import platform.windows.DefWindowProcW
import platform.windows.DeleteDC
import platform.windows.DeleteObject
import platform.windows.EndPaint
import platform.windows.GetClientRect
import platform.windows.GetCursorPos
import platform.windows.GetModuleHandleW
import platform.windows.GetTickCount64
import platform.windows.GetWindowRect
import platform.windows.HDC
import platform.windows.HWND
import platform.windows.IDC_ARROW
import platform.windows.IDC_HAND
import platform.windows.InvalidateRect
import platform.windows.IsWindowVisible
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.LoadCursorW
import platform.windows.PAINTSTRUCT
import platform.windows.POINT
import platform.windows.RECT
import platform.windows.RegisterClassExW
import platform.windows.SRCCOPY
import platform.windows.SWP_NOACTIVATE
import platform.windows.SWP_SHOWWINDOW
import platform.windows.SW_HIDE
import platform.windows.SelectObject
import platform.windows.SetCursor
import platform.windows.SetForegroundWindow
import platform.windows.SetWindowPos
import platform.windows.ShowWindow
import platform.windows.TME_LEAVE
import platform.windows.TRACKMOUSEEVENT
import platform.windows.TrackMouseEvent
import platform.windows.UINT
import platform.windows.VK_ESCAPE
import platform.windows.WA_INACTIVE
import platform.windows.WM_ACTIVATE
import platform.windows.WM_ERASEBKGND
import platform.windows.WM_KEYDOWN
import platform.windows.WM_LBUTTONUP
import platform.windows.WM_MOUSELEAVE
import platform.windows.WM_MOUSEMOVE
import platform.windows.WM_PAINT
import platform.windows.WNDCLASSEXW
import platform.windows.WPARAM
import platform.windows.WS_CLIPSIBLINGS
import platform.windows.WS_EX_NOACTIVATE
import platform.windows.WS_EX_TOOLWINDOW
import platform.windows.WS_EX_TOPMOST
import platform.windows.WS_POPUP
import kotlin.math.roundToInt

/**
 * DPI-aware, GDI+ anti-aliased dark Material 3 system tray popup window with native hover flyouts,
 * matching the original dittoSPACE companion mockup (`docs/mockups/companion.html`).
 */
@OptIn(ExperimentalForeignApi::class)
object TrayPopupWindow {
    private const val MAIN_CLASS = "DittoSpaceTrayPopup"
    private const val FLY_CLASS = "DittoSpaceTrayFlyout"
    // Sizes from the companion mockup: `.wmenu`, `.wmi`, `.wsep`.
    internal const val MAIN_WIDTH_DP = 308
    internal const val FLY_WIDTH_DP = 280
    private const val PAD_DP = 5 // 1 border + 4 padding
    private const val FLY_GAP_DP = 6

    private var classesRegistered = false
    private var mainHwnd: HWND? = null
    private var flyHwnd: HWND? = null

    private var currentDpi: Int = 96
    private var currentWorkArea: WorkAreaRect = WorkAreaRect(0, 0, 1920, 1080)

    private var entries: List<TrayEntry> = emptyList()
    private var rowBounds: List<Pair<Int, Int>> = emptyList()
    private var hoveredIndex: Int = -1
    private var hiddenAt: ULong = 0u
    private var trackingMain = false

    private var flyEntries: List<TrayEntry> = emptyList()
    private var flyBounds: List<Pair<Int, Int>> = emptyList()
    private var flyParentIndex: Int = -1
    private var flyHoveredIndex: Int = -1
    private var trackingFly = false

    private var onAction: ((TrayAction) -> Unit)? = null

    private fun s(dp: Int, dpi: Int = currentDpi): Int = (dp * dpi / 96f).roundToInt()

    private fun entryHeightPx(e: TrayEntry, dpi: Int): Int = when (e) {
        is TrayEntry.Header -> s(56, dpi)
        is TrayEntry.Separator -> s(9, dpi)
        is TrayEntry.Row -> s(34, dpi)
    }

    internal fun computeLayout(list: List<TrayEntry>, dpi: Int): Pair<Int, List<Pair<Int, Int>>> {
        val pad = s(PAD_DP, dpi)
        var y = pad
        val bounds = mutableListOf<Pair<Int, Int>>()
        for (e in list) {
            val h = entryHeightPx(e, dpi)
            bounds += y to (y + h)
            y += h
        }
        return (y + pad) to bounds
    }

    fun isVisible(): Boolean {
        val h = mainHwnd ?: return false
        return IsWindowVisible(h) != 0
    }

    /** True right after the popup closed, including when the press on the tray icon closed it. */
    fun wasJustDismissed(): Boolean = GetTickCount64() - hiddenAt < 250u

    fun hide() {
        if (isVisible()) hiddenAt = GetTickCount64()
        hideFlyout()
        mainHwnd?.let { ShowWindow(it, SW_HIDE) }
        hoveredIndex = -1
        trackingMain = false
    }

    private fun hideFlyout() {
        flyHwnd?.let { ShowWindow(it, SW_HIDE) }
        flyEntries = emptyList()
        flyBounds = emptyList()
        flyParentIndex = -1
        flyHoveredIndex = -1
        trackingFly = false
    }

    fun show(list: List<TrayEntry>, dispatch: (TrayAction) -> Unit) {
        memScoped {
            ensureWindows()
            val h = mainHwnd ?: return
            hideFlyout()

            val pt = alloc<POINT>()
            GetCursorPos(pt.ptr)
            val dpi = WindowsPlatform.getPointDpi(pt.x, pt.y)
            val wa = WindowsPlatform.getMonitorWorkArea(pt.x, pt.y)
            currentDpi = dpi
            currentWorkArea = wa

            entries = list
            onAction = dispatch
            hoveredIndex = -1

            val widthPx = s(MAIN_WIDTH_DP, dpi)
            val (totalH, bounds) = computeLayout(list, dpi)
            rowBounds = bounds
            val margin = s(8, dpi)
            val offset = s(12, dpi)

            var x = pt.x - widthPx / 2
            var y = pt.y - totalH - offset
            if (x + widthPx > wa.right - margin) x = wa.right - widthPx - margin
            if (x < wa.left + margin) x = wa.left + margin
            if (y < wa.top + margin) y = pt.y + offset
            if (y + totalH > wa.bottom - margin) y = wa.bottom - totalH - margin

            SetWindowPos(h, null, x, y, widthPx, totalH, SWP_SHOWWINDOW.toUInt())
            SetForegroundWindow(h)
            InvalidateRect(h, null, 0)
        }
    }

    private fun showFlyoutForRow(parentIdx: Int) {
        val row = entries.getOrNull(parentIdx) as? TrayEntry.Row ?: return
        if (!row.hasSubmenu || row.submenu.isEmpty()) {
            hideFlyout()
            return
        }
        if (flyParentIndex == parentIdx && flyHwnd?.let { IsWindowVisible(it) != 0 } == true) {
            return
        }
        val mainH = mainHwnd ?: return
        val flyH = flyHwnd ?: return

        memScoped {
            val mainRc = alloc<RECT>()
            GetWindowRect(mainH, mainRc.ptr)

            val dpi = currentDpi
            val flyW = s(FLY_WIDTH_DP, dpi)
            val (totalH, bounds) = computeLayout(row.submenu, dpi)
            flyEntries = row.submenu
            flyBounds = bounds
            flyParentIndex = parentIdx
            flyHoveredIndex = -1

            val rowTopRel = rowBounds.getOrNull(parentIdx)?.first ?: s(PAD_DP, dpi)
            val gap = s(FLY_GAP_DP, dpi)
            val margin = s(8, dpi)
            val wa = currentWorkArea

            // Open to the left of main panel (like original mockup), flip right if near left screen edge.
            var fx = mainRc.left - gap - flyW
            if (fx < wa.left + margin) {
                fx = mainRc.right + gap
            }
            if (fx + flyW > wa.right - margin) {
                fx = wa.right - flyW - margin
            }
            var fy = mainRc.top + rowTopRel - s(PAD_DP, dpi)
            if (fy + totalH > wa.bottom - margin) fy = wa.bottom - totalH - margin
            if (fy < wa.top + margin) fy = wa.top + margin

            SetWindowPos(flyH, null, fx, fy, flyW, totalH, (SWP_SHOWWINDOW or SWP_NOACTIVATE).toUInt())
            InvalidateRect(flyH, null, 0)
        }
    }

    private fun ensureWindows() {
        memScoped {
            val hInst = GetModuleHandleW(null)
            if (!classesRegistered) {
                val wcMain = alloc<WNDCLASSEXW>()
                wcMain.cbSize = sizeOf<WNDCLASSEXW>().toUInt()
                wcMain.lpfnWndProc = staticCFunction(::trayPopupWndProc)
                wcMain.hInstance = hInst
                wcMain.lpszClassName = MAIN_CLASS.wcstr.ptr
                wcMain.hCursor = LoadCursorW(null, IDC_ARROW)
                RegisterClassExW(wcMain.ptr)

                val wcFly = alloc<WNDCLASSEXW>()
                wcFly.cbSize = sizeOf<WNDCLASSEXW>().toUInt()
                wcFly.lpfnWndProc = staticCFunction(::trayFlyoutWndProc)
                wcFly.hInstance = hInst
                wcFly.lpszClassName = FLY_CLASS.wcstr.ptr
                wcFly.hCursor = LoadCursorW(null, IDC_ARROW)
                RegisterClassExW(wcFly.ptr)

                classesRegistered = true
            }
            if (mainHwnd == null) {
                val created = CreateWindowExW(
                    (WS_EX_TOPMOST or WS_EX_TOOLWINDOW).toUInt(),
                    MAIN_CLASS,
                    "dittoSPACE",
                    WS_POPUP or WS_CLIPSIBLINGS.toUInt(),
                    0,
                    0,
                    MAIN_WIDTH_DP,
                    200,
                    null,
                    null,
                    hInst,
                    null,
                )
                mainHwnd = created
                if (created != null) {
                    WindowsPlatform.enableRoundedCorners(created, GdiTheme.popupBorder)
                }
            }
            if (flyHwnd == null) {
                val created = CreateWindowExW(
                    (WS_EX_TOPMOST or WS_EX_TOOLWINDOW or WS_EX_NOACTIVATE).toUInt(),
                    FLY_CLASS,
                    "dittoSPACE",
                    WS_POPUP or WS_CLIPSIBLINGS.toUInt(),
                    0,
                    0,
                    FLY_WIDTH_DP,
                    160,
                    null,
                    null,
                    hInst,
                    null,
                )
                flyHwnd = created
                if (created != null) {
                    WindowsPlatform.enableRoundedCorners(created, GdiTheme.popupBorder)
                }
            }
        }
    }

    private fun hitIndex(list: List<TrayEntry>, bounds: List<Pair<Int, Int>>, y: Int): Int {
        for (i in list.indices) {
            val (top, bot) = bounds.getOrNull(i) ?: continue
            if (y in top until bot) {
                return when (list[i]) {
                    is TrayEntry.Header, is TrayEntry.Row -> i
                    is TrayEntry.Separator -> -1
                }
            }
        }
        return -1
    }

    internal fun handleMainMessage(h: HWND, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
        when (msg.toInt()) {
            WM_ERASEBKGND -> return 1
            WM_ACTIVATE -> {
                if ((wParam.toInt() and 0xFFFF) == WA_INACTIVE) {
                    // Don't dismiss if focus somehow touched our own flyout window
                    val otherRaw = lParam.toLong()
                    val flyRaw = flyHwnd?.rawValue?.toLong() ?: -1L
                    if (otherRaw != flyRaw) {
                        hide()
                    }
                }
                return 0
            }
            WM_KEYDOWN -> {
                if (wParam.toInt() == VK_ESCAPE) {
                    hide()
                    return 0
                }
            }
            WM_MOUSEMOVE -> {
                if (!trackingMain) {
                    memScoped {
                        val tme = alloc<TRACKMOUSEEVENT>()
                        tme.cbSize = sizeOf<TRACKMOUSEEVENT>().toUInt()
                        tme.dwFlags = TME_LEAVE.toUInt()
                        tme.hwndTrack = h
                        TrackMouseEvent(tme.ptr)
                    }
                    trackingMain = true
                }
                val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                val next = hitIndex(entries, rowBounds, y)
                if (next != hoveredIndex) {
                    hoveredIndex = next
                    InvalidateRect(h, null, 0)
                    val row = entries.getOrNull(next) as? TrayEntry.Row
                    if (row != null && row.hasSubmenu && row.submenu.isNotEmpty()) {
                        showFlyoutForRow(next)
                    } else {
                        hideFlyout()
                    }
                }
                SetCursor(LoadCursorW(null, if (next >= 0) IDC_HAND else IDC_ARROW))
                return 0
            }
            WM_MOUSELEAVE -> {
                trackingMain = false
                // Keep parent row highlighted while cursor is over the open flyout!
                if (flyParentIndex >= 0 && flyHwnd?.let { IsWindowVisible(it) != 0 } == true) {
                    if (hoveredIndex != flyParentIndex) {
                        hoveredIndex = flyParentIndex
                        InvalidateRect(h, null, 0)
                    }
                } else if (hoveredIndex != -1) {
                    hoveredIndex = -1
                    InvalidateRect(h, null, 0)
                }
                return 0
            }
            WM_LBUTTONUP -> {
                val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                val idx = hitIndex(entries, rowBounds, y)
                if (idx in entries.indices) {
                    val action = when (val e = entries[idx]) {
                        is TrayEntry.Header -> e.action
                        is TrayEntry.Row -> {
                            // Clicking a submenu trigger row opens its flyout (or triggers default if already open)
                            if (e.hasSubmenu && e.submenu.isNotEmpty() && flyParentIndex != idx) {
                                showFlyoutForRow(idx)
                                return 0
                            }
                            e.action
                        }
                        is TrayEntry.Separator -> null
                    }
                    hide()
                    if (action != null) onAction?.invoke(action)
                }
                return 0
            }
            WM_PAINT -> {
                paintPanel(h, entries, rowBounds, hoveredIndex, flyParentIndex)
                return 0
            }
        }
        return DefWindowProcW(h, msg, wParam, lParam)
    }

    internal fun handleFlyoutMessage(h: HWND, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
        when (msg.toInt()) {
            WM_ERASEBKGND -> return 1
            WM_MOUSEMOVE -> {
                if (!trackingFly) {
                    memScoped {
                        val tme = alloc<TRACKMOUSEEVENT>()
                        tme.cbSize = sizeOf<TRACKMOUSEEVENT>().toUInt()
                        tme.dwFlags = TME_LEAVE.toUInt()
                        tme.hwndTrack = h
                        TrackMouseEvent(tme.ptr)
                    }
                    trackingFly = true
                }
                val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                val next = hitIndex(flyEntries, flyBounds, y)
                if (next != flyHoveredIndex) {
                    flyHoveredIndex = next
                    InvalidateRect(h, null, 0)
                }
                SetCursor(LoadCursorW(null, if (next >= 0) IDC_HAND else IDC_ARROW))
                return 0
            }
            WM_MOUSELEAVE -> {
                trackingFly = false
                if (flyHoveredIndex != -1) {
                    flyHoveredIndex = -1
                    InvalidateRect(h, null, 0)
                }
                return 0
            }
            WM_LBUTTONUP -> {
                val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
                val idx = hitIndex(flyEntries, flyBounds, y)
                if (idx in flyEntries.indices) {
                    val action = (flyEntries[idx] as? TrayEntry.Row)?.action
                    hide()
                    if (action != null) onAction?.invoke(action)
                }
                return 0
            }
            WM_PAINT -> {
                paintPanel(h, flyEntries, flyBounds, flyHoveredIndex, -1)
                return 0
            }
        }
        return DefWindowProcW(h, msg, wParam, lParam)
    }

    private fun paintPanel(
        h: HWND,
        list: List<TrayEntry>,
        bounds: List<Pair<Int, Int>>,
        hovered: Int,
        activeSubParent: Int,
    ) {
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
                    val canvas = GfxCanvas(memDc, currentDpi)
                    try {
                        drawPanelContents(canvas, w, height, list, bounds, hovered, activeSubParent)
                    } finally {
                        canvas.close()
                    }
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

    internal fun drawPanelContents(
        c: GfxCanvas,
        w: Int,
        h: Int,
        list: List<TrayEntry>,
        bounds: List<Pair<Int, Int>>,
        hovered: Int,
        activeSubParent: Int,
    ) {
        val dpi = c.dpi
        // Fill crisp dark mockup panel (Windows 11 DWM clips outer corners & draws native shadow + border)
        c.fillBox(0, 0, w, h, GdiTheme.bgPopup)

        val rowL = c.s(PAD_DP)
        val rowR = w - rowL
        val rowRadius = c.sf(4f)
        val gutterL = rowL + c.s(12)
        val gutterW = c.s(18)
        val labelL = gutterL + gutterW + c.s(12)
        val textR = rowR - c.s(12)
        val iconSize = c.sf(16f)

        for (i in list.indices) {
            val (top, bot) = bounds.getOrNull(i) ?: continue
            val highlighted = i == hovered || (activeSubParent >= 0 && i == activeSubParent)
            val cy = (top + bot) / 2f

            when (val e = list[i]) {
                is TrayEntry.Header -> {
                    if (highlighted) {
                        c.drawRoundRect(rowL, top, rowR, bot, rowRadius, GdiTheme.popupHover)
                    }
                    c.drawDittoBadge(gutterL, (cy - gutterW / 2f).roundToInt(), gutterW, e.badge)
                    val titleT = top + c.s(10)
                    val titleB = titleT + c.s(20)
                    c.drawText(e.title, labelL, titleT, textR, titleB, GdiTheme.popupText, GdiTheme.fontSection(dpi))
                    var subL = labelL
                    if (e.dot != TrayDotTone.NONE) {
                        c.fillCircle(labelL + c.sf(4.6f), titleB + c.sf(8.3f), c.sf(4.4f), GdiTheme.dotColor(e.dot))
                        subL += c.s(13)
                    }
                    c.drawText(e.subtitle, subL, titleB, textR, titleB + c.s(16), GdiTheme.popupMuted, GdiTheme.fontSmall(dpi))
                }

                is TrayEntry.Separator -> {
                    val lineT = top + c.s(4)
                    c.fillBox(rowL, lineT, rowR, lineT + maxOf(1, c.s(1)), GdiTheme.popupSep)
                }

                is TrayEntry.Row -> {
                    if (highlighted) {
                        c.drawRoundRect(rowL, top, rowR, bot, rowRadius, GdiTheme.popupHover)
                    }
                    val gutterCx = gutterL + gutterW / 2f
                    val iconPath = when (e.icon) {
                        TrayIcon.QUIET -> MaterialIcons.BEDTIME_FILLED
                        TrayIcon.PAUSE -> MaterialIcons.PAUSE
                        TrayIcon.PLAY -> MaterialIcons.PLAY
                        TrayIcon.APPS -> MaterialIcons.COMPUTER
                        TrayIcon.OPEN_IN_NEW -> MaterialIcons.OPEN_IN_NEW
                        TrayIcon.NONE -> null
                    }
                    when {
                        iconPath != null -> c.drawIcon(iconPath, gutterCx - iconSize / 2f, cy - iconSize / 2f, iconSize, GdiTheme.popupIcon)
                        e.checked -> c.drawCheckmark(gutterCx, cy, c.sf(11f), GdiTheme.popupCheck)
                        e.dot != TrayDotTone.NONE -> c.fillCircle(gutterCx, cy, c.sf(4.4f), GdiTheme.dotColor(e.dot))
                    }

                    // Right text first, so the label is cut before it.
                    val right = if (e.hasSubmenu) "${e.right} ›".trim() else e.right
                    var labelR = textR
                    if (right.isNotEmpty()) {
                        val font = GdiTheme.fontSmall(dpi)
                        val rightL = textR - c.measureText(right, font)
                        c.drawText(right, rightL, top, textR + c.s(2), bot, GdiTheme.popupMuted, font)
                        labelR = rightL - c.s(12)
                    }
                    val labelColor = if (e.danger && highlighted) GdiTheme.red else GdiTheme.popupText
                    c.drawText(e.label, labelL, top, labelR, bot, labelColor, GdiTheme.fontBody(dpi))
                }
            }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trayPopupWndProc(hwnd: HWND?, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
    if (hwnd == null) return 0
    return TrayPopupWindow.handleMainMessage(hwnd, msg, wParam, lParam)
}

@OptIn(ExperimentalForeignApi::class)
private fun trayFlyoutWndProc(hwnd: HWND?, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
    if (hwnd == null) return 0
    return TrayPopupWindow.handleFlyoutMessage(hwnd, msg, wParam, lParam)
}
