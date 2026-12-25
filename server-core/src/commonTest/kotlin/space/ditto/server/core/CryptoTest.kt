package space.ditto.server.core

import space.ditto.server.core.auth.Es256Verifier
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.UnsignedBigInt
import space.ditto.server.core.git.GitHubAppTokenProvider
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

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

    /** Signing in as the GitHub App took over 10 s of CPU on Cloud Run, so commits failed and other requests were refused. */
    @Test
    fun rs256SignsLikeOpensslAndQuickly() {
        // Made for this test, used nowhere else.
        val pem = """
            -----BEGIN RSA PRIVATE KEY-----
            MIIEogIBAAKCAQEAwZwoDHZM9wDbVZK0M77rG0jJbtq4WEV2HMZVzLmNtCAFIuxK
            Em4wH3SswoFTKWxAwVxeQYVKKhkee1xXaQlKqMHb9qbxWRTy/ioCm4LwWcJkmPYk
            wei68yMAMzgQiAsIsFqLnaZHB7SUyqrgnSKFUhy634fEeijbRioZ9Q7v4m9BTj/9
            N65KgzyfwfYqoXeulEkTU79GfldYY9DHUEhXz6/7HL9QHNX19QnWxLJ4bkTlepvY
            uF6Y0/vCgm7404QAGHzA3KUEizbEFpG8LxhJ6bAqhc2VccGAwFYjLEq6aFCyMEpj
            UW5oefvLVcVSSM3VWJRg2VhBflnh/4mVUR01HQIDAQABAoIBABq2o5X4mqz4CstX
            VxLOtFzK4bQwbIANcXsN6Je7QHCKfHrxlFTPrEciz5V0x5cvDw4+4uhybiW52olV
            19+vvwPi36k8Jo/OgqqL/Fkdq3EPD9dFGxRAOs9CVIw8n5dNwnCmxZ3GbAWFpoQC
            KMS1lySZvzUJZBQg4ARh2bwEyBd7WY1sK+JgzEbaSdod0ZuW6dorug5YEl6YK5o6
            qRY5WaipNqf7vzrrS2e/z9Y+UdPpxs1wApycAMw8i6EFduYWw10bAUFZZ/cHyweQ
            KgKDpN6wRCgfdIrXIQ0ukroThYco5sMtSg+E2M4OlOtxLesTXp1BVQKCzhgMxjGE
            hQaG7VcCgYEA9jn1LogGj2lYY6cRXek2R8X16zrMxv0oFzDixmQR/Vp9IwutRJxQ
            G0pUKWbGGBBCMSELR/57EtlfoUAvCltu4Rzbbfln2Y8kl5ctzVLtzzx/gvly1vHC
            QVd1TiF0r9D5KGqmetOW4HFyYvDL360kbdsabp7B/QefB4gTDIqRL38CgYEAyUuI
            yPrqB7+M0c0FKqvs8Cc35q72Wz99BM0A5/+UItOs2rjp3a0ncVl+f0Lh1CMxKAWD
            7/XKg3A3miwQy98viUslB4OvgZMsHnIFrzn/YR3c7gfxIE4msAkDtrBgTuK/6HDj
            +5tUh0HtBRRikcj+RkcxJtlNZIBjOYahrbvjqWMCgYAx72Ec9bM25GtrkldAT2qV
            tb0A3qTm+jJmOaDUETlgwzg7okOadYT9c96Lou8rtChoZEYwbJizIuh1AFpJ5G8h
            MkQCEqGQCqqmH5/HUzktXRyTCFnU46S8sar1lG1gtqXBH5fxsvWXQQqsrB78ltWb
            feLnakT3NtN2qI8MbRGyqwKBgFlsPtXZ8cGDbNF/HL56JgYBximqrDKZH7bUQ4TM
            20gldPKtluctlwoZ0cJDOgN9psa6vIQLUu3VGj5ZORT4jyuUwFx4Oa18besQiEnx
            n+vK0mzEBnBth25IcufjrsUcolhmXkFWHdUAioTpK2jMO3mJAuLZQjJVfr79ejGt
            +FM1AoGAd6DpxmtHa82vl5+lb2dYmap9SQj73jxourvHNH/Sz37NIsl+7tWlMFWj
            CTCW8PXdWU76X8m/fX+0LWCHg1DxCZlPyJvDJVeQro3hOxQVTdYBD8bPKc/qVHwE
            1NmLlimzjQ6qsM3nrJBK80n1qzvxyao8bTFUzRKxfQBy8IuP8YI=
            -----END RSA PRIVATE KEY-----
        """.trimIndent()
        val key = assertNotNull(GitHubAppTokenProvider.parseRsaPrivateKeyPem(pem))
        val started = TimeSource.Monotonic.markNow()
        val jwt = GitHubAppTokenProvider.createAppJwt(42L, key, nowSec = 1_750_000_000L)
        val took = started.elapsedNow()
        assertEquals("ii2Y8yIm-mC64_VzyTPb7WcCViUbU3jNQn6kDchAVrQdmCNIAKhRDsUUE5olqU6e0_nP7miFfF7iHaLc9FVbVjnWj61vSV8TXBtigCSQSXX0ITqK8HtxayPT9jdousvPBHi_mhXr6cGoOeeF9VW5HiD6jrKTci_0cJT6JmwZSUx_A5RQrdjxkiDR2ZC4iVRqStxk1MAeHG1ipHYzdHGEEnZvxsOkd-QUsys0GXx_U-_eiulWC1MKnG6p95Slh_1cJo1wD9uCWhFaF-B0LzAryv513uEvBCF0PgZgRyyPR6GF3eoDVWlbUpuU5ac9LODxV2IXgBGc9F6rK6zkfj564g", jwt.substringAfterLast('.'))
        assertTrue(took < 10.seconds, "signing took $took")
    }

    @Test
    fun remainderIsExactForNumbersOfAnySize() {
        val random = Random(7)
        // Words of only ones or zeros reach the rare steps of long division.
        fun number(bytes: Int) = ByteArray(bytes).also { out ->
            for (word in 0 until bytes step 4) {
                val kind = random.nextInt(4)
                for (i in word until minOf(word + 4, bytes)) {
                    out[i] = when (kind) {
                        0 -> 0
                        1 -> 0xff.toByte()
                        else -> random.nextInt(256).toByte()
                    }
                }
            }
        }
        repeat(20_000) {
            val divisor = UnsignedBigInt.fromBytes(number(random.nextInt(1, 40)))
            val any = UnsignedBigInt.fromBytes(number(random.nextInt(0, 40)))
            if (divisor == UnsignedBigInt.ZERO) return@repeat
            val rest = any % divisor
            assertTrue(rest < divisor)
            val factor = UnsignedBigInt.fromBytes(number(random.nextInt(0, 40)))
            assertEquals(rest, (divisor * factor + rest) % divisor)
        }
    }

    /** The public example of RFC 6979, appendix A.2.5: P-256 with SHA-256, message "sample". */
    @Test
    fun es256AcceptsTheRfc6979SignatureAndNothingElse() {
        val key = Es256Verifier.P256PublicKey(
            "60FED4BA255A9D31C961EB74C6356D68C049B8923B61FA6CE669622E60F29FB6".hexToByteArray(),
            "7903FE1008B8BC99A41AE9E95628BC64F2F1B20C2D7E9F5177A3C294D4462299".hexToByteArray(),
        )
        val signature = (
            "EFD48B2AACB6A8FD1140DD9CD45E81D69D2C877B56AAF991C34D0EA84EAF3716" +
                "F7CB1C942D657C41D436C7A1B6E29F65F3E900DBB9AFF4064DC4AB2F843ACDA8"
            ).hexToByteArray()
        val message = "sample".encodeToByteArray()
        assertTrue(Es256Verifier.verify(message, signature, key))

        assertFalse(Es256Verifier.verify("Sample".encodeToByteArray(), signature, key))
        val tampered = signature.copyOf().also { it[63] = (it[63] + 1).toByte() }
        assertFalse(Es256Verifier.verify(message, tampered, key))
        assertFalse(Es256Verifier.verify(message, ByteArray(64), key))
        assertFalse(Es256Verifier.verify(message, signature, Es256Verifier.P256PublicKey(ByteArray(32), ByteArray(32))))
    }
}
