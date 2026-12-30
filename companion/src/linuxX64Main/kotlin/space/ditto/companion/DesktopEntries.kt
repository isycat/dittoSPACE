package space.ditto.companion

import space.ditto.server.core.deleteFile
import space.ditto.server.core.fileExists
import space.ditto.server.core.getEnv
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes

/**
 * How [program] shows up in the menu of apps, and how it starts at sign-in. Both are small files that every Linux desktop
 * reads. https://specifications.freedesktop.org/desktop-entry-spec/latest/
 *
 * `TryExec` makes the desktop leave out an entry whose program is gone, so nobody has to remove these files.
 */
class DesktopEntries(
    private val program: String,
    private val iconPath: String = "${CompanionPaths.rootDir()}/icon.png",
    dataDir: String = directory("XDG_DATA_HOME", ".local/share"),
    configDir: String = directory("XDG_CONFIG_HOME", ".config"),
) {
    val menuPath = "$dataDir/applications/dittospace.desktop"
    val startupPath = "$configDir/autostart/dittospace.desktop"

    /** Adds the entry in the menu of apps, or corrects it when the program was moved. */
    fun showInMenu(icon: ByteArray?) {
        if (icon != null && !fileExists(iconPath)) writeFileBytes(iconPath, icon)
        write(
            menuPath,
            entry(START) + "Actions=preferences;restart;quit;\n" +
                action("preferences", "Preferences", PREFERENCES) + action("restart", "Restart", RESTART) + action("quit", "Quit", QUIT),
        )
    }

    /** Returns why it failed, or null. */
    fun setStartup(on: Boolean): String? {
        val done = if (on) write(startupPath, entry(BACKGROUND)) else !fileExists(startupPath) || deleteFile(startupPath)
        return if (done) null else "Cannot write to $startupPath."
    }

    private fun entry(argument: String) = "[Desktop Entry]\nType=Application\nName=dittoSPACE\n" +
        "Comment=Tasks, roadmap, wiki and chat for your team\nCategories=Office;ProjectManagement;\nIcon=${escaped(iconPath)}\n" +
        "TryExec=${escaped(program)}\nExec=${command(argument)}\nTerminal=false\nStartupNotify=false\n"

    private fun action(id: String, name: String, argument: String) = "\n[Desktop Action $id]\nName=$name\nExec=${command(argument)}\n"

    /** Written only when it differs, so that the desktop doesn't read it again at every start. */
    private fun write(path: String, text: String): Boolean =
        readFileBytes(path)?.decodeToString() == text || writeFileBytes(path, text.encodeToByteArray())

    private fun escaped(value: String) = value.replace("\\", "\\\\")

    /** In quotes, with the characters that mean something in them escaped, and then escaped again as every value is. */
    private fun command(argument: String): String {
        val quoted = program.replace(Regex("[\"`$\\\\]")) { "\\" + it.value }.replace("%", "%%")
        return escaped("\"$quoted\"") + if (argument.isEmpty()) "" else " $argument"
    }

    companion object {
        const val START = ""
        const val BACKGROUND = "--background"
        const val PREFERENCES = "--preferences"
        const val RESTART = "--restart"
        const val QUIT = "--quit"

        private fun directory(variable: String, otherwise: String): String =
            getEnv(variable)?.takeIf { it.startsWith('/') } ?: "${CompanionPaths.homeDir()}/$otherwise"
    }
}
