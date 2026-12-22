package space.ditto.companion

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import platform.posix.localtime
import platform.posix.time_tVar
import platform.wincred.CREDENTIALW
import platform.wincred.CRED_PERSIST_LOCAL_MACHINE
import platform.wincred.CRED_TYPE_GENERIC
import platform.wincred.CredDeleteW
import platform.wincred.CredFree
import platform.wincred.CredReadW
import platform.wincred.CredWriteW
import platform.wincred.PCREDENTIALWVar
import platform.windows.BI_RGB
import platform.windows.BITMAPV5HEADER
import platform.windows.COLORREF
import platform.windows.CREATE_NO_WINDOW
import platform.windows.CloseHandle
import platform.windows.CreateBitmap
import platform.windows.CreateDIBSection
import platform.windows.CreateIconIndirect
import platform.windows.CreateProcessW
import platform.windows.DIB_RGB_COLORS
import platform.windows.DeleteObject
import platform.windows.DwmSetWindowAttribute
import platform.windows.ERROR_SUCCESS
import platform.windows.GetDC
import platform.windows.GetModuleFileNameW
import platform.windows.HKEY_CURRENT_USER
import platform.windows.HKEYVar
import platform.windows.HICON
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
import platform.windows.STARTUPINFOW
import platform.windows.SW_SHOWNORMAL
import platform.windows.ShellExecuteW
import platform.windows.WCHARVar
import platform.windows.WaitForSingleObject
import platform.winui.ds_enable_dpi_awareness
import platform.winui.ds_gdiplus_init
import platform.winui.ds_get_monitor_work_area
import platform.winui.ds_get_point_dpi
import platform.winui.ds_get_system_dpi
import platform.winui.ds_get_window_dpi
import platform.winui.ds_has_font_family
import platform.winui.ds_set_window_border_color
import kotlin.math.roundToInt
import kotlin.math.sqrt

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

    fun enableDarkTitleBar(hwnd: HWND) = memScoped {
        val dark = alloc<IntVar>()
        dark.value = 1
        // DWMWA_USE_IMMERSIVE_DARK_MODE = 20
        DwmSetWindowAttribute(hwnd, 20u, dark.ptr, sizeOf<IntVar>().toUInt())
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
     * Native Windows directory picker invoked with `CREATE_NO_WINDOW` (zero console flash).
     */
    fun pickDirectory(initialDir: String): String? = memScoped {
        val safeInit = initialDir.replace("'", "''").replace('/', '\\')
        val outFile = "${CompanionPaths.logsDir()}\\.dirpick.tmp"
        val safeOut = outFile.replace("'", "''")
        space.ditto.server.core.ensureDir(CompanionPaths.logsDir())
        space.ditto.server.core.deleteFile(outFile)

        val script = buildString {
            append("Add-Type -AssemblyName System.Windows.Forms; ")
            append("\$d = New-Object System.Windows.Forms.OpenFileDialog; ")
            append("\$d.ValidateNames = \$false; \$d.CheckFileExists = \$false; \$d.CheckPathExists = \$true; ")
            append("\$d.FileName = 'Select Directory'; \$d.Title = 'Choose local vault directory'; ")
            if (safeInit.isNotBlank()) {
                append("if (Test-Path '$safeInit') { \$d.InitialDirectory = '$safeInit' }; ")
            }
            append("if (\$d.ShowDialog() -eq 'OK') { [System.IO.File]::WriteAllText('$safeOut', [System.IO.Path]::GetDirectoryName(\$d.FileName)) }")
        }
        val cmdLine = "powershell.exe -NoProfile -STA -WindowStyle Hidden -Command \"$script\""
        val cmdBuf = allocArray<WCHARVar>(cmdLine.length + 1)
        for (i in cmdLine.indices) cmdBuf[i] = cmdLine[i].code.toUShort()
        cmdBuf[cmdLine.length] = 0u

        val si = alloc<STARTUPINFOW>()
        si.cb = sizeOf<STARTUPINFOW>().toUInt()
        val pi = alloc<PROCESS_INFORMATION>()
        val created = CreateProcessW(
            null,
            cmdBuf,
            null,
            null,
            0,
            CREATE_NO_WINDOW.toUInt(),
            null,
            null,
            si.ptr,
            pi.ptr,
        ) != 0
        if (!created) return null
        try {
            WaitForSingleObject(pi.hProcess, INFINITE)
        } finally {
            CloseHandle(pi.hThread)
            CloseHandle(pi.hProcess)
        }
        val picked = space.ditto.server.core.readFileBytes(outFile)?.decodeToString()?.trim()?.takeIf { it.isNotBlank() }
        space.ditto.server.core.deleteFile(outFile)
        picked
    }

    /**
     * Renders an anti-aliased, high-DPI dittoSPACE `[ ]` icon (with optional status dot badge)
     * directly into a 32-bit BGRA `HICON` for the Windows system tray and window chrome.
     */
    fun createDittoIcon(size: Int = 64, dotRgb: Int? = null): HICON? = memScoped {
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
                val r = size * 0.24f
                val borderW = maxOf(1.5f, size * 0.045f)

                fun packArgb(a: Int, red: Int, green: Int, blue: Int): UInt =
                    (((a.coerceIn(0, 255) shl 24) or ((red.coerceIn(0, 255)) shl 16) or ((green.coerceIn(0, 255)) shl 8) or (blue.coerceIn(0, 255)))).toUInt()

                fun blendOver(dst: UInt, srcR: Int, srcG: Int, srcB: Int, alpha: Float): UInt {
                    val a = alpha.coerceIn(0f, 1f)
                    if (a <= 0.001f) return dst
                    val dRaw = dst.toInt()
                    val da = ((dRaw ushr 24) and 0xFF) / 255f
                    val dr = (dRaw ushr 16) and 0xFF
                    val dg = (dRaw ushr 8) and 0xFF
                    val db = dRaw and 0xFF
                    val outA = a + da * (1f - a)
                    if (outA <= 0.001f) return 0u
                    val or = ((srcR * a + dr * da * (1f - a)) / outA).roundToInt()
                    val og = ((srcG * a + dg * da * (1f - a)) / outA).roundToInt()
                    val ob = ((srcB * a + db * da * (1f - a)) / outA).roundToInt()
                    return packArgb((outA * 255f).roundToInt(), or, og, ob)
                }

                // Smooth signed-distance rounded rectangle
                val half = size / 2f
                val bx = half - r - 1f
                val by = half - r - 1f
                for (y in 0 until size) {
                    for (x in 0 until size) {
                        val px = x + 0.5f - half
                        val py = y + 0.5f - half
                        val qx = kotlin.math.abs(px) - bx
                        val qy = kotlin.math.abs(py) - by
                        val ox = maxOf(qx, 0f)
                        val oy = maxOf(qy, 0f)
                        val sd = sqrt(ox * ox + oy * oy) + minOf(maxOf(qx, qy), 0f) - r
                        val outerCov = (0.5f - sd).coerceIn(0f, 1f)
                        if (outerCov <= 0f) {
                            pixels[y * size + x] = 0u
                        } else {
                            val innerCov = (0.5f - (sd + borderW)).coerceIn(0f, 1f)
                            var pxCol = blendOver(0u, 0x4C, 0x46, 0x70, outerCov)
                            pxCol = blendOver(pxCol, 0x1D, 0x1C, 0x28, innerCov)
                            pixels[y * size + x] = pxCol
                        }
                    }
                }

                // Crisp `[ ]` brackets
                val stroke = maxOf(2, (size * 0.095f).roundToInt())
                val top = (size * 0.26f).roundToInt()
                val bot = (size * 0.74f).roundToInt()
                val lx = (size * 0.26f).roundToInt()
                val rx = (size * 0.74f).roundToInt()
                val arm = maxOf(4, (size * 0.16f).roundToInt())
                val fg = packArgb(255, 0xC5, 0xB6, 0xFF)

                fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int) {
                    for (yy in y0 until y1) {
                        for (xx in x0 until x1) {
                            if (xx in 0 until size && yy in 0 until size) pixels[yy * size + xx] = fg
                        }
                    }
                }
                // Left `[`
                fillRect(lx, top, lx + stroke, bot)
                fillRect(lx, top, lx + arm, top + stroke)
                fillRect(lx, bot - stroke, lx + arm, bot)
                // Right `]`
                fillRect(rx - stroke, top, rx, bot)
                fillRect(rx - arm, top, rx, top + stroke)
                fillRect(rx - arm, bot - stroke, rx, bot)

                // Anti-aliased status dot badge in bottom-right corner
                if (dotRgb != null) {
                    val dr = size * 0.20f
                    val ringW = maxOf(1.5f, size * 0.055f)
                    val cx = size - dr - 1.5f
                    val cy = size - dr - 1.5f
                    val dR = (dotRgb ushr 16) and 0xFF
                    val dG = (dotRgb ushr 8) and 0xFF
                    val dB = dotRgb and 0xFF
                    for (y in 0 until size) {
                        for (x in 0 until size) {
                            val d = sqrt((x + 0.5f - cx) * (x + 0.5f - cx) + (y + 0.5f - cy) * (y + 0.5f - cy))
                            val ringCov = (0.5f - (d - (dr + ringW * 0.4f))).coerceIn(0f, 1f)
                            if (ringCov > 0f) {
                                val dotCov = (0.5f - (d - (dr - ringW * 0.5f))).coerceIn(0f, 1f)
                                var c = blendOver(pixels[y * size + x], 0x14, 0x14, 0x1C, ringCov)
                                c = blendOver(c, dR, dG, dB, dotCov)
                                pixels[y * size + x] = c
                            }
                        }
                    }
                }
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
