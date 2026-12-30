package space.ditto.companion

import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The color of the dot on the icon's corner, as 0xRRGGBB, or null for none. */
val TrayBadge.dotRgb: Int?
    get() = when (this) {
        TrayBadge.NONE -> null
        TrayBadge.QUIET -> 0xC7BEF5
        TrayBadge.PAUSED -> 0xF2C14E
        TrayBadge.OFFLINE -> 0x7E7C96
        TrayBadge.PROBLEM -> 0xF2B8B5
    }

/**
 * The app's icon as [size] rows of [size] ARGB pixels: on its rounded dark [tile] or only the brackets, with a dot in the
 * bottom right corner if [dotRgb] is given.
 */
fun appIconPixels(size: Int = EmbeddedAppIcons.SIZE, dotRgb: Int? = null, tile: Boolean = true): IntArray {
    val src = if (tile) EmbeddedAppIcons.appTile64 else EmbeddedAppIcons.trayMark64
    val srcSize = EmbeddedAppIcons.SIZE
    val pixels = IntArray(size * size) { i ->
        val at = ((i / size) * srcSize / size * srcSize + (i % size) * srcSize / size) * 4
        (0..3).fold(0) { pixel, byte -> pixel or ((src[at + byte].toInt() and 0xFF) shl (8 * byte)) }
    }
    if (dotRgb == null) return pixels
    val radius = size * 0.20f
    val ring = maxOf(1.5f, size * 0.055f)
    val center = size - radius - 1.5f
    for (y in 0 until size) {
        for (x in 0 until size) {
            val d = sqrt((x + 0.5f - center) * (x + 0.5f - center) + (y + 0.5f - center) * (y + 0.5f - center))
            val ringCover = (0.5f - (d - (radius + ring * 0.4f))).coerceIn(0f, 1f)
            if (ringCover <= 0f) continue
            val dotCover = (0.5f - (d - (radius - ring * 0.5f))).coerceIn(0f, 1f)
            pixels[y * size + x] = blendOver(blendOver(pixels[y * size + x], 0x14141C, ringCover), dotRgb, dotCover)
        }
    }
    return pixels
}

private fun blendOver(under: Int, rgb: Int, alpha: Float): Int {
    if (alpha <= 0.001f) return under
    val underAlpha = (under ushr 24) / 255f
    val outAlpha = alpha + underAlpha * (1f - alpha)
    fun mix(shift: Int): Int {
        val mixed = ((rgb shr shift and 0xFF) * alpha + (under shr shift and 0xFF) * underAlpha * (1f - alpha)) / outAlpha
        return mixed.roundToInt().coerceIn(0, 255) shl shift
    }
    return ((outAlpha * 255f).roundToInt().coerceIn(0, 255) shl 24) or mix(16) or mix(8) or mix(0)
}
