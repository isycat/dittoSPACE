package space.ditto.server.core.auth

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import space.ditto.server.core.CoreJson
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Pure Kotlin/Native NIST P-256 (secp256r1) ECDSA + ES256 JWT verifier.
 * Zero external C/OpenSSL dependencies; runs identically on linuxX64 and mingwX64.
 */
@OptIn(ExperimentalEncodingApi::class)
object Es256Verifier {
    data class P256PublicKey(val x: ByteArray, val y: ByteArray)

    data class Es256JwtClaims(
        val sub: String,
        val gid: String = "",
        val iss: String = "",
        val exp: Long = 0L,
    )

    // NIST P-256 / secp256r1 domain parameters
    private val P = fromHex("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF")
    private val B = fromHex("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B")
    private val N = fromHex("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551")
    private val GX = fromHex("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296")
    private val GY = fromHex("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5")

    private val TWO = UnsignedBigInt.fromBytes(byteArrayOf(2))
    private val THREE = UnsignedBigInt.fromBytes(byteArrayOf(3))
    private val FOUR = UnsignedBigInt.fromBytes(byteArrayOf(4))
    private val EIGHT = UnsignedBigInt.fromBytes(byteArrayOf(8))

    private val P_MINUS_2 = P - TWO
    private val N_MINUS_2 = N - TWO

    // Jacobian projective point (X, Y, Z); infinity is represented by Z == ZERO.
    private data class JPoint(val x: UnsignedBigInt, val y: UnsignedBigInt, val z: UnsignedBigInt) {
        val isInfinity: Boolean get() = z == UnsignedBigInt.ZERO
    }

    private val INFINITY = JPoint(UnsignedBigInt.ZERO, UnsignedBigInt.ZERO, UnsignedBigInt.ZERO)
    private val G = JPoint(GX, GY, UnsignedBigInt.ONE)

    private fun modAdd(a: UnsignedBigInt, b: UnsignedBigInt, m: UnsignedBigInt): UnsignedBigInt =
        (a + b) % m

    private fun modSub(a: UnsignedBigInt, b: UnsignedBigInt, m: UnsignedBigInt): UnsignedBigInt {
        val aa = if (a >= m) a % m else a
        val bb = if (b >= m) b % m else b
        return if (aa >= bb) aa - bb else (aa + m) - bb
    }

    private fun modMul(a: UnsignedBigInt, b: UnsignedBigInt, m: UnsignedBigInt): UnsignedBigInt =
        (a * b) % m

    private fun modInvP(a: UnsignedBigInt): UnsignedBigInt = a.modPow(P_MINUS_2, P)
    private fun modInvN(a: UnsignedBigInt): UnsignedBigInt = a.modPow(N_MINUS_2, N)

    private fun isOnCurve(x: UnsignedBigInt, y: UnsignedBigInt): Boolean {
        if (x >= P || y >= P) return false
        // y^2 == x^3 - 3x + b (mod p)
        val lhs = modMul(y, y, P)
        val x2 = modMul(x, x, P)
        val x3 = modMul(x2, x, P)
        val threeX = modMul(THREE, x, P)
        val rhs = modAdd(modSub(x3, threeX, P), B, P)
        return lhs == rhs
    }

    private fun pointDouble(p: JPoint): JPoint {
        if (p.isInfinity || p.y == UnsignedBigInt.ZERO) return INFINITY
        val delta = modMul(p.z, p.z, P)
        val gamma = modMul(p.y, p.y, P)
        val beta = modMul(p.x, gamma, P)
        // alpha = 3 * (X - delta) * (X + delta) mod P (for a = -3)
        val alpha = modMul(THREE, modMul(modSub(p.x, delta, P), modAdd(p.x, delta, P), P), P)
        val x3 = modSub(modMul(alpha, alpha, P), modMul(EIGHT, beta, P), P)
        val yPlusZ = modAdd(p.y, p.z, P)
        val z3 = modSub(modSub(modMul(yPlusZ, yPlusZ, P), gamma, P), delta, P)
        val fourBeta = modMul(FOUR, beta, P)
        val gammaSq = modMul(gamma, gamma, P)
        val y3 = modSub(modMul(alpha, modSub(fourBeta, x3, P), P), modMul(EIGHT, gammaSq, P), P)
        return JPoint(x3, y3, z3)
    }

