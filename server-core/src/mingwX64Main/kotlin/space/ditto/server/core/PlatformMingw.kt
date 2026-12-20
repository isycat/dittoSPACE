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
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.getenv
import platform.windows.AF_INET
import platform.windows.AF_UNSPEC
import platform.windows.CRYPT_VERIFYCONTEXT
import platform.windows.CryptAcquireContextA
import platform.windows.CryptGenRandom
import platform.windows.CryptReleaseContext
import platform.windows.HCRYPTPROVVar
import platform.windows.PROV_RSA_FULL
import platform.windows.SOCK_STREAM
import platform.windows.WSAStartup
import platform.windows.addrinfo
import platform.windows.freeaddrinfo
import platform.windows.getaddrinfo
import platform.windows.getnameinfo
import platform.windows.NI_NUMERICHOST

@OptIn(ExperimentalForeignApi::class)
actual fun getEnv(name: String): String? = getenv(name)?.toKString()

actual fun createHttpClient(): HttpClient = HttpClient(WinHttp) {
    expectSuccess = false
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
