package space.ditto.companion.wake

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import space.ditto.companion.CompanionConfig
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.parseIsoTimestampMillis
import kotlin.concurrent.Volatile

/** Where this PC receives wakes from. */
data class WakeTarget(
    val server: String,
    val device: String,
    val project: String,
    val database: String,
    val apiKey: String,
    /** Whether robots in Antigravity's cloud are woken from here. */
    val antigravityCloud: Boolean = false,
) {
    /** False for a way to wake robots that the person has not turned on. */
    fun offers(route: String): Boolean = route != ANTIGRAVITY_CLOUD || antigravityCloud

    companion object {
        const val ANTIGRAVITY_CLOUD = "antigravity-cloud"

        /** Null when AI features are off or this PC is not paired: then nothing connects anywhere. */
        fun of(config: CompanionConfig, paired: Boolean): WakeTarget? {
            if (!config.aiEnabled || !paired) return null
            val server = config.updateServer() ?: return null
            val ai = config.ai
            if (listOf(ai.device, ai.firebase.projectId, ai.firebase.apiKey).any { it.isBlank() }) return null
            return WakeTarget(server, ai.device, ai.firebase.projectId, ai.firebase.database, ai.firebase.apiKey, ai.antigravityCloud)
        }
    }
}

/** Receives wakes for the robots on this PC, hands each to its app, and reports the result to the server. */
class WakeService(
    private val scope: CoroutineScope,
    private val http: HttpClient,
    /** Used only for the listen stream. WinHTTP timeouts belong to the whole client, so the stream needs its own. */
    private val streamHttp: HttpClient,
    private val senders: Map<String, WakeSender>,
    private val version: String,
    private val readRefreshToken: () -> String?,
    private val saveRefreshToken: (String) -> Unit,
    private val log: (String) -> Unit,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private var target: WakeTarget? = null
    private var job: Job? = null

    @Volatile
    private var paused = false

    fun syncWith(config: CompanionConfig, paired: Boolean) {
        paused = config.ai.paused
        val next = WakeTarget.of(config, paired)
        if (next == target) return
        stop()
        target = next
        if (next != null) job = scope.launch { run(next) }
    }

    fun stop() {
        job?.cancel()
        job = null
        target = null
    }

    private suspend fun run(target: WakeTarget) {
        val session = FirebaseSession(http, target.apiKey, readRefreshToken, saveRefreshToken)
        val listener = DeliveryListener(http, streamHttp, target.project, target.database, target.device, session::idToken)
        val seen = mutableSetOf<String>()
        var wait = FIRST_WAIT_MS
        while (true) {
            try {
                // A stream whose token has expired stays open but brings no more wakes, so a new one takes over first.
                session.idToken()
                withTimeoutOrNull(session.validMillis()) {
                    listener.listen(
                        onConnected = {
                            wait = FIRST_WAIT_MS
                            log("wakes: connected")
                            scope.launch { report(target, session, "/companion/presence", presence(target)) }
                        },
                        onDelivery = { d ->
                            if (d.device == target.device && d.route in senders && target.offers(d.route) && seen.add("${d.state} ${d.wakeId} ${d.created}")) {
                                scope.launch {
                                    when (d.state) {
                                        Delivery.PENDING -> report(target, session, "/companion/ack", result(target, d, deliver(d)))
                                        Delivery.READ -> if (withdraw(d)) report(target, session, "/companion/ack", withdrawn(d))
                                    }
                                }
                            }
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: PairingRevoked) {
                log("wakes: stopped, ${e.message}")
                return
            } catch (e: Throwable) {
                if (e is ListenFailed && e.status in setOf(401, 403, DeliveryListener.UNAUTHENTICATED)) session.forget()
                log("wakes: ${e.message ?: e::class.simpleName}; connecting again in ${wait / 1000} s")
            }
            delay(wait)
            wait = (wait * 2).coerceAtMost(LAST_WAIT_MS)
        }
    }

    /** Returns why the wake was not delivered, or null. */
    internal suspend fun deliver(d: Delivery): String? {
        val age = parseIsoTimestampMillis(d.created)?.let { nowMillis() - it }
        val failure = when {
            paused -> "wakes are paused in the dittoSPACE app on the PC"
            d.digest.isBlank() -> "the wake has no text"
            age == null || age > MAX_AGE_MS -> "the PC was off or offline for more than a day after this was sent"
            else -> try {
                senders.getValue(d.route).send(d)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e.message ?: "the app on the PC failed"
            }
        }
        log("wakes: ${d.wakeId} for ${d.coordinator}: ${failure ?: "sent"}")
        return failure
    }

    /** False when the app could not be asked. The server keeps the request, so it is done when this app next starts. */
    internal suspend fun withdraw(d: Delivery): Boolean = try {
        senders.getValue(d.route).withdraw(d)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        log("wakes: ${d.wakeId} for ${d.coordinator} was read but could not be taken off the queue: ${e.message}")
        false
    }

    private fun withdrawn(d: Delivery) = buildJsonObject {
        put("wake_id", d.wakeId)
        put("result", "withdrawn")
    }

    private fun result(target: WakeTarget, d: Delivery, failure: String?) = buildJsonObject {
        put("wake_id", d.wakeId)
        put("result", if (failure == null) "sent" else "failed")
        put("error", failure.orEmpty())
        put("presence", presence(target))
    }

    private fun presence(target: WakeTarget) = buildJsonObject {
        put("state", if (paused) "paused" else "online")
        put("version", version)
        putJsonObject("quiet") { put("on", false) }
        // The server sends nothing by a way that this version does not know.
        putJsonArray("routes") { senders.keys.filter(target::offers).forEach { add(it) } }
    }

    private suspend fun report(target: WakeTarget, session: FirebaseSession, path: String, body: JsonObject) {
        var wait = FIRST_WAIT_MS
        repeat(REPORT_TRIES) { attempt ->
            val problem = try {
                val reply = http.post(target.server + path) {
                    header(HttpHeaders.Authorization, "Bearer ${session.idToken()}")
                    contentType(ContentType.Application.Json)
                    setBody(body.toString())
                }
                if (reply.status.isSuccess()) return
                "HTTP ${reply.status.value}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e.message ?: e::class.simpleName
            }
            log("wakes: $path: $problem")
            if (attempt < REPORT_TRIES - 1) delay(wait)
            wait *= 4
        }
    }

    private companion object {
        const val FIRST_WAIT_MS = 1_000L
        const val LAST_WAIT_MS = 60_000L
        const val REPORT_TRIES = 4
        const val MAX_AGE_MS = 24 * 60 * 60_000L
    }
}
