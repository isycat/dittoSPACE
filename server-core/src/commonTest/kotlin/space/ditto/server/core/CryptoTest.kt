package space.ditto.server.core

import space.ditto.server.core.auth.Es256Verifier
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.UnsignedBigInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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

    @Test
    fun es256VerifiesRealP256JwtAndRejectsExpiredOrTampered() {
        val pem = """
            -----BEGIN PRIVATE KEY-----
            MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgfVgBcoN1PAMdy16J
            wfPYFuPE6wgGMP4rPaRYioDV5xihRANCAATTpE7+QB749CpyVW4PbCWnn6QwHvfZ
            L8DDoSn9m8ycL2AGARWyxWfdltRy7eNZNcAIqEbmVn4mBr5CEvpb8NzB
            -----END PRIVATE KEY-----
        """.trimIndent()
        val validJwt = "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJhbnRpZ3Jhdml0eSIsImdpZCI6ImdfMTIzIiwiaXNzIjoiaHR0cHM6Ly9kaXR0b3NwYWNlLmlzeS5jYXQiLCJhdWQiOlsiaHR0cHM6Ly9kaXR0b3NwYWNlLmlzeS5jYXQvbWNwIl0sImV4cCI6NDEwMjQ0NDgwMH0.Za09hX0weOjvECjiDhYCeK2-Oxv6J3otOdM0hDdlGpq7GzcaDKuJqi2nxOLZkLaqZ59PlDMGj7_-AHHJ3Rp1MA"
        val expiredJwt = "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJhbnRpZ3Jhdml0eSIsImdpZCI6ImdfMTIzIiwiaXNzIjoiaHR0cHM6Ly9kaXR0b3NwYWNlLmlzeS5jYXQiLCJleHAiOjEwMDAwMDAwMDB9.2uRaXOvgAJE8sU42Zt9Ke5nrIOUgWUom8l0v_hi7EHr-3Mq1Gc06On58OzC_oW2L6jSdIV60YwE8ukGWFx-WwA"

        val pubKey = Es256Verifier.parseKeyPem(pem)
        assertNotNull(pubKey)

        // Valid JWT succeeds
        val claims = Es256Verifier.verifyJwt(validJwt, pubKey, nowEpochSeconds = 1_750_000_000L)
        assertNotNull(claims)
        assertEquals("antigravity", claims.sub)
        assertEquals("g_123", claims.gid)
        assertEquals("https://dittospace.isy.cat", claims.iss)

        // Expired JWT rejected
        assertNull(Es256Verifier.verifyJwt(expiredJwt, pubKey, nowEpochSeconds = 1_750_000_000L))

        // Tampered payload rejected
        val parts = validJwt.split('.')
        val tamperedPayload = parts[1].dropLast(1) + if (parts[1].endsWith('A')) 'B' else 'A'
        assertNull(Es256Verifier.verifyJwt("${parts[0]}.$tamperedPayload.${parts[2]}", pubKey, nowEpochSeconds = 1_750_000_000L))

        // Tampered signature rejected
        val tamperedSig = parts[2].dropLast(1) + if (parts[2].endsWith('A')) 'B' else 'A'
        assertNull(Es256Verifier.verifyJwt("${parts[0]}.${parts[1]}.$tamperedSig", pubKey, nowEpochSeconds = 1_750_000_000L))
    }
}
