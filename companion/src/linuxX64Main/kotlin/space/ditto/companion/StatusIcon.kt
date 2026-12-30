package space.ditto.companion

import platform.posix.getpid

private const val WATCHER = "org.kde.StatusNotifierWatcher"
private const val ITEM = "org.kde.StatusNotifierItem"
private const val ITEM_PATH = "/StatusNotifierItem"
private const val MENU = "com.canonical.dbusmenu"
private const val MENU_PATH = "/StatusNotifierItem/Menu"
private const val PROPERTIES = "org.freedesktop.DBus.Properties"

/**
 * The icon in the system tray, by the protocol that Linux desktops share. The desktop draws the icon and the menu, and asks
 * for what is in them over the session bus.
 * https://www.freedesktop.org/wiki/Specifications/StatusNotifierItem/ and
 * https://github.com/AyatanaIndicators/libdbusmenu/blob/master/libdbusmenu-glib/dbus-menu.xml
 */
class StatusIcon(private val bus: DBus, private val choose: (TrayAction) -> Unit, private val onShown: (Boolean) -> Unit) {
    data class Look(val menu: List<NativeMenuRow>, val tooltip: String, val badge: TrayBadge)

    private var look = Look(emptyList(), "", TrayBadge.NONE)
    private var revision = 1u
    private val name = "$ITEM-${getpid()}-1"

    /** Puts the icon in the tray, now and each time a tray starts. A desktop without one shows nothing. */
    suspend fun show(first: Look) {
        look = first
        bus.onCall = ::answer
        bus.onSignal = { signal ->
            // A panel that starts late, or again, does not know this icon yet.
            if (signal.member == "NameOwnerChanged" && signal.body.getOrNull(0) == WATCHER) {
                if (signal.body.getOrNull(2) == "") onShown(false) else register()
            }
        }
        bus.call(
            DBus.NAME, DBus.PATH, DBus.NAME, "AddMatch", "s",
            "type='signal',sender='${DBus.NAME}',interface='${DBus.NAME}',member='NameOwnerChanged',arg0='$WATCHER'",
        )
        bus.call(DBus.NAME, DBus.PATH, DBus.NAME, "RequestName", "su", name, 0u)
        register()
    }

    private suspend fun register() {
        try {
            bus.call(WATCHER, "/StatusNotifierWatcher", WATCHER, "RegisterStatusNotifierItem", "s", name)
            CompanionLogger.log("tray icon: shown")
            onShown(true)
        } catch (e: Exception) {
            CompanionLogger.log("tray icon: this desktop has no tray (${e.message})")
            onShown(false)
        }
    }

    suspend fun update(next: Look) {
        val before = look
        if (next == before) return
        look = next
        if (next.badge != before.badge) bus.signal(ITEM_PATH, ITEM, "NewIcon")
        if (next.tooltip != before.tooltip) bus.signal(ITEM_PATH, ITEM, "NewToolTip")
        if (next.menu != before.menu) {
            revision++
            bus.signal(MENU_PATH, MENU, "LayoutUpdated", "ui", revision, 0)
        }
    }

    private fun answer(call: DBusMessage): DBusReply? {
        val body = call.body
        return when (call.iface) {
            PROPERTIES -> {
                val all = when (body.firstOrNull()) {
                    ITEM -> itemProperties()
                    MENU -> menuProperties()
                    else -> emptyMap()
                }
                when (call.member) {
                    "GetAll" -> DBusReply("a{sv}", all)
                    "Get" -> all[body.getOrNull(1)]?.let { DBusReply("v", it) }
                    else -> null
                }
            }
            ITEM -> when (call.member) {
                "Activate", "SecondaryActivate" -> {
                    choose(TrayAction.OpenActiveServer)
                    DBusReply()
                }
                "ContextMenu", "Scroll", "ProvideXdgActivationToken" -> DBusReply()
                else -> null
            }
            MENU -> answerMenu(call.member, body)
            else -> null
        }
    }

