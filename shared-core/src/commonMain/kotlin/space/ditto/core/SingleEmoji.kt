package space.ditto.core

/**
 * Tells whether a text from outside is exactly one emoji. Follows the emoji sequences of Unicode TS #51, except
 * flags built from tag characters (England, Scotland, Wales): those characters are invisible and can hide text.
 */
object SingleEmoji {
    private const val JOINER = 0x200D
    private const val EMOJI_STYLE = 0xFE0F
    private const val KEYCAP = 0x20E3
    private val SKIN_TONES = 0x1F3FB..0x1F3FF
    private val FLAG_LETTERS = 0x1F1E6..0x1F1FF

    /** The longest joined emoji in use have four parts, such as a family of four. */
    private const val MAX_PARTS = 4

    fun matches(s: String): Boolean {
        if (s.isEmpty() || s.length > 32) return false
        val cps = codePoints(s) ?: return false
        if (cps.size == 2 && cps.all { it in FLAG_LETTERS }) return true
        if (cps.last() == KEYCAP) {
            val key = cps.first()
            return (key in 0x30..0x39 || key == 0x23 || key == 0x2A) && (cps.size == 2 || cps.size == 3 && cps[1] == EMOJI_STYLE)
        }
        var i = 0
        var parts = 0
        while (true) {
            if (i >= cps.size || !isPicture(cps[i]) || ++parts > MAX_PARTS) return false
            i++
            if (i < cps.size && (cps[i] == EMOJI_STYLE || cps[i] in SKIN_TONES)) i++
            if (i == cps.size) return true
            if (cps[i++] != JOINER) return false
        }
    }

    /** Null when the text has half a surrogate pair. */
    private fun codePoints(s: String): List<Int>? {
        val out = mutableListOf<Int>()
        var i = 0
        while (i < s.length) {
            val c = s[i++]
            out += when {
                !c.isSurrogate() -> c.code
                c.isHighSurrogate() && i < s.length && s[i].isLowSurrogate() -> 0x10000 + ((c.code - 0xD800) shl 10) + (s[i++].code - 0xDC00)
                else -> return null
            }
        }
        return out
    }

    private fun isPicture(cp: Int): Boolean = cp !in SKIN_TONES && PICTURES.any { cp in it }

    private val PICTURES = listOf(
        0x00A9..0x00A9, 0x00AE..0x00AE, 0x203C..0x203C, 0x2049..0x2049, 0x2122..0x2122, 0x2139..0x2139, 0x2194..0x2199,
        0x21A9..0x21AA, 0x231A..0x231B, 0x2328..0x2328, 0x23CF..0x23CF, 0x23E9..0x23F3, 0x23F8..0x23FA, 0x24C2..0x24C2,
        0x25AA..0x25AB, 0x25B6..0x25B6, 0x25C0..0x25C0, 0x25FB..0x25FE, 0x2600..0x27BF, 0x2934..0x2935, 0x2B05..0x2B07,
        0x2B1B..0x2B1C, 0x2B50..0x2B50, 0x2B55..0x2B55, 0x3030..0x3030, 0x303D..0x303D, 0x3297..0x3297, 0x3299..0x3299,
        0x1F004..0x1F004, 0x1F0CF..0x1F0CF, 0x1F170..0x1F171, 0x1F17E..0x1F17F, 0x1F18E..0x1F18E, 0x1F191..0x1F19A,
        0x1F201..0x1F202, 0x1F21A..0x1F21A, 0x1F22F..0x1F22F, 0x1F232..0x1F23A, 0x1F250..0x1F251, 0x1F300..0x1F64F,
        0x1F680..0x1F6FF, 0x1F7E0..0x1F7F0, 0x1F90C..0x1F9FF, 0x1FA70..0x1FAFF,
    )
}
