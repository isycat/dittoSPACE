package space.ditto.companion

import kotlin.math.roundToInt
import kotlinx.cinterop.alloc
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.wcstr
import platform.windows.CreateWindowExW
import platform.windows.DefWindowProcW
import platform.windows.GetCursorPos
import platform.windows.GetDC
import platform.windows.GetModuleHandleW
import platform.windows.GetTickCount64
import platform.windows.GetWindowRect
import platform.windows.HWND
import platform.windows.IDC_ARROW
import platform.windows.IDC_HAND
import platform.windows.InvalidateRect
import platform.windows.IsWindowVisible
import platform.windows.LoadCursorW
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.POINT
import platform.windows.RECT
import platform.windows.RegisterClassExW
import platform.windows.ReleaseDC
import platform.windows.SetCursor
import platform.windows.SetForegroundWindow
import platform.windows.SetWindowPos
import platform.windows.ShowWindow
import platform.windows.SW_HIDE
import platform.windows.SWP_NOACTIVATE
import platform.windows.SWP_SHOWWINDOW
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
import platform.windows.VK_RIGHT
import platform.windows.VK_SPACE
import platform.windows.VK_UP
import platform.windows.WA_INACTIVE
import platform.windows.WM_ACTIVATE
import platform.windows.WM_CHAR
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

/**
 * The tray icon's menu and its flyouts, drawn by hand so that they look like the rest of dittoSPACE at any DPI.
 */
@OptIn(ExperimentalForeignApi::class)
object TrayPopupWindow {
    private const val MAIN_CLASS = "DittoSpaceTrayPopup"
    private const val FLY_CLASS = "DittoSpaceTrayFlyout"
    private const val PAD_DP = 5 // 1 border + 4 padding
    private const val FLY_GAP_DP = 4
    private const val ROW_PAD_DP = 12
    private const val ICON_DP = 18
    private const val GAP_DP = 10
    private const val MARK_DP = 24
    private const val DOT_DP = 8
    private const val MIN_WIDTH_DP = 200
    private const val MAX_WIDTH_DP = 360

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
        is TrayEntry.Header -> s(40, dpi)
        is TrayEntry.Separator -> s(7, dpi)
        is TrayEntry.Row -> s(32, dpi)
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

    /** As wide as its longest row needs, within limits. */
    internal fun widthPx(list: List<TrayEntry>, dpi: Int): Int {
        val screen = GetDC(null) ?: return s(MAX_WIDTH_DP, dpi)
        try {
            val c = GfxCanvas(screen, dpi)
            val inner = list.maxOfOrNull { e ->
                when (e) {
                    is TrayEntry.Separator -> 0
                    is TrayEntry.Header -> c.s(MARK_DP + GAP_DP * 2 + DOT_DP) + maxOf(
                        c.measureText(e.title, GdiTheme.fontBold(dpi)),
                        c.measureText(e.subtitle, GdiTheme.fontMicro(dpi)),
                    )
                    is TrayEntry.Row -> {
                        val right = if (e.right.isEmpty()) 0 else c.measureText(e.right, GdiTheme.fontBody(dpi)) + c.s(24)
                        val icon = if (e.checked || iconPath(e.icon) != null) c.s(ICON_DP + GAP_DP) else 0
                        icon + c.measureText(e.label, GdiTheme.fontBody(dpi)) + right + if (e.hasSubmenu) c.s(ICON_DP + GAP_DP) else 0
                    }
                }
            } ?: 0
            return (inner + c.s((PAD_DP + ROW_PAD_DP) * 2) + c.s(2)).coerceIn(s(MIN_WIDTH_DP, dpi), s(MAX_WIDTH_DP, dpi))
        } finally {
            ReleaseDC(null, screen)
        }
    }

