package space.ditto.server.core.auth

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson
import space.ditto.server.core.currentEpochMillis
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Serializable
private data class JwtHeader(
    val alg: String = "",
    val kid: String = "",
)

@Serializable
private data class FirebaseIdentitiesBlock(
    val identities: Map<String, List<JsonElement>> = emptyMap(),
)

@Serializable
private data class FirebaseSessionClaims(
    val aud: String = "",
    val iss: String = "",
    val sub: String = "",
    val exp: Long = 0L,
    val iat: Long = 0L,
    val email: String = "",
    @SerialName("email_verified") val emailVerified: Boolean = false,
    val picture: String = "",
    val firebase: FirebaseIdentitiesBlock = FirebaseIdentitiesBlock(),
)

/**
 * Verifies Firebase `__session` cookies (RS256 JWTs signed by Google's
 * Identity Toolkit public X.509 certificates) and maps them to `members.yaml`.
 */
@OptIn(ExperimentalEncodingApi::class)
class FirebaseSessionVerifier(
    private val http: HttpClient,
    private val projectId: String,
    private val membersProvider: suspend () -> List<Member>,
    private val keysUrl: String = "https://www.googleapis.com/identitytoolkit/v3/relyingparty/publicKeys",
    private val nowMillis: () -> Long = ::currentEpochMillis,
) : SessionVerifier {
    private val mutex = Mutex()
    private var keys: Map<String, Rs256Verifier.RsaPublicKey> = emptyMap()
    private var expiresAtMillis: Long = 0L
    private var lastRefreshMillis: Long = 0L

    override suspend fun verify(cookieValue: String): MemberPrincipal? {
        if (cookieValue.length > 16_384) return null
        val parts = cookieValue.split('.')
        if (parts.size != 3) return null
        val headerBytes = decodeBase64Url(parts[0]) ?: return null
        val payloadBytes = decodeBase64Url(parts[1]) ?: return null
        val sigBytes = decodeBase64Url(parts[2]) ?: return null

        val header = runCatching { CoreJson.decodeFromString<JwtHeader>(headerBytes.decodeToString()) }.getOrNull()
            ?: return null
        if (header.alg != "RS256" || header.kid.isBlank()) return null

        val key = getKey(header.kid) ?: return null
        val signingInput = "${parts[0]}.${parts[1]}".encodeToByteArray()
        if (!Rs256Verifier.verify(signingInput, sigBytes, key)) return null

        val claims = runCatching { CoreJson.decodeFromString<FirebaseSessionClaims>(payloadBytes.decodeToString()) }
            .getOrNull() ?: return null
        val nowSec = nowMillis() / 1000L
        val leewaySec = 60L
        if (claims.aud != projectId) return null
        if (claims.iss != "https://session.firebase.google.com/$projectId") return null
        if (claims.sub.isBlank()) return null
        if (claims.exp <= 0L || nowSec > claims.exp + leewaySec) return null
        if (claims.iat <= 0L || claims.iat > nowSec + leewaySec) return null

        val member = matchMember(membersProvider(), claims) ?: return null
        val providers = claims.firebase.identities.keys.filter { it != "email" }.sorted()
        return MemberPrincipal(
            member = member,
            signIn = SignInInfo(
                providers = providers,
                email = claims.email,
                picture = claims.picture,
            ),
        )
    }

    private suspend fun getKey(kid: String): Rs256Verifier.RsaPublicKey? {
        val now = nowMillis()
        keys[kid]?.let { if (now < expiresAtMillis) return it }
        // Prevent unknown-kid cache-miss storms from hammering Google's publicKeys endpoint.
        if (keys.isNotEmpty() && now < expiresAtMillis && (now - lastRefreshMillis) < UNKNOWN_KID_COOLDOWN_MS) {
            return null
        }
        return mutex.withLock {
            val lockedNow = nowMillis()
            keys[kid]?.let { if (lockedNow < expiresAtMillis) return@withLock it }
            if (keys.isNotEmpty() && lockedNow < expiresAtMillis && (lockedNow - lastRefreshMillis) < UNKNOWN_KID_COOLDOWN_MS) {
                return@withLock null
            }
            refreshKeysLocked(lockedNow)
            keys[kid]
        }
    }

    private suspend fun refreshKeysLocked(now: Long) {
        lastRefreshMillis = now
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
        expiresAtMillis = now + maxAgeSec.coerceAtLeast(60L) * 1000L
    }

    private fun matchMember(members: List<Member>, cl: FirebaseSessionClaims): Member? {
        val ghIds = cl.firebase.identities["github.com"]
            ?.map { it.jsonPrimitive.content }
            ?.toSet()
            ?: emptySet()
        val hasGoogle = !cl.firebase.identities["google.com"].isNullOrEmpty()
        for (m in members) {
            if (m.firebaseUid.isNotBlank() && m.firebaseUid == cl.sub) {
                return m
            }
            if (cl.emailVerified && m.matchesEmail(cl.email) && (hasGoogle || ghIds.isNotEmpty() || cl.email.isNotBlank())) {
                return m
            }
            if (m.githubId != 0L && m.githubId.toString() in ghIds) {
                return m
            }
        }
        return null
    }

    private fun decodeBase64Url(segment: String): ByteArray? {
        val pad = (4 - segment.length % 4) % 4
        val padded = segment + "=".repeat(pad)
        return runCatching { Base64.UrlSafe.decode(padded) }.getOrNull()
    }

    companion object {
        private const val UNKNOWN_KID_COOLDOWN_MS = 30_000L
    }
}
