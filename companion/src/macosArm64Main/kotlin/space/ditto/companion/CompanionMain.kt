package space.ditto.companion

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import platform.AppKit.NSAlert
import platform.AppKit.NSApplication
import platform.AppKit.NSApplicationActivationPolicy
import platform.AppKit.NSApplicationDelegateProtocol
import platform.AppKit.NSBezierPath
import platform.AppKit.NSColor
import platform.AppKit.NSControlStateValueOn
import platform.AppKit.NSImage
import platform.AppKit.NSMenu
import platform.AppKit.NSMenuDelegateProtocol
import platform.AppKit.NSMenuItem
import platform.AppKit.NSStatusBar
import platform.AppKit.NSStatusItem
import platform.AppKit.NSVariableStatusItemLength
import platform.AppKit.NSWorkspace
import platform.Foundation.NSMakeRect
import platform.Foundation.NSMakeSize
import platform.Foundation.NSNotification
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSURL
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.ensureDir

/** The menu bar app: the same menu as the Windows tray icon, without what macOS has no window for yet. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class MenuBarApp(private val lock: SingleInstance) : NSObject(), NSApplicationDelegateProtocol, NSMenuDelegateProtocol {
    private var config = CompanionConfigStore.load()
    private val localServer = LocalServerManager()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var statusItem: NSStatusItem? = null
    private var restarting = false

    /** The action of each menu item, by its tag. */
    private val actions = mutableListOf<TrayAction>()

    override fun applicationDidFinishLaunching(notification: NSNotification) {
        val item = NSStatusBar.systemStatusBar.statusItemWithLength(NSVariableStatusItemLength)
        item.button?.image = menuBarIcon()
        item.button?.toolTip = "dittoSPACE"
        item.menu = NSMenu().also { it.delegate = this }
        statusItem = item
        if (config.servers.isEmpty()) startFirstVault() else localServer.syncWith(config.activeServer())
    }

    /** Opening the app again while it runs. */
    override fun applicationShouldHandleReopen(sender: NSApplication, hasVisibleWindows: Boolean): Boolean {
        openActiveServer()
        return false
    }

    override fun applicationWillTerminate(notification: NSNotification) = localServer.stop()

    override fun menuNeedsUpdate(menu: NSMenu) {
        menu.removeAllItems()
        menu.setAutoenablesItems(false)
        actions.clear()
        val entries = TrayMenuBuilder.build(
            // Wakes are only on Windows so far. Without a Preferences window, the menu is the only place to switch servers.
            config = config.copy(aiEnabled = false, showServersInTray = config.servers.size > 1),
            localServerRunning = localServer.isRunning(),
            localServerError = localServer.lastError,
            paired = false,
            nowEpochMs = currentEpochMillis(),
            formatClock = { "" },
        )
        for (entry in entries) when (entry) {
            is TrayEntry.Header -> {
                menu.addItem(item(entry.title, entry.action.takeIf { entry.clickable }))
                menu.addItem(item(entry.subtitle, null))
            }
            TrayEntry.Separator -> menu.addItem(NSMenuItem.separatorItem())
            is TrayEntry.Row -> if (entry.action != TrayAction.OpenPreferences) {
                menu.addItem(item(entry.label, entry.action).also { if (entry.checked) it.setState(NSControlStateValueOn) })
            }
        }
    }

    private fun item(title: String, action: TrayAction?): NSMenuItem {
        val item = NSMenuItem(title = title, action = if (action == null) null else NSSelectorFromString("choose:"), keyEquivalent = "")
        item.enabled = action != null && !restarting
        if (action != null) {
            item.target = this
            item.setTag(actions.size.toLong())
            actions += action
        }
        return item
    }

    @ObjCAction
    fun choose(sender: NSMenuItem) {
        when (val action = actions.getOrNull(sender.tag.toInt())) {
            TrayAction.OpenActiveServer -> openActiveServer()
            is TrayAction.SelectServer -> {
                config = config.copy(activeServerId = action.serverId)
                CompanionConfigStore.save(config)
                localServer.syncWith(config.activeServer())
            }
            TrayAction.OpenLogs -> {
                ensureDir(CompanionPaths.logsDir())
                NSWorkspace.sharedWorkspace.openURL(NSURL.fileURLWithPath(CompanionPaths.logsDir()))
            }
            TrayAction.Restart -> restart()
            TrayAction.Quit -> NSApplication.sharedApplication.terminate(null)
            else -> {}
        }
    }

    private fun openActiveServer() {
        val server = config.activeServer() ?: return
        localServer.syncWith(server)
        NSURL.URLWithString(server.browserUrl())?.let { NSWorkspace.sharedWorkspace.openURL(it) }
    }

    /** Saved only once its server answers. */
    private fun startFirstVault() {
        val vault = firstVault()
        localServer.syncWith(vault)
        scope.launch {
            val up = localServer.lastError == null && waitUntilUp(vault.browserUrl(), SERVER_WAIT_MILLIS)
            onMain {
                if (up) {
                    config = config.copy(servers = listOf(vault), activeServerId = vault.id)
                    CompanionConfigStore.save(config)
                    openActiveServer()
                } else {
                    CompanionLogger.log("first run: no answer from ${vault.browserUrl()}, ${localServer.lastError ?: "timed out"}")
                    NSApplication.sharedApplication.activateIgnoringOtherApps(true)
                    NSAlert().apply {
                        messageText = "dittoSPACE could not start"
                        informativeText = "No answer on port ${vault.port}. Close the app that uses it and open dittoSPACE again."
                    }.runModal()
                    NSApplication.sharedApplication.terminate(null)
                }
            }
        }
    }

    /** Installs a newer build if there is one, then starts again. Tells the user if the update check fails. */
    private fun restart() {
        if (restarting) return
        restarting = true
        val app = currentApp()
        scope.launch {
            val outcome = if (app == null) {
                UpdateOutcome.Failed("not started from the installed dittoSPACE app.")
            } else {
                checkAndInstallUpdate { installMacUpdate(app, it) }
            }
            CompanionLogger.log("update: ${outcome.logLine}")
            onMain {
                if (outcome is UpdateOutcome.Failed) {
                    NSApplication.sharedApplication.activateIgnoringOtherApps(true)
                    val alert = NSAlert().apply {
                        messageText = "Update could not be installed"
                        informativeText = "dittoSPACE could not check for or install an update:\n${outcome.reason}\n\nRestart with the current build anyway?"
                        addButtonWithTitle("Restart anyway")
                        addButtonWithTitle("Cancel")
                    }
                    // First button ("Restart anyway") is NSAlertFirstButtonReturn = 1000L.
                    if (alert.runModal() != 1000L) {
                        restarting = false
                        return@onMain
                    }
                }
                localServer.stop()
                lock.release()
                if (app != null) runProgram(listOf("open", "-n", app, "--args", "--restarted"), wait = false)
                NSApplication.sharedApplication.terminate(null)
            }
        }
    }

    private fun onMain(block: () -> Unit) = dispatch_async(dispatch_get_main_queue(), block)
}

