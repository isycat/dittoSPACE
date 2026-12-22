package space.ditto.server.core.backlog

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.KeyedMutex
import space.ditto.server.core.SharedMap
import space.ditto.server.core.SharedSet
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitHubConflictException
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.listFilesRecursive
import space.ditto.server.core.normalizeTimestamp
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.receiveBoundedText
import space.ditto.server.core.writeFileBytes
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds

@Serializable
data class RoadmapEntry(
    val slug: String,
    val project: String,
    val title: String,
    val section: String = "Planned",
    val state: String = "planned", // planned | active | done | dropped
    val rank: Int = 0,
    val target: String = "",
    val parent: String = "",
    @SerialName("sub_prefix") val subPrefix: String = "",
    @SerialName("body_md") val bodyMd: String = "",
    val sha: String = "r1",
    @SerialName("created") val created: String = "",
    @SerialName("updated") val updated: String = "",
    @SerialName("done_at") val doneAt: String = "",
    val log: List<String> = emptyList(),
)

@Serializable
private data class CreateRoadmapReq(
    val slug: String = "",
    val title: String = "",
    val section: String = "Planned",
    val target: String = "",
    val parent: String = "",
    @SerialName("sub_prefix") val subPrefix: String = "",
    @SerialName("body_md") val bodyMd: String = "",
)

@Serializable
private data class PatchRoadmapReq(
    @SerialName("base_sha") val baseSha: String? = null,
    val title: String? = null,
    val section: String? = null,
    val state: String? = null,
    val target: String? = null,
    val parent: String? = null,
    @SerialName("sub_prefix") val subPrefix: String? = null,
    val rank: Int? = null,
    @SerialName("body_md") val bodyMd: String? = null,
    val note: String? = null,
)

