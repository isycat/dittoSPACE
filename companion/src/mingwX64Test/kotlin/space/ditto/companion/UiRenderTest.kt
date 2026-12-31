package space.ditto.companion

import kotlinx.cinterop.COpaque
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.windows.BITMAPINFO
import platform.windows.BITMAPINFOHEADER
import platform.windows.BI_RGB
import platform.windows.CreateCompatibleDC
import platform.windows.CreateDIBSection
import platform.windows.DIB_RGB_COLORS
import platform.windows.DI_NORMAL
import platform.windows.DeleteDC
import platform.windows.DeleteObject
import platform.windows.DestroyIcon
import platform.windows.DrawIconEx
import platform.windows.GdiFlush
import platform.windows.SelectObject
import space.ditto.companion.wake.AntigravityState
import space.ditto.server.core.ensureDir
import space.ditto.server.core.getEnv
import space.ditto.server.core.writeFileBytes
import kotlin.math.roundToInt
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Draws the popup and Preferences off-screen with the app's own drawing code, at 100 % and 150 % scale.
 * Set `DS_PREVIEW_DIR` to also write each one as a .bmp to look at.
 */
@OptIn(ExperimentalForeignApi::class)
class UiRenderTest {
    private val config = CompanionConfig(
        activeServerId = "team",
        servers = listOf(
            ServerProfile(id = "team", name = "Team space", url = "https://space.example.com"),
            ServerProfile(id = "vault", name = "Local Vault", kind = ServerKind.LOCAL, vaultDir = "C:\\Users\\me\\.dittospace\\local-vault"),
        ),
        aiEnabled = true,
        ai = AiIntegrationConfig(device = "pc-example", quiet = QuietConfig(manualOn = true)),
    )

    private val callbacks = object : PreferencesCallbacks {
        override fun currentConfig() = config
        override fun updateConfig(transform: (CompanionConfig) -> CompanionConfig) = Unit
        override fun isLocalRunning() = false
        override fun localError(): String? = null
        override fun isPaired() = true
        override fun openActiveServer() = Unit
        override fun openServer(server: ServerProfile) = Unit
        override fun openLogsDir() = Unit
        override fun unpair() = Unit
        override fun antigravityState() = AntigravityState.READY
        override fun checkAntigravity() = Unit
        override fun setUpAntigravity() = Unit
        override fun openAntigravityDownload() = Unit
    }

    private fun menu(cfg: CompanionConfig = config) = TrayMenuBuilder.build(
        config = cfg,
        localServerRunning = false,
        localServerError = null,
        paired = true,
        nowEpochMs = 0L,
        formatClock = { "15:04" },
    )

    @BeforeTest
    fun init() = WindowsPlatform.initUiRuntime()

    /** Runs [draw] on an off-screen bitmap and returns how many different colours it holds. */
    private fun render(name: String, w: Int, h: Int, dpi: Int, draw: (GfxCanvas) -> Unit): Int = memScoped {
        val dc = CreateCompatibleDC(null)!!
        val info = alloc<BITMAPINFO>()
        info.bmiHeader.biSize = sizeOf<BITMAPINFOHEADER>().toUInt()
        info.bmiHeader.biWidth = w
        info.bmiHeader.biHeight = -h
        info.bmiHeader.biPlanes = 1u
        info.bmiHeader.biBitCount = 32u
        info.bmiHeader.biCompression = BI_RGB.toUInt()
        val bits = alloc<CPointerVar<COpaque>>()
        val bmp = CreateDIBSection(dc, info.ptr, DIB_RGB_COLORS.toUInt(), bits.ptr.reinterpret(), null, 0u)!!
        val old = SelectObject(dc, bmp)
        val canvas = GfxCanvas(dc, dpi)
        draw(canvas)
        canvas.close()
        GdiFlush()
        val px = bits.value!!.reinterpret<UIntVar>()
        val pixels = IntArray(w * h) { px[it].toInt() and 0xFFFFFF }
        SelectObject(dc, old)
        DeleteObject(bmp)
        DeleteDC(dc)
        getEnv("DS_PREVIEW_DIR")?.takeIf { it.isNotBlank() }?.let { dir ->
            ensureDir(dir)
            writeFileBytes("$dir\\$name-${dpi * 100 / 96}.bmp", bmpFile(pixels, w, h))
        }
        pixels.toSet().size
    }

    private fun renderPanel(name: String, list: List<TrayEntry>, dpi: Int, hovered: Int = -1, open: Int = -1) {
        val w = TrayPopupWindow.widthPx(list, dpi)
        val (h, bounds) = TrayPopupWindow.computeLayout(list, dpi)
        val colours = render(name, w, h, dpi) { TrayPopupWindow.drawPanelContents(it, w, h, list, bounds, hovered, open) }
        assertTrue(colours > 2, "$name drew only $colours colours")
    }

    @Test
    fun popupAndFlyoutsDraw() {
        val main = menu()
        fun row(label: String) = main.indexOfFirst { it is TrayEntry.Row && it.label == label }
        val quiet = row("Quiet mode")
        val apps = row("Apps")
        for (dpi in listOf(96, 144)) {
            renderPanel("popup", main, dpi, open = quiet)
            renderPanel("popup-paused", menu(config.copy(ai = config.ai.copy(paused = true))), dpi, hovered = 0)
            renderPanel("popup-servers", menu(config.copy(showServersInTray = true)), dpi)
            renderPanel("popup-no-server", menu(config.copy(activeServerId = "", aiEnabled = false)), dpi)
            renderPanel("flyout-quiet", (main[quiet] as TrayEntry.Row).submenu, dpi, hovered = 2)
            renderPanel("flyout-apps", (main[apps] as TrayEntry.Row).submenu, dpi)
        }
    }

