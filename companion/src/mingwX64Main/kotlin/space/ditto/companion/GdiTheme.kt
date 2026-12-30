package space.ditto.companion

import kotlin.math.roundToInt
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import platform.windows.BeginPaint
import platform.windows.BitBlt
import platform.windows.CLEARTYPE_QUALITY
import platform.windows.CLIP_DEFAULT_PRECIS
import platform.windows.COLORREF
import platform.windows.CreateCompatibleBitmap
import platform.windows.CreateCompatibleDC
import platform.windows.CreateFontW
import platform.windows.DEFAULT_CHARSET
import platform.windows.DEFAULT_PITCH
import platform.windows.DeleteDC
import platform.windows.DeleteObject
import platform.windows.DrawTextW
import platform.windows.DT_CALCRECT
import platform.windows.DT_CENTER
import platform.windows.DT_EDITCONTROL
import platform.windows.DT_END_ELLIPSIS
import platform.windows.DT_LEFT
import platform.windows.DT_NOPREFIX
import platform.windows.DT_SINGLELINE
import platform.windows.DT_VCENTER
import platform.windows.DT_WORDBREAK
import platform.windows.EndPaint
import platform.windows.FF_DONTCARE
import platform.windows.FW_MEDIUM
import platform.windows.FW_NORMAL
import platform.windows.FW_SEMIBOLD
import platform.windows.GetClientRect
import platform.windows.GetTextExtentPoint32W
import platform.windows.HDC
import platform.windows.HFONT
import platform.windows.HWND
import platform.windows.OUT_DEFAULT_PRECIS
import platform.windows.PAINTSTRUCT
import platform.windows.RECT
import platform.windows.SelectObject
import platform.windows.SetBkMode
import platform.windows.SetTextColor
import platform.windows.SIZE
import platform.windows.SRCCOPY
import platform.windows.TRANSPARENT
import platform.winui.ds_gfx_create
import platform.winui.ds_gfx_destroy
import platform.winui.ds_gfx_draw_line
import platform.winui.ds_gfx_draw_polyline
import platform.winui.ds_gfx_fill_circle
import platform.winui.ds_gfx_fill_rect
import platform.winui.ds_gfx_fill_round_rect
import platform.winui.ds_gfx_stroke_circle
import platform.winui.ds_gfx_stroke_round_rect

/**
 * The dark palette, the font cache for each DPI, and the anti-aliased drawing shared by the tray popup and the
 * companion's windows.
 */
@OptIn(ExperimentalForeignApi::class)
object GdiTheme {
    fun rgb(r: Int, g: Int, b: Int): COLORREF =
        ((r and 0xFF) or ((g and 0xFF) shl 8) or ((b and 0xFF) shl 16)).toUInt()

