package space.ditto.server.ai

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import space.ditto.core.ChatMentions
import space.ditto.core.ChatMessageDto
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.chat.ChannelRecord
import space.ditto.server.core.chat.ChatEventListener
import space.ditto.server.core.currentEpochMillis

@Serializable
data class CoordinatorRecord(
    val id: String,
    val project: String,
    val runtime: String,
    val where: String = "local",
    @SerialName("address_kind") val addressKind: String = "",
    @SerialName("address_id") val addressId: String = "",
    val subscriptions: List<String> = emptyList(),
    val enabled: Boolean = true,
    val paused: Boolean = false,
    @SerialName("pause_reason") val pauseReason: String = "",
)

@Serializable
data class WakeDelivery(
    val id: String,
    val coordinator: String,
    val channel: String,
    val seq: Long,
    val author: String,
    val preview: String,
    val state: String = "queued", // queued | acked | skipped
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("acked_at") val ackedAt: String = "",
)

@Serializable
private data class PauseReq(
    val reason: String = "",
)

/**
 * Isolated coordinator registry and wake queue in :server-ai.
 * Hooks into core [ChatService] via [ChatEventListener] — never leaks into :server-core.
 * Plain channel posts NEVER wake anyone; only explicit @mentions or @owners/@all groups do.
 */
class CoordinatorRegistry(
    private val nowMillis: () -> Long = ::currentEpochMillis,
) : ChatEventListener {
    private val coordinators = linkedMapOf<String, CoordinatorRecord>()
    private val deliveries = mutableListOf<WakeDelivery>()
    private var wakeSeq = 0

    fun register(record: CoordinatorRecord): CoordinatorRecord {
        coordinators[record.id] = record
        return record
    }

    fun deregister(id: String): Boolean = coordinators.remove(id) != null

    fun list(): List<CoordinatorRecord> = coordinators.values.toList()

    fun get(id: String): CoordinatorRecord? = coordinators[id]

    fun pause(id: String, reason: String): CoordinatorRecord? {
        val cur = coordinators[id] ?: return null
        val updated = cur.copy(paused = true, pauseReason = reason.trim())
        coordinators[id] = updated
        return updated
    }

    fun resume(id: String): CoordinatorRecord? {
        val cur = coordinators[id] ?: return null
        val updated = cur.copy(paused = false, pauseReason = "")
        coordinators[id] = updated
        return updated
    }

    fun listDeliveries(coordinatorId: String? = null, limit: Int = 50): List<WakeDelivery> =
        deliveries
            .asReversed()
            .filter { coordinatorId.isNullOrBlank() || it.coordinator == coordinatorId }
            .take(limit.coerceIn(1, 200))

    fun ackWake(wakeId: String, coordinatorId: String): WakeDelivery? {
        val idx = deliveries.indexOfFirst { it.id == wakeId && it.coordinator == coordinatorId }
        if (idx < 0) return null
        val cur = deliveries[idx]
        val acked = cur.copy(state = "acked", ackedAt = nowMillis().toString())
        deliveries[idx] = acked
        return acked
    }

    fun dismiss(id: String): Boolean {
        if (id !in coordinators) return false
        for (i in deliveries.indices) {
            val d = deliveries[i]
            if (d.coordinator == id && d.state in setOf("unread", "failed", "queued")) {
                deliveries[i] = d.copy(state = "skipped")
            }
        }
        return true
    }

    fun pendingFor(coordinatorId: String): List<WakeDelivery> =
        deliveries.filter { it.coordinator == coordinatorId && it.state == "queued" }

    override suspend fun onMessagePosted(channel: ChannelRecord, message: ChatMessageDto, mentions: List<String>) {
        if (mentions.isEmpty()) return // Plain channel messages NEVER wake anyone.

        val targets = linkedSetOf<String>()
        for (m in mentions) {
            when (m) {
                ChatMentions.GROUP_OWNERS -> {
                    for (ownerId in channel.owners) {
                        if (ownerId in coordinators) targets += ownerId
                    }
                    // Also include coordinators subscribed to this channel if owners list is empty.
                    if (channel.owners.isEmpty()) {
                        for (c in coordinators.values) {
                            if (channel.id in c.subscriptions || (channel.project.isNotEmpty() && c.project == channel.project)) {
                                targets += c.id
                            }
                        }
                    }
                }
                ChatMentions.GROUP_ALL, ChatMentions.GROUP_ALL_COORDINATORS -> {
                    targets += coordinators.keys
                }
                else -> {
                    if (m in coordinators) targets += m
                }
            }
        }
        targets.remove(message.author)

        val now = nowMillis().toString()
        for (coordId in targets) {
            val coord = coordinators[coordId] ?: continue
            if (!coord.enabled || coord.paused) continue
            wakeSeq++
            deliveries += WakeDelivery(
                id = "w_$wakeSeq",
                coordinator = coordId,
                channel = channel.id,
                seq = message.seq,
                author = message.author,
                preview = message.text.take(240),
                state = "queued",
                createdAt = now,
            )
        }
    }

    fun install(routing: Routing, verifier: SessionVerifier) {
        routing.get("/api/coordinators") {
            call.requireMember(verifier) {
                call.respondJson(HttpStatusCode.OK, """{"coordinators":${CoreJson.encodeToString(list())}}""")
            }
        }

        routing.post("/api/coordinators/{id}/pause") {
            call.requireMember(verifier) {
                val id = call.parameters["id"].orEmpty()
                val raw = runCatching { call.receiveText() }.getOrNull().orEmpty()
                val req = runCatching { CoreJson.decodeFromString<PauseReq>(raw) }.getOrDefault(PauseReq())
                val updated = pause(id, req.reason)
                if (updated == null) {
                    call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                } else {
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(updated))
                }
            }
        }

        routing.post("/api/coordinators/{id}/resume") {
            call.requireMember(verifier) {
                val id = call.parameters["id"].orEmpty()
                val updated = resume(id)
                if (updated == null) {
                    call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                } else {
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(updated))
                }
            }
        }

        routing.post("/api/coordinators/{id}/dismiss") {
            call.requireMember(verifier) { p ->
                if (p.member.role != "owner") {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"owner required"}""")
                    return@requireMember
                }
                val id = call.parameters["id"].orEmpty()
                if (!dismiss(id)) {
                    call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                } else {
                    call.respondJson(HttpStatusCode.OK, """{"dismissed":true,"id":"$id"}""")
                }
            }
        }

        routing.delete("/api/coordinators/{id}") {
            call.requireMember(verifier) { p ->
                if (p.member.role != "owner") {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"owner required"}""")
                    return@requireMember
                }
                val id = call.parameters["id"].orEmpty()
                if (!deregister(id)) {
                    call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                } else {
                    call.respondJson(HttpStatusCode.OK, """{"deregistered":true,"id":"$id"}""")
                }
            }
        }

        routing.get("/api/deliveries") {
            call.requireMember(verifier) {
                val coord = call.request.queryParameters["coordinator"]
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
                val list = listDeliveries(coord, limit)
                call.respondJson(HttpStatusCode.OK, """{"deliveries":${CoreJson.encodeToString(list)}}""")
            }
        }
    }
}
