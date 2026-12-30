package space.ditto.companion.wake

/**
 * What a terminal program shows now, to look for words on it. Understands the escape codes that move, write and erase;
 * colours and the rest are skipped. Every letter takes one cell, so wide ones shift the rest of their line.
 *
 * A screen shows the owner's conversation: never log, keep or report it.
 */
class TerminalScreen(private val columns: Int = COLUMNS, private val rows: Int = ROWS) {
    private val cells = Array(rows) { CharArray(columns) { ' ' } }
    private var row = 0
    private var column = 0
    private var savedRow = 0
    private var savedColumn = 0

    /** The rows that scroll. */
    private var top = 0
    private var bottom = rows - 1

    /** A UTF-8 letter that is not complete yet, and how many bytes of it are missing. */
    private var letter = 0
    private var left = 0

    private var state = State.TEXT
    private val codes = StringBuilder()

    private enum class State { TEXT, ESCAPE, SEQUENCE, STRING, STRING_ESCAPE, CHARSET }

    fun add(chunk: ByteArray) {
        for (byte in chunk) add(byte.toInt() and 0xFF)
    }

    /** True when [words] are on it, whatever their spacing and line breaks. */
    operator fun contains(words: String): Boolean = words.replace(" ", "") in compact()

    /** For tests. */
    override fun toString() = cells.joinToString("\n") { it.concatToString().trimEnd() }.trimEnd()

    private fun compact() = buildString { for (line in cells) for (c in line) if (c != ' ') append(c) }

    private fun add(c: Int) {
        state = when (state) {
            State.TEXT -> text(c)
            State.ESCAPE -> escape(c)
            // Ends with a letter or one of @[\]^_`{|}~
            State.SEQUENCE -> when (c) {
                in 0x40..0x7E -> { sequence(c.toChar()); State.TEXT }
                ESC -> State.ESCAPE
                else -> { if (codes.length < 64) codes.append(c.toChar()); State.SEQUENCE }
            }
            State.CHARSET -> State.TEXT
            // A title or a link: ends with BEL or ESC \
            State.STRING -> when (c) {
                BEL -> State.TEXT
                ESC -> State.STRING_ESCAPE
                else -> State.STRING
            }
            State.STRING_ESCAPE -> if (c == '\\'.code) State.TEXT else State.STRING
        }
    }

    private fun text(c: Int): State {
        when (c) {
            ESC -> return State.ESCAPE
            0x08 -> column = (minOf(column, columns - 1) - 1).coerceAtLeast(0)
            0x09 -> column = (column / 8 * 8 + 8).coerceAtMost(columns - 1)
            0x0A, 0x0B, 0x0C -> down()
            0x0D -> column = 0
            in 0x20..0x7E -> put(c.toChar())
            in 0xC0..0xFF -> {
                left = if (c >= 0xF0) 3 else if (c >= 0xE0) 2 else 1
                letter = c and (0x3F shr left)
            }
            in 0x80..0xBF -> if (left > 0) {
                letter = (letter shl 6) or (c and 0x3F)
                if (--left == 0) put(if (letter <= 0xFFFF) letter.toChar() else '?')
            }
        }
        return State.TEXT
    }

    private fun put(c: Char) {
        if (column >= columns) {
            column = 0
            down()
        }
        cells[row][column++] = c
    }

    private fun down() {
        if (row == bottom) scroll(top, 1) else if (row < rows - 1) row++
    }

    /** Moves the rows from [from] to the end of the scrolling part up by [count], or down when it is negative. */
    private fun scroll(from: Int, count: Int) {
        repeat(minOf(kotlin.math.abs(count), bottom - from + 1)) {
            if (count > 0) {
                for (r in from until bottom) cells[r + 1].copyInto(cells[r])
                cells[bottom].fill(' ')
            } else {
                for (r in bottom downTo from + 1) cells[r - 1].copyInto(cells[r])
                cells[from].fill(' ')
            }
        }
    }

    private fun escape(c: Int): State {
        when (c.toChar()) {
            '[' -> { codes.clear(); return State.SEQUENCE }
            ']', 'P', '_', '^', 'X' -> return State.STRING
            '(', ')', '*', '+', '#', '%', ' ' -> return State.CHARSET
            '7' -> { savedRow = row; savedColumn = column }
            '8' -> { row = savedRow; column = savedColumn }
            'D' -> down()
            'E' -> { column = 0; down() }
            'M' -> if (row == top) scroll(top, -1) else if (row > 0) row--
            'c' -> { cells.forEach { it.fill(' ') }; row = 0; column = 0; top = 0; bottom = rows - 1 }
            else -> if (c == ESC) return State.ESCAPE
        }
        return State.TEXT
    }

    private fun sequence(end: Char) {
        if (codes.startsWith("?")) {
            // The other screen, for programs that take the whole window.
            if (codes.toString() == "?1049" && (end == 'h' || end == 'l')) cells.forEach { it.fill(' ') }
            return
        }
        if (codes.any { it !in '0'..'9' && it != ';' }) return
        val numbers = codes.split(';').map { it.toIntOrNull() ?: 0 }
        val first = numbers[0]
        val count = first.coerceIn(1, 1_000)
        val line = cells[row]
        val at = minOf(column, columns - 1)
        when (end) {
            'A' -> row = (row - count).coerceAtLeast(0)
            'B' -> row = (row + count).coerceAtMost(rows - 1)
            'C' -> column = (at + count).coerceAtMost(columns - 1)
            'D' -> column = (at - count).coerceAtLeast(0)
            'E' -> { row = (row + count).coerceAtMost(rows - 1); column = 0 }
            'F' -> { row = (row - count).coerceAtLeast(0); column = 0 }
            'G', '`' -> column = count.coerceAtMost(columns) - 1
            'd' -> row = count.coerceAtMost(rows) - 1
            'H', 'f' -> {
                row = count.coerceAtMost(rows) - 1
                column = (numbers.getOrNull(1) ?: 1).coerceIn(1, columns) - 1
            }
            'J' -> when (first) {
                0 -> { line.fill(' ', at); for (r in row + 1 until rows) cells[r].fill(' ') }
                1 -> { line.fill(' ', 0, at + 1); for (r in 0 until row) cells[r].fill(' ') }
                2 -> cells.forEach { it.fill(' ') }
            }
            'K' -> when (first) {
                0 -> line.fill(' ', at)
                1 -> line.fill(' ', 0, at + 1)
                2 -> line.fill(' ')
            }
            'X' -> line.fill(' ', at, minOf(at + count, columns))
            'P' -> repeat(minOf(count, columns - at)) { line.copyInto(line, at, at + 1); line[columns - 1] = ' ' }
            '@' -> repeat(minOf(count, columns - at)) { line.copyInto(line, at + 1, at, columns - 1); line[at] = ' ' }
            'L' -> if (row in top..bottom) scroll(row, -count)
            'M' -> if (row in top..bottom) scroll(row, count)
            'S' -> scroll(top, count)
            'T' -> scroll(top, -count)
            'r' -> {
                val last = (numbers.getOrNull(1) ?: 0).let { if (it == 0) rows else it.coerceAtMost(rows) } - 1
                if (count - 1 < last) {
                    top = count - 1
                    bottom = last
                }
                row = 0
                column = 0
            }
            's' -> { savedRow = row; savedColumn = column }
            'u' -> { row = savedRow; column = savedColumn }
        }
    }

    companion object {
        const val COLUMNS = 160
        const val ROWS = 50
        private const val ESC = 0x1B
        private const val BEL = 0x07
    }
}
