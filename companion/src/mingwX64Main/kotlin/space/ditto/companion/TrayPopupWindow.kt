package space.ditto.companion

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.wcstr
import platform.windows.BeginPaint
import platform.windows.BitBlt
import platform.windows.CreateCompatibleBitmap
import platform.windows.CreateCompatibleDC
import platform.windows.CreateWindowExW
import platform.windows.DT_END_ELLIPSIS
import platform.windows.DT_LEFT
import platform.windows.DT_NOPREFIX
import platform.windows.DT_RIGHT
import platform.windows.DT_SINGLELINE
import platform.windows.DT_VCENTER
import platform.windows.DefWindowProcW
import platform.windows.DeleteDC
import platform.windows.DeleteObject
import platform.windows.EndPaint
import platform.windows.GetClientRect
import platform.windows.GetCursorPos
import platform.windows.GetModuleHandleW
import platform.windows.HDC
import platform.windows.HWND
import platform.windows.IDC_ARROW
import platform.windows.IDC_HAND
import platform.windows.InvalidateRect
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.LoadCursorW
import platform.windows.PAINTSTRUCT
import platform.windows.POINT
import platform.windows.RECT
import platform.windows.RegisterClassExW
import platform.windows.SPI_GETWORKAREA
import platform.windows.SRCCOPY
import platform.windows.SWP_SHOWWINDOW
import platform.windows.SW_HIDE
import platform.windows.SelectObject
import platform.windows.SetCursor
import platform.windows.SetForegroundWindow
import platform.windows.SetWindowPos
import platform.windows.ShowWindow
import platform.windows.SystemParametersInfoW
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
import platform.windows.WS_EX_TOOLWINDOW
import platform.windows.WS_EX_TOPMOST
import platform.windows.WS_POPUP
import kotlinx.cinterop.sizeOf

/**
 * Custom-drawn dark Material 3 system tray popup window.
 * Clicking the server name header opens the default browser for that server.
 */
@OptIn(ExperimentalForeignApi::class)
object TrayPopupWindow {
    private const val CLASS_NAME = "DittoSpaceTrayPopup"
    private const val WIDTH = 312
    private const val PAD = 8

    private var classRegistered = false
    private var hwnd: HWND? = null
    private var entries: List<TrayEntry> = emptyList()
    private var rowBounds: List<Pair<Int, Int>> = emptyList() // (top, bottom) per entry
    private var hoveredIndex: Int = -1
    private var trackingMouse = false
    private var onAction: ((TrayAction) -> Unit)? = null

    private fun entryHeight(e: TrayEntry): Int = when (e) {
        is TrayEntry.Header -> 58
        is TrayEntry.Separator -> 13
        is TrayEntry.SectionLabel -> 24
        is TrayEntry.Row -> 34
    }

    private fun computeLayout(list: List<TrayEntry>): Pair<Int, List<Pair<Int, Int>>> {
        var y = PAD
        val bounds = mutableListOf<Pair<Int, Int>>()
        for (e in list) {
            val h = entryHeight(e)
            bounds += y to (y + h)
            y += h
        }
        return (y + PAD) to bounds
    }

    fun isVisible(): Boolean {
        val h = hwnd ?: return false
        return platform.windows.IsWindowVisible(h) != 0
    }

    fun hide() {
        hwnd?.let { ShowWindow(it, SW_HIDE) }
        hoveredIndex = -1
        trackingMouse = false
    }

