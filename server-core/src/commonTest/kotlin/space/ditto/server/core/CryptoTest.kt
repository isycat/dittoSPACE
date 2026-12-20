package space.ditto.server.core

import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.UnsignedBigInt
import kotlin.test.Test
import kotlin.test.assertEquals

class CryptoTest {
    @Test
    fun sha256MatchesStandardTestVector() {
        val hash = Rs256Verifier.sha256("abc".encodeToByteArray())
        val hex = hash.joinToString("") { b ->
            val v = b.toInt() and 0xff
            val hi = "0123456789abcdef"[v ushr 4]
            val lo = "0123456789abcdef"[v and 0x0f]
            "$hi$lo"
        }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex)
    }

    @Test
    fun unsignedBigIntModPowWorksForRsa() {
        // 4^13 mod 497 = 445
        val base = UnsignedBigInt.fromBytes(byteArrayOf(4))
        val exp = UnsignedBigInt.fromBytes(byteArrayOf(13))
        val mod = UnsignedBigInt.fromBytes(byteArrayOf(0x01, 0xf1.toByte())) // 497
        val res = base.modPow(exp, mod).toFixedBytes(2)
        val value = ((res[0].toInt() and 0xff) shl 8) or (res[1].toInt() and 0xff)
        assertEquals(445, value)
    }
}
