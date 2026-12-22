package space.ditto.companion.wake

import io.ktor.client.HttpClient
import io.ktor.client.request.parameter
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson
import space.ditto.server.core.currentEpochMillis

/** The server no longer accepts this PC's pairing. */
class PairingRevoked(reason: String) : Exception("this PC is no longer paired ($reason); pair it again")

@Serializable
private data class RefreshReply(
    @SerialName("id_token") val idToken: String,
    @SerialName("refresh_token") val refreshToken: String = "",
    @SerialName("expires_in") val expiresIn: String = "",
)

/**
 * Keeps a valid Firebase ID token for the paired PC.
 * https://firebase.google.com/docs/reference/rest/auth#section-refresh-token
 */
class FirebaseSession(
    private val http: HttpClient,
    private val apiKey: String,
    private val readRefreshToken: () -> String?,
    private val saveRefreshToken: (String) -> Unit,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private val lock = Mutex()
    private var token = ""
    private var expiresAt = 0L

    suspend fun idToken(): String = lock.withLock {
        if (token.isNotEmpty() && nowMillis() < expiresAt - EARLY_MS) return token
        val saved = readRefreshToken()?.takeIf { it.isNotBlank() } ?: throw PairingRevoked("no saved pairing")
        val reply = http.post("https://securetoken.googleapis.com/v1/token") {
            parameter("key", apiKey)
            setBody(
                FormDataContent(
                    Parameters.build {
                        append("grant_type", "refresh_token")
                        append("refresh_token", saved)
                    },
                ),
            )
        }
        val body = reply.bodyAsText()
        if (!reply.status.isSuccess()) {
            val code = runCatching {
                (CoreJson.parseToJsonElement(body) as JsonObject).obj("error")?.get("message")?.jsonPrimitive?.contentOrNull
            }.getOrNull().orEmpty()
            if (code in REVOKED) throw PairingRevoked(code)
            error("sign-in failed: HTTP ${reply.status.value} $code")
        }
        val fresh = CoreJson.decodeFromString<RefreshReply>(body)
        if (fresh.refreshToken.isNotBlank() && fresh.refreshToken != saved) saveRefreshToken(fresh.refreshToken)
        token = fresh.idToken
        expiresAt = nowMillis() + (fresh.expiresIn.toLongOrNull() ?: 3600L) * 1000L
        token
    }

    /** How long a stream opened with the current token may run. The next [idToken] after that is a new one. */
    suspend fun validMillis(): Long = lock.withLock { (expiresAt - EARLY_MS / 2 - nowMillis()).coerceAtLeast(0L) }

    suspend fun forget() = lock.withLock { token = "" }

    private companion object {
        const val EARLY_MS = 5 * 60_000L
        val REVOKED = setOf("TOKEN_EXPIRED", "USER_DISABLED", "USER_NOT_FOUND", "INVALID_REFRESH_TOKEN")
    }
}
