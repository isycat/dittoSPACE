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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import space.ditto.core.ProjectDto
import space.ditto.server.core.OutsideLimits
import space.ditto.server.core.OutsideRefusal
import space.ditto.server.core.respondOutsideRefusal
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.receiveBoundedText
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.chat.ChatService

@Serializable
private data class CreateProjectReq(
    val name: String = "",
    val key: String = "",
    val repos: List<String> = emptyList(),
    val shared: Boolean = false,
    val private: Boolean = false,
    val icon: String = "",
    val status: String = "active",
    @SerialName("custom_fields") val customFields: Map<String, String> = emptyMap(),
    val description: String = "",
    val tags: List<String> = emptyList(),
    @SerialName("roadmap_enabled") val roadmapEnabled: Boolean = true,
)

@Serializable
private data class PatchProjectReq(
    val name: String? = null,
    val repos: List<String>? = null,
    @SerialName("tracked_branches") val trackedBranches: List<String>? = null,
    @SerialName("tracked_tags") val trackedTags: List<String>? = null,
    @SerialName("pr_merge_closes") val prMergeCloses: Boolean? = null,
    val private: Boolean? = null,
    val icon: String? = null,
    @SerialName("icon_kind") val iconKind: String? = null,
    @SerialName("icon_value") val iconValue: String? = null,
    val status: String? = null,
    @SerialName("custom_fields") val customFields: Map<String, String>? = null,
    val description: String? = null,
    val tags: List<String>? = null,
    @SerialName("roadmap_enabled") val roadmapEnabled: Boolean? = null,
    @SerialName("public_site") val publicSite: Boolean? = null,
)

@Serializable
private data class PublicReq(@SerialName("public") val isPublic: Boolean)

@Serializable
private data class CreateItemReq(
    val project: String = "",
    val title: String = "",
    val kind: String = "task",
    val state: String = "backlog",
    val priority: String = "p2",
    val assignees: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val roadmap: String = "",
    val deadline: String = "",
    @SerialName("body_md") val bodyMd: String = "",
    @SerialName("linked_project") val linkedProject: String = "",
)

@Serializable
private data class MigrateItemReq(
    val roadmap: String? = null,
    val prefix: String? = null,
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
    val deadline: String? = null,
    @SerialName("body_md") val bodyMd: String? = null,
    @SerialName("rank_before") val rankBefore: String? = null,
    @SerialName("rank_after") val rankAfter: String? = null,
    @SerialName("linked_project") val linkedProject: String? = null,
)

