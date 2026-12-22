package space.ditto.companion

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import platform.windows.CLEARTYPE_QUALITY
import platform.windows.CLIP_DEFAULT_PRECIS
import platform.windows.COLORREF
import platform.windows.CreateFontW
import platform.windows.DEFAULT_CHARSET
import platform.windows.DEFAULT_PITCH
import platform.windows.DT_CENTER
import platform.windows.DT_END_ELLIPSIS
import platform.windows.DT_LEFT
import platform.windows.DT_NOPREFIX
import platform.windows.DT_SINGLELINE
import platform.windows.DT_VCENTER
import platform.windows.DrawTextW
import platform.windows.FF_DONTCARE
import platform.windows.FW_BOLD
import platform.windows.FW_MEDIUM
import platform.windows.FW_NORMAL
import platform.windows.FW_SEMIBOLD
import platform.windows.GetTextExtentPoint32W
import platform.windows.HDC
import platform.windows.HFONT
import platform.windows.OUT_DEFAULT_PRECIS
import platform.windows.RECT
import platform.windows.SIZE
import platform.windows.SelectObject
import platform.windows.SetBkMode
import platform.windows.SetTextColor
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
import kotlin.math.roundToInt

/**
 * Material 3 dark palette, DPI-scaled ClearType font cache, and GDI+ anti-aliased
 * drawing canvas matching both the original dittoSPACE tray popup and `example3D` Preferences.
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

    // Preferences / example3D dark Material 3 palette
    val bgRail: COLORREF = rgb(24, 24, 29)          // #18181D
    val bgPanel: COLORREF = rgb(31, 31, 38)         // #1F1F26
    val bgCard: COLORREF = rgb(36, 36, 45)          // #24242D
    val bgField: COLORREF = rgb(40, 40, 50)         // #282832
    val bgHover: COLORREF = rgb(49, 49, 62)         // #31313E
    val bgSelection: COLORREF = rgb(45, 41, 68)     // #2D2944
    val border: COLORREF = rgb(52, 52, 66)          // #343442
    val borderStrong: COLORREF = rgb(72, 72, 92)    // #48485C
    val accent: COLORREF = rgb(183, 166, 246)       // #B7A6F6 (ditto lavender)
    val accentHover: COLORREF = rgb(200, 186, 252)
    val accentBg: COLORREF = rgb(62, 52, 102)       // #3E3466
    val thumbOn: COLORREF = rgb(26, 23, 38)         // #1A1726
    val text: COLORREF = rgb(236, 236, 241)         // #ECECF1
    val textSecondary: COLORREF = rgb(178, 178, 194)// #B2B2C2
    val textMuted: COLORREF = rgb(134, 134, 154)    // #86869A
    val green: COLORREF = rgb(168, 218, 181)        // #A8DAB5 (M3 soft mint)
    val greenBg: COLORREF = rgb(32, 56, 38)         // #203826
    val amber: COLORREF = rgb(246, 195, 102)        // #F6C366
    val red: COLORREF = rgb(242, 184, 181)          // #F2B8B5 (M3 soft error)
    val redBg: COLORREF = rgb(66, 32, 36)           // #422024
    val redHoverBg: COLORREF = rgb(86, 38, 44)
    val teal: COLORREF = rgb(118, 212, 200)         // #76D4C8
    val tealBg: COLORREF = rgb(29, 58, 56)          // #1D3A38

    // Tray popup palette matching original mockup (`docs/mockups/companion.html` / `popup.go`)
    val bgPopup: COLORREF = rgb(38, 37, 50)         // #262532
    val popupBorder: COLORREF = rgb(62, 61, 78)     // #3E3D4E (~rgba(255,255,255,0.09) over #262532)
    val popupSep: COLORREF = rgb(57, 56, 72)        // #393848
    val popupHover: COLORREF = rgb(54, 53, 68)      // #363544 (~rgba(255,255,255,0.08) over #262532)
    val popupText: COLORREF = rgb(241, 240, 247)    // #F1F0F7
    val popupMuted: COLORREF = rgb(174, 172, 196)   // #AEACC4
    val popupIcon: COLORREF = rgb(201, 199, 220)    // #C9C7DC
    val popupCheck: COLORREF = rgb(188, 177, 241)   // #BCB1F1
    val ticoBg: COLORREF = rgb(29, 28, 40)          // #1D1C28
    val ticoBorder: COLORREF = rgb(54, 53, 69)      // #363545

    val ticoOff: COLORREF = rgb(118, 116, 141)      // #76748D
    val badgeRing: COLORREF = rgb(28, 27, 38)       // #1C1B26
    val badgeQuietBg: COLORREF = rgb(30, 70, 82)    // #1E4652
    val badgeQuietFg: COLORREF = rgb(199, 236, 249) // #C7ECF9
    val badgePausedBg: COLORREF = rgb(74, 59, 18)   // #4A3B12
    val badgePausedFg: COLORREF = rgb(242, 193, 78) // #F2C14E
    val badgeOfflineBg: COLORREF = rgb(58, 57, 72)  // #3A3948
    val badgeOfflineFg: COLORREF = rgb(221, 221, 221)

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

    fun fontTitle(dpi: Int): HFONT? = font(dpi, 20, FW_SEMIBOLD)
    fun fontSection(dpi: Int): HFONT? = font(dpi, 14, FW_SEMIBOLD)
    fun fontBody(dpi: Int): HFONT? = font(dpi, 14, FW_NORMAL)
    fun fontMedium(dpi: Int): HFONT? = font(dpi, 14, FW_MEDIUM)
    fun fontSmall(dpi: Int): HFONT? = font(dpi, 12, FW_NORMAL)
    fun fontSmallBold(dpi: Int): HFONT? = font(dpi, 12, FW_SEMIBOLD)
    fun fontMicro(dpi: Int): HFONT? = font(dpi, 11, FW_BOLD)

    fun dotColor(tone: TrayDotTone): COLORREF = when (tone) {
        TrayDotTone.GREEN -> green
        TrayDotTone.AMBER -> amber
        TrayDotTone.RED -> red
        TrayDotTone.GREY -> textMuted
        TrayDotTone.NONE -> bgPopup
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

    fun drawCheckmark(cx: Float, cy: Float, size: Float, color: COLORREF) {
        val pts = floatArrayOf(
            cx - size * 0.36f, cy + size * 0.02f,
            cx - size * 0.10f, cy + size * 0.28f,
            cx + size * 0.38f, cy - size * 0.26f,
        )
        drawPolyline(pts, color, maxOf(1.5f, size * 0.13f))
    }

    fun drawChevronRight(cx: Float, cy: Float, size: Float, color: COLORREF) {
        val pts = floatArrayOf(
            cx - size * 0.18f, cy - size * 0.34f,
            cx + size * 0.22f, cy,
            cx - size * 0.18f, cy + size * 0.34f,
        )
        drawPolyline(pts, color, maxOf(1.3f, size * 0.14f))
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

    /**
     * Smooth anti-aliased Material 3 pill toggle switch (44x26 dp) matching `example3D`.
     */
    fun drawSwitch(x: Int, y: Int, checked: Boolean, hovered: Boolean) {
        val w = s(44)
        val h = s(26)
        val trackBg = when {
            checked -> GdiTheme.accent
            hovered -> GdiTheme.bgHover
            else -> GdiTheme.bgField
        }
        val trackBorder = if (checked) GdiTheme.accent else GdiTheme.borderStrong
        drawRoundRect(x, y, x + w, y + h, h / 2f, trackBg, trackBorder, maxOf(1f, sf(1.25f)))
        val cy = y + h / 2f
        if (checked) {
            fillCircle(x + w - sf(13f), cy, sf(9f), GdiTheme.thumbOn)
        } else {
            fillCircle(x + sf(13f), cy, sf(6.5f), GdiTheme.textSecondary)
        }
    }

    /**
     * Smooth anti-aliased Material 3 pill button.
     */
    fun drawPillButton(
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        label: String,
        hovered: Boolean,
        primary: Boolean = false,
        danger: Boolean = false,
        font: HFONT? = GdiTheme.fontSmallBold(dpi),
    ) {
        val h = b - t
        val fill = when {
            primary && hovered -> GdiTheme.accentHover
            primary -> GdiTheme.accent
            danger && hovered -> GdiTheme.redHoverBg
            danger -> GdiTheme.redBg
            hovered -> GdiTheme.bgHover
            else -> GdiTheme.bgField
        }
        val stroke = when {
            primary -> fill
            danger -> GdiTheme.red
            hovered -> GdiTheme.accent
            else -> GdiTheme.borderStrong
        }
        val fg = when {
            primary -> GdiTheme.thumbOn
            danger -> GdiTheme.red
            else -> GdiTheme.text
        }
        drawRoundRect(l, t, r, b, h / 2f, fill, stroke, maxOf(1f, sf(1f)))
        drawText(
            label,
            l + s(10),
            t,
            r - s(10),
            b,
            fg,
            font,
            DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_END_ELLIPSIS or DT_NOPREFIX,
        )
    }

    /** Width of [text] in device pixels. */
    fun measureText(text: String, font: HFONT?): Int = memScoped {
        if (text.isEmpty()) return 0
        val size = alloc<SIZE>()
        val oldFont = if (font != null) SelectObject(hdc, font) else null
        GetTextExtentPoint32W(hdc, text, text.length, size.ptr)
        if (oldFont != null) SelectObject(hdc, oldFont)
        size.cx
    }

    /**
     * The mockup's `.tico`: a rounded square with the `[ ]` mark and an optional state badge on its
     * corner. Drawn on an 18 px grid scaled to [size].
     */
    fun drawDittoBadge(x: Int, y: Int, size: Int, badge: TrayBadge = TrayBadge.NONE) {
        val k = size / 18f
        drawRoundRect(x, y, x + size, y + size, 5f * k, GdiTheme.ticoBg, GdiTheme.ticoBorder, k)
        val mark = if (badge == TrayBadge.OFFLINE) GdiTheme.ticoOff else GdiTheme.popupCheck
        fun px(v: Float) = x + k * (2.5f + v * 13f / 24f)
        fun py(v: Float) = y + k * (2.5f + v * 13f / 24f)
        drawPolyline(floatArrayOf(px(5.8f), py(4.5f), px(2.3f), py(4.5f), px(2.3f), py(19.5f), px(5.8f), py(19.5f)), mark, 1.5f * k)
        drawPolyline(floatArrayOf(px(18.2f), py(4.5f), px(21.7f), py(4.5f), px(21.7f), py(19.5f), px(18.2f), py(19.5f)), mark, 1.5f * k)
        if (badge == TrayBadge.NONE) return

        val cx = x + 17.5f * k
        val cy = y + 17.5f * k
        val (bg, fg) = when (badge) {
            TrayBadge.QUIET -> GdiTheme.badgeQuietBg to GdiTheme.badgeQuietFg
            TrayBadge.PAUSED -> GdiTheme.badgePausedBg to GdiTheme.badgePausedFg
            TrayBadge.PROBLEM -> GdiTheme.red to GdiTheme.red
            else -> GdiTheme.badgeOfflineBg to GdiTheme.badgeOfflineFg
        }
        fillCircle(cx, cy, 5.5f * k, GdiTheme.badgeRing)
        fillCircle(cx, cy, 4f * k, bg)
        when (badge) {
            TrayBadge.QUIET -> {
                fillCircle(cx - 0.2f * k, cy + 0.1f * k, 2.4f * k, fg)
                fillCircle(cx + 1f * k, cy - 0.8f * k, 2f * k, bg)
            }
            TrayBadge.PAUSED -> {
                drawLine(cx - 1.1f * k, cy - 1.4f * k, cx - 1.1f * k, cy + 1.4f * k, fg, 1.1f * k)
                drawLine(cx + 1.1f * k, cy - 1.4f * k, cx + 1.1f * k, cy + 1.4f * k, fg, 1.1f * k)
            }
            TrayBadge.OFFLINE -> {
                drawLine(cx - 1.5f * k, cy - 1.5f * k, cx + 1.5f * k, cy + 1.5f * k, fg, k)
                drawLine(cx + 1.5f * k, cy - 1.5f * k, cx - 1.5f * k, cy + 1.5f * k, fg, k)
            }
            else -> Unit
        }
    }
}

data class RectHit(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val id: String,
    val onClick: () -> Unit,
) {
    fun contains(x: Int, y: Int): Boolean = x in left until right && y in top until bottom
}
