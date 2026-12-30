package space.ditto.server.core.chat

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.receiveBoundedText
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson

@Serializable
private data class CreateChannelReq(
    val name: String = "",
    val project: String = "",
    val topic: String = "",
    val owners: List<String> = emptyList(),
    val public: Boolean = true,
)

@Serializable
private data class PatchChannelReq(
    val topic: String? = null,
    val owners: List<String>? = null,
    val muted: Boolean? = null,
    val starred: Boolean? = null,
)

@Serializable
private data class MarkReadReq(
    val seq: Long? = null,
    val unread: Boolean = false,
)

@Serializable
private data class PostMessageReq(
    val text: String = "",
    @SerialName("thread_of") val threadOf: Long? = null,
)

@Serializable
private data class EditMessageReq(
    val text: String = "",
)

@Serializable
private data class ReactionReq(
    val emoji: String = "",
    val add: Boolean = true,
)

@Serializable
private data class PinReq(
    val seq: Long = 0L,
    val pin: Boolean = true,
)

@Serializable
private data class OpenDmReq(
    val users: List<String> = emptyList(),
)

@Serializable
private data class ChannelAgentReq(
    val agent: String = "",
)

@Serializable
private data class ResendAnnouncementReq(
    val agent: String = "",
)

@Serializable
private data class CreateAnnouncementReq(
    val kind: String = "message",
    val text: String = "",
    val item: String = "",
    @SerialName("ack_required") val ackRequired: Boolean = false,
    val recipients: List<String> = emptyList(),
    val groups: List<String> = emptyList(),
    @SerialName("dry_run") val dryRun: Boolean = false,
    val wake: Boolean = false,
)