    private fun iconPath(icon: TrayIcon): String? = when (icon) {
        TrayIcon.QUIET -> MaterialIcons.DO_NOT_DISTURB
        TrayIcon.PAUSE -> MaterialIcons.PAUSE
        TrayIcon.PLAY -> MaterialIcons.PLAY
        TrayIcon.OPEN_IN_NEW -> MaterialIcons.OPEN_IN_NEW
        TrayIcon.NONE -> null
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

            val widthPx = widthPx(list, dpi)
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
            val flyW = widthPx(row.submenu, dpi)
            val (totalH, bounds) = computeLayout(row.submenu, dpi)
            flyEntries = row.submenu
            flyBounds = bounds
            flyParentIndex = parentIdx
            flyHoveredIndex = -1

            val rowTopRel = rowBounds.getOrNull(parentIdx)?.first ?: s(PAD_DP, dpi)
            val gap = s(FLY_GAP_DP, dpi)
            val margin = s(8, dpi)
            val wa = currentWorkArea

            // Open to the left of the menu, flip right if near left screen edge.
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
                    MAX_WIDTH_DP,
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
                    MAX_WIDTH_DP,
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

    private fun isInteractive(e: TrayEntry): Boolean = e !is TrayEntry.Separator

    private fun entryLabel(e: TrayEntry): String = when (e) {
        is TrayEntry.Header -> e.title
        is TrayEntry.Row -> e.label
        is TrayEntry.Separator -> ""
    }

    private fun stepInteractive(list: List<TrayEntry>, current: Int, delta: Int): Int {
        val valid = list.indices.filter { isInteractive(list[it]) }
        if (valid.isEmpty()) return -1
        val pos = valid.indexOf(current)
        val nextPos = when {
            pos < 0 -> if (delta >= 0) 0 else valid.lastIndex
            else -> (pos + delta + valid.size) % valid.size
        }
        return valid[nextPos]
    }

    private fun jumpByChar(list: List<TrayEntry>, current: Int, ch: Char): Int {
        val target = ch.lowercaseChar()
        val valid = list.indices.filter { isInteractive(list[it]) }
        if (valid.isEmpty()) return -1
        val pos = valid.indexOf(current)
        val start = if (pos < 0) 0 else (pos + 1) % valid.size
        for (offset in valid.indices) {
            val idx = valid[(start + offset) % valid.size]
            val first = entryLabel(list[idx]).trimStart().firstOrNull { it.isLetterOrDigit() }?.lowercaseChar()
            if (first == target) return idx
        }
        return -1
    }

    private fun isFlyoutOpen(): Boolean =
        flyParentIndex >= 0 && flyEntries.isNotEmpty() && flyHwnd?.let { IsWindowVisible(it) != 0 } == true

    private fun activateEntry(list: List<TrayEntry>, idx: Int, isMain: Boolean) {
        if (idx !in list.indices) return
        val action = when (val e = list[idx]) {
            is TrayEntry.Header -> e.action
            is TrayEntry.Row -> {
                if (isMain && e.hasSubmenu && e.submenu.isNotEmpty() && flyParentIndex != idx) {
                    showFlyoutForRow(idx)
                    flyHoveredIndex = stepInteractive(flyEntries, -1, 1)
                    flyHwnd?.let { InvalidateRect(it, null, 0) }
                    return
                }
                e.action
            }
            is TrayEntry.Separator -> null
        }
        hide()
        if (action != null) onAction?.invoke(action)
    }

    internal fun hoveredIndexForTest(): Int = hoveredIndex
    internal fun flyHoveredIndexForTest(): Int = flyHoveredIndex
    internal fun flyParentIndexForTest(): Int = flyParentIndex
    internal fun mainHwndForTest(): HWND? = mainHwnd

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
                val vk = wParam.toInt()
                val flyOpen = isFlyoutOpen()
                when (vk) {
                    VK_ESCAPE -> {
                        if (flyOpen) {
                            hideFlyout()
                            InvalidateRect(h, null, 0)
                        } else {
                            hide()
                        }
                        return 0
                    }
                    VK_DOWN, VK_UP -> {
                        val delta = if (vk == VK_DOWN) 1 else -1
                        if (flyOpen) {
                            flyHoveredIndex = stepInteractive(flyEntries, flyHoveredIndex, delta)
                            flyHwnd?.let { InvalidateRect(it, null, 0) }
                        } else {
                            hoveredIndex = stepInteractive(entries, hoveredIndex, delta)
                            InvalidateRect(h, null, 0)
                        }
                        return 0
                    }
                    VK_HOME, VK_END -> {
                        val list = if (flyOpen) flyEntries else entries
                        val valid = list.indices.filter { isInteractive(list[it]) }
                        if (valid.isNotEmpty()) {
                            val idx = if (vk == VK_HOME) valid.first() else valid.last()
                            if (flyOpen) {
                                flyHoveredIndex = idx
                                flyHwnd?.let { InvalidateRect(it, null, 0) }
                            } else {
                                hoveredIndex = idx
                                InvalidateRect(h, null, 0)
                            }
                        }
                        return 0
                    }
                    VK_RIGHT -> {
                        if (!flyOpen) {
                            val row = entries.getOrNull(hoveredIndex) as? TrayEntry.Row
                            if (row != null && row.hasSubmenu && row.submenu.isNotEmpty()) {
                                showFlyoutForRow(hoveredIndex)
                                flyHoveredIndex = stepInteractive(flyEntries, -1, 1)
                                InvalidateRect(h, null, 0)
                                flyHwnd?.let { InvalidateRect(it, null, 0) }
                            }
                        }
                        return 0
                    }
                    VK_LEFT -> {
                        if (flyOpen) {
                            val backTo = flyParentIndex
                            hideFlyout()
                            if (backTo >= 0) hoveredIndex = backTo
                            InvalidateRect(h, null, 0)
                        }
                        return 0
                    }
                    VK_RETURN, VK_SPACE -> {
                        if (flyOpen) activateEntry(flyEntries, flyHoveredIndex, isMain = false)
                        else activateEntry(entries, hoveredIndex, isMain = true)
                        return 0
                    }
                }
            }
            WM_CHAR -> {
                val code = wParam.toInt()
                if (code >= 33 && code != 127) {
                    val ch = code.toChar()
                    if (isFlyoutOpen()) {
                        val next = jumpByChar(flyEntries, flyHoveredIndex, ch)
                        if (next >= 0) {
                            flyHoveredIndex = next
                            flyHwnd?.let { InvalidateRect(it, null, 0) }
                        }
                    } else {
                        val next = jumpByChar(entries, hoveredIndex, ch)
                        if (next >= 0) {
                            hoveredIndex = next
                            InvalidateRect(h, null, 0)
                        }
                    }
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
        paintBuffered(h, currentDpi) { c, w, height -> drawPanelContents(c, w, height, list, bounds, hovered, activeSubParent) }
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
        // Windows rounds the corners and adds the shadow and the border.
        c.fillBox(0, 0, w, h, GdiTheme.surfaceLow)

        val rowL = c.s(PAD_DP)
        val rowR = w - rowL
        val rowRadius = c.sf(8f)
        val textL = rowL + c.s(ROW_PAD_DP)
        val textR = rowR - c.s(ROW_PAD_DP)
        val icon = c.sf(ICON_DP.toFloat())

        for (i in list.indices) {
            val (top, bot) = bounds.getOrNull(i) ?: continue
            val open = activeSubParent >= 0 && i == activeSubParent
            val cy = (top + bot) / 2f

            when (val e = list[i]) {
                is TrayEntry.Header -> {
                    if (i == hovered) c.drawRoundRect(rowL, top, rowR, bot, rowRadius, GdiTheme.hover)
                    c.drawMark(textL.toFloat(), cy - c.sf(MARK_DP / 2f), c.sf(MARK_DP.toFloat()))
                    val labelL = textL + c.s(MARK_DP + GAP_DP)
                    val dot = c.sf(DOT_DP.toFloat())
                    val labelR = textR - c.s(DOT_DP + GAP_DP)
                    val mid = top + c.s(21)
                    c.drawText(e.title, labelL, mid - c.s(18), labelR, mid, GdiTheme.onSurface, GdiTheme.fontBold(dpi))
                    c.drawText(e.subtitle, labelL, mid, labelR, mid + c.s(15), GdiTheme.onSurfaceVariant, GdiTheme.fontMicro(dpi))
                    if (e.dot != TrayDotTone.NONE) c.fillCircle(textR - dot / 2f, cy, dot / 2f, GdiTheme.dotColor(e.dot))
                }

                is TrayEntry.Separator -> {
                    val lineT = top + c.s(3)
                    c.fillBox(rowL + c.s(10), lineT, rowR - c.s(10), lineT + maxOf(1, c.s(1)), GdiTheme.outlineVariant)
                }

                is TrayEntry.Row -> {
                    when {
                        e.checked || open -> c.drawRoundRect(rowL, top, rowR, bot, rowRadius, GdiTheme.selected)
                        i == hovered -> c.drawRoundRect(rowL, top, rowR, bot, rowRadius, GdiTheme.hover)
                    }
                    val fg = if (e.checked || open) GdiTheme.onSelected else GdiTheme.onSurface
                    var labelL = textL
                    val path = iconPath(e.icon)
                    if (path != null) {
                        c.drawIcon(path, textL.toFloat(), cy - icon / 2f, icon, GdiTheme.onSurfaceVariant)
                        labelL += c.s(ICON_DP + GAP_DP)
                    }

                    // Right elements first (submenu arrow, right label, checkmark), so the label is cut before them.
                    var labelR = textR
                    if (e.hasSubmenu) {
                        c.drawIcon(MaterialIcons.ARROW_RIGHT, textR - icon, cy - icon / 2f, icon, fg)
                        labelR -= c.s(ICON_DP + GAP_DP)
                    }
                    if (e.right.isNotEmpty()) {
                        val font = GdiTheme.fontBody(dpi)
                        val rightL = labelR - c.measureText(e.right, font)
                        c.drawText(e.right, rightL, top, labelR + c.s(2), bot, GdiTheme.onSurfaceVariant, font)
                        labelR = rightL - c.s(12)
                    }
                    if (e.checked) {
                        c.drawCheckmark(labelR - icon / 2f, cy, c.sf(12f), fg)
                        labelR -= c.s(ICON_DP + GAP_DP)
                    }
                    c.drawText(e.label, labelL, top, labelR + c.s(1), bot, if (e.danger) GdiTheme.error else fg, GdiTheme.fontBody(dpi))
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