    fun show(list: List<TrayEntry>, dispatch: (TrayAction) -> Unit) {
        memScoped {
            ensureWindow()
            val h = hwnd ?: return
            entries = list
            onAction = dispatch
            hoveredIndex = -1
            val (totalH, bounds) = computeLayout(list)
            rowBounds = bounds

            val pt = alloc<POINT>()
            GetCursorPos(pt.ptr)
            val wa = alloc<RECT>()
            SystemParametersInfoW(SPI_GETWORKAREA.toUInt(), 0u, wa.ptr, 0u)

            var x = pt.x - WIDTH / 2
            var y = pt.y - totalH - 12
            if (x + WIDTH > wa.right - 8) x = wa.right - WIDTH - 8
            if (x < wa.left + 8) x = wa.left + 8
            if (y < wa.top + 8) y = pt.y + 12
            if (y + totalH > wa.bottom - 8) y = wa.bottom - totalH - 8

            SetWindowPos(h, null, x, y, WIDTH, totalH, SWP_SHOWWINDOW.toUInt())
            SetForegroundWindow(h)
            InvalidateRect(h, null, 0)
        }
    }

    private fun ensureWindow() {
        memScoped {
            if (hwnd != null) return
            val hInst = GetModuleHandleW(null)
            if (!classRegistered) {
                val wc = alloc<WNDCLASSEXW>()
                wc.cbSize = sizeOf<WNDCLASSEXW>().toUInt()
                wc.lpfnWndProc = staticCFunction(::trayPopupWndProc)
                wc.hInstance = hInst
                wc.lpszClassName = CLASS_NAME.wcstr.ptr
                wc.hCursor = LoadCursorW(null, IDC_ARROW)
                RegisterClassExW(wc.ptr)
                classRegistered = true
            }
            val created = CreateWindowExW(
                (WS_EX_TOPMOST or WS_EX_TOOLWINDOW).toUInt(),
                CLASS_NAME,
                "dittoSPACE",
                WS_POPUP or WS_CLIPSIBLINGS.toUInt(),
                0,
                0,
                WIDTH,
                200,
                null,
                null,
                hInst,
                null,
            )
            hwnd = created
            if (created != null) {
                WindowsPlatform.enableRoundedCorners(created)
            }
        }
    }

    private fun hitIndex(y: Int): Int {
        for (i in entries.indices) {
            val (top, bot) = rowBounds.getOrNull(i) ?: continue
            if (y in top until bot) {
                return when (entries[i]) {
                    is TrayEntry.Header, is TrayEntry.Row -> i
                    else -> -1
                }
            }
        }
        return -1
    }