class ChatRoutes(
    private val verifier: SessionVerifier,
    private val service: ChatService,
    private val extensions: ChatExtensions? = null,
    private val accessControl: AccessControl = AccessControl(),
) {
    fun install(routing: Routing) {
        routing.get("/api/chat/channels") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    accessControl.require(p.member.id, p.member.role, Permission.CHANNELS_READ_PUBLIC)
                    val channels = service.listChannels(p.member.id, actorRole = p.member.role)
                    val json = """{"channels":${CoreJson.encodeToString(channels)}}"""
                    call.respondJson(HttpStatusCode.OK, json)
                }
            }
        }

        routing.post("/api/chat/channels") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val req = decode<CreateChannelReq>(call)
                    val ch = service.createChannel(
                        name = req.name,
                        project = req.project,
                        topic = req.topic,
                        owners = req.owners,
                        public = req.public,
                        actorId = p.member.id,
                        actorRole = p.member.role,
                    )
                    call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(ch))
                }
            }
        }

        routing.patch("/api/chat/channels/{c}") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val c = call.parameters["c"].orEmpty()
                    val req = decode<PatchChannelReq>(call)
                    val view = service.patchChannel(c, p.member.id, req.topic, req.owners, req.muted, req.starred, actorRole = p.member.role)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(view))
                }
            }
        }

        routing.delete("/api/chat/channels/{c}") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val c = call.parameters["c"].orEmpty()
                    service.deleteChannel(c, actorRole = p.member.role, actorId = p.member.id)
                    val out = buildJsonObject {
                        put("deleted", true)
                        put("id", c)
                    }
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
                }
            }
        }

        for ((action, archived) in listOf("archive" to true, "restore" to false)) routing.post("/api/chat/channels/{c}/$action") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val ch = service.setArchived(call.parameters["c"].orEmpty(), archived, p.member.id, p.member.role)
                    val out = buildJsonObject {
                        put("id", ch.id)
                        put("archived", ch.archived)
                    }
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
                }
            }
        }

        routing.post("/api/chat/channels/{c}/read") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val c = call.parameters["c"].orEmpty()
                    val req = decode<MarkReadReq>(call)
                    val nextSeq = service.markRead(c, p.member.id, req.seq, req.unread, actorRole = p.member.role)
                    val out = buildJsonObject { put("last_read_seq", nextSeq) }
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
                }
            }
        }

        routing.post("/api/chat/channels/{c}/pins") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val c = call.parameters["c"].orEmpty()
                    val req = decode<PinReq>(call)
                    val pins = service.togglePin(c, req.seq, req.pin, actorId = p.member.id, actorRole = p.member.role)
                    call.respondJson(HttpStatusCode.OK, """{"pins":${CoreJson.encodeToString(pins)}}""")
                }
            }
        }

        routing.post("/api/chat/channels/{c}/agents") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val c = call.parameters["c"].orEmpty()
                    val req = decode<ChannelAgentReq>(call)
                    service.addChannelAgent(c, req.agent, actorId = p.member.id, actorRole = p.member.role)
                    call.respondJson(HttpStatusCode.OK, """{"ok":true}""")
                }
            }
        }

        routing.delete("/api/chat/channels/{c}/agents/{coord}") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val c = call.parameters["c"].orEmpty()
                    val coord = call.parameters["coord"].orEmpty()
                    service.removeChannelAgent(c, coord, actorId = p.member.id, actorRole = p.member.role)
                    call.respondJson(HttpStatusCode.OK, """{"ok":true}""")
                }
            }
        }

        routing.get("/api/chat/channels/{c}/messages") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    accessControl.require(p.member.id, p.member.role, Permission.CHANNELS_READ_PUBLIC)
                    val c = call.parameters["c"].orEmpty()
                    val q = call.request.queryParameters
                    val resp = service.readMessages(
                        channelId = c,
                        actorId = p.member.id,
                        before = q["before"]?.toLongOrNull(),
                        since = q["since"]?.toLongOrNull(),
                        seq = q["seq"]?.toLongOrNull(),
                        context = q["context"]?.toIntOrNull() ?: 0,
                        threadOf = q["thread"]?.toLongOrNull(),
                        limit = q["limit"]?.toIntOrNull() ?: 50,
                        unreadOnly = q["unread_only"] == "true" || q["unread_only"] == "1",
                        markRead = q["mark_read"] != "false" && q["mark_read"] != "0",
                        actorRole = p.member.role,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(resp))
                }
            }
        }

        routing.post("/api/chat/channels/{c}/messages") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val c = call.parameters["c"].orEmpty()
                    val req = decode<PostMessageReq>(call)
                    val msg = service.postMessage(c, p.member.id, req.text, req.threadOf, actorRole = p.member.role)
                    call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(msg))
                }
            }
        }

        routing.patch("/api/chat/channels/{c}/messages/{seq}") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val c = call.parameters["c"].orEmpty()
                    val seq = call.parameters["seq"]?.toLongOrNull() ?: throw ChatException("invalid", "bad seq")
                    val req = decode<EditMessageReq>(call)
                    val msg = service.editMessage(c, seq, p.member.id, req.text, actorRole = p.member.role)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(msg))
                }
            }
        }

        routing.delete("/api/chat/channels/{c}/messages/{seq}") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val c = call.parameters["c"].orEmpty()
                    val seq = call.parameters["seq"]?.toLongOrNull() ?: throw ChatException("invalid", "bad seq")
                    val msg = service.deleteMessage(c, seq, p.member.id, actorRole = p.member.role)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(msg))
                }
            }
        }

        routing.post("/api/chat/channels/{c}/messages/{seq}/reactions") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val c = call.parameters["c"].orEmpty()
                    val seq = call.parameters["seq"]?.toLongOrNull() ?: throw ChatException("invalid", "bad seq")
                    val req = decode<ReactionReq>(call)
                    val msg = service.toggleReaction(c, seq, p.member.id, req.emoji, req.add, actorRole = p.member.role)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(msg))
                }
            }
        }

        if (extensions != null) {
            routing.post("/api/chat/dms") {
                call.requireMember(verifier) { p ->
                    runChat(call) {
                        val req = decode<OpenDmReq>(call)
                        val dm = extensions.openDm(p.member.id, req.users, actorRole = p.member.role)
                        call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(dm))
                    }
                }
            }

            routing.get("/api/chat/search") {
                call.requireMember(verifier) { p ->
                    runChat(call) {
                        accessControl.require(p.member.id, p.member.role, Permission.CHANNELS_READ_PUBLIC)
                        val q = call.request.queryParameters["q"].orEmpty()
                        val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
                        val hits = extensions.search(q, limit, actorId = p.member.id, actorRole = p.member.role)
                        call.respondJson(HttpStatusCode.OK, """{"hits":${CoreJson.encodeToString(hits)}}""")
                    }
                }
            }

            routing.get("/api/chat/mentions") {
                call.requireMember(verifier) { p ->
                    runChat(call) {
                        accessControl.require(p.member.id, p.member.role, Permission.CHANNELS_READ_PUBLIC)
                        val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
                        val hits = extensions.search("@${p.member.id}", limit, actorId = p.member.id, actorRole = p.member.role)
                        val arr = kotlinx.serialization.json.buildJsonArray {
                            for (h in hits) {
                                add(buildJsonObject {
                                    put("channel", h.channel)
                                    put("seq", h.message.seq)
                                    put("thread_of", h.message.threadOf ?: 0L)
                                    put("author", h.message.author)
                                    put("at", h.message.at)
                                    put("snippet", h.message.text.take(200))
                                })
                            }
                        }
                        call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(buildJsonObject { put("hits", arr) }))
                    }
                }
            }

            routing.get("/api/chat/threads") {
                call.requireMember(verifier) { p ->
                    runChat(call) {
                        accessControl.require(p.member.id, p.member.role, Permission.CHANNELS_READ_PUBLIC)
                        val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
                        val channels = service.listChannels(p.member.id, actorRole = p.member.role)
                        val threads = mutableListOf<kotlinx.serialization.json.JsonObject>()
                        for (ch in channels) {
                            val msgs = service.readMessages(ch.id, p.member.id, limit = 200, markRead = false, actorRole = p.member.role).messages
                            val byRoot = msgs.filter { it.threadOf != null }.groupBy { it.threadOf!! }
                            val bySeq = msgs.associateBy { it.seq }
                            for ((rootSeq, replies) in byRoot) {
                                val root = bySeq[rootSeq] ?: continue
                                val last = replies.last()
                                threads += buildJsonObject {
                                    put("channel", ch.id)
                                    put("seq", root.seq)
                                    put("replies", replies.size)
                                    put("author", root.author)
                                    put("last_reply_at", last.at)
                                    put("last_author", last.author)
                                    put("snippet", root.text.take(200))
                                }
                            }
                        }
                        val out = buildJsonObject {
                            put("threads", kotlinx.serialization.json.JsonArray(threads.take(limit.coerceIn(1, 100))))
                        }
                        call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
                    }
                }
            }

            routing.get("/api/announcements") {
                call.requireMember(verifier) { p ->
                    runChat(call) {
                        accessControl.require(p.member.id, p.member.role, Permission.CHANNELS_READ_PUBLIC)
                        val author = call.request.queryParameters["author"]
                        val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 25
                        val list = extensions.listAnnouncements(author, limit, actorId = p.member.id, actorRole = p.member.role)
                        call.respondJson(HttpStatusCode.OK, """{"announcements":${CoreJson.encodeToString(list)}}""")
                    }
                }
            }

            routing.get("/api/announcements/{id}") {
                call.requireMember(verifier) { p ->
                    runChat(call) {
                        accessControl.require(p.member.id, p.member.role, Permission.CHANNELS_READ_PUBLIC)
                        val id = call.parameters["id"].orEmpty()
                        val rec = extensions.getAnnouncement(id, actorId = p.member.id, actorRole = p.member.role)
                        val receiptList = mutableListOf<kotlinx.serialization.json.JsonObject>()
                        for (target in rec.recipients) {
                            val state = when {
                                target in rec.ackedBy -> "acked"
                                target in rec.readBy -> "read"
                                else -> extensions.resolveAnnouncementReceiptState(rec.id, target)?.takeIf { it.isNotBlank() } ?: "delivered"
                            }
                            val kind = if (extensions.isRobotTarget(target)) "coordinator" else "member"
                            receiptList += buildJsonObject {
                                put("user", target)
                                put("target", target)
                                put("kind", kind)
                                put("state", state)
                            }
                        }
                        val out = """{"announcement":${CoreJson.encodeToString(rec)},"receipts":${CoreJson.encodeToString(JsonArray(receiptList))}}"""
                        call.respondJson(HttpStatusCode.OK, out)
                    }
                }
            }

            routing.post("/api/announcements") {
                call.requireMember(verifier) { p ->
                    runChat(call) {
                        accessControl.require(p.member.id, p.member.role, Permission.ANNOUNCEMENTS_SEND)
                        val req = decode<CreateAnnouncementReq>(call)
                        val rawResolved = extensions.resolveAnnouncementRecipients(req.recipients, req.groups)
                        val canReadRobots = accessControl.can(p.member.id, p.member.role, Permission.ROBOTS_READ)
                        val resolved = if (canReadRobots) {
                            rawResolved
                        } else {
                            rawResolved.filter { target -> !extensions.isRobotTarget(target) }
                        }
                        if (req.dryRun) {
                            var coordCount = 0
                            for (target in resolved) {
                                if (extensions.isRobotTarget(target)) coordCount++
                            }
                            val preview = buildJsonObject {
                                put("recipients", JsonArray(resolved.map { JsonPrimitive(it) }))
                                put("people", resolved.size - coordCount)
                                put("coordinators", coordCount)
                                put("paused", JsonArray(emptyList()))
                                put("paused_agents", JsonArray(emptyList()))
                                put("too_many", resolved.size > 100)
                            }
                            call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(preview))
                            return@runChat
                        }
                        val rec = extensions.createAnnouncement(
                            author = p.member.id,
                            kind = req.kind,
                            text = req.text,
                            item = req.item,
                            ackRequired = req.ackRequired,
                            recipients = resolved,
                        )
                        val receiptList = mutableListOf<kotlinx.serialization.json.JsonObject>()
                        for (target in rec.recipients) {
                            val state = extensions.resolveAnnouncementReceiptState(rec.id, target)?.takeIf { it.isNotBlank() } ?: "delivered"
                            val kind = if (extensions.isRobotTarget(target)) "coordinator" else "member"
                            receiptList += buildJsonObject {
                                put("user", target)
                                put("target", target)
                                put("kind", kind)
                                put("state", state)
                            }
                        }
                        val out = """{"id":${CoreJson.encodeToString(rec.id)},"announcement":${CoreJson.encodeToString(rec)},"receipts":${CoreJson.encodeToString(JsonArray(receiptList))}}"""
                        call.respondJson(HttpStatusCode.Created, out)
                    }
                }
            }

            routing.post("/api/announcements/{id}/resend") {
                call.requireMember(verifier) { p ->
                    runChat(call) {
                        accessControl.require(p.member.id, p.member.role, Permission.ROBOTS_MANAGE)
                        val id = call.parameters["id"].orEmpty()
                        val req = decode<ResendAnnouncementReq>(call)
                        val cleanAgent = req.agent.trim()
                        if (cleanAgent.isEmpty()) {
                            throw ChatException("invalid", "agent is required")
                        }
                        val rec = extensions.findAnnouncement(id)
                            ?: throw ChatException("not_found", "announcement $id not found")
                        val target = rec.recipients.firstOrNull { it.equals(cleanAgent, ignoreCase = true) }
                            ?: throw ChatException("invalid", "agent $cleanAgent is not a recipient of announcement $id")
                        if (!extensions.hasAnnouncementResendHandler()) {
                            call.respondJson(HttpStatusCode.ServiceUnavailable, """{"error":"unavailable"}""")
                            return@runChat
                        }
                        val receipt = extensions.invokeAnnouncementResend(rec.id, target, rec.text, rec.author)
                            ?: buildJsonObject {
                                put("ok", true)
                                put("user", target)
                                put("state", "delivered")
                            }
                        call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(receipt))
                    }
                }
            }

            routing.post("/api/announcements/{id}/read") {
                call.requireMember(verifier) { p ->
                    runChat(call) {
                        accessControl.require(p.member.id, p.member.role, Permission.CHANNELS_READ_PUBLIC)
                        val id = call.parameters["id"].orEmpty()
                        val rec = extensions.markAnnouncement(id, p.member.id, ack = false, actorRole = p.member.role)
                        call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(rec))
                    }
                }
            }

            routing.post("/api/announcements/{id}/ack") {
                call.requireMember(verifier) { p ->
                    runChat(call) {
                        accessControl.require(p.member.id, p.member.role, Permission.CHANNELS_READ_PUBLIC)
                        val id = call.parameters["id"].orEmpty()
                        val rec = extensions.markAnnouncement(id, p.member.id, ack = true, actorRole = p.member.role)
                        call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(rec))
                    }
                }
            }
        }
    }
}

