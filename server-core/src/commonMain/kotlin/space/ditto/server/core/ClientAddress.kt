package space.ditto.server.core

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.util.AttributeKey

/**
 * The proxies in front of this server (`DS_TRUSTED_PROXIES`), as `range=header`: a request from an address in the range came
 * through that proxy, which says in that header whom it got the request from. A header counts only when the address that sent
 * it is in its range, so one that a visitor writes themselves changes nothing.
 */
class TrustedProxies private constructor(private val proxies: List<Proxy>) {
    private class Proxy(val network: ByteArray, val bits: Int, val header: String) {
        operator fun contains(address: ByteArray): Boolean = address.size == network.size &&
            (0 until bits).all { i -> ((address[i / 8].toInt() xor network[i / 8].toInt()) shr (7 - i % 8)) and 1 == 0 }
    }

    /** Follows the proxies back from [peer], the address that connected, to the first one that is none of them. */
    fun visitor(peer: String, header: (String) -> String?): String {
        var at = parseIp(peer) ?: return peer
        val left = proxies.toMutableList()
        while (true) {
            val proxy = left.firstOrNull { at in it } ?: break
            // Each proxy tells once, so that this ends whatever the headers say.
            left.removeAll { it.header.equals(proxy.header, ignoreCase = true) }
            at = header(proxy.header)?.let { parseIp(it.trim()) } ?: break
        }
        return at.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    companion object {
        private val HEADER = Regex("^[A-Za-z0-9-]{1,64}$")

        /** Null when [setting] is empty. */
        fun of(setting: String): TrustedProxies? {
            val parts = setting.split(Regex("[,;\\s]+")).filter { it.isNotEmpty() }
            if (parts.isEmpty()) return null
            return TrustedProxies(parts.map { part ->
                val range = part.substringBefore('=')
                val network = parseIp(range.substringBefore('/'))
                val bits = range.substringAfter('/', "").toIntOrNull()
                val header = part.substringAfter('=', "")
                require(network != null && bits != null && bits in 8..network.size * 8 && HEADER.matches(header)) {
                    "DS_TRUSTED_PROXIES: \"$part\" must look like 203.0.113.0/24=X-Client-Address"
                }
                Proxy(network, bits, header)
            })
        }

        /** 4 or 16 bytes, or null when [text] is no address. An IPv4 address written as IPv6 is the IPv4 one. */
        internal fun parseIp(text: String): ByteArray? {
            if (':' !in text) return ipv4(text)
            if (text.length > 45 || text.indexOf("::") != text.lastIndexOf("::")) return null
            var rest = text
            val tail = if ('.' in text) ipv4(text.substringAfterLast(':')) ?: return null else ByteArray(0)
            if (tail.isNotEmpty()) rest = text.substringBeforeLast(':').let { if (it.endsWith(':')) "$it:" else it }
            fun groups(part: String): List<Byte>? {
                if (part.isEmpty()) return emptyList()
                return part.split(':').flatMap { g ->
                    if (g.length !in 1..4 || g.any { it.digitToIntOrNull(16) == null }) return null
                    g.toInt(16).let { listOf((it shr 8).toByte(), it.toByte()) }
                }
            }
            val gap = rest.indexOf("::")
            val before = groups(if (gap < 0) rest else rest.substring(0, gap)) ?: return null
            val after = (if (gap < 0) emptyList() else groups(rest.substring(gap + 2)) ?: return null) + tail.toList()
            val missing = 16 - before.size - after.size
            if (if (gap < 0) missing != 0 else missing < 2) return null
            val all = (before + List(missing) { 0.toByte() } + after).toByteArray()
            val mapped = (0..9).all { all[it] == 0.toByte() } && all[10] == (-1).toByte() && all[11] == (-1).toByte()
            return if (mapped) all.copyOfRange(12, 16) else all
        }

        private fun ipv4(text: String): ByteArray? {
            val parts = text.split('.')
            if (parts.size != 4) return null
            return ByteArray(4) { i ->
                val p = parts[i]
                if (p.length !in 1..3 || p.any { it !in '0'..'9' } || p.toInt() > 255) return null
                p.toInt().toByte()
            }
        }
    }
}

internal val TrustedProxiesKey = AttributeKey<TrustedProxies>("TrustedProxies")

/**
 * The address a call comes from, for limits.
 *
 * With [TrustedProxies] it starts at the address that the server's front end saw, which it adds last to X-Forwarded-For,
 * and believes only headers of proxies named there. Without the setting it takes what the content network in front says.
 * Somebody who calls the server past that network can make this header up; the limits for all together still hold.
 */
internal fun clientAddress(call: ApplicationCall): String {
    val headers = call.request.headers
    val peer = headers.getAll("X-Forwarded-For")?.lastOrNull()?.substringAfterLast(',')?.trim()?.ifEmpty { null } ?: call.request.origin.remoteHost
    val proxies = call.application.attributes.getOrNull(TrustedProxiesKey)
        ?: return headers["Fastly-Client-IP"]?.trim()?.ifEmpty { null } ?: peer
    // A header that arrives twice says nothing: one of them may be the visitor's own.
    return proxies.visitor(peer) { headers.getAll(it)?.singleOrNull() }
}
