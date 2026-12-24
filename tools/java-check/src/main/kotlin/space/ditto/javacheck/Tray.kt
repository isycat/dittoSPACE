package space.ditto.javacheck

import java.awt.SystemTray
import java.awt.TrayIcon

/** The test's icon in the notification area. */
class Tray {
    private var icon: TrayIcon? = null

    fun show() {
        check(SystemTray.isSupported()) { "Java finds no notification area here." }
        val newIcon = TrayIcon(iconImage(32), "dittoSPACE Java test")
        newIcon.isImageAutoSize = true
        SystemTray.getSystemTray().add(newIcon)
        icon = newIcon
    }

    fun notify(text: String) {
        val shown = checkNotNull(icon) { "Needs the tray icon." }
        shown.displayMessage("dittoSPACE Java test", text, TrayIcon.MessageType.INFO)
    }

    fun remove() {
        icon?.let(SystemTray.getSystemTray()::remove)
        icon = null
    }
}
