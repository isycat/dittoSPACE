package space.ditto.server.core.local

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import space.ditto.server.core.parseIsoDateDays
import space.ditto.server.core.parseIsoTimestampMillis

internal const val MAX_ENTRY_SECONDS = 86_400L

/** One block of time an AI derived from ActivityWatch. The schema is documented in `docs/activity-data.md`. */
@Serializable
data class LocalActivityEntry(
    /** Chosen by the sender. Pushing the same ID again replaces the entry. */
    val id: String,
    /** The user's calendar date, `YYYY-MM-DD`. */
    val date: String,
    @SerialName("duration_seconds") val durationSeconds: Long,
    /** Project ID (e.g. `examplecad`) or custom project name (e.g. `talking to robot`). */
    val project: String = "",
    /** Optional dittoSPACE task ID (e.g. `CAD-42`). */
    @SerialName("task_id") val taskId: String = "",
    /** Optional custom activity name. */
    @SerialName("task_name") val taskName: String = "",
    val start: String = "",
    val end: String = "",
    val source: String = "activitywatch",
    val notes: String = "",
)

/** A push or the stored file does not match the schema. Nothing was written. */
class LocalActivityException(message: String) : Exception(message)

private val controlChars = Regex("[\\u0000-\\u001F\\u007F]+")

/** Checks [raw] against the schema and returns it with control characters and outer spaces removed. */
internal fun validateActivityEntry(raw: LocalActivityEntry, where: String): LocalActivityEntry {
    fun fail(reason: String): Nothing = throw LocalActivityException("$where: $reason")
    fun text(name: String, value: String, max: Int): String {
        val clean = value.replace(controlChars, " ").trim()
        if (clean.length > max) fail("$name is longer than $max characters")
        return clean
    }

    val entry = LocalActivityEntry(
        id = text("id", raw.id, 120),
        date = text("date", raw.date, 10),
        durationSeconds = raw.durationSeconds,
        project = text("project", raw.project, 96),
        taskId = text("task_id", raw.taskId, 48),
        taskName = text("task_name", raw.taskName, 120),
        start = text("start", raw.start, 48),
        end = text("end", raw.end, 48),
        source = text("source", raw.source, 48).ifEmpty { "activitywatch" },
        notes = text("notes", raw.notes, 240),
    )
    if (entry.id.isEmpty()) fail("id is empty")
    if (parseIsoDateDays(entry.date) == null) fail("date is not a YYYY-MM-DD date")
    if (entry.durationSeconds !in 1..MAX_ENTRY_SECONDS) fail("duration_seconds is not between 1 and $MAX_ENTRY_SECONDS")
    val start = entry.start.ifEmpty { null }?.let { parseIsoTimestampMillis(it) ?: fail("start is not an ISO-8601 time") }
    val end = entry.end.ifEmpty { null }?.let { parseIsoTimestampMillis(it) ?: fail("end is not an ISO-8601 time") }
    if (start != null && end != null && end <= start) fail("end is not after start")
    return entry
}

/** The markdown form of the activity data: YAML front matter, then one table row per entry. */
internal object ActivityMarkdown {
    private const val SCHEMA_LINE = "schema: dittospace-activity/1"
    private val columns = listOf(
        "date", "project", "task_id", "task_name", "duration_seconds", "start", "end", "source", "notes", "id",
    )
    private val headerRow = row(columns)

    private fun row(cells: List<String>): String = cells.joinToString(" | ", "| ", " |")

    private fun escape(cell: String): String = cell.replace("\\", "\\\\").replace("|", "\\|")

    fun render(entries: List<LocalActivityEntry>): String = buildString {
        append("---\n$SCHEMA_LINE\n---\n\n# Activity\n\n")
        append(headerRow).append('\n')
        append(row(columns.map { "---" })).append('\n')
        for (e in entries) {
            val cells = listOf(
                e.date, e.project, e.taskId, e.taskName, e.durationSeconds.toString(),
                e.start, e.end, e.source, e.notes, e.id,
            )
            append(row(cells.map(::escape))).append('\n')
        }
    }

    /** Throws [LocalActivityException] on anything it cannot read, so that a later write never drops it. */
    fun parse(text: String): List<LocalActivityEntry> {
        val lines = text.lines()
        if (lines.none { it.trim() == SCHEMA_LINE }) throw LocalActivityException("activity file has no '$SCHEMA_LINE'")
        val header = lines.indexOfFirst { it.trim() == headerRow }
        if (header < 0) throw LocalActivityException("activity file has no table with the expected columns")
        return lines.withIndex().drop(header + 2).filter { it.value.isNotBlank() }.map { (index, line) ->
            val where = "activity file line ${index + 1}"
            val cells = splitRow(line.trim())
            if (cells.size != columns.size) throw LocalActivityException("$where: expected ${columns.size} cells")
            val entry = LocalActivityEntry(
                date = cells[0],
                project = cells[1],
                taskId = cells[2],
                taskName = cells[3],
                durationSeconds = cells[4].toLongOrNull()
                    ?: throw LocalActivityException("$where: duration_seconds is not a number"),
                start = cells[5],
                end = cells[6],
                source = cells[7],
                notes = cells[8],
                id = cells[9],
            )
            validateActivityEntry(entry, where)
        }
    }

    private fun splitRow(line: String): List<String> {
        val cells = mutableListOf<String>()
        val cell = StringBuilder()
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '\\' && i + 1 < line.length -> {
                    i++
                    cell.append(line[i])
                }
                c == '|' -> {
                    cells += cell.toString().trim()
                    cell.clear()
                }
                else -> cell.append(c)
            }
            i++
        }
        // The first cell is the empty text before the leading pipe.
        return cells.drop(1)
    }
}
