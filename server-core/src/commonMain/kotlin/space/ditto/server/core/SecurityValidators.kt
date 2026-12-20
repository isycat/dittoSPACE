package space.ditto.server.core

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.readAvailable

/**
 * Centralized input validation and neutralization helpers for :server-core.
 *
 * All validators are allowlist-based and fail closed (returning `null` on rejection)
 * to prevent path traversal, XSS/scheme injection, SSRF, YAML frontmatter breakout,
 * unbounded body DoS, and CRLF header injection across routes and stores.
 */
object SecurityValidators {
    private val ENCODED_TRAVERSAL_RE = Regex("%(?:2e|2f|5c|00|3f|23|25)", RegexOption.IGNORE_CASE)
    private val RASTER_DATA_URL_RE = Regex(
        """^data:image/(png|jpeg|jpg|webp|gif);base64,[A-Za-z0-9+/=]+$""",
        RegexOption.IGNORE_CASE,
    )
    private val SAFE_HOST_RE = Regex("""^[A-Za-z0-9._-]+(?::\d{1,5})?$""")
    private val PURE_NUMERIC_HOST_RE = Regex("""^(?:0x[0-9a-f]+|0[0-7]*|\d+)$""", RegexOption.IGNORE_CASE)
    private val IPV4_LIKE_RE = Regex("""^[0-9a-fxX.]+$""")

    val ALLOWED_IMAGE_MIMES: Set<String> = setOf(
        "image/png",
        "image/jpeg",
        "image/webp",
        "image/gif",
    )

    private fun hasControlChar(s: String): Boolean =
        s.any { ch ->
            val c = ch.code
            c < 0x20 || c == 0x7F || (c in 0x80..0x9F) || c == 0x2028 || c == 0x2029
        }

    private fun hasWhitespace(s: String): Boolean =
        s.any { it.isWhitespace() }

    /**
     * Constant-time string comparison over UTF-8 bytes to mitigate timing attacks on
     * secrets, PKCE challenges, HMAC digests, and refresh tokens.
     */
    fun constantTimeEquals(a: String, b: String): Boolean {
        val ab = a.encodeToByteArray()
        val bb = b.encodeToByteArray()
        var diff = ab.size xor bb.size
        val maxLen = maxOf(ab.size, bb.size)
        for (i in 0 until maxLen) {
            val av = if (i < ab.size) ab[i].toInt() and 0xff else 0
            val bv = if (i < bb.size) bb[i].toInt() and 0xff else 0
            diff = diff or (av xor bv)
        }
        return diff == 0
    }

