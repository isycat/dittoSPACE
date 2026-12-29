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
import platform.windows.DestroyWindow
import platform.windows.DT_LEFT
import platform.windows.DT_NOPREFIX
import platform.windows.DT_WORDBREAK
import platform.windows.EnableWindow
import platform.windows.GetCursorPos
import platform.windows.GetDC
import platform.windows.GetModuleHandleW
import platform.windows.HWND
import platform.windows.IDC_ARROW
import platform.windows.IDC_HAND
import platform.windows.InvalidateRect
import platform.windows.LoadCursorW
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.POINT
import platform.windows.RegisterClassExW
import platform.windows.ReleaseDC
import platform.windows.SetCursor
import platform.windows.SetForegroundWindow
import platform.windows.ShowWindow
import platform.windows.SW_SHOW
import platform.windows.UINT
import platform.windows.VK_ESCAPE
import platform.windows.VK_RETURN
import platform.windows.WM_CLOSE
import platform.windows.WM_ERASEBKGND
import platform.windows.WM_KEYDOWN
import platform.windows.WM_LBUTTONUP
import platform.windows.WM_MOUSEMOVE
import platform.windows.WM_PAINT
import platform.windows.WNDCLASSEXW
import platform.windows.WPARAM
import platform.windows.WS_CAPTION
import platform.windows.WS_SYSMENU

/** A question with one action and Cancel. */
@OptIn(ExperimentalForeignApi::class)
object ConfirmDialog {
    private const val CLASS_NAME = "DittoSpaceConfirm"
    internal const val WIDTH_DP = 440
    private const val PAD_DP = 24

    private var classRegistered = false
    private var hwnd: HWND? = null
    private var ownerHwnd: HWND? = null
    private var text = ""
    private var action = ""
    private var buttonKind: ButtonKind = ButtonKind.DANGER
    private var onYes: (() -> Unit)? = null
    private var hits: List<RectHit> = emptyList()
    private var hoveredId: String? = null

    fun ask(owner: HWND?, title: String, text: String, action: String, kind: ButtonKind = ButtonKind.DANGER, onYes: () -> Unit): Unit = memScoped {
        hwnd?.let {
            SetForegroundWindow(it)
            return
        }
        this@ConfirmDialog.text = text
        this@ConfirmDialog.action = action
        this@ConfirmDialog.buttonKind = kind
        this@ConfirmDialog.onYes = onYes
        ownerHwnd = owner
        hoveredId = null

        val hInst = GetModuleHandleW(null)
        if (!classRegistered) {
            val wc = alloc<WNDCLASSEXW>()
            wc.cbSize = sizeOf<WNDCLASSEXW>().toUInt()
            wc.lpfnWndProc = staticCFunction(::confirmWndProc)
            wc.hInstance = hInst
            wc.lpszClassName = CLASS_NAME.wcstr.ptr
            wc.hCursor = LoadCursorW(null, IDC_ARROW)
            RegisterClassExW(wc.ptr)
            classRegistered = true
        }
        val pt = alloc<POINT>()
        GetCursorPos(pt.ptr)
        val dpi = if (owner != null) WindowsPlatform.getWindowDpi(owner) else WindowsPlatform.getPointDpi(pt.x, pt.y)
        val wa = WindowsPlatform.getMonitorWorkArea(pt.x, pt.y)
        val width = (WIDTH_DP * dpi / 96f).roundToInt()
        val (w, h) = WindowsPlatform.dialogSize(width, heightPx(text, dpi), dpi)
        val made = CreateWindowExW(
            0u,
            CLASS_NAME,
            title,
            (WS_CAPTION or WS_SYSMENU).toUInt(),
            wa.left + maxOf(24, (wa.right - wa.left - w) / 2),
            wa.top + maxOf(24, (wa.bottom - wa.top - h) / 2),
            w,
            h,
            owner,
            null,
            hInst,
            null,
        ) ?: return
        hwnd = made
        WindowsPlatform.enableDarkTitleBar(made, GdiTheme.surfaceLow)
        if (owner != null) EnableWindow(owner, 0)
        ShowWindow(made, SW_SHOW)
        SetForegroundWindow(made)
    }

    internal fun heightPx(text: String, dpi: Int): Int {
        val screen = GetDC(null) ?: return 160
        try {
            val c = GfxCanvas(screen, dpi)
            return c.s(8 + 20 + DIALOG_BUTTON_DP + 20) + c.measureHeight(text, GdiTheme.fontBody(dpi), c.s(WIDTH_DP - PAD_DP * 2))
        } finally {
            ReleaseDC(null, screen)
        }
    }