    private fun answerMenu(member: String?, body: List<Any>): DBusReply? = when (member) {
        "GetLayout" -> DBusReply("u(ia{sv}av)", revision, layout(body[0] as Int))
        "GetGroupProperties" -> {
            val asked = (body[0] as List<*>).map { it as Int }.ifEmpty { look.menu.indices.map { it + 1 } }
            DBusReply("a(ia{sv})", asked.mapNotNull { id -> look.menu.getOrNull(id - 1)?.let { listOf(id, rowProperties(it)) } })
        }
        "GetProperty" -> look.menu.getOrNull(body[0] as Int - 1)?.let { rowProperties(it)[body[1]] }?.let { DBusReply("v", it) }
        "Event" -> {
            event(body)
            DBusReply()
        }
        "EventGroup" -> {
            for (one in body[0] as List<*>) event((one as List<*>).map { it!! })
            DBusReply("ai", emptyList<Int>())
        }
        "AboutToShow" -> DBusReply("b", false)
        "AboutToShowGroup" -> DBusReply("aiai", emptyList<Int>(), emptyList<Int>())
        else -> null
    }

    private fun event(body: List<Any>) {
        if (body[1] == "clicked") look.menu.getOrNull(body[0] as Int - 1)?.action?.let(choose)
    }

    /** The row [id], or with 0 the whole menu. */
    private fun layout(id: Int): List<Any> =
        if (id != 0) {
            listOf(id, look.menu.getOrNull(id - 1)?.let(::rowProperties) ?: emptyMap<String, Variant>(), emptyList<Variant>())
        } else {
            val rows = look.menu.mapIndexed { i, row -> Variant("(ia{sv}av)", listOf(i + 1, rowProperties(row), emptyList<Variant>())) }
            listOf(0, mapOf("children-display" to Variant("s", "submenu")), rows)
        }

    private fun rowProperties(row: NativeMenuRow): Map<String, Variant> = buildMap {
        if (row.isSeparator) {
            put("type", Variant("s", "separator"))
            return@buildMap
        }
        put("label", Variant("s", row.label.replace("_", "__"))) // a single one would underline the next letter
        put("enabled", Variant("b", row.action != null))
        if (row.checked) {
            put("toggle-type", Variant("s", "checkmark"))
            put("toggle-state", Variant("i", 1))
        }
    }

    private fun menuProperties(): Map<String, Variant> = mapOf(
        "Version" to Variant("u", 3u),
        "TextDirection" to Variant("s", "ltr"),
        "Status" to Variant("s", "normal"),
        "IconThemePath" to Variant("as", emptyList<String>()),
    )

    private fun itemProperties(): Map<String, Variant> = mapOf(
        "Category" to Variant("s", "ApplicationStatus"),
        "Id" to Variant("s", "dittospace"),
        "Title" to Variant("s", "dittoSPACE"),
        "Status" to Variant("s", "Active"),
        "WindowId" to Variant("i", 0),
        "IconName" to Variant("s", ""),
        "IconThemePath" to Variant("s", ""),
        "IconPixmap" to Variant("a(iiay)", listOf(iconPixmap(look.badge))),
        "OverlayIconName" to Variant("s", ""),
        "OverlayIconPixmap" to Variant("a(iiay)", emptyList<Any>()),
        "AttentionIconName" to Variant("s", ""),
        "AttentionIconPixmap" to Variant("a(iiay)", emptyList<Any>()),
        "AttentionMovieName" to Variant("s", ""),
        "ToolTip" to Variant("(sa(iiay)ss)", listOf("", emptyList<Any>(), look.tooltip, "")),
        "ItemIsMenu" to Variant("b", true),
        "Menu" to Variant("o", MENU_PATH),
    )

    /** ARGB with the first byte first, whatever the processor does. */
    private fun iconPixmap(badge: TrayBadge): List<Any> {
        val size = EmbeddedAppIcons.SIZE
        val pixels = appIconPixels(size, badge.dotRgb)
        return listOf(size, size, ByteArray(pixels.size * 4) { i -> (pixels[i / 4] ushr (24 - i % 4 * 8)).toByte() })
    }
}
