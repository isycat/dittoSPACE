package space.ditto.companion

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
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

/** The menu bar app: the same menu as the Windows tray icon. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class MenuBarApp(private val lock: SingleInstance, private val quietly: Boolean) :
    NSObject(), NSApplicationDelegateProtocol, NSMenuDelegateProtocol {
    private var statusItem: NSStatusItem? = null
    private val core: CompanionCore = CompanionCore(
        MacDesktop(lock, showChange = ::showTooltip, stop = ::stopCore),
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )

    /** What each menu item does, by its tag. */
    private var rows = emptyList<NativeMenuRow>()

    override fun applicationDidFinishLaunching(notification: NSNotification) {
        val item = NSStatusBar.systemStatusBar.statusItemWithLength(NSVariableStatusItemLength)
        item.button?.image = menuBarIcon()
        item.menu = NSMenu().also { it.delegate = this }
        statusItem = item
        core.start(quietly)
    }

    /** Opening the app again while it runs. */
    override fun applicationShouldHandleReopen(sender: NSApplication, hasVisibleWindows: Boolean): Boolean {
        core.openActiveServer()
        return false
    }

    override fun applicationWillTerminate(notification: NSNotification) = stopCore()

    private fun stopCore() = core.stop()

    private fun showTooltip() {
        statusItem?.button?.toolTip = core.tooltip()
    }

    /** The menu is made anew each time it opens. */
    override fun menuNeedsUpdate(menu: NSMenu) {
        menu.removeAllItems()
        menu.setAutoenablesItems(false)
        rows = core.menu()
        rows.forEachIndexed { i, row -> menu.addItem(if (row.isSeparator) NSMenuItem.separatorItem() else item(row, i)) }
    }

    private fun item(row: NativeMenuRow, index: Int): NSMenuItem {
        val item = NSMenuItem(title = row.label, action = if (row.action == null) null else NSSelectorFromString("choose:"), keyEquivalent = "")
        item.enabled = row.action != null
        item.setTag(index.toLong())
        if (row.action != null) item.target = this
        if (row.checked) item.setState(NSControlStateValueOn)
        return item
    }

    @ObjCAction
    fun choose(sender: NSMenuItem) {
        rows.getOrNull(sender.tag.toInt())?.action?.let(core::choose)
    }
}

private class MacDesktop(private val lock: SingleInstance, private val showChange: () -> Unit, private val stop: () -> Unit) : Desktop {
    override val system = "macos"
    override val hasMenu = true

    override fun onMain(block: () -> Unit) = dispatch_async(dispatch_get_main_queue(), block)

    override fun open(target: String) {
        val url = if (target.startsWith('/')) NSURL.fileURLWithPath(target) else NSURL.URLWithString(target)
        url?.let { NSWorkspace.sharedWorkspace.openURL(it) }
    }

    override fun setStartup(on: Boolean): String? = LoginItem().set(on, currentApp())

    override fun changed() = showChange()

    override suspend fun update(): UpdateOutcome {
        val app = currentApp() ?: return UpdateOutcome.Failed("not started from the installed dittoSPACE app.")
        return checkAndInstallUpdate { installMacUpdate(app, it) }
    }

    override fun quit(startAgain: Boolean) {
        val app = currentApp()
        if (startAgain && app != null) {
            stop()
            lock.release()
            runProgram(listOf("open", "-n", app, "--args", "--restarted", BACKGROUND), wait = false)
        }
        NSApplication.sharedApplication.terminate(null)
    }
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
    val delegate = MenuBarApp(lock, quietly = BACKGROUND in args)
    app.delegate = delegate
    app.run()
}
