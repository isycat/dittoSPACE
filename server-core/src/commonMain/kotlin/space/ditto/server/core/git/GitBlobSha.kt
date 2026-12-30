package space.ditto.server.core.git

/** The sha git and GitHub give a file with this content, so a page or item has the same one before and after its push. */
fun gitBlobSha(content: String): String {
    val bytes = content.encodeToByteArray()
    return sha1("blob ${bytes.size}\u0000".encodeToByteArray() + bytes).toHexString()
}

/** SHA-1 (RFC 3174), only for git's object names. Never use it to protect anything. */
internal fun sha1(data: ByteArray): ByteArray {
    val padLen = ((56 - (data.size + 1) % 64) + 64) % 64
    val padded = data.copyOf(data.size + 1 + padLen + 8)
    padded[data.size] = 0x80.toByte()
    val bitLen = data.size.toLong() * 8L
    for (i in 0 until 8) padded[padded.size - 1 - i] = (bitLen ushr (i * 8)).toByte()

    val h = intArrayOf(0x67452301, 0xefcdab89.toInt(), 0x98badcfe.toInt(), 0x10325476, 0xc3d2e1f0.toInt())
    val w = IntArray(80)
    for (offset in padded.indices step 64) {
        for (i in 0 until 16) {
            w[i] = (0 until 4).fold(0) { acc, b -> (acc shl 8) or (padded[offset + i * 4 + b].toInt() and 0xff) }
        }
        for (i in 16 until 80) w[i] = (w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]).rotateLeft(1)
        var a = h[0]
        var b = h[1]
        var c = h[2]
        var d = h[3]
        var e = h[4]
        for (i in 0 until 80) {
            val (f, k) = when {
                i < 20 -> ((b and c) or (b.inv() and d)) to 0x5a827999
                i < 40 -> (b xor c xor d) to 0x6ed9eba1
                i < 60 -> ((b and c) or (b and d) or (c and d)) to 0x8f1bbcdc.toInt()
                else -> (b xor c xor d) to 0xca62c1d6.toInt()
            }
            val next = a.rotateLeft(5) + f + e + k + w[i]
            e = d
            d = c
            c = b.rotateLeft(30)
            b = a
            a = next
        }
        h[0] += a
        h[1] += b
        h[2] += c
        h[3] += d
        h[4] += e
    }
    return ByteArray(20) { (h[it / 4] ushr (24 - it % 4 * 8)).toByte() }
}
