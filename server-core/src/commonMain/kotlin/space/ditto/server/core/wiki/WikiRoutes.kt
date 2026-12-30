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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.OutsideLimits
import space.ditto.server.core.OutsideRefusal
import space.ditto.server.core.respondOutsideRefusal
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.receiveBoundedText
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogService

@Serializable
private data class PutWikiPageReq(
    @SerialName("body_md") val bodyMd: String = "",
    @SerialName("base_sha") val baseSha: String? = null,
    val title: String? = null,
    val kind: String? = null,
    val status: String? = null,
    val tags: List<String>? = null,
)

@Serializable
private data class MoveWikiPageReq(
    val path: String = "",
    @SerialName("new_path") val newPath: String = "",
    @SerialName("base_sha") val baseSha: String? = null,
    /** The names in the page's new place, in the wanted order. */
    val order: List<String>? = null,
)

@Serializable
private data class OrderWikiPagesReq(
    val parent: String = "",
    val names: List<String> = emptyList(),
)

@Serializable
private data class RestoreWikiPageReq(
    val path: String = "",
    val commit: String = "",
    @SerialName("base_sha") val baseSha: String? = null,
)

@Serializable
private data class PreviewWikiReq(
    val space: String = "",
    @SerialName("body_md") val bodyMd: String = "",
)

@Serializable
data class WikiSpaceView(
    val id: String,
    val space: String,
    val name: String,
    val icon: String = "",
    @SerialName("icon_image") val iconImage: String = "",
    val shared: Boolean = false,
    val pages: Int = 0,
    @SerialName("page_count") val pageCount: Int = 0,
)

@Serializable
data class WikiEntryView(
    val space: String,
    val path: String,
    val title: String,
    val kind: String = "",
    val folder: Boolean = false,
    val children: Int = 0,
    val updated: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
    @SerialName("updated_by") val updatedBy: String = "",
    val sha: String = "",
    val snippet: String = "",
)

@Serializable
data class WikiHeadingView(
    val level: Int,
    val text: String,
    val id: String,
)