    private fun pointAdd(p1: JPoint, p2: JPoint): JPoint {
        if (p1.isInfinity) return p2
        if (p2.isInfinity) return p1
        val z1z1 = modMul(p1.z, p1.z, P)
        val z2z2 = modMul(p2.z, p2.z, P)
        val u1 = modMul(p1.x, z2z2, P)
        val u2 = modMul(p2.x, z1z1, P)
        val s1 = modMul(p1.y, modMul(p2.z, z2z2, P), P)
        val s2 = modMul(p2.y, modMul(p1.z, z1z1, P), P)
        if (u1 == u2) {
            return if (s1 == s2) pointDouble(p1) else INFINITY
        }
        val h = modSub(u2, u1, P)
        val r = modSub(s2, s1, P)
        val hh = modMul(h, h, P)
        val hhh = modMul(h, hh, P)
        val u1hh = modMul(u1, hh, P)
        val x3 = modSub(modSub(modMul(r, r, P), hhh, P), modAdd(u1hh, u1hh, P), P)
        val y3 = modSub(modMul(r, modSub(u1hh, x3, P), P), modMul(s1, hhh, P), P)
        val z3 = modMul(h, modMul(p1.z, p2.z, P), P)
        return JPoint(x3, y3, z3)
    }

    private fun scalarMul(k: UnsignedBigInt, base: JPoint): JPoint {
        if (k == UnsignedBigInt.ZERO || base.isInfinity) return INFINITY
        var acc = INFINITY
        for (bit in (k.bitLength - 1) downTo 0) {
            acc = pointDouble(acc)
            if (k.testBit(bit)) {
                acc = pointAdd(acc, base)
            }
        }
        return acc
    }

    private fun toAffine(p: JPoint): Pair<UnsignedBigInt, UnsignedBigInt>? {
        if (p.isInfinity) return null
        val zInv = modInvP(p.z)
        val zInv2 = modMul(zInv, zInv, P)
        val zInv3 = modMul(zInv2, zInv, P)
        val x = modMul(p.x, zInv2, P)
        val y = modMul(p.y, zInv3, P)
        return x to y
    }

    /**
     * Derives the P-256 public key `(x, y)` from a 32-byte private scalar `d`.
     */
    fun publicKeyFromPrivateScalar(dBytes: ByteArray): P256PublicKey? {
        val d = UnsignedBigInt.fromBytes(dBytes)
        if (d == UnsignedBigInt.ZERO || d >= N) return null
        val (x, y) = toAffine(scalarMul(d, G)) ?: return null
        return P256PublicKey(x.toFixedBytes(32), y.toFixedBytes(32))
    }

    /**
     * Extracts the P-256 public key from a PKCS#8 private key PEM (`BEGIN PRIVATE KEY`),
     * SEC1 EC private key PEM (`BEGIN EC PRIVATE KEY`), or SPKI public key PEM (`BEGIN PUBLIC KEY`).
     */
    fun parseKeyPem(pem: String): P256PublicKey? {
        val b64 = pem.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("-----") }
            .joinToString("")
        if (b64.isEmpty()) return null
        val der = runCatching { Base64.decode(b64) }.getOrNull() ?: return null

        // 1. Fast path: look for an uncompressed P-256 point BIT STRING: 03 42 00 04 <x:32> <y:32>
        for (i in 0..(der.size - 68)) {
            if (der[i] == 0x03.toByte() &&
                der[i + 1] == 0x42.toByte() &&
                der[i + 2] == 0x00.toByte() &&
                der[i + 3] == 0x04.toByte()
            ) {
                val xBytes = der.copyOfRange(i + 4, i + 36)
                val yBytes = der.copyOfRange(i + 36, i + 68)
                val x = UnsignedBigInt.fromBytes(xBytes)
                val y = UnsignedBigInt.fromBytes(yBytes)
                if (isOnCurve(x, y)) {
                    return P256PublicKey(xBytes, yBytes)
                }
            }
        }

