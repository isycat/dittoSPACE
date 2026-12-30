package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.winhttp.WinHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.SIGINT
import platform.posix.SIGTERM
import platform.posix.SIG_DFL
import platform.posix._exit
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.fwrite
import platform.posix.getenv
import platform.posix.remove
import platform.posix.signal
import platform.windows.AF_INET
import platform.windows.AF_UNSPEC
import platform.windows.CRYPT_VERIFYCONTEXT
import platform.windows.CreateDirectoryW
import platform.windows.CryptAcquireContextA
import platform.windows.CryptGenRandom
import platform.windows.CryptReleaseContext
import platform.windows.DeleteFileW
import platform.windows.ERROR_ALREADY_EXISTS
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FindClose
import platform.windows.FindFirstFileW
import platform.windows.FindNextFileW
import platform.windows.GetLastError
import platform.windows.HCRYPTPROVVar
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MoveFileExW
import platform.windows.NI_NUMERICHOST
import platform.windows.PROV_RSA_FULL
import platform.windows.SOCK_STREAM
import platform.windows.Sleep
import platform.windows.WIN32_FIND_DATAW
import platform.windows.WSAStartup
import platform.windows.addrinfo
import platform.windows.freeaddrinfo
import platform.windows.getaddrinfo
import platform.windows.getnameinfo
import kotlin.concurrent.Volatile

@OptIn(ExperimentalForeignApi::class)
actual fun getEnv(name: String): String? = getenv(name)?.toKString()

@Volatile
private var stopAsked = false

@OptIn(ExperimentalForeignApi::class)
actual fun listenForStop() {
    for (s in listOf(SIGTERM, SIGINT)) signal(s, staticCFunction<Int, Unit> { stopWaiting() })
}

actual fun stopWaiting() {
    stopAsked = true
}

@OptIn(ExperimentalForeignApi::class)
actual fun waitForStop() {
    while (!stopAsked) Sleep(200u)
    stopAsked = false
    signal(SIGINT, SIG_DFL)
}

@OptIn(ExperimentalForeignApi::class)
actual fun endProcess(code: Int): Nothing {
    fflush(null)
    _exit(code)
    error("unreachable")
}

actual fun createHttpClient(): HttpClient = HttpClient(WinHttp) {
    expectSuccess = false
    installOutgoingTiming()
    install(HttpTimeout) {
        connectTimeoutMillis = 10_000
        requestTimeoutMillis = 20_000
        socketTimeoutMillis = 15_000
    }
}

private const val MAX_READ_FILE_BYTES = 64 * 1024 * 1024

@OptIn(ExperimentalForeignApi::class)
actual fun readFileBytes(path: String): ByteArray? {
    val file = fopen(path, "rb") ?: return null
    try {
        if (fseek(file, 0, SEEK_END) != 0) return null
        val size = ftell(file)
        if (size < 0 || size > MAX_READ_FILE_BYTES) return null
        if (size == 0) return ByteArray(0)
        fseek(file, 0, SEEK_SET)
        val buffer = ByteArray(size)
        val read = buffer.usePinned { pinned ->
            fread(pinned.addressOf(0), 1u, size.toULong(), file)
        }
        return if (read.toInt() == size) buffer else buffer.copyOf(read.toInt())
    } finally {
        fclose(file)
    }
}

@OptIn(ExperimentalForeignApi::class)
actual fun fileExists(path: String): Boolean {
    val file = fopen(path, "rb") ?: return false
    fclose(file)
    return true
}

@OptIn(ExperimentalForeignApi::class)
actual fun ensureDir(path: String): Boolean {
    val norm = path.replace('/', '\\').trimEnd('\\')
    if (norm.isEmpty()) return false
    val parts = norm.split('\\')
    val sb = StringBuilder()
    for (i in parts.indices) {
        val part = parts[i]
        if (i == 0 && part.endsWith(':')) {
            sb.append(part)
            continue
        }
        if (part.isEmpty()) continue
        if (sb.isNotEmpty()) sb.append('\\')
        sb.append(part)
        val cur = sb.toString()
        val ok = CreateDirectoryW(cur, null) != 0
        if (!ok && GetLastError().toInt() != ERROR_ALREADY_EXISTS) {
            // Could be an existing drive/root or transient parent; keep walking and verify on leaf.
            if (i == parts.lastIndex) return false
        }
    }
    return true
}