    fun argb(r: Int, g: Int, b: Int, a: Int = 255): UInt =
        (((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)).toUInt()

    fun toArgb(color: COLORREF, alpha: Int = 255): UInt {
        val raw = color.toInt()
        val r = raw and 0xFF
        val g = (raw ushr 8) and 0xFF
        val b = (raw ushr 16) and 0xFF
        return argb(r, g, b, alpha)
    }

    // The same roles and values as the web app's dark theme.
    val surface: COLORREF = rgb(0x11, 0x11, 0x18)
    val surfaceLow: COLORREF = rgb(0x15, 0x15, 0x1D)
    val surfaceContainer: COLORREF = rgb(0x1D, 0x1C, 0x28)
    val surfaceHigh: COLORREF = rgb(0x24, 0x23, 0x30)
    val surfaceHighest: COLORREF = rgb(0x2B, 0x2A, 0x3A)
    val selected: COLORREF = rgb(0x4A, 0x3A, 0x6E)
    /** Text and check marks on [selected]. */
    val onSelected: COLORREF = rgb(0xE4, 0xDD, 0xFF)
    /** The ground of a switch that is off, and other fills that are not a selection. */
    val track: COLORREF = rgb(0x37, 0x36, 0x4B)
    val onSurface: COLORREF = rgb(0xEC, 0xEB, 0xF5)
    val onSurfaceVariant: COLORREF = rgb(0xA9, 0xA7, 0xC1)
    val outline: COLORREF = rgb(0x7E, 0x7C, 0x96)
    val outlineVariant: COLORREF = rgb(0x36, 0x35, 0x45)
    val primary: COLORREF = rgb(0xBC, 0xB1, 0xF1)
    val primaryHover: COLORREF = rgb(0xC8, 0xBF, 0xF4)
    val onPrimary: COLORREF = rgb(0x1F, 0x16, 0x50)
    val mark: COLORREF = rgb(0xA2, 0x7B, 0xFF)
    val error: COLORREF = rgb(0xF2, 0xB8, 0xB5)
    val warning: COLORREF = rgb(0xF2, 0xC1, 0x4E)
    val success: COLORREF = rgb(0x9F, 0xD9, 0xA8)

    // GDI has no see-through windows here, so these are the web app's see-through colours laid over their ground.
    val raise: COLORREF = rgb(0x75, 0x6D, 0x9D) // at 12 %, so that a button stands out on any ground
    val field: COLORREF = rgb(0x0C, 0x0C, 0x11) // on surface
    val fieldLow: COLORREF = rgb(0x0F, 0x0F, 0x14) // on surfaceLow
    val hover: COLORREF = rgb(0x23, 0x22, 0x31) // on surfaceLow
    val button: COLORREF = rgb(0x1D, 0x1C, 0x28) // on surface
    val buttonHover: COLORREF = rgb(0x29, 0x27, 0x38)
    val popupBorder: COLORREF = rgb(0x3A, 0x39, 0x4C)

    private val uiFontFace: String by lazy {
        if (WindowsPlatform.hasFontFamily("Segoe UI Variable Text")) {
            "Segoe UI Variable Text"
        } else {
            "Segoe UI"
        }
    }

    private data class FontKey(val dpi: Int, val px: Int, val weight: Int, val face: String)
    private val fontCache = mutableMapOf<FontKey, HFONT?>()

    fun font(dpi: Int, logicalPx: Int, weight: Int = FW_NORMAL, face: String = uiFontFace): HFONT? {
        val key = FontKey(dpi, logicalPx, weight, face)
        return fontCache.getOrPut(key) {
            val physPx = maxOf(8, (logicalPx * dpi / 96f).roundToInt())
            CreateFontW(
                -physPx,
                0,
                0,
                0,
                weight,
                0u,
                0u,
                0u,
                DEFAULT_CHARSET.toUInt(),
                OUT_DEFAULT_PRECIS.toUInt(),
                CLIP_DEFAULT_PRECIS.toUInt(),
                CLEARTYPE_QUALITY.toUInt(),
                (DEFAULT_PITCH or FF_DONTCARE).toUInt(),
                face,
            )
        }
    }

    fun fontTitle(dpi: Int): HFONT? = font(dpi, 22, FW_SEMIBOLD)
    fun fontDialogTitle(dpi: Int): HFONT? = font(dpi, 16, FW_SEMIBOLD)
    fun fontBody(dpi: Int): HFONT? = font(dpi, 13, FW_NORMAL)
    fun fontMedium(dpi: Int): HFONT? = font(dpi, 13, FW_MEDIUM)
    fun fontBold(dpi: Int): HFONT? = font(dpi, 13, FW_SEMIBOLD)
    fun fontSmall(dpi: Int): HFONT? = font(dpi, 12, FW_NORMAL)
    fun fontMicro(dpi: Int): HFONT? = font(dpi, 11, FW_NORMAL)
    fun fontChip(dpi: Int): HFONT? = font(dpi, 11, FW_MEDIUM)

    fun dotColor(tone: TrayDotTone): COLORREF = when (tone) {
        TrayDotTone.GREEN -> success
        TrayDotTone.AMBER -> warning
        TrayDotTone.RED -> error
        TrayDotTone.GREY, TrayDotTone.NONE -> outline
    }
}

/**
 * DPI-aware, GDI+ anti-aliased drawing canvas for a single paint pass on an offscreen HDC.
 * Coordinates passed to methods are physical device pixels; use [s] / [sf] to convert logical dp.
 */
@OptIn(ExperimentalForeignApi::class)
class GfxCanvas(val hdc: HDC, val dpi: Int) {
    val scale: Float = dpi / 96f
    private var gfx: COpaquePointer? = null

    fun s(dp: Int): Int = (dp * scale).roundToInt()
    fun sf(dp: Float): Float = dp * scale

    private fun ensureGfx(): COpaquePointer? {
        if (gfx == null) gfx = ds_gfx_create(hdc)
        return gfx
    }

    /** Flushes & releases GDI+ before GDI ClearType DrawTextW to keep exact Z-order. */
    fun flushGfx() {
        gfx?.let {
            ds_gfx_destroy(it)
            gfx = null
        }
    }

    fun close() {
        flushGfx()
    }

    fun fillBox(l: Int, t: Int, r: Int, b: Int, color: COLORREF, alpha: Int = 255) {
        val g = ensureGfx() ?: return
        ds_gfx_fill_rect(g, l.toFloat(), t.toFloat(), (r - l).toFloat(), (b - t).toFloat(), GdiTheme.toArgb(color, alpha))
    }