@Serializable
private data class ApproveReq(
    /** From `GET /api/items/{project}/{id}/review`. */
    val version: String = "",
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
    private val chat: ChatService? = null,
    private val limits: OutsideLimits = OutsideLimits(),
) {
    private suspend fun countIfFromOutside(p: MemberPrincipal, project: String) {
        val scope = project.trim().lowercase().takeIf { it.isNotEmpty() }
        if (accessControl.can(p.member.id, p.member.role, Permission.ITEMS_CREATE_APPROVED, project = scope)) return
        limits.item(p.member.id, author = p.member.id, backlog = service)
    }

    init {
        if (chat != null && !chat.hasProjectsProvider) {
            chat.setProjectsProvider { service.listProjects().map { it.id } }
            service.addProjectListener { project -> chat.syncProjectChannel(project.id) }
        }
    }
    private suspend fun resolveProject(dto: ProjectDto): ProjectDto {
        val isPriv = accessControl.isProjectPrivate(dto.id, dto.private)
        return dto.copy(private = isPriv)
    }

    private suspend fun findProject(projectId: String): ProjectDto? {
        val clean = projectId.trim()
        if (clean.isEmpty()) return null
        val raw = service.listProjects().firstOrNull {
            it.id.equals(clean, ignoreCase = true) || it.key.equals(clean, ignoreCase = true)
        } ?: return null
        return resolveProject(raw)
    }

    private suspend fun canRestore(p: MemberPrincipal, deleted: ProjectDto): Boolean =
        accessControl.can(p.member.id, p.member.role, Permission.PROJECTS_DELETE, project = deleted.id) &&
            accessControl.couldViewProject(p.member.id, p.member.role, deleted.id, deleted.private)

    private suspend fun requireProjectAccess(p: MemberPrincipal, projectId: String) {
        val clean = SecurityValidators.safePathSegment(projectId.trim())
            ?: throw BacklogException("invalid", "invalid project id")
        val proj = findProject(clean)
        val resolvedId = proj?.id ?: clean
        val isPriv = accessControl.isProjectPrivate(resolvedId, proj?.private ?: false)
        accessControl.requireProjectView(p.member.id, p.member.role, resolvedId, isPriv)
    }

    private suspend fun canViewProjectId(
        p: MemberPrincipal,
        projectId: String,
        projectsById: Map<String, ProjectDto>,
    ): Boolean {
        val norm = projectId.trim().lowercase()
        val proj = projectsById[norm]
        val resolvedId = proj?.id ?: norm
        val isPriv = accessControl.isProjectPrivate(resolvedId, proj?.private ?: false)
        return accessControl.canViewProject(p.member.id, p.member.role, resolvedId, isPriv)
    }

    private fun itemsFor(p: MemberPrincipal): BacklogView = service.seenBy(p.member.id, p.member.role)

    private fun encodeItemRow(item: ItemRecord): JsonObject {
        val base = CoreJson.encodeToJsonElement(ItemRecord.serializer(), item).jsonObject
        if (!item.kind.equals("project", ignoreCase = true)) return base
        val preview = BacklogService.projectItemDescriptionPreview(item.bodyMd).ifEmpty { item.boardDescription }
        return JsonObject(base + ("description" to JsonPrimitive(preview)))
    }

    fun install(routing: Routing) {
        routing.get("/api/projects") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val projects = service.listProjects()
                        .map { resolveProject(it) }
                        .filter { accessControl.canViewProject(p.member.id, p.member.role, it.id, it.private) }
                    call.respondJson(HttpStatusCode.OK, """{"projects":${CoreJson.encodeToString(projects)}}""")
                }
            }
        }

        routing.get("/api/deleted-projects") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val projects = service.listDeletedProjects().filter { canRestore(p, it) }
                    call.respondJson(HttpStatusCode.OK, """{"projects":${CoreJson.encodeToString(projects)}}""")
                }
            }
        }

        routing.delete("/api/projects/{id}") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = findProject(call.parameters["id"].orEmpty())
                        ?.takeIf { accessControl.canViewProject(p.member.id, p.member.role, it.id, it.private) }
                        ?: throw BacklogException("not_found", "project not found")
                    accessControl.require(p.member.id, p.member.role, Permission.PROJECTS_DELETE, project = project.id)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(service.deleteProject(project.id, p.member.id)))
                }
            }
        }

        routing.post("/api/projects/{id}/restore") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val id = call.parameters["id"].orEmpty()
                    val project = service.listDeletedProjects().firstOrNull { it.id.equals(id, ignoreCase = true) && canRestore(p, it) }
                        ?: throw BacklogException("not_found", "no deleted project $id")
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(resolveProject(service.restoreProject(project.id))))
                }
            }
        }

        routing.get("/api/projects/{id}/icon") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val id = call.parameters["id"].orEmpty()
                    requireProjectAccess(p, id)
                    val icon = service.getProjectIcon(id)
                    if (icon == null) {
                        call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                    } else {
                        val etag = "\"${Rs256Verifier.sha256(icon.first).joinToString("") { b -> (b.toInt() and 0xff).toString(16).padStart(2, '0') }.take(16)}\""
                        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400, immutable")
                        call.response.header(HttpHeaders.ETag, etag)
                        call.response.header("X-Content-Type-Options", "nosniff")
                        call.response.header("Content-Security-Policy", "sandbox; default-src 'none'")
                        if (call.request.headers[HttpHeaders.IfNoneMatch] == etag) {
                            call.respondText("", status = HttpStatusCode.NotModified)
                        } else {
                            call.respondBytes(icon.first, ContentType.parse(icon.second), HttpStatusCode.OK)
                        }
                    }
                }
            }
        }

        routing.post("/api/projects") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    accessControl.require(p.member.id, p.member.role, Permission.PROJECTS_WRITE)
                    val req = decode<CreateProjectReq>(call)
                    if (req.private) {
                        accessControl.require(p.member.id, p.member.role, Permission.PROJECTS_VISIBILITY)
                    }
                    val proj = service.createProject(
                        name = req.name,
                        key = req.key,
                        repos = req.repos,
                        shared = req.shared,
                        icon = req.icon,
                        status = req.status,
                        customFields = req.customFields,
                        description = req.description,
                        tags = req.tags,
                        private = req.private,
                        actorId = p.member.id,
                        roadmapEnabled = req.roadmapEnabled,
                    )
                    call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(resolveProject(proj)))
                }
            }
        }

        routing.patch("/api/projects/{id}") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val id = call.parameters["id"].orEmpty()
                    val req = decode<PatchProjectReq>(call)
                    val scope = id.trim().lowercase().takeIf { it.isNotEmpty() }
                    val wantsVisibility = req.private != null || req.publicSite != null
                    val wantsIcon = req.icon != null || req.iconKind != null || req.iconValue != null
                    val wantsOther = req.name != null || req.repos != null || req.trackedBranches != null || req.trackedTags != null || req.prMergeCloses != null ||
                        req.status != null || req.customFields != null ||
                        req.description != null || req.tags != null || req.roadmapEnabled != null
                    if (wantsVisibility) {
                        accessControl.require(p.member.id, p.member.role, Permission.PROJECTS_VISIBILITY, project = scope)
                    }
                    if (wantsIcon) {
                        accessControl.require(p.member.id, p.member.role, Permission.PROJECT_ICON_WRITE, project = scope)
                    }
                    if (wantsOther || (!wantsVisibility && !wantsIcon)) {
                        accessControl.require(p.member.id, p.member.role, Permission.PROJECTS_WRITE, project = scope)
                    }
                    val existing = findProject(id) ?: throw BacklogException("not_found", "project $id not found")
                    if (req.publicSite == true && (req.private ?: existing.private)) {
                        throw BacklogException("invalid", "a private project can't be on the public site")
                    }
                    if (req.private != null) {
                        accessControl.setProjectPrivate(existing.id, req.private, p.member.id)
                    }
                    val resolvedIcon = when {
                        req.icon != null -> req.icon
                        req.iconValue != null -> req.iconValue
                        req.iconKind?.equals("none", ignoreCase = true) == true -> ""
                        else -> null
                    }
                    val updated = if (wantsOther || wantsVisibility || wantsIcon) {
                        service.updateProject(
                            id = existing.id,
                            name = req.name,
                            repos = req.repos,
                            trackedBranches = req.trackedBranches,
                            trackedTags = req.trackedTags,
                            prMergeCloses = req.prMergeCloses,
                            private = req.private,
                            icon = resolvedIcon,
                            status = req.status,
                            customFields = req.customFields,
                            description = req.description,
                            tags = req.tags,
                            roadmapEnabled = req.roadmapEnabled,
                            // A project that stops being private goes on the public site only when that is asked for too.
                            publicSite = if (existing.private || req.private == true) req.publicSite == true && req.private == false else req.publicSite,
                        )
                    } else {
                        existing
                    }
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(resolveProject(updated)))
                }
            }
        }

        routing.get("/api/tags") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.request.queryParameters["project"]?.takeIf { it.isNotBlank() }
                    accessControl.require(p.member.id, p.member.role, Permission.BACKLOG_READ, project = project)
                    val projectsById = service.listProjects().associateBy { it.id.lowercase() }
                    val items = if (project != null) {
                        requireProjectAccess(p, project)
                        itemsFor(p).listItems(project = project, limit = 200)
                    } else {
                        itemsFor(p).listItems(project = null, limit = 200)
                            .filter { canViewProjectId(p, it.project, projectsById) }
                    }
                    val tags = buildList {
                        for (item in items) {
                            addAll(item.tags)
                            if (item.kind.equals("project", ignoreCase = true) && item.linkedProject.isNotBlank()) {
                                val linked = projectsById[item.linkedProject.lowercase()]
                                if (linked != null && canViewProjectId(p, linked.id, projectsById)) {
                                    addAll(linked.tags)
                                }
                            }
                        }
                    }.distinct().sorted()
                    call.respondJson(HttpStatusCode.OK, """{"tags":${CoreJson.encodeToString(tags)}}""")
                }
            }
        }

        routing.get("/api/items") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val q = call.request.queryParameters
                    val project = q["project"]?.takeIf { it.isNotBlank() }
                    accessControl.require(p.member.id, p.member.role, Permission.BACKLOG_READ, project = project)
                    val requestedLimit = q["limit"]?.toIntOrNull() ?: 50
                    val (items, total) = if (q["approval"] == "waiting") {
                        if (project == null) throw BacklogException("invalid", "project is required")
                        requireProjectAccess(p, project)
                        val projectId = findProject(project)?.id ?: project
                        itemsFor(p).listUnapproved(projectId).let { it to it.size }
                    } else if (project != null) {
                        requireProjectAccess(p, project)
                        itemsFor(p).listItemsWithTotal(
                            project = project,
                            q = q["q"],
                            state = q["state"],
                            kind = q["kind"],
                            assignee = q["assignee"],
                            limit = requestedLimit,
                            tag = q["tag"],
                        )
                    } else {
                        val projectsById = service.listProjects().associateBy { it.id.lowercase() }
                        val allCandidate = itemsFor(p).listItemsWithTotal(
                            project = null,
                            q = q["q"],
                            state = q["state"],
                            kind = q["kind"],
                            assignee = q["assignee"],
                            limit = 200,
                            tag = q["tag"],
                        ).first
                        val visible = allCandidate.filter { canViewProjectId(p, it.project, projectsById) }
                        visible.take(requestedLimit.coerceIn(1, 200)) to visible.size
                    }
                    val encoded = CoreJson.encodeToString(JsonArray(items.map(::encodeItemRow)))
                    call.respondJson(HttpStatusCode.OK, """{"items":$encoded,"rows":$encoded,"total":$total}""")
                }
            }
        }

        routing.post("/api/items") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val req = decode<CreateItemReq>(call)
                    requireProjectAccess(p, req.project)
                    countIfFromOutside(p, req.project)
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
                        roadmap = req.roadmap,
                        deadline = req.deadline,
                        linkedProject = req.linkedProject,
                    )
                    call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(item))
                }
            }
        }

        routing.post("/api/items/{project}") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val pathProject = call.parameters["project"].orEmpty().trim()
                    val req = decode<CreateItemReq>(call)
                    val targetProject = pathProject.ifEmpty { req.project }
                    requireProjectAccess(p, targetProject)
                    countIfFromOutside(p, targetProject)
                    val item = service.createItem(
                        project = targetProject,
                        title = req.title,
                        actorId = p.member.id,
                        kind = req.kind,
                        state = req.state,
                        priority = req.priority,
                        assignees = req.assignees,
                        tags = req.tags,
                        bodyMd = req.bodyMd,
                        actorRole = p.member.role,
                        roadmap = req.roadmap,
                        deadline = req.deadline,
                        linkedProject = req.linkedProject,
                    )
                    call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(item))
                }
            }
        }

        routing.get("/api/items/{project}/{id}") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    val id = call.parameters["id"].orEmpty()
                    if (SecurityValidators.safePathSegment(id.trim()) == null) {
                        throw BacklogException("invalid", "invalid item id")
                    }
                    requireProjectAccess(p, project)
                    accessControl.require(p.member.id, p.member.role, Permission.BACKLOG_READ, project = project.trim())
                    val item = itemsFor(p).getItem(project.trim(), id.trim())
                    requireProjectAccess(p, item.project)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.patch("/api/items/{project}/{id}") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireProjectAccess(p, project)
                    val req = decode<PatchItemReq>(call)
                    val item = itemsFor(p).updateItem(
                        project = project,
                        id = call.parameters["id"].orEmpty(),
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
                        deadline = req.deadline,
                        bodyMd = req.bodyMd,
                        rankBefore = req.rankBefore,
                        rankAfter = req.rankAfter,
                        linkedProject = req.linkedProject,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.delete("/api/items/{project}/{id}") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    val id = call.parameters["id"].orEmpty()
                    if (SecurityValidators.safePathSegment(id.trim()) == null) {
                        throw BacklogException("invalid", "invalid item id")
                    }
                    requireProjectAccess(p, project)
                    val deleted = itemsFor(p).deleteItem(
                        project = project.trim(),
                        id = id.trim(),
                    )
                    val resp = buildJsonObject {
                        put("ok", true)
                        put("id", deleted.id)
                        put("project", deleted.project)
                    }
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(resp))
                }
            }
        }

        routing.get("/api/items/{project}/{id}/review") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireProjectAccess(p, project)
                    val item = service.itemForReview(project, call.parameters["id"].orEmpty(), p.member.id, p.member.role)
                    val resp = buildJsonObject {
                        put("version", BacklogService.reviewVersion(item))
                        put("item", CoreJson.encodeToJsonElement(ItemRecord.serializer(), item))
                    }
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(resp))
                }
            }
        }

        routing.post("/api/items/{project}/{id}/approve") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireProjectAccess(p, project)
                    val req = decode<ApproveReq>(call)
                    accessControl.require(p.member.id, p.member.role, Permission.ITEMS_APPROVE, project = project)
                    if (req.version.isBlank()) throw BacklogException("invalid", "version is required: open the report and read it first")
                    val item = service.approveItem(
                        project = project,
                        id = call.parameters["id"].orEmpty(),
                        actorId = p.member.id,
                        actorRole = p.member.role,
                        version = req.version,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.post("/api/items/{project}/{id}/public") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireProjectAccess(p, project)
                    val req = decode<PublicReq>(call)
                    accessControl.require(p.member.id, p.member.role, Permission.ITEMS_PUBLISH, project = project)
                    val id = itemsFor(p).getItem(project, call.parameters["id"].orEmpty()).id
                    val item = service.setItemPublic(project, id, req.isPublic, actorId = p.member.id, actorRole = p.member.role)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.post("/api/items/{project}/{id}/dismiss") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireProjectAccess(p, project)
                    val item = service.dismissItem(
                        project = project,
                        id = call.parameters["id"].orEmpty(),
                        actorId = p.member.id,
                        actorRole = p.member.role,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.post("/api/items/{project}/{id}/migrate") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    val id = call.parameters["id"].orEmpty()
                    if (SecurityValidators.safePathSegment(id.trim()) == null) {
                        throw BacklogException("invalid", "invalid item id")
                    }
                    requireProjectAccess(p, project)
                    val req = decode<MigrateItemReq>(call)
                    val (oldId, migrated) = itemsFor(p).migrateItemId(
                        project = project.trim(),
                        id = id.trim(),
                        roadmap = req.roadmap,
                        explicitPrefix = req.prefix,
                    )
                    val resp = buildJsonObject {
                        put("old_id", oldId)
                        put("id", migrated.id)
                        put("item", CoreJson.encodeToJsonElement(ItemRecord.serializer(), migrated))
                    }
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(resp))
                }
            }
        }

        routing.post("/api/items/{project}/{id}/comments") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireProjectAccess(p, project)
                    val req = decode<CommentReq>(call)
                    val item = itemsFor(p).addComment(
                        project = project,
                        id = call.parameters["id"].orEmpty(),
                        textMd = req.textMd,
                    )
                    call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(item))
                }
            }
        }

        routing.post("/api/items/{project}/{id}/reactions") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireProjectAccess(p, project)
                    accessControl.require(p.member.id, p.member.role, Permission.BACKLOG_READ, project = project.takeIf { it.isNotBlank() })
                    accessControl.require(p.member.id, p.member.role, Permission.REACTIONS_WRITE, project = project.takeIf { it.isNotBlank() })
                    val req = decode<ItemReactionReq>(call)
                    val item = itemsFor(p).toggleReaction(
                        project = project,
                        id = call.parameters["id"].orEmpty(),
                        part = req.part,
                        emoji = req.emoji,
                        on = req.on,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.post("/api/items/{project}/{id}/links") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireProjectAccess(p, project)
                    accessControl.require(p.member.id, p.member.role, Permission.ITEMS_WRITE, project = project.takeIf { it.isNotBlank() })
                    val link = decode<ItemLink>(call)
                    val item = itemsFor(p).addLink(
                        project = project,
                        id = call.parameters["id"].orEmpty(),
                        link = link,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(item))
                }
            }
        }

        routing.delete("/api/items/{project}/{id}/links") {
            call.requireMember(verifier) { p ->
                runBacklog(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireProjectAccess(p, project)
                    accessControl.require(p.member.id, p.member.role, Permission.ITEMS_WRITE, project = project.takeIf { it.isNotBlank() })
                    val link = decode<ItemLink>(call)
                    val item = itemsFor(p).removeLink(
                        project = project,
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
                    val project = call.parameters["project"].orEmpty()
                    requireProjectAccess(p, project)
                    accessControl.require(p.member.id, p.member.role, Permission.BACKLOG_READ, project = project.trim())
                    val rawId = call.parameters["id"].orEmpty().removeSuffix(".md")
                    if (SecurityValidators.safePathSegment(rawId.trim()) == null) {
                        throw BacklogException("invalid", "invalid item id")
                    }
                    val item = itemsFor(p).getItem(project.trim(), rawId.trim())
                    requireProjectAccess(p, item.project)
                    call.respondText(GitHubBacklogStore.renderItemMarkdown(item), ContentType.Text.Plain, HttpStatusCode.OK)
                }
            }
        }
    }

    private suspend inline fun <reified T> decode(call: ApplicationCall): T {
        val raw = call.receiveBoundedText(512 * 1024)
            ?: throw BacklogException("too_large", "request body too large")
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
        } catch (e: OutsideRefusal) {
            call.respondOutsideRefusal(e)
        }
    }
}
