package space.ditto.core

/** Finds characters a reader cannot see, so text from strangers can be shown with nothing hidden in it. */
object HiddenText {
    /** A piece of the text. When [hidden], [text] describes the invisible characters that stood there. */
    data class Part(val text: String, val hidden: Boolean)

    /** Splits [s] into visible text and descriptions of what is invisible. Line breaks and tabs stay as they are. */
    fun parts(s: String): List<Part> {
        val out = mutableListOf<Part>()
        val visible = StringBuilder()
        val run = mutableListOf<Int>()
        fun endRun() {
            if (run.isNotEmpty()) out += Part(describe(run), hidden = true)
            run.clear()
        }
        val text = s.replace("\r\n", "\n")
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val pair = c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
            val cp = if (pair) 0x10000 + ((c.code - 0xD800) shl 10) + (text[i + 1].code - 0xDC00) else c.code
            if (if (pair) isHiddenPair(cp) else isHidden(c)) {
                if (visible.isNotEmpty()) out += Part(visible.toString(), hidden = false)
                visible.clear()
                run += cp
            } else {
                endRun()
                visible.append(c)
                if (pair) visible.append(text[i + 1])
            }
            i += if (pair) 2 else 1
        }
        endRun()
        if (visible.isNotEmpty()) out += Part(visible.toString(), hidden = false)
        return out
    }

    private fun isHidden(c: Char): Boolean = when (c) {
        '\n', '\t', ' ' -> false
        in FILLERS, in '\uFE00'..'\uFE0F', in '\u180B'..'\u180F' -> true
        else -> c.category in HIDDEN
    }

    /** Musical and shorthand format characters, tags and variation selectors, and private use. */
    private fun isHiddenPair(cp: Int): Boolean =
        cp in 0x1BCA0..0x1BCA3 || cp in 0x1D173..0x1D17A || cp >= 0xE0000

    private fun describe(run: List<Int>): String {
        // Tag characters are an invisible copy of ASCII, so a whole sentence can hide in them.
        if (run.all { it in TAGS }) return "hidden text: " + run.joinToString("") { (it - 0xE0000).toChar().toString() }
        val names = run.distinct().map { cp -> "U+" + cp.toString(16).uppercase().padStart(4, '0') }
        return names.take(8).joinToString(" ") + (if (names.size > 8) " …" else "") + (if (run.size > 1) " (${run.size} characters)" else "")
    }

    private val TAGS = 0xE0020..0xE007E

    /** Letters and marks that draw nothing. */
    private val FILLERS = setOf('\u034F', '\u115F', '\u1160', '\u17B4', '\u17B5', '\u2800', '\u3164', '\uFFA0')

    private val HIDDEN = setOf(
        CharCategory.CONTROL, CharCategory.FORMAT, CharCategory.SURROGATE, CharCategory.PRIVATE_USE, CharCategory.UNASSIGNED,
        CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR, CharCategory.SPACE_SEPARATOR,
    )
}
