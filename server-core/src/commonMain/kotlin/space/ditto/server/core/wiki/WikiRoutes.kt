package space.ditto.server.core.wiki

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson

@Serializable
private data class PutWikiPageReq(
    @SerialName("body_md") val bodyMd: String = "",
    @SerialName("base_sha") val baseSha: String? = null,
)

@Serializable
private data class MoveWikiPageReq(
    val path: String = "",
    @SerialName("new_path") val newPath: String = "",
    @SerialName("base_sha") val baseSha: String? = null,
)

class WikiRoutes(
    private val verifier: SessionVerifier,
    private val service: WikiService,
) {
    fun install(routing: Routing) {
        routing.get("/api/wiki/spaces") {
            call.requireMember(verifier) {
                runWiki(call) {
                    val spaces = service.listSpaces()
                    call.respondJson(HttpStatusCode.OK, """{"spaces":${CoreJson.encodeToString(spaces)}}""")
                }
            }
        }

        routing.get("/api/wiki/search") {
            call.requireMember(verifier) {
                runWiki(call) {
                    val q = call.request.queryParameters["q"].orEmpty()
                    val space = call.request.queryParameters["space"]
                    val hits = service.search(q, space)
                    call.respondJson(HttpStatusCode.OK, """{"pages":${CoreJson.encodeToString(hits)}}""")
                }
            }
        }

        routing.get("/api/wiki/{space}/tree") {
            call.requireMember(verifier) {
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    val prefix = call.request.queryParameters["prefix"].orEmpty()
                    val pages = service.tree(space, prefix)
                    call.respondJson(HttpStatusCode.OK, """{"pages":${CoreJson.encodeToString(pages)}}""")
                }
            }
        }

        routing.get("/api/wiki/{space}/pages/{path...}") {
            call.requireMember(verifier) {
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    val path = call.parameters.getAll("path")?.joinToString("/").orEmpty()
                    val page = service.getPage(space, path)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(page))
                }
            }
        }

        routing.put("/api/wiki/{space}/pages/{path...}") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    val path = call.parameters.getAll("path")?.joinToString("/").orEmpty()
                    val req = decode<PutWikiPageReq>(call)
                    val page = service.putPage(space, path, req.bodyMd, p.member.id, req.baseSha)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(page))
                }
            }
        }

        routing.delete("/api/wiki/{space}/pages/{path...}") {
            call.requireMember(verifier) {
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    val path = call.parameters.getAll("path")?.joinToString("/").orEmpty()
                    val baseSha = call.request.queryParameters["base_sha"]
                    service.deletePage(space, path, baseSha)
                    call.respondJson(HttpStatusCode.OK, """{"deleted":true}""")
                }
            }
        }

        routing.post("/api/wiki/{space}/move") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    val req = decode<MoveWikiPageReq>(call)
                    val moved = service.movePage(space, req.path, req.newPath, p.member.id, req.baseSha)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(moved))
                }
            }
        }
    }

    private suspend inline fun <reified T> decode(call: ApplicationCall): T {
        val raw = runCatching { call.receiveText() }.getOrNull().orEmpty()
        return runCatching { CoreJson.decodeFromString<T>(raw) }
            .getOrElse { throw WikiException("invalid", "bad json") }
    }

    private suspend fun runWiki(call: ApplicationCall, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: WikiException) {
            val status = when (e.code) {
                "invalid" -> HttpStatusCode.BadRequest
                "not_found" -> HttpStatusCode.NotFound
                "stale", "exists" -> HttpStatusCode.Conflict
                "too_large" -> HttpStatusCode.PayloadTooLarge
                else -> HttpStatusCode.InternalServerError
            }
            val err = buildJsonObject {
                put("error", e.code)
                put("message", e.message)
            }
            call.respondJson(status, CoreJson.encodeToString(err))
        }
    }
}
