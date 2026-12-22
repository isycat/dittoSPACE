package space.ditto.server.core.auth

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Pure Kotlin/Native SHA-256 + RS256 (PKCS#1 v1.5) + X.509 PEM RSA public key
 * verifier. Zero external C/OpenSSL dependencies; runs identically on linuxX64
 * and mingwX64.
 */
object Rs256Verifier {
    private val SHA256_K = intArrayOf(
        0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
        0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
        0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
        0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
        0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
        0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
        0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
        0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
        0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
    )

    // ASN.1 DigestInfo prefix for SHA-256 (RFC 8017 §9.2)
    private val SHA256_DIGEST_INFO_PREFIX = byteArrayOf(
        0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, 0x86.toByte(), 0x48, 0x01,
        0x65, 0x03, 0x04, 0x02, 0x01, 0x05, 0x00, 0x04, 0x20,
    )

    data class RsaPublicKey(val modulus: ByteArray, val exponent: ByteArray)

    fun sha256(data: ByteArray): ByteArray {
        val bitLen = data.size.toLong() * 8L
        val padLen = ((56 - (data.size + 1) % 64) + 64) % 64
        val padded = ByteArray(data.size + 1 + padLen + 8)
        data.copyInto(padded)
        padded[data.size] = 0x80.toByte()
        for (i in 0 until 8) {
            padded[padded.size - 1 - i] = ((bitLen ushr (i * 8)) and 0xffL).toByte()
        }

        var h0 = 0x6a09e667
        var h1 = 0xbb67ae85.toInt()
        var h2 = 0x3c6ef372
        var h3 = 0xa54ff53a.toInt()
        var h4 = 0x510e527f
        var h5 = 0x9b05688c.toInt()
        var h6 = 0x1f83d9ab
        var h7 = 0x5be0cd19

        val w = IntArray(64)
        var offset = 0
        while (offset < padded.size) {
            for (i in 0 until 16) {
                val j = offset + i * 4
                w[i] = ((padded[j].toInt() and 0xff) shl 24) or
                    ((padded[j + 1].toInt() and 0xff) shl 16) or
                    ((padded[j + 2].toInt() and 0xff) shl 8) or
                    (padded[j + 3].toInt() and 0xff)
            }
            for (i in 16 until 64) {
                val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
                val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }

            var a = h0; var b = h1; var c = h2; var d = h3
            var e = h4; var f = h5; var g = h6; var h = h7
            for (i in 0 until 64) {
                val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                val ch = (e and f) xor (e.inv() and g)
                val temp1 = h + s1 + ch + SHA256_K[i] + w[i]
                val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val temp2 = s0 + maj
                h = g; g = f; f = e; e = d + temp1
                d = c; c = b; b = a; a = temp1 + temp2
            }
            h0 += a; h1 += b; h2 += c; h3 += d
            h4 += e; h5 += f; h6 += g; h7 += h
            offset += 64
        }

        val out = ByteArray(32)
        val hs = intArrayOf(h0, h1, h2, h3, h4, h5, h6, h7)
        for (i in hs.indices) {
            out[i * 4] = (hs[i] ushr 24).toByte()
            out[i * 4 + 1] = (hs[i] ushr 16).toByte()
            out[i * 4 + 2] = (hs[i] ushr 8).toByte()
            out[i * 4 + 3] = hs[i].toByte()
        }
        return out
    }

    /**
     * Verifies an RS256 (RSA PKCS#1 v1.5 + SHA-256) signature over [signingInput].
     */
    fun verify(signingInput: ByteArray, signature: ByteArray, key: RsaPublicKey): Boolean {
        val kLen = key.modulus.dropWhile { it == 0.toByte() }.size
        if (kLen < 256 || signature.size != kLen) return false
        val s = UnsignedBigInt.fromBytes(signature)
        val n = UnsignedBigInt.fromBytes(key.modulus)
        val e = UnsignedBigInt.fromBytes(key.exponent)
        if (n == UnsignedBigInt.ZERO || s >= n) return false
        // Reject degenerate/even public exponents (RSA requires odd e >= 3).
        if (e.bitLength < 2 || !e.testBit(0)) return false

        val m = s.modPow(e, n).toFixedBytes(kLen)
        val hash = sha256(signingInput)
        val tLen = SHA256_DIGEST_INFO_PREFIX.size + hash.size
        if (kLen < tLen + 11) return false

        // Expected EM = 0x00 || 0x01 || PS (0xff...) || 0x00 || DigestInfo || hash
        if (m[0] != 0x00.toByte() || m[1] != 0x01.toByte()) return false
        val psEnd = kLen - tLen - 1
        for (i in 2 until psEnd) {
            if (m[i] != 0xff.toByte()) return false
        }
        if (m[psEnd] != 0x00.toByte()) return false
        for (i in SHA256_DIGEST_INFO_PREFIX.indices) {
            if (m[psEnd + 1 + i] != SHA256_DIGEST_INFO_PREFIX[i]) return false
        }
        for (i in hash.indices) {
            if (m[psEnd + 1 + SHA256_DIGEST_INFO_PREFIX.size + i] != hash[i]) return false
        }
        return true
    }

    /**
     * Extracts the RSA public key `(n, e)` from an X.509 PEM certificate
     * (the format served by Firebase's publicKeys endpoint).
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun parseX509CertificatePem(pem: String): RsaPublicKey? {
        val b64 = pem.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("-----") }
            .joinToString("")
        val der = runCatching { Base64.decode(b64) }.getOrNull() ?: return null
        return extractRsaFromDer(der)
    }

    // rsaEncryption OID 1.2.840.113549.1.1.1 = 06 09 2a 86 48 86 f7 0d 01 01 01
    private val RSA_OID = byteArrayOf(
        0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(),
        0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01,
    )

    private fun extractRsaFromDer(der: ByteArray): RsaPublicKey? {
        var idx = -1
        outer@ for (i in 0..(der.size - RSA_OID.size)) {
            for (j in RSA_OID.indices) {
                if (der[i + j] != RSA_OID[j]) continue@outer
            }
            idx = i + RSA_OID.size
            break
        }
        if (idx < 0) return null
        // Advance past optional NULL (05 00) to BIT STRING (03)
        var p = idx
        while (p < der.size && der[p] != 0x03.toByte()) p++
        if (p >= der.size) return null
        val (_, bitStart) = readDerTlv(der, p) ?: return null
        // First byte of BIT STRING is unused-bits count (0x00)
        val seqPos = bitStart + 1
        if (seqPos >= der.size || der[seqPos] != 0x30.toByte()) return null
        val (_, seqStart) = readDerTlv(der, seqPos) ?: return null
        // First INTEGER = modulus n
        if (seqStart >= der.size || der[seqStart] != 0x02.toByte()) return null
        val (nLen, nStart) = readDerTlv(der, seqStart) ?: return null
        val nEnd = nStart + nLen
        if (nEnd >= der.size || der[nEnd] != 0x02.toByte()) return null
        val (eLen, eStart) = readDerTlv(der, nEnd) ?: return null
        if (eStart + eLen > der.size) return null
        return RsaPublicKey(
            modulus = der.copyOfRange(nStart, nEnd),
            exponent = der.copyOfRange(eStart, eStart + eLen),
        )
    }

    private fun readDerTlv(buf: ByteArray, pos: Int): Pair<Int, Int>? {
        if (pos + 2 > buf.size) return null
        val firstLen = buf[pos + 1].toInt() and 0xff
        if (firstLen < 0x80) return firstLen to (pos + 2)
        val count = firstLen and 0x7f
        if (count == 0 || count > 4 || pos + 2 + count > buf.size) return null
        var len = 0
        for (i in 0 until count) {
            len = (len shl 8) or (buf[pos + 2 + i].toInt() and 0xff)
        }
        if (len < 0) return null
        return len to (pos + 2 + count)
    }
}

/**
 * Compact unsigned big-integer (base 2^32, little-endian limbs) supporting
 * RSA modular exponentiation `base^exp mod modulus`.
 */
internal class UnsignedBigInt private constructor(private val limbs: UIntArray) : Comparable<UnsignedBigInt> {
    val bitLength: Int
        get() {
            if (limbs.isEmpty()) return 0
            val top = limbs.last()
            return (limbs.size - 1) * 32 + (32 - top.countLeadingZeroBits())
        }

    fun testBit(bit: Int): Boolean {
        val word = bit / 32
        if (word >= limbs.size) return false
        return ((limbs[word] shr (bit % 32)) and 1u) != 0u
    }

    override fun compareTo(other: UnsignedBigInt): Int {
        if (limbs.size != other.limbs.size) return limbs.size.compareTo(other.limbs.size)
        for (i in limbs.indices.reversed()) {
            if (limbs[i] != other.limbs[i]) return limbs[i].compareTo(other.limbs[i])
        }
        return 0
    }

    override fun equals(other: Any?): Boolean =
        other is UnsignedBigInt && compareTo(other) == 0

    override fun hashCode(): Int = limbs.contentHashCode()

    operator fun times(other: UnsignedBigInt): UnsignedBigInt {
        if (limbs.isEmpty() || other.limbs.isEmpty()) return ZERO
        val out = UIntArray(limbs.size + other.limbs.size)
        for (i in limbs.indices) {
            var carry = 0uL
            val a = limbs[i].toULong()
            for (j in other.limbs.indices) {
                val prod = a * other.limbs[j].toULong() + out[i + j].toULong() + carry
                out[i + j] = prod.toUInt()
                carry = prod shr 32
            }
            out[i + other.limbs.size] = (out[i + other.limbs.size].toULong() + carry).toUInt()
        }
        return normalized(out)
    }

    operator fun plus(other: UnsignedBigInt): UnsignedBigInt {
        val maxLen = maxOf(limbs.size, other.limbs.size)
        val out = UIntArray(maxLen + 1)
        var carry = 0uL
        for (i in 0 until maxLen) {
            val a = if (i < limbs.size) limbs[i].toULong() else 0uL
            val b = if (i < other.limbs.size) other.limbs[i].toULong() else 0uL
            val sum = a + b + carry
            out[i] = sum.toUInt()
            carry = sum shr 32
        }
        out[maxLen] = carry.toUInt()
        return normalized(out)
    }

    operator fun minus(other: UnsignedBigInt): UnsignedBigInt {
        val out = UIntArray(limbs.size)
        var borrow = 0L
        for (i in limbs.indices) {
            val a = limbs[i].toLong() and 0xffffffffL
            val b = if (i < other.limbs.size) (other.limbs[i].toLong() and 0xffffffffL) else 0L
            val diff = a - b - borrow
            if (diff < 0) {
                out[i] = (diff + (1L shl 32)).toUInt()
                borrow = 1L
            } else {
                out[i] = diff.toUInt()
                borrow = 0L
            }
        }
        return normalized(out)
    }

    fun shl(bits: Int): UnsignedBigInt {
        if (limbs.isEmpty() || bits <= 0) return this
        val wordShift = bits / 32
        val bitShift = bits % 32
        val out = UIntArray(limbs.size + wordShift + 1)
        if (bitShift == 0) {
            for (i in limbs.indices) out[i + wordShift] = limbs[i]
        } else {
            var carry = 0u
            for (i in limbs.indices) {
                val v = limbs[i]
                out[i + wordShift] = (v shl bitShift) or carry
                carry = v shr (32 - bitShift)
            }
            out[limbs.size + wordShift] = carry
        }
        return normalized(out)
    }

    operator fun rem(mod: UnsignedBigInt): UnsignedBigInt {
        require(mod.limbs.isNotEmpty()) { "division by zero" }
        if (this < mod) return this
        if (mod.limbs.size == 1) {
            val d = mod.limbs[0].toULong()
            var r = 0uL
            for (i in limbs.indices.reversed()) r = ((r shl 32) or limbs[i].toULong()) % d
            return normalized(uintArrayOf(r.toUInt()))
        }
        // Knuth, The Art of Computer Programming vol. 2, 4.3.1, algorithm D: one step per 32-bit word.
        // One step per bit took over 10 s for an RSA signature on Cloud Run and kept its CPU busy.
        val shift = mod.limbs.last().countLeadingZeroBits()
        val v = mod.shl(shift).limbs
        val n = v.size
        val u = shl(shift).limbs.copyOf(limbs.size + 1)
        val top = v[n - 1].toULong()
        val second = v[n - 2].toULong()
        for (j in limbs.size - n downTo 0) {
            val head = (u[j + n].toULong() shl 32) or u[j + n - 1].toULong()
            var q = head / top
            var rest = head % top
            while (q > WORD_MASK || q * second > ((rest shl 32) or u[j + n - 2].toULong())) {
                q--
                rest += top
                if (rest > WORD_MASK) break
            }
            var carry = 0uL
            var borrow = 0L
            for (i in 0 until n) {
                val product = q * v[i].toULong() + carry
                carry = product shr 32
                val diff = u[i + j].toLong() - (product and WORD_MASK).toLong() - borrow
                u[i + j] = diff.toUInt()
                borrow = if (diff < 0L) 1L else 0L
            }
            val last = u[j + n].toLong() - carry.toLong() - borrow
            u[j + n] = last.toUInt()
            if (last < 0L) {
                // q was one too large: add the divisor back.
                var c = 0uL
                for (i in 0 until n) {
                    val sum = u[i + j].toULong() + v[i].toULong() + c
                    u[i + j] = sum.toUInt()
                    c = sum shr 32
                }
                u[j + n] = (u[j + n].toULong() + c).toUInt()
            }
        }
        if (shift > 0) {
            for (i in 0 until n - 1) u[i] = (u[i] shr shift) or (u[i + 1] shl (32 - shift))
            u[n - 1] = u[n - 1] shr shift
        }
        return normalized(u.copyOf(n))
    }

    fun modPow(exp: UnsignedBigInt, mod: UnsignedBigInt): UnsignedBigInt {
        var result = ONE % mod
        var base = this % mod
        for (bit in 0 until exp.bitLength) {
            if (exp.testBit(bit)) {
                result = (result * base) % mod
            }
            base = (base * base) % mod
        }
        return result
    }

    fun toFixedBytes(length: Int): ByteArray {
        val out = ByteArray(length)
        for (i in 0 until length) {
            val limbIdx = i / 4
            val byteShift = (i % 4) * 8
            val b = if (limbIdx < limbs.size) ((limbs[limbIdx] shr byteShift) and 0xffu).toByte() else 0
            out[length - 1 - i] = b
        }
        return out
    }

    companion object {
        val ZERO = UnsignedBigInt(UIntArray(0))
        val ONE = UnsignedBigInt(uintArrayOf(1u))
        private const val WORD_MASK = 0xffffffffuL

        private fun normalized(raw: UIntArray): UnsignedBigInt {
            var n = raw.size
            while (n > 0 && raw[n - 1] == 0u) n--
            return UnsignedBigInt(if (n == raw.size) raw else raw.copyOf(n))
        }

        fun fromBytes(bytes: ByteArray): UnsignedBigInt {
            var start = 0
            while (start < bytes.size && bytes[start] == 0.toByte()) start++
            val len = bytes.size - start
            if (len == 0) return ZERO
            val limbCount = (len + 3) / 4
            val limbs = UIntArray(limbCount)
            for (i in 0 until len) {
                val b = (bytes[bytes.size - 1 - i].toInt() and 0xff).toUInt()
                limbs[i / 4] = limbs[i / 4] or (b shl ((i % 4) * 8))
            }
            return normalized(limbs)
        }
    }
}