    /**
     * Validates a single URL/storage/Firestore path segment (project ID, item ID,
     * channel ID, image ID, slug, actor ID, token).
     *
     * Rejects empty, whitespace, `.`, `..`, `/`, `\`, `:`, `?`, `#`, `%`, null bytes,
     * and ASCII/Unicode control characters.
     */
    fun safePathSegment(raw: String): String? {
        if (raw.isEmpty() || hasControlChar(raw)) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed != raw) return null
        if (hasWhitespace(trimmed)) return null
        if (trimmed == "." || trimmed == ".." || trimmed.contains("..")) return null
        if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains(':') ||
            trimmed.contains('?') || trimmed.contains('#') || trimmed.contains('%') ||
            trimmed.contains('"') || trimmed.contains('\'') || trimmed.contains('<') || trimmed.contains('>')
        ) return null
        if (ENCODED_TRAVERSAL_RE.containsMatchIn(trimmed)) return null
        return trimmed
    }

    /**
     * Validates a multi-segment relative storage/API path (e.g. `oauth_tokens/ds_at_123`,
     * `items/dittospace/DS-1.md`, `channels/general/chunks/000000`).
     *
     * Rejects empty paths, leading/trailing `/`, empty segments, `.` / `..`, `\`, `:`,
     * `?`, `#`, `%`, whitespace, and control characters in any segment.
     */
    fun safeRelativePath(raw: String): String? {
        if (raw.isEmpty() || hasControlChar(raw)) return null
        val trimmed = raw.trim('/')
        if (trimmed.isEmpty()) return null
        if (raw.contains('\\') || raw.contains('?') || raw.contains('#') || raw.contains('%')) return null
        val segments = trimmed.split('/')
        for (seg in segments) {
            if (safePathSegment(seg) == null) return null
        }
        return segments.joinToString("/")
    }

    /**
     * Normalizes and validates a relative wiki path (e.g. `arch/design`, `public/guide`).
     *
     * Rejects empty paths, leading `/`, trailing `/`, empty segments (`a//b`),
     * `.` or `..` segments, `\`, `:`, `?`, `#`, `%`, null bytes, and control chars.
     */
    fun safeWikiPath(raw: String): String? {
        if (raw.isEmpty() || hasControlChar(raw)) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("/") || trimmed.endsWith("/")) return null
        if (trimmed.contains('\\') || trimmed.contains('?') || trimmed.contains('#') || trimmed.contains('%')) return null
        if (ENCODED_TRAVERSAL_RE.containsMatchIn(trimmed)) return null
        val segments = trimmed.split('/')
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == ".." || seg.contains("..")) return null
            if (seg.contains(':')) return null
        }
        return segments.joinToString("/")
    }

    /**
     * Allowlists ONLY `https://`, `http://`, `mailto:`, or safe root-relative `/...` URLs
     * (when [allowRelative] is true).
     *
     * Blocks `javascript:`, `vbscript:`, `data:`, `blob:`, `file:`, HTML-entity-obfuscated
     * schemes, protocol-relative `//evil.com`, `/\evil.com`, backslashes, newlines, and
     * ASCII control characters.
     */
    fun safeUrl(raw: String, allowRelative: Boolean = true): String? {
        if (raw.isEmpty() || hasControlChar(raw)) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || hasWhitespace(trimmed)) return null
        if (trimmed.contains('\\')) return null

        if (trimmed.startsWith("/")) {
            if (!allowRelative) return null
            // Reject protocol-relative URLs (//evil.com)
            if (trimmed.startsWith("//")) return null
            return trimmed
        }

        val lower = trimmed.lowercase()
        return when {
            lower.startsWith("https://") -> {
                val host = trimmed.substring(8).substringBefore('/').substringBefore('?').substringBefore('#')
                if (host.isEmpty() || host.contains('@')) null else trimmed
            }
            lower.startsWith("http://") -> {
                val host = trimmed.substring(7).substringBefore('/').substringBefore('?').substringBefore('#')
                if (host.isEmpty() || host.contains('@')) null else trimmed
            }
            lower.startsWith("mailto:") -> {
                val addr = trimmed.substring(7)
                if (addr.isEmpty() || !addr.contains('@')) null else trimmed
            }
            else -> null
        }
    }

    /**
     * Allowlists ONLY safe image URLs:
     * - `https://...` (strictly validated)
     * - Safe relative `/api/...`, `/img/...`, `/space/api/...`, `/space/img/...`
     * - Raster `data:image/(png|jpeg|jpg|webp|gif);base64,...`
     *
     * Explicitly BLOCKS `data:image/svg+xml`, `data:text/html`, `javascript:`,
     * protocol-relative `//...`, and path traversal segments.
     */
    fun safeImageUrl(raw: String): String? {
        if (raw.isEmpty() || hasControlChar(raw)) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || hasWhitespace(trimmed)) return null
        if (trimmed.contains('\\')) return null

        val lower = trimmed.lowercase()
        if (lower.startsWith("https://")) {
            return safeUrl(trimmed, allowRelative = false)
        }
        if (trimmed.startsWith("/")) {
            if (trimmed.startsWith("//")) return null
            if (trimmed.contains("..") || ENCODED_TRAVERSAL_RE.containsMatchIn(trimmed)) return null
            val pathOnly = trimmed.substringBefore('?').substringBefore('#')
            val allowedPrefix = pathOnly.startsWith("/api/") ||
                pathOnly.startsWith("/img/") ||
                pathOnly.startsWith("/space/api/") ||
                pathOnly.startsWith("/space/img/")
            return if (allowedPrefix) trimmed else null
        }
        if (lower.startsWith("data:")) {
            return if (RASTER_DATA_URL_RE.matches(trimmed)) trimmed else null
        }
        return null
    }

    /**
     * Checks whether a MIME type (stripping parameters such as `; charset=...`) is in the
     * strict raster image allowlist (`image/png`, `image/jpeg`, `image/webp`, `image/gif`).
     */
    fun isAllowedImageMime(rawMime: String?): Boolean {
        val base = rawMime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return base in ALLOWED_IMAGE_MIMES
    }

    /**
     * Neutralizes YAML frontmatter breakout (`\r`, `\n`, `---`, leading special YAML tokens,
     * control chars) by collapsing newlines to spaces, stripping control characters, escaping
     * backslashes and double quotes, and emitting a double-quoted single-line YAML scalar.
     */
    fun safeYamlScalar(raw: String): String {
        val cleaned = buildString(raw.length) {
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                when {
                    c == '\r' || c == '\n' -> {
                        if (isEmpty() || last() != ' ') append(' ')
                        if (c == '\r' && i + 1 < raw.length && raw[i + 1] == '\n') i++
                    }
                    c.code < 0x20 || c.code == 0x7F || (c.code in 0x80..0x9F) || c == '\u2028' || c == '\u2029' -> {
                        // Strip null bytes, C0/C1 control chars, and Unicode line separators.
                    }
                    c == '\\' -> append("\\\\")
                    c == '"' -> append("\\\"")
                    else -> append(c)
                }
                i++
            }
        }
        return "\"$cleaned\""
    }

    /**
     * Strips `\r`, `\n`, `\u0000`, and all ASCII control characters from an HTTP header value
     * to prevent CRLF header injection and HTTP response splitting.
     */
    fun safeHeaderValue(raw: String): String = buildString(raw.length) {
        for (c in raw) {
            if (c.code >= 0x20 && c.code != 0x7F) {
                append(c)
            }
        }
    }

    /** Validates an HTTP `Host` header value (hostname + optional port, no path/CRLF/userinfo). */
    fun safeHostHeader(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 255) return null
        if (!SAFE_HOST_RE.matches(trimmed)) return null
        return trimmed
    }

    /** Validates `X-Forwarded-Proto` strictly to `"http"` or `"https"`. */
    fun safeForwardedProto(raw: String?): String? {
        val first = raw?.substringBefore(',')?.trim()?.lowercase().orEmpty()
        return when (first) {
            "http", "https" -> first
            else -> null
        }
    }

    /**
     * Strict SSRF guard for server-side outbound URL fetches (e.g. MCP `image_upload_url`).
     *
     * Allowlists ONLY public `https://` URLs on port 443 (or default port) with public DNS
     * hostnames. Explicitly blocks:
     * - Non-HTTPS schemes (`http://`, `file://`, `gopher://`, `ftp://`, `data:`, etc.)
     * - Userinfo (`user:pass@host`), backslashes, whitespace, control characters
     * - Loopback, link-local, metadata, RFC1918 private, CGNAT, unspecified, and multicast IPs
     * - Numeric/octal/hex IP obfuscations (e.g. `2130706433`, `0x7f000001`, `0177.0.0.1`)
     * - IPv6 literals (`[::1]`, `[::ffff:127.0.0.1]`, `[fd00::1]`, `[fe80::1]`)
     * - Internal DNS suffixes (`localhost`, `*.localhost`, `*.local`, `*.internal`, `metadata`,
     *   `metadata.google.internal`, single-label hostnames without a dot)
     */
    fun safePublicFetchUrl(raw: String): String? {
        val trimmed = safeUrl(raw, allowRelative = false) ?: return null
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        val authority = trimmed.substring(8).substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || authority.contains('@')) return null
        // Reject IPv6 literals outright for public internet image fetches.
        if (authority.startsWith("[") || authority.contains('[' ) || authority.contains(']')) return null
        val colonIdx = authority.lastIndexOf(':')
        val hostPart: String
        if (colonIdx >= 0) {
            val portStr = authority.substring(colonIdx + 1)
            val port = portStr.toIntOrNull() ?: return null
            if (port != 443) return null
            hostPart = authority.substring(0, colonIdx)
        } else {
            hostPart = authority
        }
        val host = hostPart.trimEnd('.').lowercase()
        if (host.isEmpty() || host.length > 253) return null
        if (!SAFE_HOST_RE.matches(host) || host.contains(':')) return null
        if (host == "localhost" ||
            host == "metadata" ||
            host == "metadata.google.internal" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host.endsWith(".localdomain") ||
            host.endsWith(".home.arpa") ||
            !host.contains('.')
        ) {
            return null
        }
        // Reject any numeric / hex / octal IPv4 literal or private/reserved IPv4 address.
        if (PURE_NUMERIC_HOST_RE.matches(host)) return null
        val labels = host.split('.')
        if (labels.any { it.isEmpty() }) return null
        if (IPV4_LIKE_RE.matches(host) && labels.all { PURE_NUMERIC_HOST_RE.matches(it) }) {
            val octets = parseStrictIpv4Octets(labels) ?: return null
            if (isPrivateOrReservedIpv4(octets)) return null
        }
        return trimmed
    }

    /** Extracts the normalized lowercase hostname from a validated `https://` URL. */
    fun extractHostFromHttpsUrl(url: String): String? {
        if (!url.startsWith("https://", ignoreCase = true)) return null
        val authority = url.substring(8).substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || authority.contains('@') || authority.contains('[')) return null
        return authority.substringBefore(':').trimEnd('.').lowercase().takeIf { it.isNotEmpty() }
    }

    /**
     * Checks that a resolved numeric IPv4 or IPv6 literal is globally routable (not loopback,
     * link-local/metadata, RFC1918, CGNAT, ULA, multicast, unspecified, or IPv4-mapped private).
     */
    fun isPublicIpLiteral(rawIp: String): Boolean {
        val ip = rawIp.trim().substringBefore('%').lowercase()
        if (ip.isEmpty()) return false
        if (!ip.contains(':')) {
            val labels = ip.split('.')
            val octets = parseStrictIpv4Octets(labels) ?: return false
            return !isPrivateOrReservedIpv4(octets)
        }
        // IPv6 checks
        if (ip == "::" || ip == "::1") return false
        // IPv4-mapped IPv6 (e.g., ::ffff:127.0.0.1 or ::ffff:7f00:1)
        if (ip.startsWith("::ffff:")) {
            val tail = ip.removePrefix("::ffff:")
            if (tail.contains('.')) {
                val octets = parseStrictIpv4Octets(tail.split('.')) ?: return false
                return !isPrivateOrReservedIpv4(octets)
            }
            val hexParts = tail.split(':')
            if (hexParts.size == 2) {
                val hi = hexParts[0].toIntOrNull(16) ?: return false
                val lo = hexParts[1].toIntOrNull(16) ?: return false
                val octets = intArrayOf((hi ushr 8) and 0xff, hi and 0xff, (lo ushr 8) and 0xff, lo and 0xff)
                return !isPrivateOrReservedIpv4(octets)
            }
            return false
        }
        val firstHextet = ip.substringBefore(':').ifEmpty { "0" }.toIntOrNull(16) ?: return false
        // Unspecified/loopback/reserved 0000::/16, ULA fc00::/7, link-local fe80::/10, site-local fec0::/10, multicast ff00::/8
        if (firstHextet == 0x0000) return false
        if ((firstHextet and 0xfe00) == 0xfc00) return false
        if ((firstHextet and 0xffc0) == 0xfe80) return false
        if ((firstHextet and 0xffc0) == 0xfec0) return false
        if ((firstHextet and 0xff00) == 0xff00) return false
        // Documentation 2001:db8::/32
        if (ip.startsWith("2001:db8:") || ip.startsWith("2001:0db8:")) return false
        return true
    }

    /**
     * Resolves the URL's host via [resolver] and verifies every returned IP is globally routable.
     * Fails closed if resolution returns empty or any private/internal IP.
     */
    fun verifyPublicDnsResolution(
        url: String,
        resolver: (String) -> List<String> = ::resolveHostIps,
    ): Boolean {
        val host = extractHostFromHttpsUrl(url) ?: return false
        val ips = runCatching { resolver(host) }.getOrDefault(emptyList())
        if (ips.isEmpty()) return false
        return ips.all(::isPublicIpLiteral)
    }

    private fun parseStrictIpv4Octets(labels: List<String>): IntArray? {
        if (labels.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val s = labels[i]
            // Reject octal (leading zero) or hex encodings outright.
            if (s.length > 1 && s.startsWith("0")) return null
            val v = s.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }

    private fun isPrivateOrReservedIpv4(o: IntArray): Boolean {
        val a = o[0]
        val b = o[1]
        return when {
            a == 0 -> true // 0.0.0.0/8 (this network)
            a == 10 -> true // 10.0.0.0/8 (RFC1918)
            a == 100 && b in 64..127 -> true // 100.64.0.0/10 (CGNAT / Tailscale)
            a == 127 -> true // 127.0.0.0/8 (loopback)
            a == 169 && b == 254 -> true // 169.254.0.0/16 (link-local & cloud metadata!)
            a == 172 && b in 16..31 -> true // 172.16.0.0/12 (RFC1918)
            a == 192 && b == 0 && o[2] == 0 -> true // 192.0.0.0/24
            a == 192 && b == 0 && o[2] == 2 -> true // TEST-NET-1
            a == 192 && b == 168 -> true // 192.168.0.0/16 (RFC1918)
            a == 198 && (b == 18 || b == 19) -> true // benchmarking
            a == 198 && b == 51 && o[2] == 100 -> true // TEST-NET-2
            a == 203 && b == 0 && o[2] == 113 -> true // TEST-NET-3
            a >= 224 -> true // multicast + reserved + broadcast
            else -> false
        }
    }

    /**
     * Validates an OAuth 2.1 `redirect_uri` (RFC 8252 / OAuth 2.1):
     * - `https://...` (non-loopback, no userinfo, no fragment)
     * - `http://127.0.0.1[:port]/...`, `http://localhost[:port]/...`, or `http://[::1][:port]/...`
     * - `dittospace://...` (companion native app scheme)
     *
     * Rejects `javascript:`, `data:`, `file:`, arbitrary cleartext `http://`, fragments (`#`),
     * userinfo (`@`), backslashes, whitespace, and control chars.
     */
    fun safeOAuthRedirectUri(raw: String): String? {
        if (raw.isEmpty() || raw.length > 2048 || hasControlChar(raw)) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || hasWhitespace(trimmed)) return null
        if (trimmed.contains('\\') || trimmed.contains('#')) return null
        val lower = trimmed.lowercase()
        return when {
            lower.startsWith("https://") -> {
                val authority = trimmed.substring(8).substringBefore('/').substringBefore('?')
                if (authority.isEmpty() || authority.contains('@')) null else trimmed
            }
            lower.startsWith("http://") -> {
                val authority = trimmed.substring(7).substringBefore('/').substringBefore('?')
                if (authority.isEmpty() || authority.contains('@')) return null
                val host = if (authority.startsWith("[")) {
                    val end = authority.indexOf(']')
                    if (end < 0) return null
                    authority.substring(0, end + 1).lowercase()
                } else {
                    authority.substringBefore(':').lowercase()
                }
                if (host == "127.0.0.1" || host == "localhost" || host == "[::1]") trimmed else null
            }
            lower.startsWith("dittospace://") -> {
                val rest = trimmed.substring("dittospace://".length)
                if (rest.isEmpty() || rest.contains('@')) null else trimmed
            }
            else -> null
        }
    }
}

