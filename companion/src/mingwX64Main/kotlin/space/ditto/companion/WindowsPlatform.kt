package space.ditto.companion

import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import platform.posix.localtime
import platform.posix.time_tVar
import platform.wincred.CRED_PERSIST_LOCAL_MACHINE
import platform.wincred.CRED_TYPE_GENERIC
import platform.wincred.CredDeleteW
import platform.wincred.CREDENTIALW
import platform.wincred.CredFree
import platform.wincred.CredReadW
import platform.wincred.CredWriteW
import platform.wincred.PCREDENTIALWVar
import platform.windows.BI_RGB
import platform.windows.BITMAPV5HEADER
import platform.windows.CloseHandle
import platform.windows.COLORREF
import platform.windows.CREATE_NO_WINDOW
import platform.windows.CreateBitmap
import platform.windows.CreateDIBSection
import platform.windows.CreateIconIndirect
import platform.windows.CreateProcessW
import platform.windows.DeleteObject
import platform.windows.DIB_RGB_COLORS
import platform.windows.DwmSetWindowAttribute
import platform.windows.ERROR_SUCCESS
import platform.windows.GetDC
import platform.windows.GetModuleFileNameW
import platform.windows.HICON
import platform.windows.HKEY_CURRENT_USER
import platform.windows.HKEYVar
import platform.windows.HWND
import platform.windows.ICONINFO
import platform.windows.INFINITE
import platform.windows.KEY_READ
import platform.windows.KEY_SET_VALUE
import platform.windows.PROCESS_INFORMATION
import platform.windows.RECT
import platform.windows.REG_SZ
import platform.windows.RegCloseKey
import platform.windows.RegDeleteValueW
import platform.windows.RegOpenKeyExW
import platform.windows.RegQueryValueExW
import platform.windows.RegSetValueExW
import platform.windows.ReleaseDC
import platform.windows.ShellExecuteW
import platform.windows.STARTUPINFOW
import platform.windows.SW_SHOWNORMAL
import platform.windows.WaitForSingleObject
import platform.windows.WCHARVar
import platform.windows.WS_CAPTION
import platform.windows.WS_SYSMENU
import platform.winui.ds_enable_dpi_awareness
import platform.winui.ds_gdiplus_init
import platform.winui.ds_get_monitor_work_area
import platform.winui.ds_get_point_dpi
import platform.winui.ds_get_system_dpi
import platform.winui.ds_get_window_dpi
import platform.winui.ds_has_font_family
import platform.winui.ds_set_window_border_color
import platform.winui.ds_window_rect_for_client

data class WorkAreaRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

@OptIn(ExperimentalForeignApi::class)
object WindowsPlatform {
    private const val RUN_REG_PATH = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private const val RUN_VALUE_NAME = "dittoSPACE"
    private const val CRED_SERVICE = "dittoSPACE companion"

    /**
     * Enables Per-Monitor V2 DPI awareness and initializes GDI+ BEFORE any window is created.
     * Prevents Windows DWM from bitmap-stretching and blurring the UI on 125%/150%/175%/200% displays.
     */
    fun initUiRuntime() {
        ds_enable_dpi_awareness()
        ds_gdiplus_init()
    }

    fun getSystemDpi(): Int = ds_get_system_dpi().coerceIn(96, 480)

    fun getWindowDpi(hwnd: HWND?): Int =
        if (hwnd == null) getSystemDpi()
        else ds_get_window_dpi(hwnd.reinterpret()).coerceIn(96, 480)

    fun getPointDpi(x: Int, y: Int): Int = ds_get_point_dpi(x, y).coerceIn(96, 480)

    fun getMonitorWorkArea(x: Int, y: Int): WorkAreaRect = memScoped {
        val rc = alloc<RECT>()
        ds_get_monitor_work_area(x, y, rc.ptr.reinterpret())
        WorkAreaRect(rc.left, rc.top, rc.right, rc.bottom)
    }

    fun hasFontFamily(face: String): Boolean = memScoped {
        ds_has_font_family(face.wcstr.ptr) != 0
    }

    /** Local wall-clock time as `HH:mm`. */
    fun formatLocalClock(epochMs: Long): String = memScoped {
        val t = alloc<time_tVar>()
        t.value = epochMs / 1000
        val tm = localtime(t.ptr)?.pointed ?: return ""
        "${tm.tm_hour.toString().padStart(2, '0')}:${tm.tm_min.toString().padStart(2, '0')}"
    }

