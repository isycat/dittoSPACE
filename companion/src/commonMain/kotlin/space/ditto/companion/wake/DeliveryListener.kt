package space.ditto.companion.wake

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

class ListenFailed(val status: Int, message: String) : Exception(message)

/**
 * Holds one Firestore listen stream for this PC's pending deliveries, over the HTTP channel the Firebase
 * web SDK uses. The server pushes each delivery; nothing is polled. Read access is limited by firestore.rules.
 */
class DeliveryListener(
    private val http: HttpClient,
    private val project: String,
    database: String,
    private val device: String,
    private val idToken: suspend () -> String,
) {
    private val databasePath = "projects/$project/databases/${database.ifBlank { "(default)" }}"

    /** Runs until the stream ends or fails. [onConnected] is called once the server has accepted the query. */
    suspend fun listen(onConnected: suspend () -> Unit, onDelivery: suspend (Delivery) -> Unit) {
        val bearer = idToken()
        val opened = http.post(CHANNEL_URL) {
            channel(bearer)
            parameter("RID", 1)
            parameter("CVER", 22)
            parameter("X-HTTP-Session-Id", "gsessionid")
            setBody(
                FormDataContent(
                    Parameters.build {
                        append("count", "1")
                        append("ofs", "0")
                        append("req0___data__", query().toString())
                    },
                ),
            )
        }
        if (opened.status.value != 200) throw ListenFailed(opened.status.value, "listen: HTTP ${opened.status.value}")
        val hello = ChannelDecoder().feed(opened.bodyAsBytes()).firstOrNull()?.payload
        val sid = hello?.getOrNull(1)?.jsonPrimitive?.contentOrNull ?: throw ListenFailed(0, "listen: no session id")
        val session = opened.headers["X-HTTP-Session-Id"].orEmpty()

        var last = 0
        var connected = false
        while (true) {
            val before = last
            http.prepareGet(CHANNEL_URL) {
                channel(bearer)
                if (session.isNotEmpty()) parameter("gsessionid", session)
                parameter("RID", "rpc")
                parameter("SID", sid)
                parameter("AID", last)
                parameter("CI", 0)
                parameter("TYPE", "xmlhttp")
                timeout {
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    socketTimeoutMillis = SILENCE_MS
                }
            }.execute { reply ->
                if (reply.status.value != 200) throw ListenFailed(reply.status.value, "listen: HTTP ${reply.status.value}")
                val body = reply.bodyAsChannel()
                val decoder = ChannelDecoder()
                val chunk = ByteArray(16 * 1024)
                while (true) {
                    val n = body.readAvailable(chunk)
                    if (n < 0) break
                    for (message in decoder.feed(chunk.copyOf(n))) {
                        if (message.id <= last) continue
                        last = message.id
                        for (part in message.payload) {
                            if ((part as? JsonPrimitive)?.contentOrNull in setOf("close", "stop")) return@execute
                            if (accepted(part) && !connected) {
                                connected = true
                                onConnected()
                            }
                            Delivery.from(part)?.let { onDelivery(it) }
                        }
                    }
                }
            }
            // The server ends a request now and then and expects the next one. One that carried nothing is the end.
            if (last == before) return
        }
    }

    /** True when the server confirmed the query. Throws when it refused or dropped it. */
    private fun accepted(part: JsonElement): Boolean {
        val change = (part as? JsonObject)?.obj("targetChange") ?: return false
        val type = change["targetChangeType"]?.jsonPrimitive?.contentOrNull
        if (type == "REMOVE") {
            val cause = change.obj("cause")
            throw ListenFailed(
                cause?.get("code")?.jsonPrimitive?.intOrNull ?: 0,
                "listen: ${cause?.get("message")?.jsonPrimitive?.contentOrNull ?: "the server dropped the query"}",
            )
        }
        return type == "CURRENT"
    }

    private fun HttpRequestBuilder.channel(bearer: String) {
        header(HttpHeaders.Authorization, "Bearer $bearer")
        parameter("database", databasePath)
        parameter("VER", 8)
        parameter("t", 1)
    }

    private fun query() = buildJsonObject {
        put("database", databasePath)
        putJsonObject("addTarget") {
            put("targetId", 2)
            putJsonObject("query") {
                put("parent", "$databasePath/documents")
                putJsonObject("structuredQuery") {
                    putJsonArray("from") { addJsonObject { put("collectionId", "deliveries") } }
                    putJsonObject("where") {
                        putJsonObject("compositeFilter") {
                            put("op", "AND")
                            putJsonArray("filters") {
                                for ((field, value) in listOf("device" to device, "state" to "pending")) {
                                    addJsonObject {
                                        putJsonObject("fieldFilter") {
                                            putJsonObject("field") { put("fieldPath", field) }
                                            put("op", "EQUAL")
                                            putJsonObject("value") { put("stringValue", value) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val CHANNEL_URL = "https://firestore.googleapis.com/google.firestore.v1.Firestore/Listen/channel"

        /** The server sends a keep-alive about every 30 to 45 seconds, so a longer silence means a dead connection. */
        private const val SILENCE_MS = 100_000L
        const val UNAUTHENTICATED = 16
    }
}