    /** The taskbar icon: running, and with the dots for quiet, paused, no active server and a problem. */
    @Test
    fun taskbarIconsDiffer() {
        val dots = listOf(null, 0xC7BEF5, 0xF2C14E, 0x7E7C96, 0xF2B8B5)
        val colours = render("taskbar-icons", 40 * dots.size, 40, 96) { c ->
            c.fillBox(0, 0, 40 * dots.size, 40, GdiTheme.surface)
            c.flushGfx()
            dots.forEachIndexed { i, dot ->
                val icon = checkNotNull(WindowsPlatform.createAppIcon(64, dot, tile = true))
                DrawIconEx(c.hdc, 40 * i + 4, 4, icon, 32, 32, 0u, null, DI_NORMAL.toUInt())
                DestroyIcon(icon)
            }
        }
        assertTrue(colours > dots.size, "The icons drew only $colours colours")
    }

    @Test
    fun preferencesPagesDraw() {
        for (dpi in listOf(96, 144)) {
            // Client area of the default 1000x620 window.
            val w = (984 * dpi / 96f).roundToInt()
            val h = (581 * dpi / 96f).roundToInt()
            for (page in PrefsPage.entries) {
                val colours = render("prefs-${page.id}", w, h, dpi) { PreferencesWindow.drawPreview(it, w, h, callbacks, page, false) }
                assertTrue(colours > 2, "${page.id} drew only $colours colours")
            }
            val off = object : PreferencesCallbacks by callbacks {
                override fun currentConfig() = config.copy(aiEnabled = false)
            }
            render("prefs-ai-off", w, h, dpi) { PreferencesWindow.drawPreview(it, w, h, off, PrefsPage.AI, false) }
            for (state in AntigravityState.entries) {
                val cloud = object : PreferencesCallbacks by callbacks {
                    override fun currentConfig() = config.copy(ai = config.ai.copy(antigravityCloud = true))
                    override fun antigravityState() = state
                }
                render("prefs-ai-antigravity-${state.name.lowercase()}", w, h, dpi) { PreferencesWindow.drawPreview(it, w, h, cloud, PrefsPage.AI, false) }
            }
            val vault = config.servers.last()
            for ((name, profile) in mapOf(
                "server-local-off" to vault,
                "server-local-on" to vault.copy(aiEnabled = true, activityWatchEnabled = true),
                "server-remote" to config.servers.first(),
            )) {
                val dw = (ServerEditorDialog.WIDTH_DP * dpi / 96f).roundToInt()
                val dh = (ServerEditorDialog.heightDp(profile.kind) * dpi / 96f).roundToInt()
                val colours = render(name, dw, dh, dpi) { ServerEditorDialog.drawPreview(it, dw, dh, profile) }
                assertTrue(colours > 2, "$name drew only $colours colours")
            }
            for ((name, kind, waiting) in listOf(
                Triple("first-run-local", ServerKind.LOCAL, false),
                Triple("first-run-remote", ServerKind.REMOTE, false),
                Triple("first-run-waiting", ServerKind.LOCAL, true),
            )) {
                val profile = if (kind == ServerKind.LOCAL) vault else config.servers.first()
                val dw = (ServerEditorDialog.WIDTH_DP * dpi / 96f).roundToInt()
                val dh = (ServerEditorDialog.heightDp(kind, firstRun = true) * dpi / 96f).roundToInt()
                val colours = render(name, dw, dh, dpi) { ServerEditorDialog.drawPreview(it, dw, dh, profile, firstRun = true, waiting = waiting) }
                assertTrue(colours > 2, "$name drew only $colours colours")
            }
            val question = "Remove server 'Local Vault' from companion settings? Local vault files on disk are never deleted."
            val qw = (ConfirmDialog.WIDTH_DP * dpi / 96f).roundToInt()
            val qh = ConfirmDialog.heightPx(question, dpi)
            render("confirm", qw, qh, dpi) { ConfirmDialog.drawPreview(it, qw, qh, question, "Remove") }
            render("prefs-general-open", w, h, dpi) { PreferencesWindow.drawPreview(it, w, h, callbacks, PrefsPage.GENERAL, true) }
        }
    }
}

/** A 32-bit .bmp file, its rows from the top down. */
internal fun bmpFile(pixels: IntArray, w: Int, h: Int): ByteArray {
    val out = ByteArray(54 + pixels.size * 4)
    fun le(at: Int, v: Int, n: Int = 4) {
        for (i in 0 until n) out[at + i] = (v ushr (8 * i)).toByte()
    }
    out[0] = 'B'.code.toByte()
    out[1] = 'M'.code.toByte()
    le(2, out.size)
    le(10, 54)
    le(14, 40)
    le(18, w)
    le(22, -h)
    le(26, 1, 2)
    le(28, 32, 2)
    for (i in pixels.indices) le(54 + i * 4, pixels[i])
    return out
}
