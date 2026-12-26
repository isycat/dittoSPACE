package space.ditto.web.ui

import kotlin.js.Date

/** Calendar days as ISO `YYYY-MM-DD` text, and how people read and type them. */

internal val MONTH_SHORT = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
internal val MONTH_FULL = listOf(
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
)
internal val WEEKDAY_FULL = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

private fun pad2(v: Int): String = v.toString().padStart(2, '0')

internal fun isoFromParts(year: Int, month1: Int, day: Int): String =
    "${year.toString().padStart(4, '0')}-${pad2(month1)}-${pad2(day)}"

internal fun todayIso(): String {
    val d = Date()
    return isoFromParts(d.getFullYear(), d.getMonth() + 1, d.getDate())
}

/** Year, month and day of a real calendar day, or null (31 February is none). */
internal fun parseIsoParts(iso: String): Triple<Int, Int, Int>? {
    val p = iso.trim().split('-')
    if (p.size != 3) return null
    return dayOrNull(p[0].toIntOrNull(), p[1].toIntOrNull(), p[2].toIntOrNull())
}

private fun dayOrNull(y: Int?, m: Int?, d: Int?): Triple<Int, Int, Int>? {
    if (y == null || m == null || d == null) return null
    if (y !in 1..9999 || m !in 1..12 || d !in 1..monthDaysCount(y, m)) return null
    return Triple(y, m, d)
}

internal fun addDaysIso(iso: String, deltaDays: Int): String {
    val (y, m, d) = parseIsoParts(iso) ?: return iso
    val dt = Date(Date.UTC(y, m - 1, d + deltaDays))
    return isoFromParts(dt.getUTCFullYear(), dt.getUTCMonth() + 1, dt.getUTCDate())
}

/** The same day some months on, or that month's last day when it is shorter. */
internal fun addMonthsIso(iso: String, delta: Int): String {
    val (y, m, d) = parseIsoParts(iso) ?: return iso
    val months = y * 12 + (m - 1) + delta
    val year = months.floorDiv(12)
    val month = months.mod(12) + 1
    return isoFromParts(year, month, minOf(d, monthDaysCount(year, month)))
}

internal fun monthDaysCount(year: Int, month1: Int): Int = Date(Date.UTC(year, month1, 0)).getUTCDate()

/** 0 = Monday .. 6 = Sunday. */
internal fun weekdayMon0(iso: String): Int {
    val (y, m, d) = parseIsoParts(iso) ?: return 0
    return (Date(Date.UTC(y, m - 1, d)).getUTCDay() + 6) % 7
}

internal fun normalizeDateRange(a: String, b: String): Pair<String, String> = if (a <= b) a to b else b to a

/** "9 January", with the year when it isn't this one. */
internal fun dayLabel(iso: String, alwaysYear: Boolean = false): String {
    val (y, m, d) = parseIsoParts(iso) ?: return iso
    return "$d ${MONTH_FULL[m - 1]}" + if (alwaysYear || y != Date().getFullYear()) " $y" else ""
}

/** "18 December", "14 to 20 December" or "27 November to 3 December", with the year when it isn't this one. */
internal fun formatPeriodLabel(fromIso: String, toIso: String): String {
    val a = parseIsoParts(fromIso) ?: return "$fromIso to $toIso"
    val b = parseIsoParts(toIso) ?: return "$fromIso to $toIso"
    if (fromIso == toIso) return dayLabel(fromIso)
    val start = if (a.first == b.first && a.second == b.second) "${a.third}" else dayLabel(fromIso, alwaysYear = a.first != b.first)
    return "$start to ${dayLabel(toIso, alwaysYear = a.first != b.first)}"
}

/** The order people here write a date in: "dmy", "mdy" or "ymd", from the browser's language. */
private val typedOrder: String by lazy {
    try {
        val parts = js("new Intl.DateTimeFormat().formatToParts(new Date())").unsafeCast<Array<dynamic>>()
        parts.map { it.type as String }.filter { it == "day" || it == "month" || it == "year" }.joinToString("") { it.take(1) }
            .takeIf { it.length == 3 } ?: "dmy"
    } catch (_: Throwable) { "dmy" }
}

internal val typedHint: String get() = when (typedOrder) { "mdy" -> "mm/dd/yyyy"; "ymd" -> "yyyy-mm-dd"; else -> "dd/mm/yyyy" }

/** [iso] the way it is typed into a date field. */
internal fun typedDate(iso: String): String {
    val (y, m, d) = parseIsoParts(iso) ?: return ""
    return when (typedOrder) { "mdy" -> "${pad2(m)}/${pad2(d)}/$y"; "ymd" -> iso; else -> "${pad2(d)}/${pad2(m)}/$y" }
}

/** Reads what was typed: numbers in the local order with any separator, or year first. Null while it isn't a whole date. */
internal fun parseTyped(text: String): String? {
    val n = text.trim().split(Regex("[^0-9]+")).filter { it.isNotEmpty() }
    if (n.size != 3) return null
    val order = if (n[0].length == 4) "ymd" else typedOrder
    val yearText = n[order.indexOf('y')]
    if (yearText.length != 4 && yearText.length != 2) return null
    val year = yearText.toInt() + if (yearText.length == 2) 2000 else 0
    val p = dayOrNull(year, n[order.indexOf('m')].toIntOrNull(), n[order.indexOf('d')].toIntOrNull()) ?: return null
    return isoFromParts(p.first, p.second, p.third)
}
