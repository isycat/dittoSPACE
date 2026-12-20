package space.ditto.server.core

/**
 * Pure Kotlin/Native UTC ISO-8601 timestamp helpers (zero JVM deps, works on mingwX64 & linuxX64).
 */

private fun floorDivLong(a: Long, b: Long): Long {
    var q = a / b
    if ((a xor b) < 0L && q * b != a) q -= 1L
    return q
}

private fun floorModLong(a: Long, b: Long): Long = a - floorDivLong(a, b) * b

private fun pad2(n: Int): String = if (n in 0..9) "0$n" else n.toString()

private fun pad4(n: Long): String = when {
    n < 0L -> "-" + (-n).toString().padStart(4, '0')
    n < 10L -> "000$n"
    n < 100L -> "00$n"
    n < 1000L -> "0$n"
    else -> n.toString()
}

/**
 * Formats [epochMillis] as strict UTC ISO-8601 `"YYYY-MM-DDTHH:MM:SSZ"` using
 * Howard Hinnant's civil-from-days integer algorithm.
 */
fun formatEpochMillisIso(epochMillis: Long): String {
    val totalSeconds = floorDivLong(epochMillis, 1000L)
    val days = floorDivLong(totalSeconds, 86_400L)
    val secsOfDay = floorModLong(totalSeconds, 86_400L)

    val hour = (secsOfDay / 3600L).toInt()
    val minute = ((secsOfDay % 3600L) / 60L).toInt()
    val second = (secsOfDay % 60L).toInt()

    // Howard Hinnant's civil_from_days: https://howardhinnant.github.io/date_algorithms.html
    val z = days + 719_468L
    val era = (if (z >= 0L) z else z - 146_096L) / 146_097L
    val doe = z - era * 146_097L // [0, 146096]
    val yoe = (doe - doe / 1460L + doe / 36_524L - doe / 146_096L) / 365L // [0, 399]
    var y = yoe + era * 400L
    val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L) // [0, 365]
    val mp = (5L * doy + 2L) / 153L // [0, 11]
    val d = (doy - (153L * mp + 2L) / 5L + 1L).toInt() // [1, 31]
    val m = (mp + (if (mp < 10L) 3L else -9L)).toInt() // [1, 12]
    if (m <= 2) y += 1L

    return "${pad4(y)}-${pad2(m)}-${pad2(d)}T${pad2(hour)}:${pad2(minute)}:${pad2(second)}Z"
}

/**
 * Normalizes a persisted or incoming timestamp string:
 * - Blank input returns `""`.
 * - Pure ASCII digits of length 10..14 are converted via [formatEpochMillisIso]
 *   (>= 12 digits treated as epoch milliseconds; 10..11 digits treated as epoch seconds).
 * - Any other value is returned unchanged.
 */
fun normalizeTimestamp(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.length in 10..14 && trimmed.all { it in '0'..'9' }) {
        val value = trimmed.toLongOrNull() ?: return trimmed
        val millis = if (trimmed.length >= 12) value else value * 1000L
        return formatEpochMillisIso(millis)
    }
    return raw
}