    fun currentExecutablePath(): String = memScoped {
        val buf = allocArray<WCHARVar>(1024)
        val len = GetModuleFileNameW(null, buf, 1024u).toInt()
        if (len <= 0) "" else buf.toKString()
    }

    fun openUrl(url: String) {
        val clean = url.trim()
        if (clean.isEmpty()) return
        ShellExecuteW(null, "open", clean, null, null, SW_SHOWNORMAL)
    }

    fun openDirectory(dir: String) {
        val norm = dir.replace('/', '\\')
        space.ditto.server.core.ensureDir(norm)
        ShellExecuteW(null, "open", norm, null, null, SW_SHOWNORMAL)
    }

    fun restartSelf() {
        val exe = currentExecutablePath()
        if (exe.isNotEmpty()) {
            ShellExecuteW(null, "open", exe, "--restarted", null, SW_SHOWNORMAL)
        }
    }

    fun isStartupEnabled(): Boolean = memScoped {
        val hKey = alloc<HKEYVar>()
        if (RegOpenKeyExW(HKEY_CURRENT_USER, RUN_REG_PATH, 0u, KEY_READ.toUInt(), hKey.ptr) != ERROR_SUCCESS) {
            return false
        }
        try {
            val rc = RegQueryValueExW(hKey.value, RUN_VALUE_NAME, null, null, null, null)
            rc == ERROR_SUCCESS
        } finally {
            RegCloseKey(hKey.value)
        }
    }

    fun setStartupEnabled(enabled: Boolean): Boolean = memScoped {
        val hKey = alloc<HKEYVar>()
        if (RegOpenKeyExW(HKEY_CURRENT_USER, RUN_REG_PATH, 0u, KEY_SET_VALUE.toUInt(), hKey.ptr) != ERROR_SUCCESS) {
            return false
        }
        try {
            if (enabled) {
                val exe = currentExecutablePath()
                if (exe.isEmpty()) return false
                val cmd = "\"$exe\""
                val wide = cmd.wcstr
                val byteSize = ((cmd.length + 1) * 2).toUInt()
                RegSetValueExW(
                    hKey.value,
                    RUN_VALUE_NAME,
                    0u,
                    REG_SZ.toUInt(),
                    wide.getPointer(this).reinterpret(),
                    byteSize,
                ) == ERROR_SUCCESS
            } else {
                val rc = RegDeleteValueW(hKey.value, RUN_VALUE_NAME)
                rc == ERROR_SUCCESS || rc == 2 // ERROR_FILE_NOT_FOUND
            }
        } finally {
            RegCloseKey(hKey.value)
        }
    }

    /** A dark title bar, in [color] from Windows 11 on. */
    fun enableDarkTitleBar(hwnd: HWND, color: COLORREF) = memScoped {
        val dark = alloc<IntVar>()
        dark.value = 1
        // DWMWA_USE_IMMERSIVE_DARK_MODE = 20
        DwmSetWindowAttribute(hwnd, 20u, dark.ptr, sizeOf<IntVar>().toUInt())
        val caption = alloc<UIntVar>()
        caption.value = color
        // DWMWA_CAPTION_COLOR = 35
        DwmSetWindowAttribute(hwnd, 35u, caption.ptr, sizeOf<UIntVar>().toUInt())
        ds_set_window_border_color(hwnd.reinterpret(), GdiTheme.popupBorder)
    }

    /** The outer size of a dialog window whose inside is [w] by [h]. */
    fun dialogSize(w: Int, h: Int, dpi: Int): Pair<Int, Int> = memScoped {
        val rc = alloc<RECT>()
        ds_window_rect_for_client(w, h, (WS_CAPTION or WS_SYSMENU).toUInt(), dpi, rc.ptr.reinterpret())
        (rc.right - rc.left) to (rc.bottom - rc.top)
    }

    fun enableRoundedCorners(hwnd: HWND, borderColor: COLORREF? = null) = memScoped {
        val pref = alloc<IntVar>()
        pref.value = 2 // DWMWCP_ROUND
        // DWMWA_WINDOW_CORNER_PREFERENCE = 33
        DwmSetWindowAttribute(hwnd, 33u, pref.ptr, sizeOf<IntVar>().toUInt())
        if (borderColor != null) {
            ds_set_window_border_color(hwnd.reinterpret(), borderColor)
        }
    }

