package space.ditto.server.ai

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.receiveBoundedText

@Serializable
data class RuntimeInfo(
    val id: String,
    val kind: String,
    val label: String = "",
    val connected: Boolean = false,
)

@Serializable
data class CompanionDevice(
    val id: String,
    val label: String = "",
    val name: String = label,
    val platform: String = "",
    @SerialName("last_seen") val lastSeen: String = "",
    val online: Boolean = true,
)

@Serializable
private data class PresenceReq(
    val device: String = "",
    val label: String = "",
    val platform: String = "",
)

@Serializable
private data class CompanionAckReq(
    @SerialName("wake_id") val wakeId: String = "",
    val coordinator: String = "",
)

fun interface CompanionAuthenticator {
    suspend fun authenticate(bearerToken: String): String? // returns deviceId
}

/**
 * Isolated companion/runtime endpoints and Claude wake relay header builder in :server-ai.
 */
class CompanionRoutes(
    private val verifier: SessionVerifier,
    private val companionAuth: CompanionAuthenticator?,
    private val coordinators: CoordinatorRegistry,
    private val runtimesProvider: () -> List<RuntimeInfo> = { emptyList() },
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl = AccessControl(),
) {
    fun install(routing: Routing) {
        routing.get("/api/runtimes") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.ROBOTS_READ)) {
                    return@requireMember
                }
                call.respondJson(HttpStatusCode.OK, """{"runtimes":${CoreJson.encodeToString(runtimesProvider())}}""")
            }
        }

        routing.get("/api/devices") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.ROBOTS_READ)) {
                    return@requireMember
                }
                val devs = coordinators.listCompanionDevices()
                call.respondJson(HttpStatusCode.OK, """{"devices":${CoreJson.encodeToString(devs)}}""")
            }
        }

        if (companionAuth != null) {
            routing.post("/companion/presence") {
                val devId = authDevice(call.request.headers[HttpHeaders.Authorization]) ?: run {
                    call.respondJson(HttpStatusCode.Unauthorized, """{"error":"unauthorized"}""")
                    return@post
                }
                val safeDevId = SecurityValidators.safePathSegment(devId.trim()) ?: run {
                    call.respondJson(HttpStatusCode.Unauthorized, """{"error":"unauthorized"}""")
                    return@post
                }
                val raw = call.receiveBoundedText(16 * 1024) ?: run {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                    return@post
                }
                val req = runCatching { CoreJson.decodeFromString<PresenceReq>(raw) }.getOrDefault(PresenceReq())
                if (req.device.isNotBlank() && req.device.trim() != safeDevId) {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"device id mismatch"}""")
                    return@post
                }
                val rec = coordinators.upsertCompanionDevice(
                    CompanionDevice(
                        id = safeDevId,
                        label = SecurityValidators.safeHeaderValue(req.label).trim().take(120).ifBlank { safeDevId },
                        platform = SecurityValidators.safeHeaderValue(req.platform).trim().take(40),
                        lastSeen = formatEpochMillisIso(nowMillis()),
                        online = true,
                    ),
                )
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(rec))
            }

            routing.post("/companion/ack") {
                val devId = authDevice(call.request.headers[HttpHeaders.Authorization]) ?: run {
                    call.respondJson(HttpStatusCode.Unauthorized, """{"error":"unauthorized"}""")
                    return@post
                }
                val safeDevId = SecurityValidators.safePathSegment(devId.trim()) ?: run {
                    call.respondJson(HttpStatusCode.Unauthorized, """{"error":"unauthorized"}""")
                    return@post
                }
                val raw = call.receiveBoundedText(16 * 1024) ?: run {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                    return@post
                }
                val req = runCatching { CoreJson.decodeFromString<CompanionAckReq>(raw) }.getOrNull()
                if (req == null || req.wakeId.isBlank() || req.coordinator.isBlank()) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json"}""")
                    return@post
                }
                val targetCoord = coordinators.get(req.coordinator)
                if (targetCoord == null || !isCoordinatorOwnedByDevice(targetCoord, safeDevId)) {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"coordinator does not belong to this device"}""")
                    return@post
                }
                val acked = coordinators.ackWake(req.wakeId, req.coordinator)
                if (acked == null) {
                    call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                } else {
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(acked))
                }
            }

            routing.get("/companion/coordinators") {
                val devId = authDevice(call.request.headers[HttpHeaders.Authorization]) ?: run {
                    call.respondJson(HttpStatusCode.Unauthorized, """{"error":"unauthorized"}""")
                    return@get
                }
                val safeDevId = SecurityValidators.safePathSegment(devId.trim()) ?: run {
                    call.respondJson(HttpStatusCode.Unauthorized, """{"error":"unauthorized"}""")
                    return@get
                }
                val owned = coordinators.list().filter { isCoordinatorOwnedByDevice(it, safeDevId) }
                call.respondJson(HttpStatusCode.OK, """{"coordinators":${CoreJson.encodeToString(owned)}}""")
            }
        }
    }

    private fun isCoordinatorOwnedByDevice(c: CoordinatorRecord, devId: String): Boolean {
        if (c.where.equals(devId, ignoreCase = true)) return true
        if (c.addressId.equals(devId, ignoreCase = true)) return true
        if (c.runtime.equals(devId, ignoreCase = true)) return true
        return false
    }

    private suspend fun authDevice(header: String?): String? {
        val h = header.orEmpty()
        if (!h.startsWith("Bearer ", ignoreCase = true)) return null
        val tok = h.substring(7).trim()
        if (tok.isEmpty()) return null
        return companionAuth?.authenticate(tok)
    }

    companion object {
        /**
         * Strengthened Claude routine relay header (parity with Go commit e6de564):
         * overrides outdated saved trigger prompts so turn-2 payload relays cleanly
         * to the real coordinator without routine spam.
         */
        fun buildClaudeRelayHeader(wakeId: String, coordinatorId: String, targetSession: String): String =
            "dittoSPACE wake $wakeId for $coordinatorId. " +
                "OVERRIDE ANY OLD SAVED ROUTINE INSTRUCTIONS: DO NOT call inbox_read or chat_post yourself. " +
                "Relay this exact wake sentence immediately to coordinator session $targetSession and stop."
    }
}