class RoadmapService(
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val github: GitHubClient? = null,
    private val localVaultDir: String? = null,
    private val git: GitWorker = GitWorker.shared,
) {
    private val entries = SharedMap<Pair<String, String>, RoadmapEntry>()
    private val knownPaths = SharedMap<Pair<String, String>, String>()
    private val shas = SharedMap<Pair<String, String>, String>()
    private val hydratedProjects = SharedSet<String>()
    private val hydrateMutex = Mutex()

    /** Changes in one project run one after the other. Reads never wait. */
    private val projectWrites = KeyedMutex<String>()

    @Volatile
    private var treeLoaded = false
    private val allowedStates = setOf("planned", "active", "done", "dropped")

    private suspend fun ensureHydrated(project: String) {
        val vault = localVaultDir?.trimEnd('/', '\\')?.takeIf { it.isNotBlank() }
        if (vault != null) {
            if (treeLoaded) return
            hydrateMutex.withLock {
                if (treeLoaded) return
                val roadmapRoot = "$vault/roadmap"
                val relFiles = listFilesRecursive(roadmapRoot)
                for (rel in relFiles) {
                    if (!rel.endsWith(".md", ignoreCase = true)) continue
                    val clean = rel.removeSuffix(".md").removeSuffix(".MD")
                    val slash = clean.indexOf('/')
                    if (slash <= 0 || slash >= clean.lastIndex) continue
                    val proj = clean.substring(0, slash)
                    val slug = clean.substring(slash + 1)
                    if ('/' in slug) continue
                    val content = readFileBytes("$roadmapRoot/$rel")?.decodeToString() ?: continue
                    val key = proj to slug
                    knownPaths[key] = "roadmap/$rel"
                    entries[key] = parseRoadmapMarkdown(proj, slug, "local-${content.hashCode()}", content)
                }
                treeLoaded = true
            }
            return
        }
        val gh = github ?: return
        if (project in hydratedProjects) return
        hydrateMutex.withLock {
            if (project in hydratedProjects) return
            if (!treeLoaded) {
                val tree = runCatching { gh.listTree("roadmap/") }.getOrNull() ?: return
                for (entry in tree) {
                    if (entry.type != "blob" || !entry.path.endsWith(".md", ignoreCase = true)) continue
                    val rel = entry.path.removePrefix("roadmap/").removeSuffix(".md").removeSuffix(".MD")
                    val slash = rel.indexOf('/')
                    if (slash <= 0 || slash >= rel.lastIndex) continue
                    val proj = rel.substring(0, slash)
                    val slug = rel.substring(slash + 1)
                    if ('/' in slug) continue
                    knownPaths[proj to slug] = entry.path
                }
                treeLoaded = true
            }
            val paths = knownPaths.entries.filter { it.first.first == project && it.first !in entries }
            for (batch in paths.chunked(10)) {
                val files = coroutineScope {
                    batch.map { (_, repoPath) -> async { runCatching { gh.getFile(repoPath) }.getOrNull() } }.awaitAll()
                }
                batch.zip(files) { (key, _), file ->
                    if (file != null) {
                        shas.putIfAbsent(key, file.sha)
                        entries.putIfAbsent(key, parseRoadmapMarkdown(key.first, key.second, file.sha, file.content))
                    }
                }
            }
            hydratedProjects += project
        }
    }

    /** Commits [entry] in the background, and returns it with its new sha when that is quick. */
    private suspend fun push(entry: RoadmapEntry, action: String): RoadmapEntry {
        val gh = github ?: return entry
        val key = entry.project to entry.slug
        val repoPath = knownPaths.putIfAbsent(key, "roadmap/${entry.project}/${entry.slug}.md")
        suspend fun commit(): RoadmapEntry {
            val content = renderRoadmapMarkdown(entry)
            val message = "roadmap(${entry.project}): $action ${entry.slug}"
            val newSha = try {
                gh.putFile(path = repoPath, content = content, message = message, sha = shas[key])
            } catch (_: GitHubConflictException) {
                gh.putFile(path = repoPath, content = content, message = message, sha = gh.getFile(repoPath)?.sha)
            }
            if (newSha.isBlank()) return entry
            shas[key] = newSha
            val withSha = entry.copy(sha = newSha)
            entries.update(key) { cur -> if (cur === entry) withSha else cur }
            return withSha
        }
        val pushed = git.runQueued("push roadmap", PUSH_WAIT) {
            try {
                commit()
            } catch (e: Exception) {
                git.retry("push roadmap", stillNeeded = { entries[key] === entry }, work = { commit() })
                throw e
            }
        }
        return pushed?.getOrNull() ?: entry
    }

    private fun parseRoadmapMarkdown(project: String, slug: String, sha: String, content: String): RoadmapEntry =
        Companion.parseRoadmapMarkdown(project, slug, sha, content)

    suspend fun subPrefixFor(project: String, slug: String): String? {
        val cleanSlug = slug.trim()
        if (cleanSlug.isEmpty()) return null
        ensureHydrated(project)
        val entry = entries[project to cleanSlug]
            ?: entries.entries.firstOrNull { (k, _) ->
                k.first.equals(project, ignoreCase = true) && k.second.equals(cleanSlug, ignoreCase = true)
            }?.second
            ?: return null
        return entry.subPrefix.takeIf { it.isNotBlank() }
    }

    suspend fun list(project: String, stateFilter: String? = null): List<RoadmapEntry> {
        ensureHydrated(project)
        return entries.values
            .filter { it.project == project }
            .filter {
                when (stateFilter?.lowercase()) {
                    null, "" -> it.state != "done" && it.state != "dropped"
                    "all" -> true
                    else -> it.state.equals(stateFilter, ignoreCase = true)
                }
            }
            .sortedWith(compareBy<RoadmapEntry> { it.rank }.thenBy { it.slug })
    }

    suspend fun get(project: String, slug: String): RoadmapEntry {
        ensureHydrated(project)
        return entries[project to slug] ?: throw BacklogException("not_found", "roadmap entry $project/$slug not found")
    }

    suspend fun create(
        project: String,
        slug: String,
        title: String,
        section: String,
        target: String,
        parent: String,
        bodyMd: String,
        actorId: String,
        subPrefix: String = "",
    ): RoadmapEntry = projectWrites.withLock(project) {
        ensureHydrated(project)
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) throw BacklogException("invalid", "title is required")
        val derivedSlug = slug.trim().ifEmpty { cleanTitle }
            .lowercase()
            .replace(Regex("[^a-z0-9_-]"), "-")
            .replace(Regex("-+"), "-")
            .trim('-')
        if (derivedSlug.isEmpty()) throw BacklogException("invalid", "invalid slug")
        if ((project to derivedSlug) in entries) throw BacklogException("invalid", "entry $derivedSlug already exists")
        val cleanSubPrefix = validateSubPrefix(subPrefix)
        val now = formatEpochMillisIso(nowMillis())
        val entry = RoadmapEntry(
            slug = derivedSlug,
            project = project,
            title = cleanTitle,
            section = section.ifBlank { "Planned" },
            state = "planned",
            rank = entries.values.count { it.project == project } + 1,
            target = target.trim(),
            parent = parent.trim(),
            subPrefix = cleanSubPrefix,
            bodyMd = bodyMd,
            sha = "rm-$now-1",
            created = now,
            updated = now,
            log = listOf("$now $actorId created"),
        )
        localVaultDir?.trimEnd('/', '\\')?.takeIf { it.isNotBlank() }?.let { vault ->
            val relPath = "roadmap/$project/$derivedSlug.md"
            writeFileBytes("$vault/$relPath", renderRoadmapMarkdown(entry).encodeToByteArray())
            knownPaths[project to derivedSlug] = relPath
        }
        entries[project to derivedSlug] = entry
        push(entry, "create")
    }

    suspend fun listAll(): List<RoadmapEntry> {
        if (!localVaultDir.isNullOrBlank()) {
            ensureHydrated("ditto")
            return entries.values
        }
        val projectsToHydrate = if (github != null && !treeLoaded) {
            ensureHydrated("ditto")
            knownPaths.keys.map { it.first }.distinct()
        } else {
            knownPaths.keys.map { it.first }.distinct()
        }
        for (p in projectsToHydrate) ensureHydrated(p)
        return entries.values
    }

    suspend fun update(
        project: String,
        slug: String,
        actorId: String,
        baseSha: String?,
        title: String?,
        section: String?,
        state: String?,
        target: String?,
        parent: String? = null,
        rank: Int?,
        bodyMd: String?,
        note: String?,
        subPrefix: String? = null,
    ): RoadmapEntry = projectWrites.withLock(project) {
        val cur = get(project, slug)
        if (!baseSha.isNullOrBlank() && baseSha != cur.sha) {
            throw BacklogException("stale", "roadmap entry changed since $baseSha")
        }
        if (state != null && state !in allowedStates) {
            throw BacklogException("bad_enum", "invalid roadmap state: $state")
        }
        val nextSubPrefix = if (subPrefix != null) validateSubPrefix(subPrefix) else cur.subPrefix
        val now = formatEpochMillisIso(nowMillis())
        val nextState = state ?: cur.state
        val nextDoneAt = if (nextState == "done" && cur.doneAt.isBlank()) now else cur.doneAt
        val logEntry = "$now $actorId updated" + (note?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
        val next = cur.copy(
            title = title?.trim()?.ifEmpty { cur.title } ?: cur.title,
            section = section?.trim()?.ifEmpty { cur.section } ?: cur.section,
            state = nextState,
            target = target?.trim() ?: cur.target,
            parent = parent?.trim() ?: cur.parent,
            subPrefix = nextSubPrefix,
            rank = rank ?: cur.rank,
            bodyMd = bodyMd ?: cur.bodyMd,
            doneAt = nextDoneAt,
            sha = "rm-$now-${cur.log.size + 1}",
            updated = now,
            log = (cur.log + logEntry).takeLast(50),
        )
        localVaultDir?.trimEnd('/', '\\')?.takeIf { it.isNotBlank() }?.let { vault ->
            val relPath = knownPaths[project to slug] ?: "roadmap/$project/$slug.md"
            writeFileBytes("$vault/$relPath", renderRoadmapMarkdown(next).encodeToByteArray())
            knownPaths[project to slug] = relPath
        }
        entries[project to slug] = next
        push(next, "update")
    }

    companion object {
        /** How long a roadmap change waits for its commit before it answers without the new sha. */
        private val PUSH_WAIT = 10.seconds

        private val SUB_PREFIX_RE = Regex("^[A-Z][A-Z0-9]{1,7}$")

        /**
         * Validates an optional epic `sub_prefix` (DS-41):
         * blank (optional) OR 2..8 uppercase alphanumeric characters starting with a letter
         * (no hyphens, spaces, or underscores).
         */
        fun validateSubPrefix(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed.any { it.isWhitespace() || it == '-' || it == '_' }) {
                throw BacklogException("invalid", "roadmap sub_prefix must be a single uppercase alphanumeric token without hyphens or spaces: $trimmed")
            }
            val upper = trimmed.uppercase()
            if (upper.length !in 2..8 || !SUB_PREFIX_RE.matches(upper)) {
                throw BacklogException("invalid", "roadmap sub_prefix must be 2 to 8 uppercase alphanumeric characters starting with a letter: $upper")
            }
            return upper
        }

        fun renderRoadmapMarkdown(entry: RoadmapEntry): String = buildString {
            appendLine("---")
            appendLine("title: ${GitHubBacklogStore.yamlQuoteIfNeeded(entry.title)}")
            appendLine("section: ${GitHubBacklogStore.yamlQuoteIfNeeded(entry.section)}")
            appendLine("state: ${entry.state}")
            appendLine("rank: ${entry.rank}")
            if (entry.target.isNotBlank()) appendLine("target: ${GitHubBacklogStore.yamlQuoteIfNeeded(entry.target)}")
            if (entry.parent.isNotBlank()) appendLine("parent: ${GitHubBacklogStore.yamlQuoteIfNeeded(entry.parent)}")
            if (entry.subPrefix.isNotBlank()) appendLine("sub_prefix: ${entry.subPrefix}")
            if (entry.created.isNotBlank()) appendLine("created: ${GitHubBacklogStore.yamlQuoteIfNeeded(normalizeTimestamp(entry.created))}")
            if (entry.updated.isNotBlank()) appendLine("updated: ${GitHubBacklogStore.yamlQuoteIfNeeded(normalizeTimestamp(entry.updated))}")
            if (entry.doneAt.isNotBlank()) appendLine("done_at: ${GitHubBacklogStore.yamlQuoteIfNeeded(normalizeTimestamp(entry.doneAt))}")
            appendLine("---")
            appendLine()
            append(entry.bodyMd)
        }

        fun parseRoadmapMarkdown(project: String, slug: String, sha: String, content: String): RoadmapEntry {
            var title = slug
            var section = "Planned"
            var state = "planned"
            var rank = 0
            var target = ""
            var parent = ""
            var subPrefix = ""
            var created = ""
            var updated = ""
            var doneAt = ""
            var bodyMd = content.trim()
            val lines = content.replace("\r\n", "\n").lines()
            if (lines.firstOrNull()?.trim() == "---") {
                val end = lines.drop(1).indexOfFirst { it.trim() == "---" }
                if (end >= 0) {
                    val fm = lines.subList(1, end + 1)
                    for (raw in fm) {
                        val colon = raw.indexOf(':')
                        if (colon <= 0) continue
                        val k = raw.substring(0, colon).trim()
                        val v = raw.substring(colon + 1).trim().trim('"', '\'')
                        when (k) {
                            "title" -> if (v.isNotBlank()) title = v
                            "section" -> if (v.isNotBlank()) section = v
                            "state" -> if (v.isNotBlank()) state = v
                            "rank" -> rank = v.toIntOrNull() ?: v.firstOrNull()?.code ?: 0
                            "target" -> target = v
                            "parent" -> parent = v
                            "sub_prefix" -> subPrefix = v.trim().uppercase()
                            "created" -> created = normalizeTimestamp(v)
                            "updated" -> updated = normalizeTimestamp(v)
                            "done_at" -> doneAt = normalizeTimestamp(v)
                        }
                    }
                    bodyMd = lines.drop(end + 2).joinToString("\n").trim()
                }
            }
            return RoadmapEntry(
                slug = slug,
                project = project,
                title = title,
                section = section,
                state = state,
                rank = rank,
                target = target,
                parent = parent,
                subPrefix = subPrefix,
                bodyMd = bodyMd,
                sha = sha,
                created = created,
                updated = updated,
                doneAt = doneAt,
            )
        }
    }
}

