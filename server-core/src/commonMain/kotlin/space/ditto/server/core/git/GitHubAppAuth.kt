package space.ditto.server.core.git

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SingleFlight
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.UnsignedBigInt
import space.ditto.server.core.currentEpochMillis
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Serializable
private data class InstallationTokenResponse(
    val token: String = "",
    @SerialName("expires_at") val expiresAt: String = "",
)

/** The App exists, but is not installed on [repo], or the repo does not exist. */
class GitHubAppNotInstalled(repo: String) : IllegalStateException("the GitHub App is not installed on $repo")

data class RsaPrivateKey(
    val modulus: ByteArray,
    val publicExponent: ByteArray,
    val privateExponent: ByteArray,
)

/**
 * Pure Kotlin/Native GitHub App authenticator:
 * signs short-lived RS256 App JWTs using the Data GitHub App's RSA private key
 * (`data_app_id` + `data_app_key_pem` from `DS_SECRETS_FILE`) and exchanges them
 * for cached repository installation access tokens.
 */
@OptIn(ExperimentalEncodingApi::class)
class GitHubAppTokenProvider(
    private val http: HttpClient,
    private val appId: Long,
    private val privateKeyPem: String,
    private val owner: String,
    private val repo: String,
    private val apiBase: String = "https://api.github.com",
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private class Token(val value: String, val expiresAtMillis: Long)

    private val refresh = SingleFlight()
    private val key: RsaPrivateKey = parseRsaPrivateKeyPem(privateKeyPem)
        ?: error("Invalid RSA private key PEM for GitHub App $appId")

    @Volatile
    private var installationId: Long = 0L

    @Volatile
    private var cached: Token? = null

    suspend fun accessToken(): String {
        cached?.let { if (nowMillis() < it.expiresAtMillis - 120_000L) return it.value }
        val result = refresh.run { fetch() }
        // A token in its last two minutes still works, so a slow refresh does not fail the call.
        cached?.let { if (nowMillis() < it.expiresAtMillis - 5_000L) return it.value }
        throw result?.exceptionOrNull() ?: IllegalStateException("GitHub App token exchange timed out")
    }

    private suspend fun fetch() {
        val now = nowMillis()
        val jwt = createAppJwt(appId, key, now / 1000L)
        if (installationId == 0L) {
            val instResp = http.get("${apiBase.trimEnd('/')}/repos/$owner/$repo/installation") {
                header(HttpHeaders.Authorization, "Bearer $jwt")
                header(HttpHeaders.Accept, "application/vnd.github+json")
                header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
            }
            if (instResp.status == HttpStatusCode.NotFound) throw GitHubAppNotInstalled("$owner/$repo")
            if (instResp.status != HttpStatusCode.OK) {
                error("GitHub App installation lookup failed: HTTP ${instResp.status.value}: ${instResp.bodyAsText().take(200)}")
            }
            installationId = CoreJson.parseToJsonElement(instResp.bodyAsText()).jsonObject["id"]?.jsonPrimitive?.longOrNull
                ?: error("GitHub App installation response missing id")
        }
        val tokResp = http.post("${apiBase.trimEnd('/')}/app/installations/$installationId/access_tokens") {
            header(HttpHeaders.Authorization, "Bearer $jwt")
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
        }
        if (tokResp.status != HttpStatusCode.Created && tokResp.status != HttpStatusCode.OK) {
            error("GitHub App token exchange failed: HTTP ${tokResp.status.value}: ${tokResp.bodyAsText().take(200)}")
        }
        val parsed = CoreJson.decodeFromString<InstallationTokenResponse>(tokResp.bodyAsText())
        if (parsed.token.isBlank()) error("GitHub App token response missing token")
        // GitHub installation tokens live 60 minutes; cache for 50 minutes.
        cached = Token(parsed.token, now + 50L * 60L * 1000L)
    }

    companion object {
        private val SHA256_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, 0x86.toByte(), 0x48, 0x01,
            0x65, 0x03, 0x04, 0x02, 0x01, 0x05, 0x00, 0x04, 0x20,
        )

        fun createAppJwt(appId: Long, key: RsaPrivateKey, nowSec: Long): String {
            val header = """{"alg":"RS256","typ":"JWT"}"""
            val payload = """{"iat":${nowSec - 60},"exp":${nowSec + 540},"iss":"$appId"}"""
            val h64 = base64UrlNoPad(header.encodeToByteArray())
            val p64 = base64UrlNoPad(payload.encodeToByteArray())
            val signingInput = "$h64.$p64".encodeToByteArray()
            val sig = signRs256(signingInput, key)
            return "$h64.$p64.${base64UrlNoPad(sig)}"
        }

        fun signRs256(signingInput: ByteArray, key: RsaPrivateKey): ByteArray {
            val kLen = key.modulus.dropWhile { it == 0.toByte() }.size
            val hash = Rs256Verifier.sha256(signingInput)
            val tLen = SHA256_DIGEST_INFO_PREFIX.size + hash.size
            require(kLen >= tLen + 11) { "RSA modulus too small for RS256" }
            val em = ByteArray(kLen)
            em[0] = 0x00
            em[1] = 0x01
            val psEnd = kLen - tLen - 1
            for (i in 2 until psEnd) em[i] = 0xff.toByte()
            em[psEnd] = 0x00
            SHA256_DIGEST_INFO_PREFIX.copyInto(em, destinationOffset = psEnd + 1)
            hash.copyInto(em, destinationOffset = psEnd + 1 + SHA256_DIGEST_INFO_PREFIX.size)

            val m = UnsignedBigInt.fromBytes(em)
            val d = UnsignedBigInt.fromBytes(key.privateExponent)
            val n = UnsignedBigInt.fromBytes(key.modulus)
            return m.modPow(d, n).toFixedBytes(kLen)
        }

        /**
         * Parses a PKCS#1 (`BEGIN RSA PRIVATE KEY`) or PKCS#8 (`BEGIN PRIVATE KEY`) PEM.
         */
        fun parseRsaPrivateKeyPem(pem: String): RsaPrivateKey? {
            val b64 = pem.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("-----") }
                .joinToString("")
            val der = runCatching { Base64.decode(b64) }.getOrNull() ?: return null
            // PKCS#1 starts with SEQUENCE { INTEGER(0), INTEGER(n), INTEGER(e), INTEGER(d), ... }
            parsePkcs1Sequence(der)?.let { return it }
            // PKCS#8 wraps PKCS#1 inside an OCTET STRING (tag 0x04)
            var p = 0
            while (p < der.size) {
                if (der[p] == 0x04.toByte()) {
                    val tlv = readTlv(der, p)
                    if (tlv != null && tlv.second + tlv.first <= der.size) {
                        val inner = der.copyOfRange(tlv.second, tlv.second + tlv.first)
                        parsePkcs1Sequence(inner)?.let { return it }
                    }
                }
                p++
            }
            return null
        }

        private fun parsePkcs1Sequence(der: ByteArray): RsaPrivateKey? {
            if (der.isEmpty() || der[0] != 0x30.toByte()) return null
            val (_, seqStart) = readTlv(der, 0) ?: return null
            // version INTEGER
            if (seqStart >= der.size || der[seqStart] != 0x02.toByte()) return null
            val (vLen, vStart) = readTlv(der, seqStart) ?: return null
            var pos = vStart + vLen
            // modulus n INTEGER
            if (pos >= der.size || der[pos] != 0x02.toByte()) return null
            val (nLen, nStart) = readTlv(der, pos) ?: return null
            val n = der.copyOfRange(nStart, nStart + nLen)
            pos = nStart + nLen
            // publicExponent e INTEGER
            if (pos >= der.size || der[pos] != 0x02.toByte()) return null
            val (eLen, eStart) = readTlv(der, pos) ?: return null
            val e = der.copyOfRange(eStart, eStart + eLen)
            pos = eStart + eLen
            // privateExponent d INTEGER
            if (pos >= der.size || der[pos] != 0x02.toByte()) return null
            val (dLen, dStart) = readTlv(der, pos) ?: return null
            if (dStart + dLen > der.size) return null
            val d = der.copyOfRange(dStart, dStart + dLen)
            return RsaPrivateKey(modulus = n, publicExponent = e, privateExponent = d)
        }

        private fun readTlv(buf: ByteArray, pos: Int): Pair<Int, Int>? {
            if (pos + 2 > buf.size) return null
            val first = buf[pos + 1].toInt() and 0xff
            if (first < 0x80) return first to (pos + 2)
            val count = first and 0x7f
            if (count == 0 || count > 4 || pos + 2 + count > buf.size) return null
            var len = 0
            for (i in 0 until count) len = (len shl 8) or (buf[pos + 2 + i].toInt() and 0xff)
            return len to (pos + 2 + count)
        }

        private fun base64UrlNoPad(bytes: ByteArray): String =
            Base64.UrlSafe.encode(bytes).trimEnd('=')
    }
}
