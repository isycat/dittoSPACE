package space.ditto.server.core.subscriptions

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.core.SubscriptionCommand
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.chat.ChatException
import space.ditto.server.core.chat.decode
import space.ditto.server.core.chat.runChat
import space.ditto.server.core.receiveBoundedText

@Serializable
private data class AddSourceReq(val name: String = "", val description: String = "")

@Serializable
private data class SubscriptionKey(val source: String = "", @SerialName("package") val packageId: String = "")

@Serializable
private data class SubscribeReq(
    val source: String = "",
    @SerialName("package") val packageId: String = "",
    val snapshots: Boolean = false,
    val mention: String = "",
    /** The subscription this one takes the place of, when an edit changed the source or package. */
    val replaces: SubscriptionKey? = null,
)

@Serializable
private data class EventReq(
    @SerialName("package") val packageId: String = "",
    val version: String = "",
    val link: String = "",
)

/**
 * Sources (`/api/sources`), a channel's subscriptions (`/api/chat/channels/{c}/subscriptions`), and the address a
 * source sends its events to: `POST /events/{source}` with its secret as bearer token.
 */
class SubscriptionRoutes(
    private val verifier: SessionVerifier,
    private val service: SubscriptionService,
    private val publicOrigin: String = "",
) {
    fun install(routing: Routing) {
        routing.get("/api/sources") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val list = service.listSources(actor(p))
                    call.respondJson(
                        HttpStatusCode.OK,
                        CoreJson.encodeToString(buildJsonObject { put("sources", buildJsonArray { list.forEach { add(view(it)) } }) }),
                    )
                }
            }
        }

        routing.post("/api/sources") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val req = decode<AddSourceReq>(call)
                    val (source, secret) = service.addSource(actor(p), req.name, req.description)
                    call.respondSecret(HttpStatusCode.Created, source, secret)
                }
            }
        }

        routing.post("/api/sources/{name}/secret") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val (source, secret) = service.renewSecret(actor(p), call.parameters["name"].orEmpty())
                    call.respondSecret(HttpStatusCode.OK, source, secret)
                }
            }
        }

        routing.delete("/api/sources/{name}") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    service.removeSource(actor(p), call.parameters["name"].orEmpty())
                    call.respondJson(HttpStatusCode.OK, """{"deleted":true}""")
                }
            }
        }

        routing.get("/api/chat/channels/{c}/subscriptions") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val list = service.listSubscriptions(actor(p), call.parameters["c"].orEmpty())
                    call.respondJson(
                        HttpStatusCode.OK,
                        CoreJson.encodeToString(buildJsonObject { put("subscriptions", buildJsonArray { list.forEach { add(view(it)) } }) }),
                    )
                }
            }
        }

        routing.put("/api/chat/channels/{c}/subscriptions") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val req = decode<SubscribeReq>(call)
                    val saved = service.subscribe(
                        actor = actor(p),
                        channel = call.parameters["c"].orEmpty(),
                        wanted = SubscriptionCommand.Subscribe(req.source, req.packageId.trim(), req.snapshots, req.mention),
                        replaces = req.replaces?.let { it.source to it.packageId },
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(view(saved)))
                }
            }
        }

        routing.delete("/api/chat/channels/{c}/subscriptions") {
            call.requireMember(verifier) { p ->
                runChat(call) {
                    val q = call.request.queryParameters
                    val gone = service.unsubscribe(
                        actor(p), call.parameters["c"].orEmpty(), q["source"].orEmpty(), q["package"].orEmpty(),
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(view(gone)))
                }
            }
        }

        routing.post("/events/{source}") {
            runChat(call) { receive(call) }
        }
    }

    private suspend fun receive(call: ApplicationCall) {
        val source = call.parameters["source"].orEmpty()
        val auth = call.request.headers[HttpHeaders.Authorization].orEmpty()
        val secret = if (auth.startsWith("Bearer ", ignoreCase = true)) auth.substring(7).trim() else ""
        if (secret.isEmpty() || !service.authenticate(source, secret)) {
            call.respondJson(HttpStatusCode.Unauthorized, """{"error":"unauthorized","message":"unknown source or wrong secret"}""")
            return
        }
        val raw = call.receiveBoundedText(MAX_EVENT_BYTES) ?: throw ChatException("too_large", "an event is at most $MAX_EVENT_BYTES bytes")
        val event = runCatching { CoreJson.decodeFromString<EventReq>(raw) }.getOrElse { throw ChatException("invalid", "bad json") }
        val result = service.receive(source, event.packageId, event.version, event.link)
        call.respondJson(
            HttpStatusCode.OK,
            CoreJson.encodeToString(
                buildJsonObject {
                    put("duplicate", result.duplicate)
                    put("posted", result.posted)
                },
            ),
        )
    }

    private fun actor(p: MemberPrincipal) = SubscriptionActor(p.member.id, p.member.role, p.member.name)

    private suspend fun ApplicationCall.respondSecret(status: HttpStatusCode, source: SourceRecord, secret: String) {
        respondJson(
            status,
            CoreJson.encodeToString(
                buildJsonObject {
                    put("source", view(source))
                    // Empty origin: the web app puts its own in front.
                    put("address", "${publicOrigin.trimEnd('/')}/events/${source.name}")
                    put("secret", secret)
                },
            ),
        )
    }

    private fun view(s: SourceRecord): JsonObject = buildJsonObject {
        put("name", s.name)
        put("description", s.description)
        put("last_event_at", s.lastEventAt)
        put("configured", s.configured)
        put("channels", service.channelsFollowing(s.name))
        put(
            "packages",
            buildJsonArray {
                for (p in s.packages) {
                    add(buildJsonObject { put("id", p.id); put("latest", p.release.ifEmpty { p.snapshot }) })
                }
            },
        )
    }

    private fun view(s: SubscriptionRecord): JsonObject = buildJsonObject {
        put("source", s.source)
        put("package", s.packageId)
        put("snapshots", s.snapshots)
        put("mention", s.mention)
    }

    private companion object {
        const val MAX_EVENT_BYTES = 8 * 1024
    }
}
