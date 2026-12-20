package space.ditto.server.core.backlog

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import space.ditto.server.core.git.GitHubBacklogStore
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson

@Serializable
private data class CreateProjectReq(
    val name: String = "",
    val key: String = "",
    val repos: List<String> = emptyList(),
    val shared: Boolean = false,
    val icon: String = "",
)

@Serializable
private data class CreateItemReq(
    val project: String = "",
    val title: String = "",
    val kind: String = "task",
    val state: String = "backlog",
    val priority: String = "p2",
    val assignees: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    @SerialName("body_md") val bodyMd: String = "",
)

@Serializable
private data class PatchItemReq(
    @SerialName("base_sha") val baseSha: String? = null,
    val title: String? = null,
    val state: String? = null,
    val kind: String? = null,
    val priority: String? = null,
    val assignees: List<String>? = null,
    @SerialName("assign_add") val assignAdd: List<String>? = null,
    @SerialName("assign_remove") val assignRemove: List<String>? = null,
    val tags: List<String>? = null,
    @SerialName("tags_add") val tagsAdd: List<String>? = null,
    @SerialName("tags_remove") val tagsRemove: List<String>? = null,
    @SerialName("enum_tags") val enumTags: Map<String, String>? = null,
    val roadmap: String? = null,
    @SerialName("body_md") val bodyMd: String? = null,
)

@Serializable
private data class CommentReq(
    @SerialName("text_md") val textMd: String = "",
)

@Serializable
private data class ItemReactionReq(
    val part: String = "body",
    val emoji: String = "",
    val on: Boolean = true,
)