class WikiRoutes(
    private val verifier: SessionVerifier,
    private val service: WikiService,
    private val accessControl: AccessControl = AccessControl(),
    private val backlog: BacklogService? = null,
    private val limits: OutsideLimits = OutsideLimits(),
) {
    private suspend fun countHistoryIfFromOutside(p: MemberPrincipal) {
        if (!accessControl.isTrusted(p.member.id, p.member.role)) limits.history(p.member.id)
    }

    private fun isPublicPath(path: String): Boolean {
        val clean = path.trim().trim('/')
        return clean == "public" || clean.startsWith("public/")
    }

    private fun projectScope(space: String?): String? =
        space?.trim()?.takeIf { it.isNotEmpty() && it != SHARED_SPACE }

    private suspend fun projectPrivacyMap(): Map<String, Boolean> {
        val out = linkedMapOf<String, Boolean>()
        val projects = runCatching { backlog?.listProjects().orEmpty() }.getOrDefault(emptyList())
        for (proj in projects) {
            out[proj.id.lowercase()] = accessControl.isProjectPrivate(proj.id, proj.private)
        }
        for (privId in accessControl.config().privateProjects) {
            val norm = privId.trim().lowercase()
            if (norm.isNotEmpty() && norm !in out) {
                out[norm] = accessControl.isProjectPrivate(norm, true)
            }
        }
        return out
    }

    private suspend fun canViewSpace(
        p: MemberPrincipal,
        space: String,
        privMap: Map<String, Boolean>? = null,
    ): Boolean {
        val norm = space.trim().lowercase()
        if (norm.isEmpty() || norm == SHARED_SPACE) return true
        val isPriv = if (privMap != null) {
            privMap[norm] ?: accessControl.isProjectPrivate(norm, false)
        } else {
            val proj = runCatching { backlog?.listProjects().orEmpty() }.getOrDefault(emptyList())
                .firstOrNull { it.id.equals(norm, ignoreCase = true) }
            accessControl.isProjectPrivate(proj?.id ?: norm, proj?.private ?: false)
        }
        return accessControl.canViewProject(p.member.id, p.member.role, norm, isPriv)
    }

    private suspend fun requireSpaceAccess(p: MemberPrincipal, space: String) {
        if (!canViewSpace(p, space)) {
            throw AccessDeniedException(Permission.PROJECTS_READ, "actor '${p.member.id}' cannot access private project '$space'")
        }
    }

    private suspend fun requireWikiRead(p: MemberPrincipal, space: String? = null): Boolean {
        val scope = projectScope(space)
        if (accessControl.can(p.member.id, p.member.role, Permission.WIKI_READ_PRIVATE, project = scope)) return true
        accessControl.require(p.member.id, p.member.role, Permission.WIKI_READ_PUBLIC, project = scope)
        return false
    }

    private suspend fun canReadPage(p: MemberPrincipal, page: WikiPage, privMap: Map<String, Boolean>): Boolean {
        if (!canViewSpace(p, page.space, privMap)) return false
        val scope = projectScope(page.space)
        if (accessControl.can(p.member.id, p.member.role, Permission.WIKI_READ_PRIVATE, project = scope)) return true
        return isPublicPath(page.path) &&
            accessControl.can(p.member.id, p.member.role, Permission.WIKI_READ_PUBLIC, project = scope)
    }

    fun install(routing: Routing) {
        routing.get("/api/wiki/spaces") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    requireWikiRead(p)
                    val privMap = projectPrivacyMap()
                    val visiblePages = service.allPages().filter { canReadPage(p, it, privMap) }
                    val countsBySpace = visiblePages.groupingBy { it.space }.eachCount()
                    val byId = linkedMapOf<String, WikiSpaceView>()

                    val projects = runCatching { backlog?.listProjects().orEmpty() }.getOrDefault(emptyList())
                    for (proj in projects) {
                        if (!canViewSpace(p, proj.id, privMap)) continue
                        val count = countsBySpace[proj.id] ?: 0
                        byId[proj.id] = WikiSpaceView(
                            id = proj.id,
                            space = proj.id,
                            name = proj.name.ifBlank { proj.id },
                            icon = proj.icon,
                            iconImage = proj.iconImage,
                            shared = proj.shared,
                            pages = count,
                            pageCount = count,
                        )
                    }

                    // Always include the shared space (_shared).
                    if (SHARED_SPACE !in byId) {
                        val sharedCount = countsBySpace[SHARED_SPACE] ?: 0
                        byId[SHARED_SPACE] = WikiSpaceView(
                            id = SHARED_SPACE,
                            space = SHARED_SPACE,
                            name = "Shared",
                            icon = "🌐",
                            iconImage = "",
                            shared = true,
                            pages = sharedCount,
                            pageCount = sharedCount,
                        )
                    }

                    // Include any additional visible spaces that have pages.
                    for ((sp, count) in countsBySpace.entries.sortedBy { it.key }) {
                        if (sp !in byId && canViewSpace(p, sp, privMap)) {
                            byId[sp] = WikiSpaceView(
                                id = sp,
                                space = sp,
                                name = if (sp == SHARED_SPACE) "Shared" else sp,
                                icon = if (sp == SHARED_SPACE) "🌐" else "",
                                shared = sp == SHARED_SPACE,
                                pages = count,
                                pageCount = count,
                            )
                        }
                    }

                    val spaces = byId.values.toList()
                    call.respondJson(HttpStatusCode.OK, """{"spaces":${CoreJson.encodeToString(spaces)}}""")
                }
            }
        }

        routing.get("/api/wiki/recent") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    requireWikiRead(p)
                    val privMap = projectPrivacyMap()
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 12
                    val pages = service.recent(limit = 50)
                        .filter { canReadPage(p, it, privMap) }
                        .take(limit.coerceIn(1, 50))
                        .map { toEntryView(it) }
                    call.respondJson(HttpStatusCode.OK, """{"pages":${CoreJson.encodeToString(pages)}}""")
                }
            }
        }

        routing.get("/api/wiki/search") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val q = call.request.queryParameters["q"].orEmpty()
                    val space = call.request.queryParameters["space"]?.takeIf { it.isNotBlank() }
                    if (space != null) requireSpaceAccess(p, space)
                    requireWikiRead(p, space)
                    val privMap = projectPrivacyMap()
                    val hits = service.search(q, space)
                        .filter { canReadPage(p, it, privMap) }
                        .map { toEntryView(it, snippet = buildSnippet(it.bodyMd, q)) }
                    val encoded = CoreJson.encodeToString(hits)
                    call.respondJson(HttpStatusCode.OK, """{"hits":$encoded,"pages":$encoded}""")
                }
            }
        }

        routing.post("/api/wiki/preview") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val req = decode<PreviewWikiReq>(call)
                    val safeSpace = if (req.space.isBlank()) {
                        ""
                    } else {
                        SecurityValidators.safePathSegment(req.space.trim())
                            ?: throw WikiException("invalid", "invalid wiki space")
                    }
                    if (safeSpace.isNotBlank()) requireSpaceAccess(p, safeSpace)
                    requireWikiRead(p, safeSpace)
                    val (html, _) = renderMarkdown(safeSpace, req.bodyMd)
                    val out = buildJsonObject { put("html", html) }
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
                }
            }
        }

        routing.get("/api/wiki/{space}/tree") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    requireSpaceAccess(p, space)
                    val canPrivate = requireWikiRead(p, space)
                    val prefix = call.request.queryParameters["prefix"].orEmpty()
                    val pages = service.tree(space, prefix).filter { canPrivate || isPublicPath(it.path) }
                    val entries = buildTreeEntries(space, pages, service.order(space))
                    call.respondJson(HttpStatusCode.OK, """{"pages":${CoreJson.encodeToString(entries)}}""")
                }
            }
        }

        suspend fun handleGetPage(call: ApplicationCall, p: MemberPrincipal, space: String, rawPath: String) {
            requireSpaceAccess(p, space)
            val canPrivate = requireWikiRead(p, space)
            if (!canPrivate && !isPublicPath(rawPath)) {
                throw AccessDeniedException(Permission.WIKI_READ_PRIVATE, "private wiki page requires WIKI_READ_PRIVATE")
            }
            val privMap = projectPrivacyMap()
            val page = service.getPage(space, rawPath)
            val allInSpace = service.tree(space).filter { canPrivate || isPublicPath(it.path) }
            val allPages = service.allPages().filter { canReadPage(p, it, privMap) }
            val pageObj = buildPageJson(
                page,
                allInSpace,
                allPages,
                viewer = p,
                canViewProject = { projId -> canViewSpace(p, projId, privMap) },
                canReadBacklog = { projId ->
                    p != null && accessControl.can(p.member.id, p.member.role, Permission.BACKLOG_READ, project = projId)
                },
            )
            val out = buildJsonObject {
                put("page", pageObj)
                put("space", page.space)
                put("path", page.path)
                put("title", page.title)
                put("sha", page.sha)
                put("body_md", page.bodyMd)
            }
            call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
        }

        routing.get("/api/wiki/{space}/pages") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    handleGetPage(call, p, call.parameters["space"].orEmpty(), "")
                }
            }
        }

        routing.get("/api/wiki/{space}/pages/{path...}") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    val path = call.parameters.getAll("path")?.joinToString("/").orEmpty()
                    handleGetPage(call, p, space, path)
                }
            }
        }

        suspend fun handlePutPage(call: ApplicationCall, p: MemberPrincipal, space: String, rawPath: String) {
            requireSpaceAccess(p, space)
            accessControl.require(p.member.id, p.member.role, Permission.WIKI_WRITE, project = projectScope(space))
            val req = decode<PutWikiPageReq>(call)
            val page = service.putPage(
                space = space,
                rawPath = rawPath,
                bodyMd = req.bodyMd,
                actorId = p.member.id,
                baseSha = req.baseSha,
                title = req.title,
                kind = req.kind,
                status = req.status,
                tags = req.tags,
            )
            val privMap = projectPrivacyMap()
            val allInSpace = service.tree(space)
            val allPages = service.allPages().filter { canReadPage(p, it, privMap) }
            val pageObj = buildPageJson(
                page,
                allInSpace,
                allPages,
                viewer = p,
                canViewProject = { projId -> canViewSpace(p, projId, privMap) },
                canReadBacklog = { projId ->
                    p != null && accessControl.can(p.member.id, p.member.role, Permission.BACKLOG_READ, project = projId)
                },
            )
            val out = buildJsonObject {
                put("page", pageObj)
                put("space", page.space)
                put("path", page.path)
                put("title", page.title)
                put("sha", page.sha)
                put("body_md", page.bodyMd)
            }
            call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
        }

        routing.put("/api/wiki/{space}/pages") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    handlePutPage(call, p, call.parameters["space"].orEmpty(), "")
                }
            }
        }

        routing.put("/api/wiki/{space}/pages/{path...}") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    val path = call.parameters.getAll("path")?.joinToString("/").orEmpty()
                    handlePutPage(call, p, space, path)
                }
            }
        }

        suspend fun handleDeletePage(call: ApplicationCall, p: MemberPrincipal, space: String, rawPath: String) {
            requireSpaceAccess(p, space)
            accessControl.require(p.member.id, p.member.role, Permission.WIKI_DELETE, project = projectScope(space))
            val baseSha = call.request.queryParameters["base_sha"]
            service.deletePage(space, rawPath, p.member.id, baseSha)
            call.respondJson(HttpStatusCode.OK, """{"deleted":true}""")
        }

        routing.delete("/api/wiki/{space}/pages") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    handleDeletePage(call, p, call.parameters["space"].orEmpty(), "")
                }
            }
        }

        routing.delete("/api/wiki/{space}/pages/{path...}") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    val path = call.parameters.getAll("path")?.joinToString("/").orEmpty()
                    handleDeletePage(call, p, space, path)
                }
            }
        }

        routing.post("/api/wiki/{space}/move") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    requireSpaceAccess(p, space)
                    accessControl.require(p.member.id, p.member.role, Permission.WIKI_MOVE, project = projectScope(space))
                    val req = decode<MoveWikiPageReq>(call)
                    val moved = service.movePage(space, req.path, req.newPath, p.member.id, req.baseSha, req.order)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(moved))
                }
            }
        }

        routing.put("/api/wiki/{space}/order") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    requireSpaceAccess(p, space)
                    accessControl.require(p.member.id, p.member.role, Permission.WIKI_MOVE, project = projectScope(space))
                    val req = decode<OrderWikiPagesReq>(call)
                    service.setOrder(space, req.parent, req.names, p.member.id)
                    call.respondJson(HttpStatusCode.OK, """{"ok":true}""")
                }
            }
        }

        routing.post("/api/wiki/{space}/restore") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    requireSpaceAccess(p, space)
                    val canPrivate = requireWikiRead(p, space)
                    accessControl.require(p.member.id, p.member.role, Permission.WIKI_WRITE, project = projectScope(space))
                    val req = decode<RestoreWikiPageReq>(call)
                    val revision = service.history(space, req.path, onlyPublic = !canPrivate).firstOrNull { it.id == req.commit }
                        ?: throw WikiException("not_found", "the page has no version ${req.commit}")
                    val page = service.restorePage(space, req.path, revision, p.member.id, req.baseSha)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(page))
                }
            }
        }

        suspend fun handleHistory(call: ApplicationCall, p: MemberPrincipal, space: String, rawPath: String) {
            requireSpaceAccess(p, space)
            val canPrivate = requireWikiRead(p, space)
            if (!canPrivate && !isPublicPath(rawPath)) {
                throw AccessDeniedException(Permission.WIKI_READ_PRIVATE, "private wiki page requires WIKI_READ_PRIVATE")
            }
            countHistoryIfFromOutside(p)
            val out = buildJsonObject { put("commits", historyJson(service.history(space, rawPath, onlyPublic = !canPrivate))) }
            call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
        }

        routing.get("/api/wiki/{space}/history") {
            call.requireMember(verifier) { p ->
                runWiki(call) { handleHistory(call, p, call.parameters["space"].orEmpty(), "") }
            }
        }

        routing.get("/api/wiki/{space}/history/{path...}") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    val path = call.parameters.getAll("path")?.joinToString("/").orEmpty()
                    handleHistory(call, p, space, path)
                }
            }
        }

        suspend fun handleVersion(call: ApplicationCall, p: MemberPrincipal, space: String, rawPath: String) {
            requireSpaceAccess(p, space)
            val canPrivate = requireWikiRead(p, space)
            if (!canPrivate && !isPublicPath(rawPath)) {
                throw AccessDeniedException(Permission.WIKI_READ_PRIVATE, "private wiki page requires WIKI_READ_PRIVATE")
            }
            countHistoryIfFromOutside(p)
            val history = service.history(space, rawPath, onlyPublic = !canPrivate)
            val commit = call.request.queryParameters["commit"].orEmpty()
            val index = history.indexOfFirst { it.id == commit }
            if (index < 0) throw WikiException("not_found", "the page has no version $commit")
            val page = service.pageAt(space, rawPath, history[index])
            val before = history.getOrNull(index + 1)?.let { service.pageAt(space, rawPath, it) }
            val out = buildJsonObject {
                put("diff", buildJsonArray {
                    for (line in diffLines(before?.bodyMd.orEmpty(), page?.bodyMd.orEmpty())) {
                        add(
                            buildJsonObject {
                                put("op", line.op.toString())
                                put("text", line.text)
                            },
                        )
                    }
                })
                put("details", detailChanges(before, page))
                // Nothing to go back to: the page was deleted then.
                put("exists", page != null && page.movedTo.isEmpty())
                put("title", page?.title.orEmpty())
                put("body_md", page?.bodyMd.orEmpty())
            }
            call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
        }

        routing.get("/api/wiki/{space}/version") {
            call.requireMember(verifier) { p ->
                runWiki(call) { handleVersion(call, p, call.parameters["space"].orEmpty(), "") }
            }
        }

        routing.get("/api/wiki/{space}/version/{path...}") {
            call.requireMember(verifier) { p ->
                runWiki(call) {
                    val space = call.parameters["space"].orEmpty()
                    val path = call.parameters.getAll("path")?.joinToString("/").orEmpty()
                    handleVersion(call, p, space, path)
                }
            }
        }
    }

    /** What a version changed besides the text. Versions from before details were kept say nothing about them. */
    private fun detailChanges(before: WikiPage?, after: WikiPage?) = buildJsonArray {
        if (before == null || after == null || before.authors.isEmpty() || after.authors.isEmpty()) return@buildJsonArray
        val fields = listOf<Pair<String, (WikiPage) -> String>>(
            "title" to { it.title }, "path" to { it.path }, "kind" to { it.kind }, "status" to { it.status },
            "tags" to { it.tags.joinToString(" ") },
        )
        for ((name, read) in fields) {
            if (read(before) == read(after)) continue
            add(buildJsonObject {
                put("field", name)
                put("from", read(before))
                put("to", read(after))
            })
        }
    }

    private fun toEntryView(
        page: WikiPage,
        folder: Boolean = false,
        children: Int = 0,
        snippet: String = "",
    ): WikiEntryView = WikiEntryView(
        space = page.space,
        path = page.path,
        title = page.title,
        kind = page.kind,
        folder = folder,
        children = children,
        updated = page.updatedAt,
        updatedAt = page.updatedAt,
        updatedBy = page.updatedBy,
        sha = page.sha,
        snippet = snippet,
    )

    private fun buildTreeEntries(space: String, pages: List<WikiPage>, order: WikiOrder): List<WikiEntryView> {
        val byPath = linkedMapOf<String, WikiPage>()
        for (p in pages) {
            if (p.path.isNotBlank() && p.path != "home" && p.path != "_home") {
                byPath[p.path] = p
            }
        }
        val childCounts = mutableMapOf<String, Int>()
        val implicitFolders = linkedSetOf<String>()
        for (path in byPath.keys) {
            val parts = path.split('/')
            for (i in 1 until parts.size) {
                val ancestor = parts.subList(0, i).joinToString("/")
                if (ancestor !in byPath) implicitFolders += ancestor
            }
            val parent = path.substringBeforeLast('/', "")
            if (parent.isNotEmpty()) {
                childCounts[parent] = (childCounts[parent] ?: 0) + 1
            }
        }
        for (folder in implicitFolders) {
            val parent = folder.substringBeforeLast('/', "")
            if (parent.isNotEmpty()) {
                childCounts[parent] = (childCounts[parent] ?: 0) + 1
            }
        }

        val allPaths = orderedPaths(byPath.keys + implicitFolders, order)
        return allPaths.map { path ->
            val p = byPath[path]
            val count = childCounts[path] ?: 0
            if (p != null) {
                toEntryView(p, folder = false, children = count)
            } else {
                val title = path.substringAfterLast('/').replace('-', ' ').replaceFirstChar { it.uppercase() }
                WikiEntryView(
                    space = space,
                    path = path,
                    title = title,
                    folder = true,
                    children = count,
                )
            }
        }
    }

    private suspend fun buildPageJson(
        page: WikiPage,
        allInSpace: List<WikiPage>,
        allPages: List<WikiPage>,
        viewer: MemberPrincipal?,
        canViewProject: suspend (String) -> Boolean = { true },
        canReadBacklog: suspend (String) -> Boolean = { true },
    ): JsonObject {
        val (html, toc) = renderMarkdown(page.space, page.bodyMd)
        val byPath = allInSpace.associateBy { it.path }
        val isHome = page.path == "home" || page.path == "_home" || page.path.isBlank()
        val displayPath = if (isHome) "" else page.path

        val directChildren = buildTreeEntries(page.space, allInSpace, service.order(page.space)).filter { entry ->
            if (displayPath.isEmpty()) '/' !in entry.path
            else entry.path.startsWith("$displayPath/") && '/' !in entry.path.removePrefix("$displayPath/")
        }

        val breadcrumbs = buildJsonArray {
            if (displayPath.isNotEmpty()) {
                val parts = displayPath.split('/')
                for (i in 1..parts.size) {
                    val sub = parts.subList(0, i).joinToString("/")
                    val title = byPath[sub]?.title
                        ?: parts[i - 1].replace('-', ' ').replaceFirstChar { it.uppercase() }
                    add(
                        buildJsonObject {
                            put("space", page.space)
                            put("path", sub)
                            put("title", title)
                        },
                    )
                }
            }
        }

        // Links to an address the page moved away from still lead to it.
        val movedHere = service.redirects(page.space).filterValues { it == page.path }.keys
        val targets = movedHere + displayPath
        val fullTargets = targets.mapTo(mutableSetOf()) { "${page.space}/$it" }
        val backlinks = buildJsonArray {
            for (other in allPages) {
                if (other.space == page.space && other.path == page.path) continue
                val links = extractWikiLinks(other.bodyMd)
                val matches = links.any { raw ->
                    val target = raw.substringBefore('|').trim().trim('/')
                    target in fullTargets || (other.space == page.space && target in targets)
                }
                if (matches) {
                    add(
                        buildJsonObject {
                            put("space", other.space)
                            put("path", if (other.path == "home" || other.path == "_home") "" else other.path)
                            put("title", other.title)
                        },
                    )
                }
            }
        }

        val itemBacklinks = buildJsonArray {
            val items = runCatching {
                viewer?.let { backlog?.seenBy(it.member.id, it.member.role)?.listItems(limit = 200) }.orEmpty()
            }.getOrDefault(emptyList())
            for (item in items) {
                if (!canViewProject(item.project) || !canReadBacklog(item.project)) continue
                val linked = item.links.any { l ->
                    l.type == "wiki" && (
                        l.id.trim('/') in fullTargets ||
                            (item.project == page.space && l.id.trim('/') in targets)
                        )
                }
                if (linked) {
                    add(
                        buildJsonObject {
                            put("project", item.project)
                            put("id", item.id)
                            put("title", item.title)
                            put("state", item.state)
                        },
                    )
                }
            }
        }

        return buildJsonObject {
            put("space", page.space)
            put("path", displayPath)
            put("title", page.title)
            put("sha", page.sha)
            put("exists", true)
            put("front", buildJsonObject {
                put("kind", page.kind)
                put("status", page.status)
                put("tags", JsonArray(page.tags.map(::JsonPrimitive)))
                put("authors", JsonArray(page.authors.map(::JsonPrimitive)))
                put("updated", page.updatedAt)
                put("created", page.createdAt)
                put("moved_to", page.movedTo)
            })
            put("body_md", page.bodyMd)
            put("html", html)
            put("toc", buildJsonArray {
                for (h in toc) {
                    add(
                        buildJsonObject {
                            put("level", h.level)
                            put("text", h.text)
                            put("id", h.id)
                        },
                    )
                }
            })
            put("children", CoreJson.parseToJsonElement(CoreJson.encodeToString(directChildren)))
            put("breadcrumbs", breadcrumbs)
            put("backlinks", backlinks)
            put("invalid", "")
            put("item_backlinks", itemBacklinks)
        }
    }

    private suspend inline fun <reified T> decode(call: ApplicationCall): T {
        val raw = call.receiveBoundedText(512 * 1024)
            ?: throw WikiException("too_large", "request body too large")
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
        } catch (e: OutsideRefusal) {
            call.respondOutsideRefusal(e)
        } catch (e: WikiException) {
            val status = when (e.code) {
                "invalid" -> HttpStatusCode.BadRequest
                "not_found" -> HttpStatusCode.NotFound
                "stale", "exists" -> HttpStatusCode.Conflict
                "too_large" -> HttpStatusCode.PayloadTooLarge
                "unavailable" -> HttpStatusCode.ServiceUnavailable
                else -> HttpStatusCode.InternalServerError
            }
            val err = buildJsonObject {
                put("error", e.code)
                put("message", e.message)
            }
            call.respondJson(status, CoreJson.encodeToString(err))
        }
    }

    companion object {
        fun historyJson(revisions: List<WikiRevision>) = buildJsonArray {
            for (r in revisions) {
                add(
                    buildJsonObject {
                        put("sha", r.id)
                        put("author", r.by)
                        put("date", r.at)
                        put("message", describe(r))
                        put("path", if (WikiFile.isHome(r.path)) "" else r.path)
                        // The page is not there after a deletion, and only an address after a move away.
                        put("exists", r.action != WikiChange.DELETE && r.action != WikiChange.REDIRECT)
                    },
                )
            }
        }

        private fun describe(r: WikiRevision): String = when (r.action) {
            WikiChange.CREATE -> "Created"
            WikiChange.DELETE -> "Deleted"
            WikiChange.RESTORE -> "Restored an older version"
            WikiChange.REDIRECT -> "Moved away"
            WikiChange.MOVE -> if (r.movedFrom.isEmpty()) "Moved" else "Moved from ${r.movedFrom}"
            WikiChange.UPDATE -> "Edited"
            else -> r.note.ifBlank { "Edited" }
        }

        private const val SHARED_SPACE = "_shared"
        private val WIKI_LINK_RE = Regex("\\[\\[([^\\[\\]\\n]+)]]")
        private val MD_LINK_RE = Regex("\\[([^\\[\\]\\n]+)]\\(([^)\\s]+)\\)")
        private val BOLD_RE = Regex("\\*\\*([^*\\n]+)\\*\\*")
        private val ITALIC_RE = Regex("(?<!\\*)\\*([^*\\n]+)\\*(?!\\*)")
        private val CODE_RE = Regex("`([^`\\n]+)`")

        fun extractWikiLinks(bodyMd: String): List<String> =
            WIKI_LINK_RE.findAll(bodyMd).map { it.groupValues[1] }.toList()

        fun buildSnippet(bodyMd: String, query: String): String {
            val clean = bodyMd.replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty()) return ""
            val q = query.trim().lowercase()
            if (q.isEmpty()) return clean.take(140)
            val idx = clean.lowercase().indexOf(q)
            if (idx < 0) return clean.take(140)
            val start = (idx - 40).coerceAtLeast(0)
            val end = (idx + q.length + 80).coerceAtMost(clean.length)
            return (if (start > 0) "…" else "") + clean.substring(start, end) + (if (end < clean.length) "…" else "")
        }

        private fun escapeHtml(s: String): String =
            s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")

        private fun headingSlug(text: String): String =
            text.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .ifEmpty { "section" }

        private fun renderInline(space: String, raw: String): String {
            var s = escapeHtml(raw)
            val safeSpace = escapeHtml(SecurityValidators.safePathSegment(space.trim()) ?: SHARED_SPACE)
            s = CODE_RE.replace(s) { "<code>${it.groupValues[1]}</code>" }
            s = WIKI_LINK_RE.replace(s) { m ->
                val inner = m.groupValues[1]
                val target = inner.substringBefore('|').trim()
                val label = inner.substringAfter('|', target).trim()
                val safeTarget = target.trimStart('/').replace("..", "")
                val href = if (safeSpace == SHARED_SPACE) "/wiki/shared/$safeTarget" else "/p/$safeSpace/wiki/$safeTarget"
                """<a href="$href">$label</a>"""
            }
            s = MD_LINK_RE.replace(s) { m ->
                val label = m.groupValues[1]
                val url = m.groupValues[2]
                val safeUrl = SecurityValidators.safeUrl(url, allowRelative = true) ?: "#"
                """<a href="${escapeHtml(safeUrl)}" rel="noopener noreferrer">$label</a>"""
            }
            s = BOLD_RE.replace(s) { "<strong>${it.groupValues[1]}</strong>" }
            s = ITALIC_RE.replace(s) { "<em>${it.groupValues[1]}</em>" }
            return s
        }

        fun renderMarkdown(space: String, bodyMd: String): Pair<String, List<WikiHeadingView>> {
            val out = StringBuilder()
            val toc = mutableListOf<WikiHeadingView>()
            val lines = bodyMd.replace("\r\n", "\n").lines()
            var inCode = false
            var inList = false
            val para = mutableListOf<String>()

            fun flushPara() {
                if (para.isNotEmpty()) {
                    out.append("<p>").append(para.joinToString("<br>") { renderInline(space, it) }).append("</p>\n")
                    para.clear()
                }
            }

            fun closeList() {
                if (inList) {
                    out.append("</ul>\n")
                    inList = false
                }
            }

            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.startsWith("```")) {
                    flushPara()
                    closeList()
                    if (!inCode) {
                        out.append("<pre><code>")
                        inCode = true
                    } else {
                        out.append("</code></pre>\n")
                        inCode = false
                    }
                    continue
                }
                if (inCode) {
                    out.append(escapeHtml(line)).append("\n")
                    continue
                }
                if (trimmed.isEmpty()) {
                    flushPara()
                    closeList()
                    continue
                }
                val headingMatch = Regex("^(#{1,6})\\s+(.+)$").matchEntire(trimmed)
                if (headingMatch != null) {
                    flushPara()
                    closeList()
                    val level = headingMatch.groupValues[1].length
                    val text = headingMatch.groupValues[2].trim()
                    val id = headingSlug(text)
                    toc += WikiHeadingView(level = level, text = text, id = id)
                    out.append("""<h$level id="$id">${renderInline(space, text)}</h$level>""").append("\n")
                    continue
                }
                if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                    flushPara()
                    if (!inList) {
                        out.append("<ul>\n")
                        inList = true
                    }
                    out.append("<li>").append(renderInline(space, trimmed.substring(2))).append("</li>\n")
                    continue
                }
                if (trimmed.startsWith("> ")) {
                    flushPara()
                    closeList()
                    out.append("<blockquote><p>").append(renderInline(space, trimmed.substring(2))).append("</p></blockquote>\n")
                    continue
                }
                closeList()
                para += line
            }
            if (inCode) out.append("</code></pre>\n")
            flushPara()
            closeList()
            return out.toString() to toc
        }
    }
}
