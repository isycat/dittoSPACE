package space.ditto.core

/**
 * The order of tasks that have the same priority: by [key], compared as text. A task that was moved by hand has a
 * `rank`. All others follow the ranked ones by id, and [between] can put a rank in between those too, so that a move
 * changes only the task that was moved.
 */
object TaskOrder {
    fun key(id: String, rank: String?): String = rank?.trim().orEmpty().ifEmpty { "~" + id.uppercase() }

    /** A rank after [above] and before [below]. Null stands for the start or the end. [above] must be less than [below]. */
    fun between(above: String?, below: String?): String {
        val a = above.orEmpty()
        val last = a.lastOrNull()
        // Counts on, "aB" to "aO", so that a rank doesn't get longer with every move to the end.
        if (last != null && last in 'A'..'y' && last in DIGITS) {
            val next = a.dropLast(1) + middle(last, 'z')
            if (below == null || next < below) return next
        }
        return if (below == null || !below.startsWith(a)) a + MIDDLE else a + before(below.drop(a.length))
    }

    /** Text that is less than [text] and not empty. */
    private fun before(text: String): String {
        val first = text.firstOrNull() ?: return MIDDLE
        return when {
            first > 'z' -> MIDDLE
            first > '1' -> middle('0', first).toString()
            first == '1' -> "0$MIDDLE"
            first == '0' -> "-$MIDDLE"
            // Only a "-" of an id or of an earlier rank is left, and something always follows it.
            else -> first + before(text.drop(1))
        }
    }

    private const val MIDDLE = "V"
    private const val DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

    /** A letter or digit between the two, or the next one after [from] when they are neighbours. */
    private fun middle(from: Char, to: Char): Char {
        val low = DIGITS.count { it <= from }
        val high = DIGITS.count { it < to }
        return DIGITS[(low + high) / 2]
    }
}
