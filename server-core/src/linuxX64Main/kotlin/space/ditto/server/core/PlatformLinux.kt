package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.curl.Curl
import io.ktor.client.plugins.HttpTimeout
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.AF_UNSPEC
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.freeaddrinfo
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.getaddrinfo
import platform.posix.getenv
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6

@OptIn(ExperimentalForeignApi::class)
actual fun getEnv(name: String): String? = getenv(name)?.toKString()

actual fun createHttpClient(): HttpClient = HttpClient(Curl) {
    expectSuccess = false
    install(HttpTimeout) {
        connectTimeoutMillis = 10_000
        requestTimeoutMillis = 20_000
        socketTimeoutMillis = 15_000
    }
}

private const val MAX_READ_FILE_BYTES = 64L * 1024L * 1024L

@OptIn(ExperimentalForeignApi::class)
actual fun readFileBytes(path: String): ByteArray? {
    val file = fopen(path, "rb") ?: return null
    try {
        if (fseek(file, 0, SEEK_END) != 0) return null
        val size = ftell(file)
        if (size < 0L || size > MAX_READ_FILE_BYTES) return null
        if (size == 0L) return ByteArray(0)
        fseek(file, 0, SEEK_SET)
        val buffer = ByteArray(size.toInt())
        val read = buffer.usePinned { pinned ->
            fread(pinned.addressOf(0), 1u, size.toULong(), file)
        }
        return if (read.toLong() == size) buffer else buffer.copyOf(read.toInt())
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
    val file = fopen("/dev/urandom", "rb") ?: error("failed to open /dev/urandom")
    try {
        val out = ByteArray(count)
        var offset = 0
        out.usePinned { pinned ->
            while (offset < count) {
                val n = fread(pinned.addressOf(offset), 1u, (count - offset).toULong(), file).toInt()
                if (n <= 0) error("short read from /dev/urandom")
                offset += n
            }
        }
        return out
    } finally {
        fclose(file)
    }
}

@OptIn(ExperimentalForeignApi::class)
actual fun resolveHostIps(host: String): List<String> {
    if (host.isBlank()) return emptyList()
    val ips = linkedSetOf<String>()
    memScoped {
        val hints = alloc<addrinfo>()
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_STREAM
        val resPtr = alloc<CPointerVar<addrinfo>>()
        if (getaddrinfo(host, null, hints.ptr, resPtr.ptr) != 0) return emptyList()
        val head = resPtr.value ?: return emptyList()
        try {
            var cur = head
            while (true) {
                val info = cur.pointed
                val addr = info.ai_addr
                if (addr != null) {
                    val str: String? = when (info.ai_family) {
                        AF_INET -> {
                            val sin = addr.reinterpret<sockaddr_in>().pointed
                            val bytes = sin.sin_addr.ptr.reinterpret<UByteVar>()
                            "${bytes[0].toInt()}.${bytes[1].toInt()}.${bytes[2].toInt()}.${bytes[3].toInt()}"
                        }
                        AF_INET6 -> {
                            val sin6 = addr.reinterpret<sockaddr_in6>().pointed
                            val b = sin6.sin6_addr.ptr.reinterpret<UByteVar>()
                            val isV4Mapped = (0 until 10).all { b[it].toInt() == 0 } &&
                                b[10].toInt() == 0xff && b[11].toInt() == 0xff
                            if (isV4Mapped) {
                                "::ffff:${b[12].toInt()}.${b[13].toInt()}.${b[14].toInt()}.${b[15].toInt()}"
                            } else {
                                (0 until 8).joinToString(":") { i ->
                                    val hi = b[i * 2].toInt() and 0xff
                                    val lo = b[i * 2 + 1].toInt() and 0xff
                                    ((hi shl 8) or lo).toString(16)
                                }
                            }
                        }
                        else -> null
                    }
                    if (!str.isNullOrBlank()) ips.add(str)
                }
                cur = info.ai_next ?: break
            }
        } finally {
            freeaddrinfo(head)
        }
    }
    return ips.toList()
}
