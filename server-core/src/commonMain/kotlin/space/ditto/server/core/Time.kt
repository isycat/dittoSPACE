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

private val ISO_DATE_RE = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")
private val ISO_TS_RE = Regex("""^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})(?::(\d{2})(?:\.\d+)?)?(Z|[+-]\d{2}:?\d{2})?$""")

private fun isLeapYear(y: Long): Boolean = (y % 4L == 0L && y % 100L != 0L) || (y % 400L == 0L)

private fun daysInMonth(y: Long, m: Int): Int = when (m) {
    1, 3, 5, 7, 8, 10, 12 -> 31
    4, 6, 9, 11 -> 30
    2 -> if (isLeapYear(y)) 29 else 28
    else -> 0
}

/** Howard Hinnant's days_from_civil: days since 1970-01-01 UTC. */
fun daysFromCivil(year: Long, month: Int, day: Int): Long {
    val y = if (month <= 2) year - 1L else year
    val era = (if (y >= 0L) y else y - 399L) / 400L
    val yoe = y - era * 400L
    val mp = month.toLong() + (if (month > 2) -3L else 9L)
    val doy = (153L * mp + 2L) / 5L + day.toLong() - 1L
    val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
    return era * 146_097L + doe - 719_468L
}

/** Validates a strict `YYYY-MM-DD` calendar date and returns days since 1970-01-01, or null if invalid. */
fun parseIsoDateDays(raw: String): Long? {
    val m = ISO_DATE_RE.matchEntire(raw.trim()) ?: return null
    val year = m.groupValues[1].toLongOrNull() ?: return null
    val month = m.groupValues[2].toIntOrNull() ?: return null
    val day = m.groupValues[3].toIntOrNull() ?: return null
    if (month !in 1..12 || day !in 1..daysInMonth(year, month)) return null
    return daysFromCivil(year, month, day)
}

/** Formats UTC epoch millis as `YYYY-MM-DD`. */
fun formatEpochMillisDate(epochMillis: Long): String = formatEpochMillisIso(epochMillis).substring(0, 10)

/** Parses an ISO-8601 UTC/offset timestamp, `YYYY-MM-DD`, or numeric epoch string into epoch millis. */
fun parseIsoTimestampMillis(raw: String): Long? {
    val s = raw.trim()
    if (s.isEmpty()) return null
    if (s.length in 10..14 && s.all { it in '0'..'9' }) {
        val v = s.toLongOrNull() ?: return null
        return if (s.length >= 12) v else v * 1000L
    }
    ISO_DATE_RE.matchEntire(s)?.let {
        val days = parseIsoDateDays(s) ?: return null
        return days * 86_400_000L
    }
    val m = ISO_TS_RE.matchEntire(s) ?: return null
    val year = m.groupValues[1].toLongOrNull() ?: return null
    val month = m.groupValues[2].toIntOrNull() ?: return null
    val day = m.groupValues[3].toIntOrNull() ?: return null
    if (month !in 1..12 || day !in 1..daysInMonth(year, month)) return null
    val hour = m.groupValues[4].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
    val min = m.groupValues[5].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
    val sec = m.groupValues[6].ifEmpty { "0" }.toIntOrNull()?.takeIf { it in 0..60 } ?: return null
    val tz = m.groupValues[7]
    val offsetSeconds = when {
        tz.isEmpty() || tz == "Z" -> 0L
        else -> {
            val sign = if (tz[0] == '-') -1L else 1L
            val digits = tz.substring(1).replace(":", "")
            if (digits.length != 4) return null
            val th = digits.substring(0, 2).toLongOrNull() ?: return null
            val tm = digits.substring(2, 4).toLongOrNull() ?: return null
            sign * (th * 3600L + tm * 60L)
        }
    }
    val days = daysFromCivil(year, month, day)
    val totalSec = days * 86_400L + hour * 3600L + min * 60L + sec.coerceAtMost(59) - offsetSeconds
    return totalSec * 1000L
}
