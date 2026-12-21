package space.ditto.server.core.git

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.gcp.TokenProvider
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Serializable
data class EventsAppCredentials(
    @SerialName("app_id") val appId: Long = 0L,
    val slug: String = "",
    @SerialName("webhook_secret") val webhookSecret: String = "",
    @SerialName("private_key_pem") val privateKeyPem: String = "",
) {
    val isValid: Boolean get() = appId > 0L && privateKeyPem.isNotBlank()
}

/**
 * Loads and persists the self-service `dittospace-events` GitHub App credentials in
 * GCP Secret Manager (`DS_EVENTS_APP_SECRET`, e.g. `projects/<p>/secrets/dittospace-events-app`).
 * Keeps hot-reloaded credentials in memory so newly created Apps work immediately without restart.
 */
@OptIn(ExperimentalEncodingApi::class)
class GitHubEventsAppStore(
    private val http: HttpClient,
    private val secretResource: String,
    private val tokenProvider: TokenProvider,
    private val secretManagerBase: String = "https://secretmanager.googleapis.com",
) {
    private val mutex = Mutex()
    private var loaded = false
    private var cached: EventsAppCredentials? = null

    private val cleanResource: String = secretResource.trim().trimEnd('/')

    suspend fun current(): EventsAppCredentials? {
        mutex.withLock {
            if (loaded) return cached
        }
        val fetched = fetchLatest()
        return mutex.withLock {
            if (!loaded) {
                cached = fetched
                loaded = true
            }
            cached
        }
    }

    suspend fun save(creds: EventsAppCredentials) {
        if (cleanResource.isNotBlank()) {
            val tok = tokenProvider.accessToken()
            val encoded = Base64.encode(CoreJson.encodeToString(creds).encodeToByteArray())
            val body = buildJsonObject {
                put("payload", buildJsonObject { put("data", encoded) })
            }
            val resp = http.post("${secretManagerBase.trimEnd('/')}/v1/$cleanResource:addVersion") {
                header(HttpHeaders.Authorization, "Bearer $tok")
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
            if (resp.status.value !in 200..299) {
                error("Secret Manager addVersion failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(200)}")
            }
        }
        mutex.withLock {
            cached = creds
            loaded = true
        }
    }

    private suspend fun fetchLatest(): EventsAppCredentials? {
        if (cleanResource.isBlank()) return null
        return runCatching {
            val tok = tokenProvider.accessToken()
            val resp = http.get("${secretManagerBase.trimEnd('/')}/v1/$cleanResource/versions/latest:access") {
                header(HttpHeaders.Authorization, "Bearer $tok")
            }
            if (resp.status != HttpStatusCode.OK) return@runCatching null
            val root = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject
            val b64 = root["payload"]?.jsonObject?.get("data")?.jsonPrimitive?.content.orEmpty()
            if (b64.isBlank()) return@runCatching null
            val jsonText = Base64.decode(b64).decodeToString()
            CoreJson.decodeFromString<EventsAppCredentials>(jsonText).takeIf { it.isValid }
        }.getOrNull()
    }
}
