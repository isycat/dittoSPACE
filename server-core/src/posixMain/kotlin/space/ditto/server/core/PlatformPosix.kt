// Compiled into both the Linux and the macOS target (see build.gradle.kts).
package space.ditto.server.core

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.AF_UNSPEC
import platform.posix.DT_DIR
import platform.posix.EEXIST
import platform.posix.EINTR
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.SIGINT
import platform.posix.SIGTERM
import platform.posix.SIG_DFL
import platform.posix.SOCK_STREAM
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix._exit
import platform.posix.addrinfo
import platform.posix.closedir
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fopen
import platform.posix.fread
import platform.posix.freeaddrinfo
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.fwrite
import platform.posix.getaddrinfo
import platform.posix.getenv
import platform.posix.mkdir
import platform.posix.opendir
import platform.posix.pipe
import platform.posix.read
import platform.posix.readdir
import platform.posix.remove
import platform.posix.rename
import platform.posix.signal
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6
import platform.posix.stat
import platform.posix.write

@OptIn(ExperimentalForeignApi::class)
actual fun getEnv(name: String): String? = getenv(name)?.toKString()

/** The two ends of the pipe that [waitForStop] reads from. A signal handler may do little more than write to one. */
private var stopPipe: Pair<Int, Int>? = null

@OptIn(ExperimentalForeignApi::class)
actual fun listenForStop() {
    if (stopPipe == null) {
        memScoped {
            val ends = allocArray<IntVar>(2)
            check(pipe(ends) == 0) { "pipe failed: $errno" }
            stopPipe = ends[0] to ends[1]
        }
    }
    for (s in listOf(SIGTERM, SIGINT)) signal(s, staticCFunction<Int, Unit> { stopWaiting() })
}

@OptIn(ExperimentalForeignApi::class)
actual fun stopWaiting() {
    val end = stopPipe?.second ?: return
    write(end, "x".cstr, 1.convert())
}

@OptIn(ExperimentalForeignApi::class)
actual fun waitForStop() {
    val end = checkNotNull(stopPipe) { "listenForStop was not called" }.first
    memScoped {
        val byte = alloc<ByteVar>()
        // A signal interrupts the read, and the next one finds what its handler wrote.
        while (read(end, byte.ptr, 1.convert()) != 1L) check(errno == EINTR) { "read failed: $errno" }
    }
    // Left open, because a second signal may still write to it.
    stopPipe = null
    signal(SIGINT, SIG_DFL)
}

@OptIn(ExperimentalForeignApi::class)
actual fun endProcess(code: Int): Nothing {
    fflush(null)
    _exit(code)
    error("unreachable")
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
actual fun ensureDir(path: String): Boolean {
    val norm = path.trimEnd('/')
    if (norm.isEmpty()) return false
    val leadingSlash = norm.startsWith('/')
    val parts = norm.split('/').filter { it.isNotEmpty() }
    val sb = StringBuilder()
    if (leadingSlash) sb.append('/')
    for (i in parts.indices) {
        if (i > 0) sb.append('/')
        sb.append(parts[i])
        val cur = sb.toString()
        val rc = mkdir(cur, 0x1ED.convert()) // 0755
        if (rc != 0 && errno != EEXIST && i == parts.lastIndex) {
            return false
        }
    }
    return true
}

@OptIn(ExperimentalForeignApi::class)
actual fun writeFileBytes(path: String, bytes: ByteArray): Boolean {
    val parent = path.substringBeforeLast('/', "")
    if (parent.isNotEmpty()) ensureDir(parent)
    val tmp = "$path.tmp.${currentEpochMillis()}"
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
    if (rename(tmp, path) == 0) return true
    remove(tmp)
    return false
}

@OptIn(ExperimentalForeignApi::class)
actual fun deleteFile(path: String): Boolean = remove(path) == 0

@OptIn(ExperimentalForeignApi::class)
actual fun listFilesRecursive(dir: String): List<String> {
    val root = dir.trimEnd('/')
    if (root.isEmpty()) return emptyList()
    val out = mutableListOf<String>()
    fun walk(absDir: String, relPrefix: String) {
        val dp = opendir(absDir) ?: return
        try {
            while (true) {
                val ent = readdir(dp) ?: break
                val name = ent.pointed.d_name.toKString()
                if (name == "." || name == "..") continue
                val full = "$absDir/$name"
                val rel = if (relPrefix.isEmpty()) name else "$relPrefix/$name"
                val isDir = if (ent.pointed.d_type.toInt() != 0) {
                    ent.pointed.d_type.toInt() == DT_DIR
                } else {
                    memScoped {
                        val st = alloc<stat>()
                        stat(full, st.ptr) == 0 && (st.st_mode.toInt() and S_IFMT) == S_IFDIR
                    }
                }
                if (isDir) walk(full, rel) else out += rel
            }
        } finally {
            closedir(dp)
        }
    }
    walk(root, "")
    return out.sorted()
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