    fun drawRoundRect(
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        radius: Float,
        fill: COLORREF,
        stroke: COLORREF? = null,
        strokeWidth: Float = sf(1f),
        fillAlpha: Int = 255,
        strokeAlpha: Int = 255,
    ) {
        val g = ensureGfx() ?: return
        val x = l.toFloat()
        val y = t.toFloat()
        val w = (r - l).toFloat()
        val h = (b - t).toFloat()
        ds_gfx_fill_round_rect(g, x, y, w, h, radius, GdiTheme.toArgb(fill, fillAlpha))
        if (stroke != null && strokeWidth > 0f) {
            ds_gfx_stroke_round_rect(g, x, y, w, h, radius, GdiTheme.toArgb(stroke, strokeAlpha), strokeWidth)
        }
    }

    fun fillCircle(cx: Float, cy: Float, r: Float, color: COLORREF, alpha: Int = 255) {
        val g = ensureGfx() ?: return
        ds_gfx_fill_circle(g, cx, cy, r, GdiTheme.toArgb(color, alpha))
    }

    fun strokeCircle(cx: Float, cy: Float, r: Float, color: COLORREF, strokeW: Float = sf(1f)) {
        val g = ensureGfx() ?: return
        ds_gfx_stroke_circle(g, cx, cy, r, GdiTheme.toArgb(color), strokeW)
    }

    fun drawLine(x1: Float, y1: Float, x2: Float, y2: Float, color: COLORREF, strokeW: Float = sf(1f)) {
        val g = ensureGfx() ?: return
        ds_gfx_draw_line(g, x1, y1, x2, y2, GdiTheme.toArgb(color), strokeW)
    }

    fun drawPolyline(points: FloatArray, color: COLORREF, strokeW: Float) {
        val g = ensureGfx() ?: return
        if (points.size < 4) return
        points.usePinned { pinned ->
            ds_gfx_draw_polyline(g, pinned.addressOf(0), points.size / 2, GdiTheme.toArgb(color), strokeW)
        }
    }

    fun drawIcon(pathData: String, x: Float, y: Float, size: Float, color: COLORREF) {
        val g = ensureGfx() ?: return
        MaterialIcons.draw(g, pathData, x, y, size, GdiTheme.toArgb(color))
    }

    fun drawCheckmark(cx: Float, cy: Float, size: Float, color: COLORREF, strokeW: Float = maxOf(1.4f, size * 0.11f)) {
        val pts = floatArrayOf(
            cx - size * 0.36f, cy + size * 0.02f,
            cx - size * 0.10f, cy + size * 0.28f,
            cx + size * 0.38f, cy - size * 0.26f,
        )
        drawPolyline(pts, color, strokeW)
    }

    fun drawChevronDown(cx: Float, cy: Float, size: Float, color: COLORREF) {
        val pts = floatArrayOf(
            cx - size * 0.34f, cy - size * 0.16f,
            cx, cy + size * 0.22f,
            cx + size * 0.34f, cy - size * 0.16f,
        )
        drawPolyline(pts, color, maxOf(1.3f, size * 0.14f))
    }

    fun drawText(
        text: String,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        color: COLORREF,
        font: HFONT?,
        flags: Int = DT_LEFT or DT_VCENTER or DT_SINGLELINE or DT_END_ELLIPSIS or DT_NOPREFIX,
    ) {
        flushGfx()
        memScoped {
            val rc = alloc<RECT>()
            rc.left = l
            rc.top = t
            rc.right = r
            rc.bottom = b
            val oldFont = if (font != null) SelectObject(hdc, font) else null
            SetBkMode(hdc, TRANSPARENT)
            SetTextColor(hdc, color)
            DrawTextW(hdc, text, -1, rc.ptr, flags.toUInt())
            if (oldFont != null) SelectObject(hdc, oldFont)
        }
    }

    /** A slim switch, 44x24. */
    fun drawSwitch(x: Int, y: Int, checked: Boolean, hovered: Boolean) {
        val w = s(SWITCH_W)
        val h = s(SWITCH_H)
        val track = when {
            checked && hovered -> GdiTheme.primaryHover
            checked -> GdiTheme.primary
            else -> GdiTheme.track
        }
        drawRoundRect(x, y, x + w, y + h, h / 2f, track)
        val cx = if (checked) x + w - sf(12f) else x + sf(12f)
        fillCircle(cx, y + h / 2f, sf(10f), if (checked) GdiTheme.surfaceHigh else GdiTheme.onSurface)
    }

