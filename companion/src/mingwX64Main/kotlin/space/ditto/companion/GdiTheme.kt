package space.ditto.companion

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.windows.CLEARTYPE_QUALITY
import platform.windows.COLORREF
import platform.windows.CreateFontW
import platform.windows.CreatePen
import platform.windows.CreateSolidBrush
import platform.windows.DEFAULT_CHARSET
import platform.windows.DEFAULT_PITCH
import platform.windows.DT_END_ELLIPSIS
import platform.windows.DT_LEFT
import platform.windows.DT_NOPREFIX
import platform.windows.DT_SINGLELINE
import platform.windows.DT_VCENTER
import platform.windows.DeleteObject
import platform.windows.DrawTextW
import platform.windows.Ellipse
import platform.windows.FF_DONTCARE
import platform.windows.FW_BOLD
import platform.windows.FW_MEDIUM
import platform.windows.FW_NORMAL
import platform.windows.FW_SEMIBOLD
import platform.windows.FillRect
import platform.windows.GetStockObject
import platform.windows.HDC
import platform.windows.HFONT
import platform.windows.NULL_PEN
import platform.windows.OUT_DEFAULT_PRECIS
import platform.windows.PS_SOLID
import platform.windows.RECT
import platform.windows.RoundRect
import platform.windows.SelectObject
import platform.windows.SetBkMode
import platform.windows.SetTextColor
import platform.windows.TRANSPARENT
import platform.windows.CLIP_DEFAULT_PRECIS

/**
 * Material 3 dark palette and GDI drawing primitives modeled after `example3D`'s
 * `PreferencesContent` and `DittoSettingsControls`.
 */
@OptIn(ExperimentalForeignApi::class)
object GdiTheme {
    fun rgb(r: Int, g: Int, b: Int): COLORREF =
        ((r and 0xFF) or ((g and 0xFF) shl 8) or ((b and 0xFF) shl 16)).toUInt()

    val bgRail: COLORREF = rgb(24, 24, 29)          // #18181D
    val bgPanel: COLORREF = rgb(31, 31, 38)         // #1F1F26
    val bgPopup: COLORREF = rgb(28, 28, 36)         // #1C1C24
    val bgCard: COLORREF = rgb(36, 36, 45)          // #24242D
    val bgField: COLORREF = rgb(40, 40, 50)         // #282832
    val bgHover: COLORREF = rgb(49, 49, 62)         // #31313E
    val bgSelection: COLORREF = rgb(45, 41, 68)     // #2D2944
    val border: COLORREF = rgb(52, 52, 66)          // #343442
    val borderStrong: COLORREF = rgb(72, 72, 92)    // #48485C
    val accent: COLORREF = rgb(183, 166, 246)       // #B7A6F6 (ditto lavender)
    val accentBg: COLORREF = rgb(62, 52, 102)       // #3E3466
    val thumbOn: COLORREF = rgb(26, 23, 38)         // #1A1726
    val text: COLORREF = rgb(236, 236, 241)         // #ECECF1
    val textSecondary: COLORREF = rgb(178, 178, 194)// #B2B2C2
    val textMuted: COLORREF = rgb(127, 127, 146)    // #7F7F92
    val green: COLORREF = rgb(129, 199, 132)        // #81C784
    val greenBg: COLORREF = rgb(32, 56, 38)         // #203826
    val amber: COLORREF = rgb(246, 195, 102)        // #F6C366
    val red: COLORREF = rgb(229, 115, 115)          // #E57373
    val redBg: COLORREF = rgb(66, 32, 36)           // #422024
    val teal: COLORREF = rgb(118, 212, 200)         // #76D4C8
    val tealBg: COLORREF = rgb(29, 58, 56)          // #1D3A38

    val fontTitle: HFONT? by lazy { createFont(18, FW_SEMIBOLD) }
    val fontSection: HFONT? by lazy { createFont(14, FW_SEMIBOLD) }
    val fontBody: HFONT? by lazy { createFont(14, FW_NORMAL) }
    val fontMedium: HFONT? by lazy { createFont(14, FW_MEDIUM) }
    val fontSmall: HFONT? by lazy { createFont(12, FW_NORMAL) }
    val fontSmallBold: HFONT? by lazy { createFont(12, FW_SEMIBOLD) }
    val fontMicro: HFONT? by lazy { createFont(11, FW_BOLD) }

