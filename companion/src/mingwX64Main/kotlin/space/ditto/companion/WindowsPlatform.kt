package space.ditto.companion

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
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
import platform.windows.CREATE_NO_WINDOW
import platform.windows.CloseHandle
import platform.windows.CreateBitmap
import platform.windows.CreateDIBSection
import platform.windows.CreateIconIndirect
import platform.windows.CreateProcessW
import platform.windows.DIB_RGB_COLORS
import platform.windows.DeleteDC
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
import platform.windows.MAX_PATH
import platform.windows.PROCESS_INFORMATION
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

@OptIn(ExperimentalForeignApi::class)
object WindowsPlatform {
    private const val RUN_REG_PATH = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private const val RUN_VALUE_NAME = "dittoSPACE"
    private const val CRED_SERVICE = "dittoSPACE companion"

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

    fun enableRoundedCorners(hwnd: HWND) = memScoped {
        val pref = alloc<IntVar>()
        pref.value = 2 // DWMWCP_ROUND
        // DWMWA_WINDOW_CORNER_PREFERENCE = 33
        DwmSetWindowAttribute(hwnd, 33u, pref.ptr, sizeOf<IntVar>().toUInt())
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
     * Renders the crisp dittoSPACE `[ ]` icon (with optional status dot badge) directly into
     * a 32-bit BGRA `HICON` for the Windows system tray and window chrome.
     */
    fun createDittoIcon(size: Int = 32, dotRgb: Int? = null): HICON? = memScoped {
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
                val bg = 0xFF1F1F2E.toUInt()
                val border = 0xFF564B8A.toUInt()
                val fg = 0xFFC5B6FF.toUInt()
                val r = (size * 0.22f)

                fun setPx(x: Int, y: Int, argb: UInt) {
                    if (x in 0 until size && y in 0 until size) {
                        pixels[y * size + x] = argb
                    }
                }

                // Rounded square background + border
                for (y in 0 until size) {
                    for (x in 0 until size) {
                        val dx = when {
                            x < r -> r - x
                            x > size - 1 - r -> x - (size - 1 - r)
                            else -> 0f
                        }
                        val dy = when {
                            y < r -> r - y
                            y > size - 1 - r -> y - (size - 1 - r)
                            else -> 0f
                        }
                        val dist = kotlin.math.sqrt(dx * dx + dy * dy)
                        val isEdge = x == 1 || y == 1 || x == size - 2 || y == size - 2
                        when {
                            dist > r + 0.5f -> setPx(x, y, 0x00000000u)
                            dist > r - 1.2f || isEdge -> setPx(x, y, border)
                            else -> setPx(x, y, bg)
                        }
                    }
                }

                // Draw `[ ]` brackets cleanly scaled to size
                val stroke = maxOf(2, size / 11)
                val top = (size * 0.26f).toInt()
                val bot = (size * 0.74f).toInt()
                val lx = (size * 0.25f).toInt()
                val rx = (size * 0.75f).toInt()
                val arm = maxOf(3, (size * 0.16f).toInt())

                fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int, c: UInt) {
                    for (yy in y0 until y1) for (xx in x0 until x1) setPx(xx, yy, c)
                }
                // Left bracket `[`
                fillRect(lx, top, lx + stroke, bot, fg)
                fillRect(lx, top, lx + arm, top + stroke, fg)
                fillRect(lx, bot - stroke, lx + arm, bot, fg)
                // Right bracket `]`
                fillRect(rx - stroke, top, rx, bot, fg)
                fillRect(rx - arm, top, rx, top + stroke, fg)
                fillRect(rx - arm, bot - stroke, rx, bot, fg)

                // Optional status dot badge in bottom-right corner
                if (dotRgb != null) {
                    val dr = size * 0.21f
                    val cx = size - dr - 1f
                    val cy = size - dr - 1f
                    val dotArgb = (0xFF000000u or (dotRgb.toUInt() and 0x00FFFFFFu))
                    val ringArgb = 0xFF14141Cu
                    for (y in 0 until size) {
                        for (x in 0 until size) {
                            val d = kotlin.math.sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy))
                            if (d <= dr - 1.3f) {
                                setPx(x, y, dotArgb)
                            } else if (d <= dr + 0.5f) {
                                setPx(x, y, ringArgb)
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
