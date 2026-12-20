package space.ditto.server.core.gcp

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import space.ditto.server.core.CoreJson
import space.ditto.server.core.currentEpochMillis

@Serializable
private data class MetadataTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("expires_in") val expiresIn: Long = 3600,
    @SerialName("token_type") val tokenType: String = "Bearer",
)

interface TokenProvider {
    suspend fun accessToken(): String
}

/**
 * Fetches and caches Google Cloud OAuth2 access tokens from the Cloud Run / GCE
 * metadata server, or returns [staticToken] when configured for local dev/tests.
 */
class GcpTokenProvider(
    private val http: HttpClient,
    private val staticToken: String? = null,
    private val metadataUrl: String =
        "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token",
    private val nowMillis: () -> Long = ::currentEpochMillis,
) : TokenProvider {
    private val mutex = Mutex()
    private var cachedToken: String? = null
    private var expiresAtMillis: Long = 0L

    override suspend fun accessToken(): String {
        if (!staticToken.isNullOrBlank()) return staticToken
        val now = nowMillis()
        val existing = cachedToken
        if (existing != null && now < expiresAtMillis - 60_000L) {
            return existing
        }
        return mutex.withLock {
            val lockedNow = nowMillis()
            val lockedToken = cachedToken
            if (lockedToken != null && lockedNow < expiresAtMillis - 60_000L) {
                return@withLock lockedToken
            }
            val resp = http.get(metadataUrl) {
                header("Metadata-Flavor", "Google")
            }
            if (resp.status != HttpStatusCode.OK) {
                error("GCP metadata token request failed: HTTP ${resp.status.value}")
            }
            val parsed = CoreJson.decodeFromString<MetadataTokenResponse>(resp.bodyAsText())
            cachedToken = parsed.accessToken
            expiresAtMillis = lockedNow + parsed.expiresIn * 1000L
            parsed.accessToken
        }
    }
}