    fun createFont(px: Int, weight: Int = FW_NORMAL, face: String = "Segoe UI"): HFONT? =
        CreateFontW(
            -px,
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

    fun dotColor(tone: TrayDotTone): COLORREF = when (tone) {
        TrayDotTone.GREEN -> green
        TrayDotTone.AMBER -> amber
        TrayDotTone.RED -> red
        TrayDotTone.GREY -> textMuted
        TrayDotTone.NONE -> bgPopup
    }

    fun fillBox(hdc: HDC, l: Int, t: Int, r: Int, b: Int, color: COLORREF) = memScoped {
        val rc = alloc<RECT>()
        rc.left = l
        rc.top = t
        rc.right = r
        rc.bottom = b
        val brush = CreateSolidBrush(color)
        FillRect(hdc, rc.ptr, brush)
        DeleteObject(brush)
    }

    fun drawRoundRect(
        hdc: HDC,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        radius: Int,
        fill: COLORREF,
        stroke: COLORREF? = null,
        strokeWidth: Int = 1,
    ) {
        val brush = CreateSolidBrush(fill)
        val pen = if (stroke != null) CreatePen(PS_SOLID, strokeWidth, stroke) else null
        val oldBrush = SelectObject(hdc, brush)
        val oldPen = if (pen != null) SelectObject(hdc, pen) else SelectObject(hdc, GetStockObject(NULL_PEN))
        RoundRect(hdc, l, t, r, b, radius * 2, radius * 2)
        SelectObject(hdc, oldBrush)
        SelectObject(hdc, oldPen)
        DeleteObject(brush)
        if (pen != null) DeleteObject(pen)
    }

    fun drawCircle(hdc: HDC, cx: Int, cy: Int, r: Int, fill: COLORREF) {
        val brush = CreateSolidBrush(fill)
        val oldBrush = SelectObject(hdc, brush)
        val oldPen = SelectObject(hdc, GetStockObject(NULL_PEN))
        Ellipse(hdc, cx - r, cy - r, cx + r + 1, cy + r + 1)
        SelectObject(hdc, oldBrush)
        SelectObject(hdc, oldPen)
        DeleteObject(brush)
    }

    fun drawText(
        hdc: HDC,
        text: String,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        color: COLORREF,
        font: HFONT?,
        flags: Int = DT_LEFT or DT_VCENTER or DT_SINGLELINE or DT_END_ELLIPSIS or DT_NOPREFIX,
    ) = memScoped {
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

    /**
     * Material 3 pill toggle switch (44x26) matching `example3D`'s `DittoSwitch`.
     */
    fun drawSwitch(hdc: HDC, x: Int, y: Int, checked: Boolean, hovered: Boolean) {
        val w = 44
        val h = 26
        val trackBg = when {
            checked -> accent
            hovered -> bgHover
            else -> bgField
        }
        val trackBorder = if (checked) accent else borderStrong
        drawRoundRect(hdc, x, y, x + w, y + h, h / 2, trackBg, trackBorder, 1)
        if (checked) {
            drawCircle(hdc, x + w - 13, y + h / 2, 9, thumbOn)
        } else {
            drawCircle(hdc, x + 13, y + h / 2, 6, textSecondary)
        }
    }

    /**
     * Material 3 pill button (30px height) matching `example3D`.
     */
    fun drawPillButton(
        hdc: HDC,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        label: String,
        hovered: Boolean,
        primary: Boolean = false,
        danger: Boolean = false,
        font: HFONT? = fontSmallBold,
    ) {
        val h = b - t
        val fill = when {
            primary && hovered -> rgb(200, 186, 252)
            primary -> accent
            danger && hovered -> rgb(86, 38, 44)
            danger -> redBg
            hovered -> bgHover
            else -> bgField
        }
        val stroke = when {
            primary -> fill
            danger -> red
            hovered -> accent
            else -> borderStrong
        }
        val fg = when {
            primary -> thumbOn
            danger -> red
            else -> text
        }
        drawRoundRect(hdc, l, t, r, b, h / 2, fill, stroke, 1)
        drawText(hdc, label, l + 10, t, r - 10, b, fg, font, platform.windows.DT_CENTER or DT_VCENTER or DT_SINGLELINE or DT_END_ELLIPSIS or DT_NOPREFIX)
    }

    /**
     * Draws a small dittoSPACE `[ ]` logo square.
     */
    fun drawDittoBadge(hdc: HDC, x: Int, y: Int, size: Int) {
        drawRoundRect(hdc, x, y, x + size, y + size, 6, rgb(31, 31, 46), rgb(86, 75, 138), 1)
        val pad = size / 4
        val st = maxOf(2, size / 11)
        val arm = maxOf(3, size / 5)
        // Left bracket
        fillBox(hdc, x + pad, y + pad, x + pad + st, y + size - pad, accent)
        fillBox(hdc, x + pad, y + pad, x + pad + arm, y + pad + st, accent)
        fillBox(hdc, x + pad, y + size - pad - st, x + pad + arm, y + size - pad, accent)
        // Right bracket
        fillBox(hdc, x + size - pad - st, y + pad, x + size - pad, y + size - pad, accent)
        fillBox(hdc, x + size - pad - arm, y + pad, x + size - pad, y + pad + st, accent)
        fillBox(hdc, x + size - pad - arm, y + size - pad - st, x + size - pad, y + size - pad, accent)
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
