package space.ditto.server.core

import io.ktor.client.HttpClient
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

expect fun getEnv(name: String): String?

/** From now on the signals that ask this process to stop only end [waitForStop]. */
expect fun listenForStop()

/** Blocks this thread until such a signal comes or [stopWaiting] is called. A second Ctrl+C then ends the process at once. */
expect fun waitForStop()

expect fun stopWaiting()

/** Ends the process at once, whatever its other threads are doing. */
expect fun endProcess(code: Int): Nothing

/** An on/off setting, off when it is not set. Anything but `true` or `false` stops the start, so a typo is noticed. */
fun envFlag(name: String, read: (String) -> String? = ::getEnv): Boolean =
    when (val value = read(name)?.trim()?.lowercase().orEmpty()) {
        "", "false" -> false
        "true" -> true
        else -> error("$name must be true or false, not \"$value\"")
    }

expect fun createHttpClient(): HttpClient

expect fun readFileBytes(path: String): ByteArray?

expect fun fileExists(path: String): Boolean

expect fun writeFileBytes(path: String, bytes: ByteArray): Boolean

expect fun deleteFile(path: String): Boolean

expect fun ensureDir(path: String): Boolean

/** Recursively lists all regular files under [dir] as forward-slash relative paths. */
expect fun listFilesRecursive(dir: String): List<String>

/** Cryptographically secure random bytes from the OS CSPRNG (`/dev/urandom` on Linux, `CryptGenRandom` on Windows). */
expect fun secureRandomBytes(count: Int): ByteArray

/**
 * Resolves [host] via OS DNS (`getaddrinfo`) and returns numeric IPv4/IPv6 strings,
 * or empty list if resolution fails. Used for DNS-rebinding SSRF defense.
 */
expect fun resolveHostIps(host: String): List<String>

@OptIn(ExperimentalTime::class)
fun currentEpochMillis(): Long = Clock.System.now().toEpochMilliseconds()
