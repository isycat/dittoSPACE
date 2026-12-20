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
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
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
    private val accessControl: AccessControl = AccessControl(),
) {
    private fun isPublicPath(path: String): Boolean {
        val clean = path.trim().trim('/')
        return clean == "public" || clean.startsWith("public/")
    }

    private suspend fun requireWikiRead(p: MemberPrincipal): Boolean {
        if (accessControl.can(p.member.id, p.member.role, Permission.WIKI_READ_PRIVATE)) return true
        accessControl.require(p.member.id, p.member.role, Permission.WIKI_READ_PUBLIC)
        return false
    }

    fun install(routing: Routing) {
        routing.get("/api/wiki/spaces") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val canPrivate = requireWikiRead(p)
                    val spaces = if (canPrivate) {
                        service.listSpaces()
                    } else {
                        service.allPages()
                            .filter { isPublicPath(it.path) }
                            .groupBy { it.space }
                            .entries
                            .sortedBy { it.key }
                            .map { (sp, list) -> WikiSpaceInfo(space = sp, pageCount = list.size) }
                    }
                    call.respondJson(HttpStatusCode.OK, """{"spaces":${CoreJson.encodeToString(spaces)}}""")
                }
            }
        }

        routing.get("/api/wiki/recent") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val canPrivate = requireWikiRead(p)
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 12
                    val pages = service.recent(limit = 50)
                        .filter { canPrivate || isPublicPath(it.path) }
                        .take(limit.coerceIn(1, 50))
                    call.respondJson(HttpStatusCode.OK, """{"pages":${CoreJson.encodeToString(pages)}}""")
                }
            }
        }

        routing.get("/api/wiki/search") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val canPrivate = requireWikiRead(p)
                    val q = call.request.queryParameters["q"].orEmpty()
                    val space = call.request.queryParameters["space"]
                    val hits = service.search(q, space).filter { canPrivate || isPublicPath(it.path) }
                    call.respondJson(HttpStatusCode.OK, """{"pages":${CoreJson.encodeToString(hits)}}""")
                }
            }
        }

        routing.get("/api/wiki/{space}/tree") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val canPrivate = requireWikiRead(p)
                    val space = call.parameters["space"].orEmpty()
                    val prefix = call.request.queryParameters["prefix"].orEmpty()
                    val pages = service.tree(space, prefix).filter { canPrivate || isPublicPath(it.path) }
                    call.respondJson(HttpStatusCode.OK, """{"pages":${CoreJson.encodeToString(pages)}}""")
                }
            }
        }

        routing.get("/api/wiki/{space}/pages/{path...}") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val canPrivate = requireWikiRead(p)
                    val space = call.parameters["space"].orEmpty()
                    val path = call.parameters.getAll("path")?.joinToString("/").orEmpty()
                    if (!canPrivate && !isPublicPath(path)) {
                        throw AccessDeniedException(Permission.WIKI_READ_PRIVATE, "private wiki page requires WIKI_READ_PRIVATE")
                    }
                    val page = service.getPage(space, path)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(page))
                }
            }
        }

        routing.put("/api/wiki/{space}/pages/{path...}") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    accessControl.require(p.member.id, p.member.role, Permission.WIKI_WRITE)
                    val space = call.parameters["space"].orEmpty()
                    val path = call.parameters.getAll("path")?.joinToString("/").orEmpty()
                    val req = decode<PutWikiPageReq>(call)
                    val page = service.putPage(space, path, req.bodyMd, p.member.id, req.baseSha)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(page))
                }
            }
        }

        routing.delete("/api/wiki/{space}/pages/{path...}") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    accessControl.require(p.member.id, p.member.role, Permission.WIKI_WRITE)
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
                    accessControl.require(p.member.id, p.member.role, Permission.WIKI_WRITE)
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
        } catch (e: AccessDeniedException) {
            val err = buildJsonObject {
                put("error", "forbidden")
                put("permission", e.permission.name)
                put("message", e.message)
            }
            call.respondJson(HttpStatusCode.Forbidden, CoreJson.encodeToString(err))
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