        // 2. Fallback: extract RFC 5915 ECPrivateKey privateKey scalar d (INTEGER 1, OCTET STRING 32 bytes)
        // Pattern inside ECPrivateKey SEQUENCE: 02 01 01 04 20 <d:32>
        for (i in 0..(der.size - 37)) {
            if (der[i] == 0x02.toByte() &&
                der[i + 1] == 0x01.toByte() &&
                der[i + 2] == 0x01.toByte() &&
                der[i + 3] == 0x04.toByte() &&
                der[i + 4] == 0x20.toByte()
            ) {
                val dBytes = der.copyOfRange(i + 5, i + 37)
                publicKeyFromPrivateScalar(dBytes)?.let { return it }
            }
        }

        return null
    }

    /**
     * Verifies a raw 64-byte JWS ES256 signature (`r[32] || s[32]`) over [signingInput].
     */
    fun verify(signingInput: ByteArray, rawSignature64: ByteArray, key: P256PublicKey): Boolean {
        if (rawSignature64.size != 64 || key.x.size != 32 || key.y.size != 32) return false
        val qx = UnsignedBigInt.fromBytes(key.x)
        val qy = UnsignedBigInt.fromBytes(key.y)
        if (!isOnCurve(qx, qy)) return false

        val r = UnsignedBigInt.fromBytes(rawSignature64.copyOfRange(0, 32))
        val s = UnsignedBigInt.fromBytes(rawSignature64.copyOfRange(32, 64))
        if (r == UnsignedBigInt.ZERO || r >= N || s == UnsignedBigInt.ZERO || s >= N) return false

        val z = UnsignedBigInt.fromBytes(Rs256Verifier.sha256(signingInput))
        val w = modInvN(s)
        val u1 = modMul(z, w, N)
        val u2 = modMul(r, w, N)

        val q = JPoint(qx, qy, UnsignedBigInt.ONE)
        val sum = pointAdd(scalarMul(u1, G), scalarMul(u2, q))
        val (px, _) = toAffine(sum) ?: return false
        return (px % N) == r
    }

    /**
     * Verifies an ES256 JWT (`header.payload.signature`), checking algorithm, signature,
     * `exp` (required), optional `nbf`, and non-blank `sub`.
     */
    fun verifyJwt(token: String, key: P256PublicKey, nowEpochSeconds: Long): Es256JwtClaims? {
        if (token.length > 16_384) return null
        val parts = token.split('.')
        if (parts.size != 3) return null

        val headerBytes = decodeBase64Url(parts[0]) ?: return null
        val headerObj = runCatching {
            CoreJson.parseToJsonElement(headerBytes.decodeToString()).jsonObject
        }.getOrNull() ?: return null
        if ((headerObj["alg"] as? JsonPrimitive)?.contentOrNull != "ES256") return null

        val sigBytes = decodeBase64Url(parts[2]) ?: return null
        if (sigBytes.size != 64) return null
        val signingInput = "${parts[0]}.${parts[1]}".encodeToByteArray()
        if (!verify(signingInput, sigBytes, key)) return null

        val payloadBytes = decodeBase64Url(parts[1]) ?: return null
        val payloadObj = runCatching {
            CoreJson.parseToJsonElement(payloadBytes.decodeToString()).jsonObject
        }.getOrNull() ?: return null

        val exp = (payloadObj["exp"] as? JsonPrimitive)?.longOrNull ?: return null
        if (nowEpochSeconds >= exp) return null
        val nbfEl = payloadObj["nbf"]
        if (nbfEl != null) {
            val nbf = (nbfEl as? JsonPrimitive)?.longOrNull ?: return null
            if (nowEpochSeconds < nbf) return null
        }

        val sub = (payloadObj["sub"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (sub.isEmpty()) return null

        return Es256JwtClaims(
            sub = sub,
            gid = (payloadObj["gid"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            iss = (payloadObj["iss"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            exp = exp,
        )
    }

    private fun decodeBase64Url(s: String): ByteArray? {
        val pad = (4 - (s.length % 4)) % 4
        val padded = if (pad == 0) s else s + "=".repeat(pad)
        return runCatching { Base64.UrlSafe.decode(padded) }.getOrNull()
    }

    private fun fromHex(hex: String): UnsignedBigInt {
        val clean = hex.trim()
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return UnsignedBigInt.fromBytes(out)
    }
}
