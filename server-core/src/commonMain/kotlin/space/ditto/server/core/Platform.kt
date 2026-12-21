package space.ditto.server.core

import io.ktor.client.HttpClient
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

expect fun getEnv(name: String): String?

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