internal suspend inline fun <reified T> decode(call: ApplicationCall): T {
    val raw = call.receiveBoundedText(64 * 1024)
        ?: throw ChatException("too_large", "request body too large")
    return runCatching { CoreJson.decodeFromString<T>(raw) }
        .getOrElse { throw ChatException("invalid", "bad json") }
}

/** Runs [block] and answers a refusal as JSON. */
internal suspend fun runChat(call: ApplicationCall, block: suspend () -> Unit) {
    try {
        block()
    } catch (e: AccessDeniedException) {
        val err = buildJsonObject {
            put("error", "forbidden")
            put("permission", e.permission.name)
            put("message", e.message)
        }
        call.respondJson(HttpStatusCode.Forbidden, CoreJson.encodeToString(err))
    } catch (e: ChatException) {
        val status = when (e.code) {
            "not_found" -> HttpStatusCode.NotFound
            "forbidden" -> HttpStatusCode.Forbidden
            "invalid" -> HttpStatusCode.BadRequest
            "too_large" -> HttpStatusCode.PayloadTooLarge
            "too_many" -> HttpStatusCode.TooManyRequests
            else -> HttpStatusCode.InternalServerError
        }
        val err = buildJsonObject {
            put("error", e.code)
            put("message", e.message)
        }
        call.respondJson(status, CoreJson.encodeToString(err))
    }
}