    // ---- Windows Credential Manager (compatible with legacy companion target names) ----

    private fun credTarget(key: String): String = "$CRED_SERVICE:$key"

    fun readSecret(key: String): String? = memScoped {
        val pCred = alloc<PCREDENTIALWVar>()
        val ok = CredReadW(credTarget(key), CRED_TYPE_GENERIC.toUInt(), 0u, pCred.ptr) != 0
        if (!ok) return null
        val cred = pCred.value ?: return null
        try {
            val size = cred.pointed.CredentialBlobSize.toInt()
            val blob = cred.pointed.CredentialBlob ?: return ""
            if (size <= 0) return ""
            val bytes = ByteArray(size) { i -> blob[i].toByte() }
            bytes.decodeToString()
        } finally {
            CredFree(cred)
        }
    }

    fun writeSecret(key: String, value: String): Boolean = memScoped {
        val target = credTarget(key)
        val bytes = value.encodeToByteArray()
        val cred = alloc<CREDENTIALW>()
        cred.Type = CRED_TYPE_GENERIC.toUInt()
        cred.TargetName = target.wcstr.ptr
        cred.UserName = key.wcstr.ptr
        cred.Persist = CRED_PERSIST_LOCAL_MACHINE.toUInt()
        cred.CredentialBlobSize = bytes.size.toUInt()
        if (bytes.isNotEmpty()) {
            val buf = allocArray<ByteVar>(bytes.size)
            for (i in bytes.indices) buf[i] = bytes[i]
            cred.CredentialBlob = buf.reinterpret()
        }
        CredWriteW(cred.ptr, 0u) != 0
    }

    fun deleteSecret(key: String) {
        CredDeleteW(credTarget(key), CRED_TYPE_GENERIC.toUInt(), 0u)
    }

    fun hasPairingCreds(): Boolean = !readSecret("refresh_token").isNullOrBlank()

    fun clearPairingCreds() {
        for (k in listOf("refresh_token", "device", "runtimes", "token:codex-local", "token:antigravity")) {
            deleteSecret(k)
        }
    }

    /**
     * Builds a 32-bit BGRA `HICON` from the official dittoSPACE PNG assets:
     * - [tile] = `true`: `dittoSPACE.png` rounded dark tile (for window titlebars, Alt+Tab, taskbar)
     * - [tile] = `false`: `dittoSPACE-transparent.png` borderless brackets (for the system tray),
     *   with an optional status dot badge in the bottom-right corner if [dotRgb] is given.
     */
    fun createAppIcon(size: Int = 64, dotRgb: Int? = null, tile: Boolean = false): HICON? = memScoped {
        val hdcScreen = GetDC(null) ?: return null
        try {
            val hdr = alloc<BITMAPV5HEADER>()
            hdr.bV5Size = sizeOf<BITMAPV5HEADER>().toUInt()
            hdr.bV5Width = size
            hdr.bV5Height = -size // top-down DIB
            hdr.bV5Planes = 1u
            hdr.bV5BitCount = 32u
            hdr.bV5Compression = BI_RGB.toUInt()

            val bitsPtr = alloc<CPointerVar<kotlinx.cinterop.COpaque>>()
            val hColor = CreateDIBSection(
                hdcScreen,
                hdr.ptr.reinterpret(),
                DIB_RGB_COLORS.toUInt(),
                bitsPtr.ptr.reinterpret(),
                null,
                0u,
            ) ?: return null

            val pixels = bitsPtr.value?.reinterpret<UIntVar>()
            if (pixels != null) {
                appIconPixels(size, dotRgb, tile).forEachIndexed { i, pixel -> pixels[i] = pixel.toUInt() }
            }

            val hMask = CreateBitmap(size, size, 1u, 1u, null)
            val info = alloc<ICONINFO>()
            info.fIcon = 1
            info.hbmColor = hColor
            info.hbmMask = hMask
            val icon = CreateIconIndirect(info.ptr)
            DeleteObject(hColor)
            if (hMask != null) DeleteObject(hMask)
            icon
        } finally {
            ReleaseDC(null, hdcScreen)
        }
    }
}
