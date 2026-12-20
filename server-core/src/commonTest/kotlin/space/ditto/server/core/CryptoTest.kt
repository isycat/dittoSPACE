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
        // Made for this test, used nowhere else.
        val pem = """
            -----BEGIN PRIVATE KEY-----
            MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgKk6qNS+RwtkGqWpB
            0brfuvbjBmb8tlErf57DdxNewmyhRANCAASu1VGZvW+XxJGHZ/8Isd4+LJ5r0hFL
            aZpGa2NWAVChroBtvfCTM7sUeEYiCs6XHeltgybDFzleaP8huUhy3mn9
            -----END PRIVATE KEY-----
        """.trimIndent()
        val validJwt = "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJhbnRpZ3Jhdml0eSIsImdpZCI6ImdfMTIzIiwiaXNzIjoiaHR0cHM6Ly9kaXR0b3NwYWNlLmV4YW1wbGUuY29tIiwiYXVkIjpbImh0dHBzOi8vZGl0dG9zcGFjZS5leGFtcGxlLmNvbS9tY3AiXSwiZXhwIjo0MTAyNDQ0ODAwfQ.y7KKmxQ0K3z5yUw9nq5LLjyzqv0UpV4VuJHuOHcO6aFxBpMLNm41qVRSzxggIiN-42t07SLmw9f9aRoEQ5rBsQ"
        val expiredJwt = "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJhbnRpZ3Jhdml0eSIsImdpZCI6ImdfMTIzIiwiaXNzIjoiaHR0cHM6Ly9kaXR0b3NwYWNlLmV4YW1wbGUuY29tIiwiZXhwIjoxMDAwMDAwMDAwfQ.vJH0ZjC0nScSsmgpe3c3IEVuVRSmOPILkKL9XDOttZ3u4huzZG1QeCzb1EBWvZRNIz1zqL1DfXyq45D5v2FwEw"

        val pubKey = Es256Verifier.parseKeyPem(pem)
        assertNotNull(pubKey)

        // Valid JWT succeeds
        val claims = Es256Verifier.verifyJwt(validJwt, pubKey, nowEpochSeconds = 1_750_000_000L)
        assertNotNull(claims)
        assertEquals("antigravity", claims.sub)
        assertEquals("g_123", claims.gid)
        assertEquals("https://dittospace.example.com", claims.iss)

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
