package space.ditto.server.ai

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SingleFlight
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.git.FIRST_LOAD_WAIT
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.receiveBoundedText
import kotlin.concurrent.Volatile

@Serializable
data class RuntimeInfo(
    val id: String,
    val kind: String,
    val label: String = "",
    val device: String? = null,
    val connected: Boolean = false,
    val coordinators: List<String> = emptyList(),
    /** Last recorded call from this app and what it means (connected | idle); null when not known. */
    @SerialName("last_seen") val lastSeen: String? = null,
    val state: String? = null,
    @SerialName("wake_ready") val wakeReady: Boolean? = null,
)

@Serializable
private data class RuntimeWakeTaskReq(
    @SerialName("fire_url") val fireUrl: String = "",
    val token: String = "",
)

@Serializable
private data class PatchRuntimeReq(
    val label: String? = null,
    val device: String? = null,
)

@Serializable
private data class DeviceControlReq(
    val cmd: String = "",
    val device: String = "",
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
    private val runtimesProvider: (suspend () -> List<RuntimeInfo>)? = null,
    private val github: GitHubClient? = null,
    private val claudeWakeStore: ClaudeWakeStore? = coordinators.claudeWakeStore,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl = AccessControl(),
) {
    private val runtimesLoad = SingleFlight(GitWorker.shared.scope)

    @Volatile
    private var yamlRuntimes: List<RuntimeInfo>? = null

    private suspend fun loadRuntimes(): List<RuntimeInfo> {
        runtimesProvider?.let { return it() }
        val gh = github
        if (yamlRuntimes == null && !coordinators.hasGitHub && gh != null && !runtimesLoad.stalledRecently) {
            runtimesLoad.run(FIRST_LOAD_WAIT) {
                val raw = gh.getFile("config/runtimes.yaml")?.content.orEmpty()
                yamlRuntimes = parseRuntimesYaml(raw)
                coordinators.seedRuntimesFromYaml(raw)
            }
        }
        return coordinators.listRuntimes()
    }

    fun install(routing: Routing) {
        routing.get("/api/runtimes") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.ROBOTS_READ)) {
                    return@requireMember
                }
                call.respondJson(HttpStatusCode.OK, """{"runtimes":${CoreJson.encodeToString(loadRuntimes())}}""")
            }
        }

        routing.patch("/api/runtimes/{id}") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.ROBOTS_MANAGE)) {
                    return@requireMember
                }
                val id = call.parameters["id"].orEmpty().trim()
                if (SecurityValidators.safePathSegment(id) == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid runtime id"}""")
                    return@requireMember
                }
                val raw = call.receiveBoundedText(16 * 1024) ?: run {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                    return@requireMember
                }
                val req = runCatching { CoreJson.decodeFromString<PatchRuntimeReq>(raw) }.getOrNull() ?: run {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json","message":"invalid json"}""")
                    return@requireMember
                }
                if (req.label == null && req.device == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"label or device is required"}""")
                    return@requireMember
                }
                if (req.label != null && req.label.trim().isEmpty()) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"label can't be empty"}""")
                    return@requireMember
                }
                val cleanDevice = req.device?.trim()
                if (cleanDevice != null && cleanDevice.isNotEmpty() && SecurityValidators.safePathSegment(cleanDevice) == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid device id"}""")
                    return@requireMember
                }
                // Ensure any YAML runtimes loaded through CompanionRoutes.github are seeded first.
                loadRuntimes()
                val updated = coordinators.updateRuntime(id, label = req.label, device = cleanDevice)
                if (updated == null) {
                    call.respondJson(
                        HttpStatusCode.NotFound,
                        CoreJson.encodeToString(buildJsonObject {
                            put("error", "not_found")
                            put("message", "no runtime $id")
                        }),
                    )
                } else {
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(updated))
                }
            }
        }

        routing.delete("/api/runtimes/{id}") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.ROBOTS_MANAGE)) {
                    return@requireMember
                }
                val id = call.parameters["id"].orEmpty().trim()
                if (SecurityValidators.safePathSegment(id) == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid runtime id"}""")
                    return@requireMember
                }
                loadRuntimes()
                when (val res = coordinators.deleteRuntime(id)) {
                    is DeleteRuntimeResult.NotFound -> call.respondJson(
                        HttpStatusCode.NotFound,
                        CoreJson.encodeToString(buildJsonObject {
                            put("error", "not_found")
                            put("message", "no runtime $id")
                        }),
                    )
                    is DeleteRuntimeResult.InUse -> call.respondJson(
                        HttpStatusCode.Conflict,
                        CoreJson.encodeToString(buildJsonObject {
                            put("error", "in_use")
                            put("message", "coordinators still use it: ${res.coordinators.joinToString(", ")}. Remove them first.")
                        }),
                    )
                    is DeleteRuntimeResult.Deleted -> call.respondJson(
                        HttpStatusCode.OK,
                        CoreJson.encodeToString(buildJsonObject {
                            put("ok", true)
                            put("deleted", true)
                            put("id", res.id)
                        }),
                    )
                }
            }
        }

        routing.put("/api/runtimes/{id}/wake-task") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.ROBOTS_WAKE_WRITE)) {
                    return@requireMember
                }
                val store = claudeWakeStore ?: run {
                    call.respondJson(HttpStatusCode.ServiceUnavailable, """{"error":"wake_secret_unconfigured"}""")
                    return@requireMember
                }
                val id = call.parameters["id"].orEmpty().trim()
                val raw = call.receiveBoundedText(16 * 1024) ?: run {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                    return@requireMember
                }
                val req = runCatching { CoreJson.decodeFromString<RuntimeWakeTaskReq>(raw) }.getOrNull() ?: run {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_json"}""")
                    return@requireMember
                }
                try {
                    val trigger = store.saveRuntimeWakeTask(id, req.fireUrl, req.token)
                    val out = buildJsonObject {
                        put("ok", true)
                        put("runtime", id)
                        put("wake_ready", true)
                        if (trigger.isNotBlank()) put("wake_trigger", trigger)
                    }
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
                } catch (e: IllegalArgumentException) {
                    call.respondJson(HttpStatusCode.BadRequest, CoreJson.encodeToString(buildJsonObject { put("error", e.message ?: "invalid") }))
                } catch (e: Throwable) {
                    call.respondJson(HttpStatusCode.BadGateway, CoreJson.encodeToString(buildJsonObject { put("error", e.message ?: "failed") }))
                }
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

        routing.post("/api/devices/control") {
            call.requireMember(verifier) { p ->
                if (!accessControl.can(p.member.id, p.member.role, Permission.ROBOTS_MANAGE)) {
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        """{"error":"owner_only","permission":"ROBOTS_MANAGE"}""",
                    )
                    return@requireMember
                }
                val raw = call.receiveBoundedText(16 * 1024) ?: run {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                    return@requireMember
                }
                val req = runCatching { CoreJson.decodeFromString<DeviceControlReq>(raw) }.getOrNull() ?: run {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json"}""")
                    return@requireMember
                }
                val cmd = req.cmd.trim()
                if (cmd !in CONTROL_COMMANDS) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"unknown_cmd"}""")
                    return@requireMember
                }
                val devs = coordinators.listCompanionDevices()
                val requested = req.device.trim()
                val targetDevice = when {
                    requested.isEmpty() && devs.isEmpty() -> {
                        call.respondJson(HttpStatusCode.Conflict, """{"error":"no_paired_pc"}""")
                        return@requireMember
                    }
                    requested.isEmpty() && devs.size == 1 -> devs[0].id
                    requested.isEmpty() -> {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"pick_a_device"}""")
                        return@requireMember
                    }
                    else -> {
                        val safeDev = SecurityValidators.safePathSegment(requested)
                        val match = safeDev?.let { id -> devs.firstOrNull { it.id == id } }
                        if (match == null) {
                            call.respondJson(HttpStatusCode.NotFound, """{"error":"unknown_device"}""")
                            return@requireMember
                        }
                        match.id
                    }
                }
                val delivery = runCatching { coordinators.enqueueControlCommand(targetDevice, cmd) }.getOrElse {
                    call.respondJson(HttpStatusCode.ServiceUnavailable, """{"error":"unavailable"}""")
                    return@requireMember
                }
                val out = buildJsonObject {
                    put("wake_id", delivery.wakeId)
                    put("device", delivery.device)
                    put("cmd", delivery.cmd)
                }
                call.respondJson(HttpStatusCode.Accepted, CoreJson.encodeToString(out))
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
                // Go desktop companion wire format: {wake_id, result: "sent"|"failed"|"withdrawn", error, address, presence}
                if (req.result.isNotBlank()) {
                    val res = req.result.trim().lowercase()
                    if (res !in setOf("sent", "failed", "withdrawn")) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid"}""")
                        return@post
                    }
                    val control = coordinators.findControlDelivery(req.wakeId)
                    if (control != null) {
                        if (!control.device.equals(safeDevId, ignoreCase = true)) {
                            call.respondJson(HttpStatusCode.Forbidden, """{"error":"not_your_delivery"}""")
                            return@post
                        }
                        coordinators.ackControlDelivery(req.wakeId, res)
                    } else {
                        val existing = coordinators.findDelivery(req.wakeId)
                        if (existing != null) {
                            val targetCoord = coordinators.get(existing.coordinator)
                            if (targetCoord != null && !isCoordinatorAccessibleToDevice(targetCoord, safeDevId)) {
                                call.respondJson(HttpStatusCode.Forbidden, """{"error":"not_your_delivery"}""")
                                return@post
                            }
                        }
                        if (res == "withdrawn") {
                            if (existing != null) coordinators.companionWithdrew(existing.id)
                        } else {
                            coordinators.companionAckWake(
                                wakeId = req.wakeId,
                                result = res,
                                errorMsg = SecurityValidators.safeHeaderValue(req.error),
                                address = SecurityValidators.safeHeaderValue(req.address),
                            )
                        }
                    }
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
        val CONTROL_COMMANDS: Set<String> = setOf(
            "connect_apps",
            "quiet_on",
            "quiet_off",
            "pause",
            "resume",
            "update",
        )

        /**
         * Strengthened Claude routine relay header (parity with Go commit e6de564):
         * overrides outdated saved trigger prompts so turn-2 payload relays cleanly
         * to the real coordinator without routine spam.
         */
        fun parseRuntimesYaml(raw: String): List<RuntimeInfo> {
            val out = mutableListOf<RuntimeInfo>()
            var curId = ""
            var curKind = ""
            var curLabel = ""
            var curDevice: String? = null
            fun flush() {
                if (curId.isNotBlank()) {
                    out += RuntimeInfo(
                        id = curId,
                        kind = curKind.ifBlank { curId },
                        label = curLabel.ifBlank { curId },
                        device = curDevice?.takeIf { it.isNotBlank() },
                    )
                }
                curId = ""; curKind = ""; curLabel = ""; curDevice = null
            }
            for (line in raw.lineSequence()) {
                val t = line.trim()
                if (t.isEmpty() || t.startsWith("#")) continue
                if (t.startsWith("- id:")) {
                    flush()
                    curId = t.removePrefix("- id:").trim().trim('"', '\'')
                } else if (t.startsWith("kind:")) {
                    curKind = t.removePrefix("kind:").trim().trim('"', '\'')
                } else if (t.startsWith("label:")) {
                    curLabel = t.removePrefix("label:").trim().trim('"', '\'')
                } else if (t.startsWith("device:")) {
                    curDevice = t.removePrefix("device:").trim().trim('"', '\'')
                }
            }
            flush()
            return out
        }
    }
}