    internal fun handleMessage(h: HWND, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
        when (msg.toInt()) {
            WM_ERASEBKGND -> return 1
            WM_ACTIVATE -> {
                if ((wParam.toInt() and 0xFFFF) == WA_INACTIVE) {
                    hide()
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
                val y = (lParam.toInt() shr 16) and 0xFFFF
                val next = hitIndex(y)
                if (next != hoveredIndex) {
                    hoveredIndex = next
                    InvalidateRect(h, null, 0)
                }
                SetCursor(LoadCursorW(null, if (next >= 0) IDC_HAND else IDC_ARROW))
                return 0
            }
            WM_MOUSELEAVE -> {
                trackingMouse = false
                if (hoveredIndex != -1) {
                    hoveredIndex = -1
                    InvalidateRect(h, null, 0)
                }
                return 0
            }
            WM_LBUTTONUP -> {
                val y = (lParam.toInt() shr 16) and 0xFFFF
                val idx = hitIndex(y)
                if (idx in entries.indices) {
                    val action = when (val e = entries[idx]) {
                        is TrayEntry.Header -> e.action
                        is TrayEntry.Row -> e.action
                        else -> null
                    }
                    hide()
                    if (action != null) onAction?.invoke(action)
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
                val w = rc.right - rc.left
                val height = rc.bottom - rc.top

                val memDc = CreateCompatibleDC(hdc) ?: return
                val bmp = CreateCompatibleBitmap(hdc, w, height)
                val oldBmp = if (bmp != null) SelectObject(memDc, bmp) else null
                try {
                    drawContents(memDc, w, height)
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

    private fun drawContents(hdc: HDC, w: Int, h: Int) {
        GdiTheme.fillBox(hdc, 0, 0, w, h, GdiTheme.bgPopup)
        GdiTheme.drawRoundRect(hdc, 0, 0, w, h, 10, GdiTheme.bgPopup, GdiTheme.border, 1)

        for (i in entries.indices) {
            val (top, bot) = rowBounds.getOrNull(i) ?: continue
            val isHover = i == hoveredIndex
            when (val e = entries[i]) {
                is TrayEntry.Header -> {
                    if (isHover) {
                        GdiTheme.drawRoundRect(hdc, 6, top, w - 6, bot, 8, GdiTheme.bgHover)
                    }
                    GdiTheme.drawDittoBadge(hdc, 16, top + 13, 32)
                    val titleColor = if (isHover && e.clickable) GdiTheme.accent else GdiTheme.text
                    GdiTheme.drawText(
                        hdc,
                        e.title,
                        58,
                        top + 8,
                        w - 72,
                        top + 29,
                        titleColor,
                        GdiTheme.fontSection,
                    )
                    if (e.clickable) {
                        GdiTheme.drawText(
                            hdc,
                            "Open ↗",
                            w - 70,
                            top + 8,
                            w - 16,
                            top + 29,
                            if (isHover) GdiTheme.accent else GdiTheme.textMuted,
                            GdiTheme.fontSmall,
                            DT_RIGHT or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX,
                        )
                    }
                    if (e.dot != TrayDotTone.NONE) {
                        GdiTheme.drawCircle(hdc, 63, top + 39, 4, GdiTheme.dotColor(e.dot))
                    }
                    GdiTheme.drawText(
                        hdc,
                        e.subtitle,
                        74,
                        top + 29,
                        w - 16,
                        top + 49,
                        GdiTheme.textSecondary,
                        GdiTheme.fontSmall,
                    )
                }
                is TrayEntry.Separator -> {
                    val mid = (top + bot) / 2
                    GdiTheme.fillBox(hdc, 10, mid, w - 10, mid + 1, GdiTheme.border)
                }
                is TrayEntry.SectionLabel -> {
                    GdiTheme.drawText(
                        hdc,
                        e.text,
                        16,
                        top + 2,
                        w - 16,
                        bot,
                        GdiTheme.textMuted,
                        GdiTheme.fontMicro,
                    )
                }
                is TrayEntry.Row -> {
                    if (isHover) {
                        GdiTheme.drawRoundRect(hdc, 6, top + 1, w - 6, bot - 1, 6, GdiTheme.bgHover)
                    }
                    if (e.checked) {
                        GdiTheme.drawText(
                            hdc,
                            "✓",
                            14,
                            top,
                            32,
                            bot,
                            GdiTheme.accent,
                            GdiTheme.fontMedium,
                        )
                    } else if (e.dot != TrayDotTone.NONE) {
                        GdiTheme.drawCircle(hdc, 22, (top + bot) / 2, 4, GdiTheme.dotColor(e.dot))
                    }
                    val labelColor = when {
                        e.danger -> GdiTheme.red
                        e.checked -> GdiTheme.accent
                        else -> GdiTheme.text
                    }
                    val rightW = if (e.right.isNotEmpty()) 82 else 0
                    GdiTheme.drawText(
                        hdc,
                        e.label,
                        36,
                        top,
                        w - 16 - rightW,
                        bot,
                        labelColor,
                        GdiTheme.fontBody,
                    )
                    if (e.right.isNotEmpty()) {
                        GdiTheme.drawText(
                            hdc,
                            e.right,
                            w - 16 - rightW,
                            top,
                            w - 16,
                            bot,
                            GdiTheme.textMuted,
                            GdiTheme.fontSmall,
                            DT_RIGHT or DT_VCENTER or DT_SINGLELINE or DT_END_ELLIPSIS or DT_NOPREFIX,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trayPopupWndProc(hwnd: HWND?, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
    if (hwnd == null) return 0
    return TrayPopupWindow.handleMessage(hwnd, msg, wParam, lParam)
}