/** The two brackets, on a 128 grid like the Windows icon. A template image, so that macOS colors it. */
@OptIn(ExperimentalForeignApi::class)
private fun menuBarIcon(): NSImage {
    val size = 16.0
    val image = NSImage(size = NSMakeSize(size, size))
    image.lockFocus()
    NSColor.blackColor.setFill()
    val bars = listOf(listOf(13, 11, 35, 117), listOf(13, 11, 57, 33), listOf(13, 95, 57, 117))
    for ((x0, y0, x1, y1) in bars.flatMap { (x0, y0, x1, y1) -> listOf(listOf(x0, y0, x1, y1), listOf(128 - x1, y0, 128 - x0, y1)) }) {
        val scale = size / 128
        val rect = NSMakeRect(x0 * scale, y0 * scale, (x1 - x0) * scale, (y1 - y0) * scale)
        NSBezierPath.bezierPathWithRoundedRect(rect, xRadius = 10 * scale, yRadius = 10 * scale).fill()
    }
    image.unlockFocus()
    image.setTemplate(true)
    return image
}

@OptIn(ExperimentalForeignApi::class)
fun main(args: Array<String>) {
    if (serveLocal(args)) return
    if ("--version" in args) return println("$COMPANION_VERSION build $COMPANION_BUILD")
    val lock = SingleInstance()
    if (!lock.take(if ("--restarted" in args) RESTART_WAIT_MILLIS else 0)) return
    CompanionLogger.log("dittoSPACE companion $COMPANION_VERSION build $COMPANION_BUILD starting")
    val app = NSApplication.sharedApplication
    app.setActivationPolicy(NSApplicationActivationPolicy.NSApplicationActivationPolicyAccessory)
    val delegate = MenuBarApp(lock)
    app.delegate = delegate
    app.run()
}