@OptIn(ExperimentalForeignApi::class)
actual fun writeFileBytes(path: String, bytes: ByteArray): Boolean {
    val norm = path.replace('/', '\\')
    val parent = norm.substringBeforeLast('\\', "")
    if (parent.isNotEmpty() && !parent.endsWith(':')) {
        ensureDir(parent)
    }
    val tmp = "$norm.tmp.${currentEpochMillis()}"
    val file = fopen(tmp, "wb") ?: return false
    val wroteOk = try {
        if (bytes.isEmpty()) {
            true
        } else {
            val written = bytes.usePinned { pinned ->
                fwrite(pinned.addressOf(0), 1u, bytes.size.toULong(), file)
            }
            written.toInt() == bytes.size
        }
    } finally {
        fclose(file)
    }
    if (!wroteOk) {
        remove(tmp)
        return false
    }
    if (MoveFileExW(tmp, norm, MOVEFILE_REPLACE_EXISTING.toUInt()) != 0) {
        return true
    }
    // Fallback if replace failed
    DeleteFileW(norm)
    val moved = MoveFileExW(tmp, norm, MOVEFILE_REPLACE_EXISTING.toUInt()) != 0
    if (!moved) remove(tmp)
    return moved
}

@OptIn(ExperimentalForeignApi::class)
actual fun deleteFile(path: String): Boolean {
    val norm = path.replace('/', '\\')
    return DeleteFileW(norm) != 0 || remove(norm) == 0
}

@OptIn(ExperimentalForeignApi::class)
actual fun listFilesRecursive(dir: String): List<String> {
    val root = dir.replace('/', '\\').trimEnd('\\')
    if (root.isEmpty()) return emptyList()
    val out = mutableListOf<String>()
    fun walk(absDir: String, relPrefix: String) {
        memScoped {
            val data = alloc<WIN32_FIND_DATAW>()
            val handle = FindFirstFileW("$absDir\\*", data.ptr)
            if (handle == INVALID_HANDLE_VALUE || handle == null) return
            try {
                while (true) {
                    val name = data.cFileName.toKString()
                    if (name != "." && name != "..") {
                        val isDir = (data.dwFileAttributes.toInt() and FILE_ATTRIBUTE_DIRECTORY) != 0
                        val rel = if (relPrefix.isEmpty()) name else "$relPrefix/$name"
                        if (isDir) {
                            walk("$absDir\\$name", rel)
                        } else {
                            out += rel
                        }
                    }
                    if (FindNextFileW(handle, data.ptr) == 0) break
                }
            } finally {
                FindClose(handle)
            }
        }
    }
    walk(root, "")
    return out.sorted()
}

@OptIn(ExperimentalForeignApi::class)
actual fun secureRandomBytes(count: Int): ByteArray {
    require(count >= 0) { "count must be non-negative" }
    if (count == 0) return ByteArray(0)
    val out = ByteArray(count)
    memScoped {
        val hProv = alloc<HCRYPTPROVVar>()
        val acquired = CryptAcquireContextA(
            hProv.ptr,
            null,
            null,
            PROV_RSA_FULL.toUInt(),
            CRYPT_VERIFYCONTEXT.toUInt(),
        )
        if (acquired == 0) error("CryptAcquireContextA failed")
        try {
            val ok = out.usePinned { pinned ->
                CryptGenRandom(hProv.value, count.toUInt(), pinned.addressOf(0).reinterpret())
            }
            if (ok == 0) error("CryptGenRandom failed")
        } finally {
            CryptReleaseContext(hProv.value, 0u)
        }
    }
    return out
}

@OptIn(ExperimentalForeignApi::class)
actual fun resolveHostIps(host: String): List<String> {
    if (host.isBlank()) return emptyList()
    val ips = linkedSetOf<String>()
    memScoped {
        val wsaBuf = allocArray<ByteVar>(512)
        WSAStartup(0x0202u, wsaBuf.reinterpret())
        val hints = alloc<addrinfo>()
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_STREAM
        val resPtr = alloc<CPointerVar<addrinfo>>()
        if (getaddrinfo(host, null, hints.ptr, resPtr.ptr) != 0) return emptyList()
        val head = resPtr.value ?: return emptyList()
        try {
            val hostBuf = ByteArray(128)
            var cur = head
            while (true) {
                val info = cur.pointed
                val addr = info.ai_addr
                if (addr != null && (info.ai_family == AF_INET || info.ai_family == 23)) {
                    val rc = hostBuf.usePinned { pinned ->
                        getnameinfo(addr, info.ai_addrlen.toInt(), pinned.addressOf(0), 128u, null, 0u, NI_NUMERICHOST)
                    }
                    if (rc == 0) {
                        val s = hostBuf.toKString().substringBefore('%')
                        if (s.isNotBlank()) ips += s
                    }
                }
                cur = info.ai_next ?: break
            }
        } finally {
            freeaddrinfo(head)
        }
    }
    return ips.toList()
}