    /** A box with a check mark, 18x18. */
    fun drawCheckbox(x: Int, y: Int, checked: Boolean, hovered: Boolean) {
        val size = s(CHECKBOX)
        val inset = sf(1f).roundToInt()
        if (checked) {
            drawRoundRect(x + inset, y + inset, x + size - inset, y + size - inset, sf(4f), if (hovered) GdiTheme.primaryHover else GdiTheme.primary)
            drawCheckmark(x + size / 2f, y + size / 2f, sf(12f), GdiTheme.onPrimary, sf(2f))
        } else {
            ensureGfx()?.let {
                ds_gfx_stroke_round_rect(
                    it, x + sf(2f), y + sf(2f), size - sf(4f), size - sf(4f), sf(3f),
                    GdiTheme.toArgb(if (hovered) GdiTheme.onSurface else GdiTheme.onSurfaceVariant), sf(2f),
                )
            }
        }
    }

    /** How wide a button with [label] is. */
    fun buttonWidth(label: String, icon: Boolean = false): Int =
        measureText(label, GdiTheme.fontMedium(dpi)) + s(if (icon) 26 + 28 else 32)

    fun drawButton(
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        label: String,
        hovered: Boolean,
        kind: ButtonKind = ButtonKind.PLAIN,
        icon: String? = null,
    ) {
        val font = GdiTheme.fontMedium(dpi)
        val fg = when (kind) {
            ButtonKind.MAIN -> GdiTheme.onPrimary
            ButtonKind.DANGER -> GdiTheme.error
            ButtonKind.PLAIN -> GdiTheme.onSurface
        }
        when (kind) {
            ButtonKind.MAIN -> drawRoundRect(l, t, r, b, (b - t) / 2f, if (hovered) GdiTheme.primaryHover else GdiTheme.primary)
            ButtonKind.PLAIN -> drawRoundRect(l, t, r, b, sf(8f), GdiTheme.raise, fillAlpha = if (hovered) 61 else 31)
            ButtonKind.DANGER -> {
                if (hovered) drawRoundRect(l, t, r, b, sf(8f), GdiTheme.error, fillAlpha = 28)
                ensureGfx()?.let {
                    ds_gfx_stroke_round_rect(
                        it, l + sf(.5f), t + sf(.5f), r - l - sf(1f), b - t - sf(1f), sf(8f), GdiTheme.toArgb(GdiTheme.error), maxOf(1f, sf(1f)),
                    )
                }
            }
        }
        val centred = DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_END_ELLIPSIS or DT_NOPREFIX
        if (icon == null) {
            drawText(label, l + s(8), t, r - s(8), b, fg, font, centred)
        } else {
            drawIcon(icon, l + sf(12f), (t + b) / 2f - sf(9f), sf(18f), fg)
            drawText(label, l + s(36), t, r - s(8), b, fg, font)
        }
    }

    /** A small label in a pill, [t] at its top. Returns its right edge. */
    fun drawChip(l: Int, t: Int, label: String, fill: COLORREF, fg: COLORREF): Int {
        val font = GdiTheme.fontChip(dpi)
        val r = l + measureText(label, font) + s(16)
        drawRoundRect(l, t, r, t + s(20), sf(10f), fill)
        drawText(label, l, t, r, t + s(20), fg, font, DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX)
        return r
    }

    /** The well behind a text field or a picker; [focused] draws the ring, [error] draws a red ring. */
    fun drawField(l: Int, t: Int, r: Int, b: Int, fill: COLORREF, focused: Boolean = false, error: Boolean = false) {
        drawRoundRect(l, t, r, b, sf(8f), fill)
        if (error || focused) {
            val ring = if (error) GdiTheme.error else GdiTheme.primary
            ensureGfx()?.let {
                ds_gfx_stroke_round_rect(it, l + sf(1f), t + sf(1f), r - l - sf(2f), b - t - sf(2f), sf(7f), GdiTheme.toArgb(ring), sf(2f))
            }
        }
    }

    /** One choice out of a few: joined pieces with round outer ends. */
    fun drawSegments(l: Int, t: Int, r: Int, b: Int, labels: List<String>, selected: Int, hovered: Int): List<IntRange> {
        val gap = s(2)
        val outer = (b - t) / 2f
        val inner = sf(4f)
        val each = (r - l + gap) / labels.size
        return labels.mapIndexed { i, label ->
            val sl = l + i * each
            val sr = if (i == labels.lastIndex) r else sl + each - gap
            val fill = when {
                i == selected -> GdiTheme.selected
                i == hovered -> GdiTheme.buttonHover
                else -> GdiTheme.button
            }
            if (i == selected) {
                drawRoundRect(sl, t, sr, b, outer, fill)
            } else {
                // The inner corners stay almost square, the outer ones follow the end of the row.
                drawRoundRect(sl, t, sr, b, if (i == 0 || i == labels.lastIndex) outer else inner, fill)
                val mid = (sl + sr) / 2
                if (i == 0) drawRoundRect(mid, t, sr, b, inner, fill)
                if (i == labels.lastIndex) drawRoundRect(sl, t, mid, b, inner, fill)
            }
            drawText(
                label, sl, t, sr, b,
                if (i == selected) GdiTheme.onSelected else GdiTheme.onSurfaceVariant,
                GdiTheme.fontMedium(dpi),
                DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_NOPREFIX,
            )
            sl until sr
        }
    }

