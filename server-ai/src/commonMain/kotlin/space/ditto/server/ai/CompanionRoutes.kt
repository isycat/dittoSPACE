package space.ditto.server.ai

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
private data class QuietReq(
    val on: Boolean = false,
    val reason: String = "",
)

@Serializable
private data class PresenceReq(
    val device: String = "",
    val label: String = "",
    val platform: String = "",
    val state: String = "",
    val version: String = "",
    val quiet: QuietReq? = null,
    val runtimes: Map<String, String> = emptyMap(),
    @SerialName("last_error") val lastError: String = "",
)

@Serializable
private data class CompanionAckReq(
    @SerialName("wake_id") val wakeId: String = "",
    val coordinator: String = "",
    val result: String = "",
    val error: String = "",
    val address: String = "",
    val presence: PresenceReq? = null,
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
                if (req.state.isNotBlank()) {
                    val cleanState = req.state.trim().lowercase()
                    if (cleanState !in setOf("online", "offline", "asleep", "paused")) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid"}""")
                        return@post
                    }
                    coordinators.recordDevicePresence(
                        deviceId = safeDevId,
                        state = cleanState,
                        version = SecurityValidators.safeHeaderValue(req.version),
                        quietOn = req.quiet?.on == true,
                        quietReason = SecurityValidators.safeHeaderValue(req.quiet?.reason.orEmpty()),
                        runtimes = req.runtimes,
                        lastError = SecurityValidators.safeHeaderValue(req.lastError),
                    )
                    call.respondJson(HttpStatusCode.NoContent, "")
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
                if (req == null || req.wakeId.isBlank()) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json"}""")
                    return@post
                }
                // Go desktop companion wire format: {wake_id, result: "sent"|"failed", error, address, presence}
                if (req.result.isNotBlank()) {
                    val res = req.result.trim().lowercase()
                    if (res != "sent" && res != "failed") {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid"}""")
                        return@post
                    }
                    val existing = coordinators.findDelivery(req.wakeId)
                    if (existing != null) {
                        val targetCoord = coordinators.get(existing.coordinator)
                        if (targetCoord != null && !isCoordinatorAccessibleToDevice(targetCoord, safeDevId)) {
                            call.respondJson(HttpStatusCode.Forbidden, """{"error":"not_your_delivery"}""")
                            return@post
                        }
                    }
                    coordinators.companionAckWake(
                        wakeId = req.wakeId,
                        result = res,
                        errorMsg = SecurityValidators.safeHeaderValue(req.error),
                        address = SecurityValidators.safeHeaderValue(req.address),
                    )
                    req.presence?.takeIf { it.state.isNotBlank() }?.let { p ->
                        coordinators.recordDevicePresence(
                            deviceId = safeDevId,
                            state = p.state.trim().lowercase(),
                            version = SecurityValidators.safeHeaderValue(p.version),
                            quietOn = p.quiet?.on == true,
                            quietReason = SecurityValidators.safeHeaderValue(p.quiet?.reason.orEmpty()),
                            runtimes = p.runtimes,
                            lastError = SecurityValidators.safeHeaderValue(p.lastError),
                        )
                    }
                    call.respondJson(HttpStatusCode.NoContent, "")
                    return@post
                }
                if (req.coordinator.isBlank()) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json"}""")
                    return@post
                }
                val targetCoord = coordinators.get(req.coordinator)
                if (targetCoord == null || !isCoordinatorAccessibleToDevice(targetCoord, safeDevId)) {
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
                val claudeRuntimes = call.request.queryParameters["claude"]
                    .orEmpty()
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .take(16)
                    .toSet()
                val servedRuntimes = coordinators.runtimesForDevice(safeDevId)
                val owned = coordinators.list().filter { c ->
                    isCoordinatorOwnedByDevice(c, safeDevId) ||
                        servedRuntimes.any { it.equals(c.runtime, ignoreCase = true) } ||
                        (c.runtime.isNotBlank() && claudeRuntimes.any { it.equals(c.runtime, ignoreCase = true) })
                }
                val arr = buildJsonArray {
                    for (c in owned) {
                        val rt = c.runtime
                        val kind = when {
                            rt.startsWith("claude", ignoreCase = true) -> "claude"
                            rt.equals("codex-local", ignoreCase = true) -> "codex-local"
                            rt.equals("antigravity", ignoreCase = true) -> "antigravity"
                            else -> c.addressKind.ifBlank { "manual" }
                        }
                        val label = when (kind) {
                            "claude" -> "Claude"
                            "codex-local" -> "Codex"
                            "antigravity" -> "Antigravity"
                            else -> rt.ifBlank { "Manual" }
                        }
                        val status = when {
                            !c.enabled -> "disabled"
                            c.paused -> "paused"
                            else -> "idle"
                        }
                        add(
                            buildJsonObject {
                                put("id", c.id)
                                put("project", c.project)
                                put("runtime", c.runtime)
                                put("kind", kind)
                                put("label", label)
                                put("status", status)
                                put("where", c.where)
                                put("enabled", c.enabled)
                                put("paused", c.paused)
                            },
                        )
                    }
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(buildJsonObject { put("coordinators", arr) }))
            }
        }
    }

    private suspend fun isCoordinatorAccessibleToDevice(c: CoordinatorRecord, devId: String): Boolean =
        isCoordinatorOwnedByDevice(c, devId) || coordinators.deviceServesRuntime(devId, c.runtime)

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