class BacklogRoutes(
    private val verifier: SessionVerifier,
    private val service: BacklogService,
    private val accessControl: AccessControl = AccessControl(),
) {
    fun install(routing: Routing) {
        routing.get("/api/projects") {
            call.requireMember(verifier) {
                runBacklog(call) {
                    val projects = service.listProjects()
                    call.respondJson(HttpStatusCode.OK, """{"projects":${CoreJson.encodeToString(projects)}}""")
                }
            }
        }

        routing.get("/api/projects/{id}/icon") {
            call.requireMember(verifier) {
                val id = call.parameters["id"].orEmpty()
                val icon = service.getProjectIcon(id)
                if (icon == null) {
                    call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                } else {
                    val etag = "\"${Rs256Verifier.sha256(icon.first).joinToString("") { b -> (b.toInt() and 0xff).toString(16).padStart(2, '0') }.take(16)}\""
                    call.response.header(HttpHeaders.CacheControl, "private, max-age=86400, immutable")
                    call.response.header(HttpHeaders.ETag, etag)
                    if (call.request.headers[HttpHeaders.IfNoneMatch] == etag) {
                        call.respondText("", status = HttpStatusCode.NotModified)
                    } else {
                        call.respondBytes(icon.first, ContentType.parse(icon.second), HttpStatusCode.OK)
                    }
                }
            }
        }

        routing.post("/api/projects") {
            call.requireMember(verifier) { p ->
                if (p.member.role != "owner") {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"owner required"}""")
                    return@requireMember
                }
                runBacklog(call) {
                    val req = decode<CreateProjectReq>(call)
                    val proj = service.createProject(req.name, req.key, req.repos, req.shared, req.icon)
                    call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(proj))
                }
            }
        }

        routing.get("/api/tags") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    accessControl.require(p.member.id, p.member.role, Permission.BACKLOG_READ)
                    val project = call.request.queryParameters["project"]
                    val tags = service.listItems(project = project, limit = 200)
                        .flatMap { it.tags }
                        .distinct()
                        .sorted()
                    call.respondJson(HttpStatusCode.OK, """{"tags":${CoreJson.encodeToString(tags)}}""")
                }
            }
        }

        routing.get("/api/items") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    accessControl.require(p.member.id, p.member.role, Permission.BACKLOG_READ)
                    val q = call.request.queryParameters
                    val (items, total) = service.listItemsWithTotal(
                        project = q["project"],
                        q = q["q"],
                        state = q["state"],
                        kind = q["kind"],
                        assignee = q["assignee"],
                        limit = q["limit"]?.toIntOrNull() ?: 50,
                    )
                    val encoded = CoreJson.encodeToString(items)
                    call.respondJson(HttpStatusCode.OK, """{"items":$encoded,"rows":$encoded,"total":$total}""")
                }
            }
        }

        routing.post("/api/items") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val req = decode<CreateItemReq>(call)
                    val item = service.createItem(
                        project = req.project,
                        title = req.title,
                        actorId = p.member.id,
                        kind = req.kind,
                        state = req.state,
                        priority = req.priority,
                        assignees = req.assignees,
                        tags = req.tags,
                        bodyMd = req.bodyMd,
                        actorRole = p.member.role,
                    )
                    call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(item))
                }
            }
        }

        routing.get("/api/items/{project}/{id}") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    accessControl.require(p.member.id, p.member.role, Permission.BACKLOG_READ)
                    val item = service.getItem(call.parameters["project"].orEmpty(), call.parameters["id"].orEmpty())
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.patch("/api/items/{project}/{id}") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val req = decode<PatchItemReq>(call)
                    val item = service.updateItem(
                        project = call.parameters["project"].orEmpty(),
                        id = call.parameters["id"].orEmpty(),
                        actorId = p.member.id,
                        baseSha = req.baseSha,
                        title = req.title,
                        state = req.state,
                        kind = req.kind,
                        priority = req.priority,
                        assignees = req.assignees,
                        assignAdd = req.assignAdd,
                        assignRemove = req.assignRemove,
                        tags = req.tags,
                        tagsAdd = req.tagsAdd,
                        tagsRemove = req.tagsRemove,
                        enumTags = req.enumTags,
                        roadmap = req.roadmap,
                        bodyMd = req.bodyMd,
                        actorRole = p.member.role,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.post("/api/items/{project}/{id}/approve") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val item = service.approveItem(
                        project = call.parameters["project"].orEmpty(),
                        id = call.parameters["id"].orEmpty(),
                        actorId = p.member.id,
                        actorRole = p.member.role,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.post("/api/items/{project}/{id}/comments") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val req = decode<CommentReq>(call)
                    val item = service.addComment(
                        project = call.parameters["project"].orEmpty(),
                        id = call.parameters["id"].orEmpty(),
                        actorId = p.member.id,
                        textMd = req.textMd,
                        actorRole = p.member.role,
                    )
                    call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(item))
                }
            }
        }

        routing.post("/api/items/{project}/{id}/reactions") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val req = decode<ItemReactionReq>(call)
                    val item = service.toggleReaction(
                        project = call.parameters["project"].orEmpty(),
                        id = call.parameters["id"].orEmpty(),
                        actorId = p.member.id,
                        part = req.part,
                        emoji = req.emoji,
                        on = req.on,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.post("/api/items/{project}/{id}/links") {
            call.requireMember(verifier) {
                runBacklog(call) {
                    val link = decode<ItemLink>(call)
                    val item = service.addLink(
                        project = call.parameters["project"].orEmpty(),
                        id = call.parameters["id"].orEmpty(),
                        link = link,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.delete("/api/items/{project}/{id}/links") {
            call.requireMember(verifier) {
                runBacklog(call) {
                    val link = decode<ItemLink>(call)
                    val item = service.removeLink(
                        project = call.parameters["project"].orEmpty(),
                        id = call.parameters["id"].orEmpty(),
                        url = link.url,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.get("/items/{project}/{id}") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    accessControl.require(p.member.id, p.member.role, Permission.BACKLOG_READ)
                    val rawId = call.parameters["id"].orEmpty().removeSuffix(".md")
                    val item = service.getItem(call.parameters["project"].orEmpty(), rawId)
                    call.respondText(GitHubBacklogStore.renderItemMarkdown(item), ContentType.Text.Plain, HttpStatusCode.OK)
                }
            }
        }
    }

    private suspend inline fun <reified T> decode(call: ApplicationCall): T {
        val raw = runCatching { call.receiveText() }.getOrNull().orEmpty()
        return runCatching { CoreJson.decodeFromString<T>(raw) }
            .getOrElse { throw BacklogException("invalid", "bad json") }
    }

    private suspend fun runBacklog(call: ApplicationCall, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: AccessDeniedException) {
            val err = buildJsonObject {
                put("error", "forbidden")
                put("permission", e.permission.name)
                put("message", e.message)
            }
            call.respondJson(HttpStatusCode.Forbidden, CoreJson.encodeToString(err))
        } catch (e: BacklogException) {
            val status = when (e.code) {
                "invalid", "bad_enum" -> HttpStatusCode.BadRequest
                "not_found" -> HttpStatusCode.NotFound
                "stale" -> HttpStatusCode.Conflict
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
