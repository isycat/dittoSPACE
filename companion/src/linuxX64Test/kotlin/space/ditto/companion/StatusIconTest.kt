package space.ditto.companion

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.deleteFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A real session bus, with this test in the place of a desktop's panel. Without dbus-daemon there is nothing to test against. */
class StatusIconTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val watcher = "org.kde.StatusNotifierWatcher"

    @Test
    fun aPanelGetsTheIconAndItsMenuAndAPressComesBack() = runBlocking {
        val base = "/tmp/dittospace-bus-${currentEpochMillis()}"
        val started = runProgram(listOf("dbus-daemon", "--session", "--fork", "--address=unix:path=$base", "--nopidfile"))
        if (started != 0) return@runBlocking println("dbus-daemon is missing: skipped")
        try {
            val bus = assertNotNull(DBus.connect(scope, "unix:path=$base"))
            val shown = CompletableDeferred<Boolean>()
            val chosen = CompletableDeferred<TrayAction>()
            val icon = StatusIcon(bus, { chosen.complete(it) }) { if (it) shown.complete(true) }
            val look = StatusIcon.Look(nativeMenu(menu()), "dittoSPACE — Team", TrayBadge.NONE)
            icon.show(look) // no panel yet

            val panel = assertNotNull(DBus.connect(scope, "unix:path=$base"))
            val registered = CompletableDeferred<String>()
            val changed = CompletableDeferred<String?>()
            panel.onCall = { call ->
                registered.complete(call.body[0] as String)
                DBusReply()
            }
            panel.onSignal = { if (it.iface == "com.canonical.dbusmenu") changed.complete(it.member) }
            panel.call(DBus.NAME, DBus.PATH, DBus.NAME, "RequestName", "su", watcher, 0u)
            val item = withTimeout(5_000) { registered.await() }
            assertTrue(withTimeout(5_000) { shown.await() }, "the icon appears when a panel starts later")

            val about = panel.call(item, "/StatusNotifierItem", "org.freedesktop.DBus.Properties", "GetAll", "s", "org.kde.StatusNotifierItem")[0] as Map<*, *>
            assertEquals(Variant("s", "Active"), about["Status"])
            val picture = ((about["IconPixmap"] as Variant).value as List<*>)[0] as List<*>
            assertEquals(64 * 64 * 4, (picture[2] as ByteArray).size)

            val menuPath = (about["Menu"] as Variant).value as String
            val layout = panel.call(item, menuPath, "com.canonical.dbusmenu", "GetLayout", "iias", 0, -1, emptyList<String>())
            val rows = (layout[1] as List<*>)[2] as List<*>
            val labels = rows.map { row -> (((row as Variant).value as List<*>)[1] as Map<*, *>)["label"]?.let { (it as Variant).value } }
            assertContentEquals(listOf("Team__space", "space.example.com", null, "Preferences…", "Open logs", "Restart", "Quit"), labels)

            panel.call(item, menuPath, "com.canonical.dbusmenu", "Event", "isvu", 4, "clicked", Variant("i", 0), 0u)
            assertEquals(TrayAction.OpenPreferences, withTimeout(5_000) { chosen.await() })

            panel.call(DBus.NAME, DBus.PATH, DBus.NAME, "AddMatch", "s", "type='signal',interface='com.canonical.dbusmenu'")
            icon.update(look.copy(menu = look.menu.drop(1)))
            assertEquals("LayoutUpdated", withTimeout(5_000) { changed.await() })
        } finally {
            runProgram(listOf("pkill", "-f", base))
            deleteFile(base)
        }
    }

    private fun menu(): List<TrayEntry> {
        val server = ServerProfile(id = "team", name = "Team_space", url = "https://space.example.com")
        return TrayMenuBuilder.build(CompanionConfig(activeServerId = "team", servers = listOf(server)), false, null, false, 0) { "" }
    }
}