    /** The explanation of a setting, in a small box under [y]. */
    fun drawTooltip(text: String, x: Int, y: Int, maxR: Int, maxB: Int) {
        val font = GdiTheme.fontSmall(dpi)
        val pad = s(10)
        val limit = s(320)
        var w = measureText(text, font)
        val h: Int
        if (w > limit) {
            w = limit
            h = measureHeight(text, font, limit, DT_EDITCONTROL)
        } else {
            h = s(16)
        }
        val l = minOf(x, maxR - w - pad * 2).coerceAtLeast(0)
        val t = if (y + h + s(12) > maxB) y - h - s(12) - s(32) else y
        drawRoundRect(l, t, l + w + pad * 2, t + h + s(12), sf(8f), GdiTheme.surfaceHighest)
        drawText(text, l + pad, t + s(6), l + pad + w, t + s(6) + h, GdiTheme.onSurface, font, DT_LEFT or DT_WORDBREAK or DT_EDITCONTROL or DT_NOPREFIX)
    }

    /** Height of [text] when it wraps at [width]. With DT_EDITCONTROL in [flags], a long path wraps inside its words too. */
    fun measureHeight(text: String, font: HFONT?, width: Int, flags: Int = 0): Int = memScoped {
        val rc = alloc<RECT>()
        rc.right = width
        val oldFont = if (font != null) SelectObject(hdc, font) else null
        DrawTextW(hdc, text, -1, rc.ptr, (DT_LEFT or DT_WORDBREAK or DT_NOPREFIX or DT_CALCRECT or flags).toUInt())
        if (oldFont != null) SelectObject(hdc, oldFont)
        rc.bottom
    }

    /** [text] when it is wider than [width], for a tooltip that shows all of it. */
    fun tipIfCut(text: String, font: HFONT?, width: Int): String? = text.takeIf { measureText(it, font) > width }

    /** Width of [text] in device pixels. */
    fun measureText(text: String, font: HFONT?): Int = memScoped {
        if (text.isEmpty()) return 0
        val size = alloc<SIZE>()
        val oldFont = if (font != null) SelectObject(hdc, font) else null
        GetTextExtentPoint32W(hdc, text, text.length, size.ptr)
        if (oldFont != null) SelectObject(hdc, oldFont)
        size.cx
    }

    /** The `[ ]` mark, on a 24 grid scaled to [size]. */
    fun drawMark(x: Float, y: Float, size: Float) {
        val k = size / 24f
        for (points in listOf(
            floatArrayOf(8.6f, 4.2f, 4.7f, 4.2f, 4.7f, 19.8f, 8.6f, 19.8f),
            floatArrayOf(15.4f, 4.2f, 19.3f, 4.2f, 19.3f, 19.8f, 15.4f, 19.8f),
        )) {
            drawPolyline(FloatArray(points.size) { (if (it % 2 == 0) x else y) + points[it] * k }, GdiTheme.mark, 4.2f * k)
        }
    }
}

const val BUTTON_DP = 32
const val DIALOG_BUTTON_DP = 40
const val DIALOG_FIELD_DP = 40
const val SWITCH_W = 44
const val SWITCH_H = 24
const val CHECKBOX = 18

enum class ButtonKind { PLAIN, MAIN, DANGER }

data class RectHit(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val id: String,
    /** The explanation shown while the pointer rests here. */
    val tip: String? = null,
    /** Nothing to press when it is missing. */
    val onClick: (() -> Unit)? = null,
) {
    fun contains(x: Int, y: Int): Boolean = x in left until right && y in top until bottom
}

/** Paints a window off-screen first, so that nothing flickers. */
@OptIn(ExperimentalForeignApi::class)
fun paintBuffered(h: HWND, dpi: Int, draw: (c: GfxCanvas, w: Int, h: Int) -> Unit): Unit = memScoped {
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
            val canvas = GfxCanvas(memDc, dpi)
            try {
                draw(canvas, w, height)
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
