package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.gcp.FirestoreClient
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Serializable
private data class CompanionJwtHeader(
    val alg: String = "",
    val kid: String = "",
)

@Serializable
private data class CompanionIdTokenClaims(
    val aud: String = "",
    val iss: String = "",
    val sub: String = "",
    val exp: Long = 0L,
    val iat: Long = 0L,
    val companion: Boolean = false,
    val device: String = "",
)

/**
 * Verifies Firebase ID tokens sent by the paired desktop companion (`Authorization: Bearer <id_token>`).
 * Checks RS256 signature against Google's securetoken X.509 certificates, verifies `companion == true`
 * and `sub == "companion:<device>"`, and confirms the device is active (not revoked) in Firestore `devices/{device}`.
 */
@OptIn(ExperimentalEncodingApi::class)
class CompanionIdTokenAuthenticator(
    private val http: HttpClient,
    private val projectId: String,
    private val firestore: FirestoreClient? = null,
    private val keysUrl: String = DEFAULT_ID_TOKEN_KEYS_URL,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) : CompanionAuthenticator {
    private val keysMutex = Mutex()
    private var keys: Map<String, Rs256Verifier.RsaPublicKey> = emptyMap()
    private var keysExpiresAtMillis: Long = 0L
    private var lastKeyRefreshMillis: Long = 0L

    private val deviceMutex = Mutex()
    private val deviceActiveCache = mutableMapOf<String, Pair<Boolean, Long>>()

    override suspend fun authenticate(bearerToken: String): String? {
        if (projectId.isBlank() || bearerToken.length > 16_384) return null
        val parts = bearerToken.split('.')
        if (parts.size != 3) return null
        val headerBytes = decodeBase64Url(parts[0]) ?: return null
        val payloadBytes = decodeBase64Url(parts[1]) ?: return null
        val sigBytes = decodeBase64Url(parts[2]) ?: return null

        val header = runCatching { CoreJson.decodeFromString<CompanionJwtHeader>(headerBytes.decodeToString()) }
            .getOrNull() ?: return null
        if (header.alg != "RS256" || header.kid.isBlank()) return null

        val key = getKey(header.kid) ?: return null
        val signingInput = "${parts[0]}.${parts[1]}".encodeToByteArray()
        if (!Rs256Verifier.verify(signingInput, sigBytes, key)) return null

        val claims = runCatching { CoreJson.decodeFromString<CompanionIdTokenClaims>(payloadBytes.decodeToString()) }
            .getOrNull() ?: return null
        val nowSec = nowMillis() / 1000L
        val leewaySec = 60L
        if (claims.aud != projectId) return null
        if (claims.iss != "https://securetoken.google.com/$projectId") return null
        if (!claims.companion) return null
        val dev = claims.device.trim()
        if (!DEVICE_ID_RE.matches(dev)) return null
        if (claims.sub != "companion:$dev") return null
        if (claims.exp <= 0L || nowSec > claims.exp + leewaySec) return null
        if (claims.iat <= 0L || claims.iat > nowSec + leewaySec) return null

        if (!isDeviceActive(dev)) return null
        return dev
    }

    private suspend fun isDeviceActive(deviceId: String): Boolean {
        val fs = firestore ?: return true
        val now = nowMillis()
        deviceMutex.withLock {
            deviceActiveCache[deviceId]?.let { (active, exp) ->
                if (now < exp) return active
                deviceActiveCache.remove(deviceId)
            }
        }
        val doc = runCatching { fs.getDocument("devices/$deviceId") }.getOrNull()
        val active = doc != null && doc.fields["revoked"]?.jsonPrimitive?.booleanOrNull != true
        deviceMutex.withLock {
            if (deviceActiveCache.size >= 128) deviceActiveCache.clear()
            deviceActiveCache[deviceId] = active to (now + DEVICE_CACHE_TTL_MS)
        }
        return active
    }

    private suspend fun getKey(kid: String): Rs256Verifier.RsaPublicKey? {
        val now = nowMillis()
        keys[kid]?.let { if (now < keysExpiresAtMillis) return it }
        if (keys.isNotEmpty() && now < keysExpiresAtMillis && (now - lastKeyRefreshMillis) < UNKNOWN_KID_COOLDOWN_MS) {
            return null
        }
        return keysMutex.withLock {
            val lockedNow = nowMillis()
            keys[kid]?.let { if (lockedNow < keysExpiresAtMillis) return@withLock it }
            if (keys.isNotEmpty() && lockedNow < keysExpiresAtMillis && (lockedNow - lastKeyRefreshMillis) < UNKNOWN_KID_COOLDOWN_MS) {
                return@withLock null
            }
            refreshKeysLocked(lockedNow)
            keys[kid]
        }
    }

    private suspend fun refreshKeysLocked(now: Long) {
        lastKeyRefreshMillis = now
        val resp = runCatching { http.get(keysUrl) }.getOrNull() ?: return
        if (resp.status != HttpStatusCode.OK) return
        val obj = runCatching { CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject }.getOrNull() ?: return
        val parsed = mutableMapOf<String, Rs256Verifier.RsaPublicKey>()
        for ((kid, el) in obj) {
            val pem = el.jsonPrimitive.content
            Rs256Verifier.parseX509CertificatePem(pem)?.let { parsed[kid] = it }
        }
        val cc = resp.headers[HttpHeaders.CacheControl].orEmpty()
        val maxAgeSec = Regex("max-age=(\\d+)").find(cc)?.groupValues?.get(1)?.toLongOrNull() ?: 3600L
        keys = parsed
        keysExpiresAtMillis = now + maxAgeSec.coerceAtLeast(60L) * 1000L
    }

    private fun decodeBase64Url(segment: String): ByteArray? {
        val pad = (4 - segment.length % 4) % 4
        val padded = segment + "=".repeat(pad)
        return runCatching { Base64.UrlSafe.decode(padded) }.getOrNull()
    }

    companion object {
        const val DEFAULT_ID_TOKEN_KEYS_URL =
            "https://www.googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com"
        private val DEVICE_ID_RE = Regex("^[A-Za-z0-9_-]{1,64}$")
        private const val UNKNOWN_KID_COOLDOWN_MS = 30_000L
        private const val DEVICE_CACHE_TTL_MS = 60_000L
    }
}