/**
 * Reads an HTTP request body from [ApplicationCall.receiveChannel] enforcing a hard byte cap
 * BEFORE buffering the full payload into memory (mitigates OOM DoS on low-memory containers).
 *
 * Returns `null` if the declared `Content-Length` or actual streamed bytes exceed [maxBytes].
 */
suspend fun ApplicationCall.receiveBoundedBytes(maxBytes: Int): ByteArray? {
    val declaredLen = request.headers[HttpHeaders.ContentLength]?.trim()?.toLongOrNull()
    if (declaredLen != null && declaredLen > maxBytes.toLong()) return null
    val channel = receiveChannel()
    val chunks = mutableListOf<ByteArray>()
    var total = 0
    val buf = ByteArray(16 * 1024)
    while (true) {
        val n = channel.readAvailable(buf, 0, buf.size)
        if (n < 0) break
        if (n == 0) continue
        total += n
        if (total > maxBytes) return null
        chunks += buf.copyOf(n)
    }
    if (chunks.isEmpty()) return ByteArray(0)
    if (chunks.size == 1) return chunks[0]
    val out = ByteArray(total)
    var pos = 0
    for (c in chunks) {
        c.copyInto(out, destinationOffset = pos)
        pos += c.size
    }
    return out
}

/**
 * Reads an HTTP request body as UTF-8 text enforcing a hard byte cap of [maxBytes].
 * Returns `null` if the body exceeds [maxBytes].
 */
suspend fun ApplicationCall.receiveBoundedText(maxBytes: Int): String? =
    receiveBoundedBytes(maxBytes)?.decodeToString()