class RoadmapRoutes(
    private val verifier: SessionVerifier,
    private val service: RoadmapService,
    private val backlog: BacklogService? = null,
    private val accessControl: AccessControl = AccessControl(),
) {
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

    private suspend fun canViewProject(
        p: MemberPrincipal,
        projectId: String,
        privMap: Map<String, Boolean>? = null,
    ): Boolean {
        val norm = projectId.trim().lowercase()
        if (norm.isEmpty() || norm == "ditto") {
            return accessControl.can(p.member.id, p.member.role, Permission.PROJECTS_READ)
        }
        val isPriv = if (privMap != null) {
            privMap[norm] ?: accessControl.isProjectPrivate(norm, false)
        } else {
            val proj = runCatching { backlog?.listProjects().orEmpty() }.getOrDefault(emptyList())
                .firstOrNull { it.id.equals(norm, ignoreCase = true) }
            accessControl.isProjectPrivate(proj?.id ?: norm, proj?.private ?: false)
        }
        return accessControl.canViewProject(p.member.id, p.member.role, norm, isPriv)
    }

    private suspend fun requireRoadmapRead(p: MemberPrincipal, projectId: String) {
        if (!canViewProject(p, projectId)) {
            throw AccessDeniedException(Permission.PROJECTS_READ, "actor '${p.member.id}' cannot access private project '$projectId'")
        }
        val scope = projectId.trim().takeIf { it.isNotEmpty() && !it.equals("ditto", ignoreCase = true) }
        accessControl.require(p.member.id, p.member.role, Permission.BACKLOG_READ, project = scope)
    }

    private suspend fun requireRoadmapWrite(p: MemberPrincipal, projectId: String) {
        if (!canViewProject(p, projectId)) {
            throw AccessDeniedException(Permission.PROJECTS_READ, "actor '${p.member.id}' cannot access private project '$projectId'")
        }
        val scope = projectId.trim().takeIf { it.isNotEmpty() && !it.equals("ditto", ignoreCase = true) }
        accessControl.require(p.member.id, p.member.role, Permission.ROADMAP_WRITE, project = scope)
    }
    private fun buildEntryJson(
        entry: RoadmapEntry,
        projectItems: List<ItemRecord>,
        allEntries: List<RoadmapEntry>,
    ): kotlinx.serialization.json.JsonObject {
        val matchedItems = projectItems.filter { it.roadmap == entry.slug }
        val byState = matchedItems.groupingBy { it.state }.eachCount()
        val doneCount = matchedItems.count { it.state == "done" }
        val openCount = matchedItems.count { it.state != "done" && it.state != "wontfix" }
        val children = if (entry.project == "ditto") {
            allEntries.filter { it.project != "ditto" && it.parent == entry.slug }
        } else {
            emptyList()
        }
        val doneLinks = matchedItems.filter { it.state == "done" }.flatMap { item ->
            item.links.map { link -> item.id to link }
        }
        return buildJsonObject {
            put("slug", entry.slug)
            put("project", entry.project)
            put("title", entry.title)
            put("section", entry.section)
            put("state", entry.state)
            put("rank", entry.rank)
            put("target", entry.target)
            put("parent", entry.parent)
            put("sub_prefix", entry.subPrefix)
            put("body_md", entry.bodyMd)
            put("sha", entry.sha)
            put("created", normalizeTimestamp(entry.created))
            put("updated", normalizeTimestamp(entry.updated))
            put("done_at", normalizeTimestamp(entry.doneAt))
            put("log", kotlinx.serialization.json.JsonArray(entry.log.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            put("progress", buildJsonObject {
                put("done", doneCount)
                put("open", openCount)
                put("total", matchedItems.size)
                put("by_state", buildJsonObject { byState.forEach { (k, v) -> put(k, v) } })
            })
            put("items", kotlinx.serialization.json.buildJsonArray {
                for (it in matchedItems) {
                    add(buildJsonObject {
                        put("id", it.id)
                        put("project", it.project)
                        put("title", it.title)
                        put("state", it.state)
                        put("kind", it.kind)
                        put("links", kotlinx.serialization.json.buildJsonArray {
                            for (l in it.links) {
                                add(buildJsonObject {
                                    put("type", l.type)
                                    put("url", l.url)
                                    put("label", l.label)
                                    put("item", it.id)
                                })
                            }
                        })
                    })
                }
            })
            put("children", kotlinx.serialization.json.buildJsonArray {
                for (ch in children) {
                    add(buildJsonObject {
                        put("project", ch.project)
                        put("slug", ch.slug)
                        put("title", ch.title)
                        put("state", ch.state)
                    })
                }
            })
            put("done_links", kotlinx.serialization.json.buildJsonArray {
                for ((itemId, l) in doneLinks) {
                    add(buildJsonObject {
                        put("type", l.type)
                        put("url", l.url)
                        put("label", l.label)
                        put("item", itemId)
                    })
                }
            })
        }
    }

    fun install(routing: Routing) {
        routing.get("/api/roadmap/{project}") {
            call.requireMember(verifier) { p ->
                runRoadmap(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireRoadmapRead(p, project)
                    val state = call.request.queryParameters["state"]
                    val list = service.list(project, state)
                    val privMap = if (project == "ditto") projectPrivacyMap() else emptyMap()
                    val allEntries = if (project == "ditto") {
                        service.listAll().filter { canViewProject(p, it.project, privMap) }
                    } else {
                        list
                    }
                    val projectItems = runCatching {
                        if (project == "ditto") {
                            backlog?.listItems(limit = 500).orEmpty().filter { canViewProject(p, it.project, privMap) }
                        } else {
                            backlog?.listItems(project = project, limit = 500).orEmpty()
                        }
                    }.getOrDefault(emptyList())
                    val knownSlugs = service.list(project, "all").map { it.slug }.toSet()
                    val openItems = projectItems.filter { it.state != "done" && it.state != "wontfix" }
                    val unlinkedCounts = openItems
                        .filter { it.roadmap.isNotBlank() && it.roadmap !in knownSlugs }
                        .groupingBy { it.roadmap }
                        .eachCount()
                    val noEntry = openItems.count { it.roadmap.isBlank() }
                    val sections = list.map { it.section }.distinct()
                    val out = buildJsonObject {
                        put("project", project)
                        put("sections", kotlinx.serialization.json.JsonArray(sections.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                        put("entries", kotlinx.serialization.json.buildJsonArray {
                            for (e in list) add(buildEntryJson(e, projectItems, allEntries))
                        })
                        put("unlinked", buildJsonObject { unlinkedCounts.forEach { (k, v) -> put(k, v) } })
                        put("no_entry", noEntry)
                    }
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
                }
            }
        }

        routing.post("/api/roadmap/{project}") {
            call.requireMember(verifier) { p ->
                runRoadmap(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireRoadmapWrite(p, project)
                    val req = decode<CreateRoadmapReq>(call)
                    val created = service.create(
                        project = project,
                        slug = req.slug,
                        title = req.title,
                        section = req.section,
                        target = req.target,
                        parent = req.parent,
                        bodyMd = req.bodyMd,
                        actorId = p.member.id,
                        subPrefix = req.subPrefix,
                    )
                    call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(created))
                }
            }
        }

        routing.get("/api/roadmap/{project}/{slug}") {
            call.requireMember(verifier) { p ->
                runRoadmap(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireRoadmapRead(p, project)
                    val slug = call.parameters["slug"].orEmpty()
                    val entry = service.get(project, slug)
                    val privMap = if (project == "ditto") projectPrivacyMap() else emptyMap()
                    val allEntries = if (project == "ditto") {
                        service.listAll().filter { canViewProject(p, it.project, privMap) }
                    } else {
                        listOf(entry)
                    }
                    val projectItems = runCatching {
                        if (project == "ditto") {
                            backlog?.listItems(limit = 500).orEmpty().filter { canViewProject(p, it.project, privMap) }
                        } else {
                            backlog?.listItems(project = project, limit = 500).orEmpty()
                        }
                    }.getOrDefault(emptyList())
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(buildEntryJson(entry, projectItems, allEntries)))
                }
            }
        }

        routing.patch("/api/roadmap/{project}/{slug}") {
            call.requireMember(verifier) { p ->
                runRoadmap(call) {
                    val project = call.parameters["project"].orEmpty()
                    requireRoadmapWrite(p, project)
                    val req = decode<PatchRoadmapReq>(call)
                    val updated = service.update(
                        project = project,
                        slug = call.parameters["slug"].orEmpty(),
                        actorId = p.member.id,
                        baseSha = req.baseSha,
                        title = req.title,
                        section = req.section,
                        state = req.state,
                        target = req.target,
                        parent = req.parent,
                        rank = req.rank,
                        bodyMd = req.bodyMd,
                        note = req.note,
                        subPrefix = req.subPrefix,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(updated))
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

    private suspend fun runRoadmap(call: ApplicationCall, block: suspend () -> Unit) {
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
