package space.ditto.server.core.gcp

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SingleFlight
import space.ditto.server.core.currentEpochMillis
import kotlin.concurrent.Volatile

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
    private class Token(val value: String, val expiresAtMillis: Long)

    private val refresh = SingleFlight()

    @Volatile
    private var cached: Token? = null

    override suspend fun accessToken(): String {
        if (!staticToken.isNullOrBlank()) return staticToken
        cached?.let { if (nowMillis() < it.expiresAtMillis - 60_000L) return it.value }
        val result = refresh.run { fetch() }
        // A token in its last minute still works, so a slow refresh does not fail the call.
        cached?.let { if (nowMillis() < it.expiresAtMillis - 5_000L) return it.value }
        throw result?.exceptionOrNull() ?: IllegalStateException("GCP metadata token request timed out")
    }

    private suspend fun fetch() {
        val now = nowMillis()
        val resp = http.get(metadataUrl) {
            header("Metadata-Flavor", "Google")
        }
        if (resp.status != HttpStatusCode.OK) {
            error("GCP metadata token request failed: HTTP ${resp.status.value}")
        }
        val parsed = CoreJson.decodeFromString<MetadataTokenResponse>(resp.bodyAsText())
        cached = Token(parsed.accessToken, now + parsed.expiresIn * 1000L)
    }
}
