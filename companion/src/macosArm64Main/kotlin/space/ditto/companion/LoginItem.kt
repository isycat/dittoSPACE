package space.ditto.companion

import space.ditto.server.core.deleteFile
import space.ditto.server.core.fileExists
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes

/** Starts the companion without opening the browser. */
const val BACKGROUND = "--background"

/** Starts the app at sign-in, with a file that macOS reads then. */
class LoginItem(private val path: String = "${CompanionPaths.homeDir()}/Library/LaunchAgents/space.ditto.companion.plist") {
    /** [app] is the `.app` directory. Returns why it failed, or null. */
    fun set(on: Boolean, app: String?): String? {
        if (!on) return if (!fileExists(path) || deleteFile(path)) null else "Cannot remove $path."
        if (app == null) return "This works only for the installed dittoSPACE app."
        // macOS runs an app that was never moved from another, random place each time.
        if ("/AppTranslocation/" in app) return "Move dittoSPACE to Applications first, and open it from there."
        val text = plist(app)
        val done = readFileBytes(path)?.decodeToString() == text || writeFileBytes(path, text.encodeToByteArray())
        return if (done) null else "Cannot write to $path."
    }

    private fun plist(app: String): String {
        val name = app.replace("&", "&amp;").replace("<", "&lt;")
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0"><dict>
              <key>Label</key><string>space.ditto.companion</string>
              <key>AssociatedBundleIdentifiers</key><string>space.ditto.companion</string>
              <key>ProgramArguments</key><array>
                <string>$name/Contents/MacOS/dittospace-companion</string><string>$BACKGROUND</string>
              </array>
              <key>RunAtLoad</key><true/>
            </dict></plist>
        """.trimIndent() + "\n"
    }
}
