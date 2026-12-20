package space.ditto.server.core.git

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.currentEpochMillis

/**
 * Core GitHub sync status, manual resync, and HMAC-SHA256 webhook receiver
 * (`GET /api/github/status`, `POST /api/github/resync`, `POST /webhooks/github`).
 */
class GitHubSyncRoutes(
    private val verifier: SessionVerifier,
    private val webhookSecret: String = "",
    private val onResync: suspend () -> Unit = {},
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private var lastEventAt: String = ""
    private var lastDeliveryId: String = ""
    private var resyncCount: Int = 0

    fun install(routing: Routing) {
        routing.get("/api/github/status") {
            call.requireMember(verifier) {
                val out = buildJsonObject {
                    put("configured", webhookSecret.isNotBlank())
                    put("last_event_at", lastEventAt)
                    put("last_delivery_id", lastDeliveryId)
                    put("resync_count", resyncCount)
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }

        routing.post("/api/github/resync") {
            call.requireMember(verifier) {
                onResync()
                resyncCount++
                val out = buildJsonObject {
                    put("ok", true)
                    put("resync_count", resyncCount)
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }

        routing.post("/webhooks/github") {
            val body = runCatching { call.receiveText() }.getOrNull().orEmpty()
            if (webhookSecret.isNotBlank()) {
                val sig = call.request.headers["X-Hub-Signature-256"].orEmpty()
                if (!verifyHmacSha256(webhookSecret, body.encodeToByteArray(), sig)) {
                    call.respondJson(HttpStatusCode.Unauthorized, """{"error":"bad_signature"}""")
                    return@post
                }
            }
            lastEventAt = nowMillis().toString()
            lastDeliveryId = call.request.headers["X-GitHub-Delivery"].orEmpty()
            call.respondJson(HttpStatusCode.OK, """{"ok":true}""")
        }
    }

    companion object {
        fun hmacSha256Hex(secret: ByteArray, message: ByteArray): String {
            val blockSize = 64
            val key = if (secret.size > blockSize) Rs256Verifier.sha256(secret) else secret
            val oKeyPad = ByteArray(blockSize) { i -> ((if (i < key.size) key[i].toInt() else 0) xor 0x5c).toByte() }
            val iKeyPad = ByteArray(blockSize) { i -> ((if (i < key.size) key[i].toInt() else 0) xor 0x36).toByte() }
            val inner = Rs256Verifier.sha256(iKeyPad + message)
            val outer = Rs256Verifier.sha256(oKeyPad + inner)
            return outer.joinToString("") { b ->
                val v = b.toInt() and 0xff
                "${"0123456789abcdef"[v ushr 4]}${"0123456789abcdef"[v and 0x0f]}"
            }
        }

        fun verifyHmacSha256(secret: String, payload: ByteArray, headerSig: String): Boolean {
            if (!headerSig.startsWith("sha256=")) return false
            val expected = hmacSha256Hex(secret.encodeToByteArray(), payload)
            val actual = headerSig.removePrefix("sha256=").lowercase()
            if (expected.length != actual.length) return false
            var diff = 0
            for (i in expected.indices) diff = diff or (expected[i].code xor actual[i].code)
            return diff == 0
        }
    }
}
