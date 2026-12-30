// Compiled into the Linux and macOS targets (see build.gradle.kts).
package space.ditto.companion

/** A row of a menu that the system draws. */
data class NativeMenuRow(
    val label: String,
    val checked: Boolean = false,
    /** Null for a line that only says something. */
    val action: TrayAction? = null,
    val isSeparator: Boolean = false,
)

/** The tray menu without its colors and icons. Its header is two rows here, because a system's own menu has one line in each. */
fun nativeMenu(entries: List<TrayEntry>): List<NativeMenuRow> = entries.flatMap { entry ->
    when (entry) {
        is TrayEntry.Header -> listOf(NativeMenuRow(entry.title, action = entry.action), NativeMenuRow(entry.subtitle))
        TrayEntry.Separator -> listOf(NativeMenuRow("", isSeparator = true))
        is TrayEntry.Row -> listOf(NativeMenuRow(entry.label, entry.checked, entry.action))
    }
}