    private fun close() {
        val h = hwnd
        hwnd = null
        ownerHwnd?.let {
            EnableWindow(it, 1)
            SetForegroundWindow(it)
        }
        ownerHwnd = null
        if (h != null) DestroyWindow(h)
    }

    private fun confirm() {
        val then = onYes
        close()
        then?.invoke()
    }

    internal fun drawPreview(c: GfxCanvas, w: Int, h: Int, text: String, action: String, kind: ButtonKind = ButtonKind.DANGER) {
        this.text = text
        this.action = action
        this.buttonKind = kind
        draw(c, w, h)
    }

    private fun draw(c: GfxCanvas, w: Int, h: Int): List<RectHit> {
        val out = mutableListOf<RectHit>()
        c.fillBox(0, 0, w, h, GdiTheme.surfaceLow)
        c.drawText(
            text, c.s(PAD_DP), c.s(8), w - c.s(PAD_DP), h - c.s(20 + DIALOG_BUTTON_DP), GdiTheme.onSurfaceVariant, GdiTheme.fontBody(c.dpi),
            DT_LEFT or DT_WORDBREAK or DT_NOPREFIX,
        )
        drawDialogButtons(c, w, h, action, buttonKind, hoveredId, out, ::close, ::confirm)
        return out
    }

    internal fun handleMessage(h: HWND, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
        val x = (lParam.toInt() and 0xFFFF).toShort().toInt()
        val y = ((lParam.toInt() shr 16) and 0xFFFF).toShort().toInt()
        when (msg.toInt()) {
            WM_ERASEBKGND -> return 1
            WM_CLOSE -> close()
            WM_KEYDOWN -> when (wParam.toInt()) {
                VK_ESCAPE -> close()
                // Not the Enter that opened the dialog and is still held down.
                VK_RETURN -> if ((lParam.toInt() ushr 30) and 1 == 0) confirm()
            }
            WM_MOUSEMOVE -> {
                val next = hits.lastOrNull { it.contains(x, y) }?.id
                if (next != hoveredId) {
                    hoveredId = next
                    InvalidateRect(h, null, 0)
                }
                SetCursor(LoadCursorW(null, if (next != null) IDC_HAND else IDC_ARROW))
            }
            WM_LBUTTONUP -> hits.lastOrNull { it.contains(x, y) }?.onClick?.invoke()
            WM_PAINT -> paintBuffered(h, WindowsPlatform.getWindowDpi(h)) { c, w, height -> hits = draw(c, w, height) }
            else -> return DefWindowProcW(h, msg, wParam, lParam)
        }
        return 0
    }
    internal fun isOpenForTest(): Boolean = hwnd != null
    internal fun hwndForTest(): HWND? = hwnd
}

/** Cancel and the dialog's own action, at the lower right. Returns where they start. */
@OptIn(ExperimentalForeignApi::class)
internal fun drawDialogButtons(
    c: GfxCanvas,
    w: Int,
    h: Int,
    action: String,
    kind: ButtonKind,
    hoveredId: String?,
    outHits: MutableList<RectHit>,
    onCancel: () -> Unit,
    onAction: () -> Unit,
): Int {
    val b = h - c.s(20)
    val t = b - c.s(DIALOG_BUTTON_DP)
    val r = w - c.s(20)
    val actionL = r - c.buttonWidth(action)
    val cancelR = actionL - c.s(8)
    val cancelL = cancelR - c.buttonWidth("Cancel")
    c.drawButton(cancelL, t, cancelR, b, "Cancel", hoveredId == "dlg:cancel")
    c.drawButton(actionL, t, r, b, action, hoveredId == "dlg:action", kind)
    outHits += RectHit(cancelL, t, cancelR, b, "dlg:cancel", onClick = onCancel)
    outHits += RectHit(actionL, t, r, b, "dlg:action", onClick = onAction)
    return cancelL
}

@OptIn(ExperimentalForeignApi::class)
private fun confirmWndProc(hwnd: HWND?, msg: UINT, wParam: WPARAM, lParam: LPARAM): LRESULT {
    if (hwnd == null) return 0
    return ConfirmDialog.handleMessage(hwnd, msg, wParam, lParam)
}
