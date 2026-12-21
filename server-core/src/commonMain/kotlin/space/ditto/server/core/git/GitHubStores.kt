package space.ditto.server.core.git

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.core.ProjectDto
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.normalizeTimestamp
import space.ditto.server.core.backlog.BacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.FirestoreDocument
import space.ditto.server.core.wiki.WikiPage
import space.ditto.server.core.wiki.WikiStore
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Serialized background pusher so GitHub data repo commits never block
 * HTTP/MCP interactions (DS-23).
 */
private class AsyncGitPusher {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private var started = false

    fun enqueue(job: suspend () -> Unit) {
        if (!started) {
            started = true
            scope.launch {
                for (work in queue) {
                    runCatching { work() }.getOrNull()
                }
            }
        }
        queue.trySend(job)
    }
}

/**
 * GitHub data-repo backed [WikiStore] (`wiki/{space}/{path}.md`) with
 * cold-start tree hydration, write-through in-memory caching, and
 * non-blocking background GitHub pushes (DS-23).
 */
class GitHubWikiStore(
    private val gh: GitHubClient,
    private val rootPrefix: String = "wiki",
) : WikiStore {
    private val cache = linkedMapOf<Pair<String, String>, WikiPage>()
    private val stubPages = mutableSetOf<Pair<String, String>>()
    private val wikiMutex = Mutex()
    private val pusher = AsyncGitPusher()
    private var treeLoaded = false

    /**
     * Public pages (`public` or `public/<subpath>`) are stored under
     * `wiki/public/<space>/<subpath>.md` so `wiki/public` can be mounted as a
     * standalone public wiki git submodule. Private pages live under
     * `wiki/<space>/<path>.md`.
     */
    private fun repoPath(space: String, path: String): String {
        val root = rootPrefix.trimEnd('/')
        val sp = space.trim('/')
        val p = path.trim('/')
        return when {
            p == "public" -> "$root/public/$sp/home.md"
            p.startsWith("public/") -> "$root/public/$sp/${p.removePrefix("public/")}.md"
            p.isEmpty() || p == "home" || p == "_home" -> "$root/$sp/_home.md"
            else -> "$root/$sp/$p.md"
        }
    }

    private suspend fun ensureTreeLoaded() {
        if (treeLoaded) return
        val prefix = "${rootPrefix.trimEnd('/')}/"
        val entries = runCatching { gh.listTree(prefix) }.getOrNull() ?: return
        if (entries.isNotEmpty()) treeLoaded = true
        for (entry in entries) {
            if (entry.type != "blob" || !entry.path.endsWith(".md", ignoreCase = true)) continue
            val rel = entry.path.removePrefix(prefix).removeSuffix(".md").removeSuffix(".MD")
            val (space, path) = if (rel.startsWith("public/")) {
                val rest = rel.removePrefix("public/")
                val slash = rest.indexOf('/')
                if (slash <= 0 || slash >= rest.lastIndex) continue
                val sp = rest.substring(0, slash)
                val sub = rest.substring(slash + 1)
                sp to (if (sub == "home") "public" else "public/$sub")
            } else {
                val slash = rel.indexOf('/')
                if (slash <= 0 || slash >= rel.lastIndex) continue
                rel.substring(0, slash) to rel.substring(slash + 1)
            }
            val key = space to path
            if (key !in cache) {
                val title = path.substringAfterLast('/')
                    .replace('-', ' ')
                    .replaceFirstChar { it.uppercase() }
                cache[key] = WikiPage(
                    space = space,
                    path = path,
                    title = title,
                    bodyMd = "",
                    sha = entry.sha,
                )
                stubPages += key
            }
        }
    }

    override suspend fun listPages(space: String?): List<WikiPage> {
        ensureTreeLoaded()
        return if (space.isNullOrBlank()) cache.values.toList()
        else cache.values.filter { it.space == space }
    }

    override suspend fun getPage(space: String, path: String): WikiPage? {
        val key = space to path
        if (key in cache && key !in stubPages) return cache[key]
        val primary = repoPath(space, path)
        val file = gh.getFile(primary)
            ?: (if (path == "home" || path == "_home" || path.isBlank()) gh.getFile("${rootPrefix.trimEnd('/')}/${space.trim('/')}/home.md") else null)
            ?: return null
        val title = file.content.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("# ") }
            ?.removePrefix("# ")
            ?.trim()
            ?: path.substringAfterLast('/')
        val page = WikiPage(
            space = space,
            path = path,
            title = title,
            bodyMd = file.content,
            sha = file.sha,
        )
        cache[key] = page
        stubPages.remove(key)
        return page
    }

    override suspend fun savePage(page: WikiPage) {
        val key = page.space to page.path
        val existingSha = cache[key]?.sha
        cache[key] = page
        stubPages.remove(key)
        pusher.enqueue {
            val newSha = gh.putFile(
                path = repoPath(page.space, page.path),
                content = page.bodyMd,
                message = "wiki(${page.space}): update ${page.path}",
                sha = existingSha,
            )
            if (newSha.isNotBlank()) {
                cache[key] = page.copy(sha = newSha)
            }
        }
    }

    override suspend fun deletePage(space: String, path: String): Boolean {
        val key = space to path
        val removed = wikiMutex.withLock {
            stubPages.remove(key)
            cache.remove(key)
        } ?: return false
        val filePath = repoPath(space, path)
        val knownSha = removed.sha
        pusher.enqueue {
            val sha = knownSha.ifBlank { runCatching { gh.getFile(filePath)?.sha }.getOrNull().orEmpty() }
            if (sha.isNotBlank()) {
                runCatching {
                    gh.deleteFile(
                        path = filePath,
                        message = "wiki($space): delete $path",
                        sha = sha,
                    )
                }
            }
        }
        return true
    }
}

data class ResyncReport(
    val projectsSynced: Int = 0,
    val itemsSynced: Int = 0,
    val reposChecked: Int = 0,
    val commitsLinked: Int = 0,
    val prsLinked: Int = 0,
    val issuesLinked: Int = 0,
    val errors: List<String> = emptyList(),
)

/**
 * GitHub data-repo backed [BacklogStore] (`config/projects.yaml` + `items/{project}/{id}.md`)
 * with cold-start lazy hydration, prefix-based project resolution, YAML frontmatter rendering,
 * and write-through caching.
 */
class GitHubBacklogStore(
    private val gh: GitHubClient,
    private val rootPrefix: String = "items",
    private val firestore: FirestoreClient? = null,
    private val accessControl: space.ditto.server.core.auth.AccessControl? = null,
) : BacklogStore {
    private val projects = linkedMapOf<String, ProjectDto>()
    private val projectPrefixes = mutableMapOf<String, List<String>>()
    private val projectIconPaths = mutableMapOf<String, String>()
    private val iconCache = mutableMapOf<String, Pair<ByteArray, String>>()
    private val items = linkedMapOf<Pair<String, String>, ItemRecord>()
    private val stubItems = mutableSetOf<Pair<String, String>>()
    private val knownItemPaths = linkedMapOf<Pair<String, String>, String>()
    private val hydratedProjects = mutableSetOf<String>()
    private val hydrateMutex = Mutex()
    private val counters = mutableMapOf<String, Int>()
    private val pusher = AsyncGitPusher()
    private var projectsLoaded = false
    private var projectsYamlSha: String? = null
    private var treeLoaded = false
    private var allBoardsHydrated = false
    private var allDoneHydrated = false

    private fun itemPath(project: String, id: String): String =
        "${rootPrefix.trimEnd('/')}/$project/$id.md"

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun ensureProjectsLoaded(forceReload: Boolean = false) {
        if (projectsLoaded && !forceReload) return
        val file = runCatching { gh.getFile(PROJECTS_YAML_PATH) }.getOrNull()
        if (file == null) {
            projectsLoaded = true
            return
        }
        projectsYamlSha = file.sha
        val parsedList = parseProjectsYaml(file.content)
        if (forceReload) {
            projects.clear()
            projectPrefixes.clear()
            projectIconPaths.clear()
            iconCache.clear()
        }
        projectsLoaded = true
        for (parsed in parsedList) {
            if (forceReload || parsed.dto.id !in projects) {
                projects[parsed.dto.id] = parsed.dto
            }
            projectPrefixes[parsed.dto.id] = parsed.prefixes
            if (parsed.iconRepoPath.isNotBlank()) {
                projectIconPaths[parsed.dto.id] = parsed.iconRepoPath
            }
        }
        // Pre-warm small project icons in parallel and inline <= 32KB as data: URLs to avoid N separate fetches.
        val iconEntries = projectIconPaths.entries.toList()
        if (iconEntries.isNotEmpty()) {
            val loaded = coroutineScope {
                iconEntries.map { (projId, rawPath) ->
                    async {
                        val candidates = if (rawPath.startsWith("config/")) listOf(rawPath) else listOf("config/$rawPath", rawPath)
                        val bytes = candidates.firstNotNullOfOrNull { p -> runCatching { gh.getFileBytes(p) }.getOrNull() }
                            ?: return@async null
                        val mime = mimeForIconPath(rawPath)
                        Triple(projId, bytes, mime)
                    }
                }.awaitAll()
            }
            for (triple in loaded) {
                if (triple == null) continue
                val (projId, bytes, mime) = triple
                iconCache[projId] = bytes to mime
                if (bytes.size <= 32 * 1024 && space.ditto.server.core.SecurityValidators.isAllowedImageMime(mime)) {
                    val dataUrl = "data:$mime;base64,${Base64.encode(bytes)}"
                    projects[projId]?.let { cur -> projects[projId] = cur.copy(iconImage = dataUrl) }
                }
            }
        }
    }

    private fun mimeForIconPath(rawPath: String): String = when {
        rawPath.endsWith(".svg", ignoreCase = true) -> "image/svg+xml"
        rawPath.endsWith(".png", ignoreCase = true) -> "image/png"
        rawPath.endsWith(".webp", ignoreCase = true) -> "image/webp"
        rawPath.endsWith(".jpg", ignoreCase = true) || rawPath.endsWith(".jpeg", ignoreCase = true) -> "image/jpeg"
        rawPath.endsWith(".ico", ignoreCase = true) -> "image/x-icon"
        else -> "application/octet-stream"
    }

    private suspend fun ensureTreeLoaded(forceReload: Boolean = false) {
        if (treeLoaded && !forceReload) return
        if (forceReload) {
            knownItemPaths.clear()
        }
        val prefix = "${rootPrefix.trimEnd('/')}/"
        val entries = runCatching { gh.listTree(prefix) }.getOrNull() ?: return
        if (entries.isNotEmpty()) treeLoaded = true
        for (entry in entries) {
            if (entry.type != "blob" || !entry.path.endsWith(".md", ignoreCase = true)) continue
            val rel = entry.path.removePrefix(prefix).removeSuffix(".md").removeSuffix(".MD")
            val slash = rel.indexOf('/')
            if (slash <= 0 || slash >= rel.lastIndex) continue
            val proj = rel.substring(0, slash)
            val id = rel.substring(slash + 1)
            if ('/' in id) continue
            knownItemPaths[proj to id] = entry.path
            val num = id.substringAfterLast('-', "").toIntOrNull()
            if (num != null && num > (counters[proj] ?: 0)) {
                counters[proj] = num
            }
        }
    }

    private fun ingestBoardDoc(doc: FirestoreDocument): Boolean {
        val proj = doc.id
        val rows = (doc.fields["rows"] as? JsonArray) ?: (doc.fields["items"] as? JsonArray) ?: return false
        fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        for (el in rows) {
            val obj = el as? JsonObject ?: continue
            val id = obj.str("id") ?: continue
            val key = proj to id
            val num = id.substringAfterLast('-', "").toIntOrNull()
            if (num != null && num > (counters[proj] ?: 0)) {
                counters[proj] = num
            }
            if (key in items && key !in stubItems) continue
            val tags = (obj["tags"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val aliases = (obj["aliases"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val assignees = (obj["assignees"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val enumTags = obj["enum_tags"] as? JsonObject
            val priority = normalizePriority(
                obj.str("priority")
                    ?: enumTags?.str("priority"),
            )
            val updated = normalizeTimestamp(
                obj.str("updated")
                    ?: obj.str("updated_at")
                    ?: "",
            )
            items[key] = ItemRecord(
                id = id,
                project = proj,
                title = obj.str("title") ?: id,
                kind = obj.str("kind") ?: "task",
                state = obj.str("state") ?: "backlog",
                priority = priority,
                assignees = assignees,
                tags = tags,
                roadmap = obj.str("roadmap") ?: "",
                aliases = aliases,
                deadline = obj.str("deadline") ?: obj.str("due") ?: "",
                rank = obj.str("rank") ?: "",
                completedAt = normalizeTimestamp(obj.str("completed_at") ?: ""),
                stateChangedAt = normalizeTimestamp(obj.str("state_changed_at") ?: ""),
                bodyMd = "",
                createdAt = normalizeTimestamp(obj.str("created") ?: obj.str("created_at") ?: ""),
                updatedAt = updated,
                approved = obj.str("approved")?.toBooleanStrictOrNull() ?: true,
            )
            stubItems += key
        }
        hydratedProjects += proj
        return true
    }

    private suspend fun ensureItemsHydrated(project: String?) {
        if (!project.isNullOrBlank() && project in hydratedProjects) return
        if (project.isNullOrBlank() && allBoardsHydrated) return
        hydrateMutex.withLock {
            if (!project.isNullOrBlank() && project in hydratedProjects) return
            if (project.isNullOrBlank() && allBoardsHydrated) return

            val fs = firestore
            if (fs != null) {
                if (!project.isNullOrBlank()) {
                    val doc = runCatching { fs.getDocument("boards/$project") }.getOrNull()
                    if (doc != null && ingestBoardDoc(doc)) {
                        hydrateDoneItemsFromFirestore(fs, project)
                        return
                    }
                } else {
                    val docs = runCatching { fs.listDocuments("boards") }.getOrDefault(emptyList())
                    if (docs.isNotEmpty()) {
                        for (doc in docs) ingestBoardDoc(doc)
                        if (!allDoneHydrated) {
                            hydrateAllDoneItemsFromFirestore(fs)
                            allDoneHydrated = true
                        }
                        allBoardsHydrated = true
                        return
                    }
                }
            }

            ensureTreeLoaded()
            val targetProjects = if (project.isNullOrBlank()) {
                knownItemPaths.keys.map { it.first }.distinct()
            } else {
                listOf(project)
            }
            for (proj in targetProjects) {
                if (proj in hydratedProjects) continue
                hydratedProjects += proj
                val paths = knownItemPaths.entries.filter { it.key.first == proj && it.key !in items }
                for (batch in paths.chunked(8)) {
                    val fetched = coroutineScope {
                        batch.map { (key, repoPath) ->
                            async {
                                val file = runCatching { gh.getFile(repoPath) }.getOrNull() ?: return@async null
                                key to parseItemMarkdown(key.first, key.second, file.sha, file.content)
                            }
                        }.awaitAll()
                    }
                    for (pair in fetched) {
                        if (pair != null) {
                            items[pair.first] = pair.second
                            stubItems.remove(pair.first)
                        }
                    }
                }
            }
            if (project.isNullOrBlank()) allBoardsHydrated = true
        }
    }

    private suspend fun hydrateDoneItemsFromFirestore(fs: FirestoreClient, project: String) {
        val query = buildJsonObject {
            put("select", buildJsonObject {
                put("fields", buildJsonArray {
                    add(buildJsonObject { put("fieldPath", "id") })
                    add(buildJsonObject { put("fieldPath", "project") })
                    add(buildJsonObject { put("fieldPath", "front") })
                })
            })
            put("from", buildJsonArray {
                add(buildJsonObject { put("collectionId", "items") })
            })
            put("where", buildJsonObject {
                put("compositeFilter", buildJsonObject {
                    put("op", "AND")
                    put("filters", buildJsonArray {
                        add(buildJsonObject {
                            put("fieldFilter", buildJsonObject {
                                put("field", buildJsonObject { put("fieldPath", "project") })
                                put("op", "EQUAL")
                                put("value", buildJsonObject { put("stringValue", project) })
                            })
                        })
                        add(buildJsonObject {
                            put("fieldFilter", buildJsonObject {
                                put("field", buildJsonObject { put("fieldPath", "front.state") })
                                put("op", "EQUAL")
                                put("value", buildJsonObject { put("stringValue", "done") })
                            })
                        })
                    })
                })
            })
        }
        val docs = runCatching { fs.runQuery("", query) }.getOrDefault(emptyList())
        fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        for (doc in docs) {
            val front = doc.fields["front"] as? JsonObject ?: continue
            val id = doc.fields.str("id") ?: front.str("id") ?: doc.id.substringAfter('~', "")
            if (id.isBlank()) continue
            val key = project to id
            val num = id.substringAfterLast('-', "").toIntOrNull()
            if (num != null && num > (counters[project] ?: 0)) {
                counters[project] = num
            }
            if (key in items && key !in stubItems) continue
            val tags = (front["tags"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val aliases = (front["aliases"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val assignees = (front["assignees"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val enumTags = (front["enum_tags"] as? JsonObject)
                ?.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull.orEmpty() }
                ?.filterValues { it.isNotBlank() }
                ?: emptyMap()
            val phaseHistory = (front["phase_history"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            items[key] = ItemRecord(
                id = id,
                project = project,
                title = front.str("title") ?: id,
                kind = front.str("kind") ?: "task",
                state = front.str("state") ?: "done",
                priority = normalizePriority(front.str("priority") ?: enumTags["priority"]),
                assignees = assignees,
                tags = tags,
                enumTags = enumTags,
                roadmap = front.str("roadmap") ?: "",
                aliases = aliases,
                deadline = front.str("deadline") ?: front.str("due") ?: "",
                rank = front.str("rank") ?: "",
                completedAt = normalizeTimestamp(front.str("completed_at") ?: ""),
                stateChangedAt = normalizeTimestamp(front.str("state_changed_at") ?: ""),
                phaseHistory = phaseHistory,
                bodyMd = "",
                createdBy = front.str("reporter") ?: front.str("created_by") ?: "",
                createdAt = normalizeTimestamp(front.str("created") ?: front.str("created_at") ?: ""),
                updatedAt = normalizeTimestamp(front.str("updated") ?: front.str("updated_at") ?: ""),
                approved = front.str("approved")?.toBooleanStrictOrNull() ?: true,
            )
            stubItems += key
        }
    }

    private suspend fun hydrateAllDoneItemsFromFirestore(fs: FirestoreClient) {
        val query = buildJsonObject {
            put("select", buildJsonObject {
                put("fields", buildJsonArray {
                    add(buildJsonObject { put("fieldPath", "id") })
                    add(buildJsonObject { put("fieldPath", "project") })
                    add(buildJsonObject { put("fieldPath", "front") })
                })
            })
            put("from", buildJsonArray {
                add(buildJsonObject { put("collectionId", "items") })
            })
            put("where", buildJsonObject {
                put("fieldFilter", buildJsonObject {
                    put("field", buildJsonObject { put("fieldPath", "front.state") })
                    put("op", "EQUAL")
                    put("value", buildJsonObject { put("stringValue", "done") })
                })
            })
        }
        val docs = runCatching { fs.runQuery("", query) }.getOrDefault(emptyList())
        fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        for (doc in docs) {
            val front = doc.fields["front"] as? JsonObject ?: continue
            val project = doc.fields.str("project") ?: front.str("project") ?: doc.id.substringBefore('~', "")
            val id = doc.fields.str("id") ?: front.str("id") ?: doc.id.substringAfter('~', "")
            if (project.isBlank() || id.isBlank()) continue
            val key = project to id
            val num = id.substringAfterLast('-', "").toIntOrNull()
            if (num != null && num > (counters[project] ?: 0)) {
                counters[project] = num
            }
            if (key in items && key !in stubItems) continue
            val tags = (front["tags"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val aliases = (front["aliases"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val assignees = (front["assignees"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val enumTags = (front["enum_tags"] as? JsonObject)
                ?.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull.orEmpty() }
                ?.filterValues { it.isNotBlank() }
                ?: emptyMap()
            val phaseHistory = (front["phase_history"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            items[key] = ItemRecord(
                id = id,
                project = project,
                title = front.str("title") ?: id,
                kind = front.str("kind") ?: "task",
                state = front.str("state") ?: "done",
                priority = normalizePriority(front.str("priority") ?: enumTags["priority"]),
                assignees = assignees,
                tags = tags,
                enumTags = enumTags,
                roadmap = front.str("roadmap") ?: "",
                aliases = aliases,
                deadline = front.str("deadline") ?: front.str("due") ?: "",
                rank = front.str("rank") ?: "",
                completedAt = normalizeTimestamp(front.str("completed_at") ?: ""),
                stateChangedAt = normalizeTimestamp(front.str("state_changed_at") ?: ""),
                phaseHistory = phaseHistory,
                bodyMd = "",
                createdBy = front.str("reporter") ?: front.str("created_by") ?: "",
                createdAt = normalizeTimestamp(front.str("created") ?: front.str("created_at") ?: ""),
                updatedAt = normalizeTimestamp(front.str("updated") ?: front.str("updated_at") ?: ""),
                approved = front.str("approved")?.toBooleanStrictOrNull() ?: true,
            )
            stubItems += key
        }
    }

    private suspend fun resolveProjectByItemId(id: String): String? {
        ensureProjectsLoaded()
        val lastDash = id.lastIndexOf('-')
        if (lastDash <= 0) return null
        val fullPrefix = id.substring(0, lastDash).uppercase()
        val firstDash = id.indexOf('-')
        val basePrefix = if (firstDash > 0) id.substring(0, firstDash).uppercase() else fullPrefix
        for (proj in projects.values) {
            if (proj.key.equals(fullPrefix, ignoreCase = true) || proj.key.equals(basePrefix, ignoreCase = true)) {
                return proj.id
            }
            val extra = projectPrefixes[proj.id].orEmpty()
            if (extra.any { it.equals(fullPrefix, ignoreCase = true) || it.equals(basePrefix, ignoreCase = true) }) {
                return proj.id
            }
        }
        return null
    }

    override suspend fun listProjects(): List<ProjectDto> {
        ensureProjectsLoaded()
        return projects.values.toList()
    }

    override suspend fun getProject(id: String): ProjectDto? {
        ensureProjectsLoaded()
        return projects[id]
            ?: projects.values.firstOrNull { it.id.equals(id, ignoreCase = true) || it.key.equals(id, ignoreCase = true) }
    }

    override suspend fun saveProject(project: ProjectDto) {
        ensureProjectsLoaded()
        projects[project.id] = project
        projectPrefixes.putIfAbsentCompat(project.id, listOf(project.key))
        val snapshot = project
        pusher.enqueue {
            val file = runCatching { gh.getFile(PROJECTS_YAML_PATH) }.getOrNull()
            val currentYaml = file?.content ?: "projects:\n"
            val updatedYaml = upsertProjectInYaml(currentYaml, snapshot)
            if (updatedYaml != currentYaml) {
                val newSha = gh.putFile(
                    path = PROJECTS_YAML_PATH,
                    content = updatedYaml,
                    message = "projects: update ${snapshot.id}",
                    sha = file?.sha ?: projectsYamlSha,
                )
                if (newSha.isNotBlank()) projectsYamlSha = newSha
            }
        }
    }

    override suspend fun listItems(project: String?): List<ItemRecord> {
        ensureProjectsLoaded()
        ensureItemsHydrated(project)
        return if (project.isNullOrBlank()) items.values.toList()
        else items.values.filter { it.project == project }
    }

    private suspend fun hydrateCanonicalRecord(record: ItemRecord): ItemRecord {
        val canonKey = record.project to record.id
        if (canonKey !in stubItems) return record
        val file = runCatching { gh.getFile(itemPath(record.project, record.id)) }.getOrNull() ?: return record
        val parsed = parseItemMarkdown(record.project, record.id, file.sha, file.content)
        items[canonKey] = parsed
        stubItems.remove(canonKey)
        return parsed
    }

    private fun findCachedMatch(project: String?, safeId: String): ItemRecord? =
        items.values.firstOrNull { item ->
            (project == null || item.project.equals(project, ignoreCase = true)) && (
                item.id.equals(safeId, ignoreCase = true) ||
                    item.aliases.any { a -> a.equals(safeId, ignoreCase = true) }
                )
        }

    override suspend fun getItem(project: String, id: String): ItemRecord? {
        val safeId = SecurityValidators.safePathSegment(id.trim()) ?: return null
        if (project.isBlank()) {
            return findItem(safeId)
        }
        val resolvedProject = SecurityValidators.safePathSegment(project.trim()) ?: return null
        val key = resolvedProject to safeId
        if (key in items && key !in stubItems) return items[key]
        findCachedMatch(resolvedProject, safeId)?.let { return hydrateCanonicalRecord(it) }

        val file = runCatching { gh.getFile(itemPath(resolvedProject, safeId)) }.getOrNull()
        if (file != null) {
            val parsed = parseItemMarkdown(resolvedProject, safeId, file.sha, file.content)
            items[key] = parsed
            stubItems.remove(key)
            return parsed
        }
        ensureItemsHydrated(resolvedProject)
        findCachedMatch(resolvedProject, safeId)?.let { return hydrateCanonicalRecord(it) }
        return null
    }

    override suspend fun findItem(id: String): ItemRecord? {
        val safeId = SecurityValidators.safePathSegment(id.trim()) ?: return null
        findCachedMatch(null, safeId)?.let { return hydrateCanonicalRecord(it) }
        val byPrefix = resolveProjectByItemId(safeId)
        if (byPrefix != null) {
            getItem(byPrefix, safeId)?.let { return it }
        }
        ensureTreeLoaded()
        knownItemPaths.keys.firstOrNull { it.second.equals(safeId, ignoreCase = true) }?.let { (p, canonicalId) ->
            getItem(p, canonicalId)?.let { return it }
        }
        ensureItemsHydrated(null)
        findCachedMatch(null, safeId)?.let { return hydrateCanonicalRecord(it) }
        return null
    }

    override suspend fun nextSeqForPrefix(project: String, prefix: String): Int {
        ensureItemsHydrated(project)
        ensureTreeLoaded()
        val upperPrefix = prefix.trim().uppercase()
        val re = Regex("^${Regex.escape(upperPrefix)}-(\\d+)$", RegexOption.IGNORE_CASE)
        var maxSeq = 0
        for ((key, item) in items) {
            if (!key.first.equals(project, ignoreCase = true)) continue
            re.matchEntire(item.id)?.groupValues?.get(1)?.toIntOrNull()?.let { n ->
                if (n > maxSeq) maxSeq = n
            }
            for (alias in item.aliases) {
                re.matchEntire(alias)?.groupValues?.get(1)?.toIntOrNull()?.let { n ->
                    if (n > maxSeq) maxSeq = n
                }
            }
        }
        for (key in knownItemPaths.keys) {
            if (!key.first.equals(project, ignoreCase = true)) continue
            re.matchEntire(key.second)?.groupValues?.get(1)?.toIntOrNull()?.let { n ->
                if (n > maxSeq) maxSeq = n
            }
        }
        val counterKey = "${project.lowercase()}:$upperPrefix"
        val next = maxOf(maxSeq, counters[counterKey] ?: 0) + 1
        counters[counterKey] = next
        return next
    }

    override suspend fun migrateItem(project: String, oldId: String, updated: ItemRecord): ItemRecord {
        val mergedAliases = (updated.aliases + oldId)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(updated.id, ignoreCase = true) }
            .distinctBy { it.uppercase() }
        val finalItem = updated.copy(aliases = mergedAliases)

        val oldKey = items.keys.firstOrNull { (p, existingId) ->
            p.equals(project, ignoreCase = true) && existingId.equals(oldId, ignoreCase = true)
        } ?: (project to oldId)
        val oldRecord = items.remove(oldKey)
        stubItems.remove(oldKey)
        knownItemPaths.remove(oldKey)

        val newKey = finalItem.project to finalItem.id
        val existingNewSha = items[newKey]?.sha?.takeIf(::isGitBlobSha)
        val rendered = renderItemMarkdown(finalItem)
        items[newKey] = finalItem
        stubItems.remove(newKey)
        knownItemPaths[newKey] = itemPath(finalItem.project, finalItem.id)

        firestore?.let { fs ->
            runCatching {
                removeBoardRowFromFirestore(fs, project, oldId)
                syncBoardRowToFirestore(fs, finalItem)
            }.getOrNull()
        }
        val oldPath = itemPath(project, oldId)
        val newPath = itemPath(finalItem.project, finalItem.id)
        val oldShaHint = oldRecord?.sha?.takeIf(::isGitBlobSha).orEmpty()
        pusher.enqueue {
            firestore?.let { fs ->
                runCatching { syncItemDocToFirestore(fs, finalItem) }.getOrNull()
                runCatching { fs.deleteDocument("items/$project~$oldId") }.getOrNull()
            }
            val newSha = gh.putFile(
                path = newPath,
                content = rendered,
                message = "backlog(${finalItem.project}): migrate $oldId -> ${finalItem.id}",
                sha = existingNewSha,
            )
            if (newSha.isNotBlank()) {
                items[newKey] = finalItem.copy(sha = newSha)
            }
            val shaToDelete = oldShaHint.ifBlank { runCatching { gh.getFile(oldPath)?.sha }.getOrNull().orEmpty() }
            if (shaToDelete.isNotBlank()) {
                runCatching {
                    gh.deleteFile(
                        path = oldPath,
                        message = "backlog(${finalItem.project}): remove migrated $oldId (now ${finalItem.id})",
                        sha = shaToDelete,
                    )
                }
            }
        }
        return finalItem
    }

    private fun isGitBlobSha(sha: String): Boolean =
        sha.length == 40 && sha.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    override suspend fun saveItem(item: ItemRecord) {
        val key = item.project to item.id
        val existingSha = items[key]?.sha
        val rendered = renderItemMarkdown(item)
        items[key] = item
        stubItems.remove(key)
        firestore?.let { fs ->
            runCatching { syncBoardRowToFirestore(fs, item) }.getOrNull()
        }
        pusher.enqueue {
            firestore?.let { fs ->
                runCatching { syncItemDocToFirestore(fs, item) }.getOrNull()
            }
            val newSha = gh.putFile(
                path = itemPath(item.project, item.id),
                content = rendered,
                message = "backlog(${item.project}): update ${item.id}",
                sha = existingSha,
            )
            if (newSha.isNotBlank()) {
                items[item.project to item.id] = item.copy(sha = newSha)
            }
        }
    }

    private fun isOpenState(state: String): Boolean {
        val s = state.trim().lowercase()
        return s != "done" && s != "wontfix" && s != "dropped"
    }

    private fun buildBoardRowJson(item: ItemRecord, prevRow: JsonObject? = null): JsonObject = buildJsonObject {
        prevRow?.forEach { (k, v) ->
            if (k != "roadmap" && k != "deadline" && k != "rank" && k != "state_changed_at") put(k, v)
        }
        put("id", item.id)
        put("title", item.title)
        put("kind", item.kind)
        put("state", item.state)
        put("priority", normalizePriority(item.priority))
        if (item.createdAt.isNotBlank()) put("created", normalizeTimestamp(item.createdAt))
        put("updated", normalizeTimestamp(item.updatedAt))
        if (item.roadmap.isNotBlank()) put("roadmap", item.roadmap)
        if (item.deadline.isNotBlank()) put("deadline", item.deadline)
        if (item.rank.isNotBlank()) put("rank", item.rank)
        if (item.stateChangedAt.isNotBlank()) put("state_changed_at", normalizeTimestamp(item.stateChangedAt))
        if (item.aliases.isNotEmpty()) put("aliases", buildJsonArray { item.aliases.forEach { add(JsonPrimitive(it)) } })
        put("assignees", buildJsonArray { item.assignees.forEach { add(JsonPrimitive(it)) } })
        put("tags", buildJsonArray { item.tags.forEach { add(JsonPrimitive(it)) } })
        if (item.enumTags.isNotEmpty() || prevRow?.get("enum_tags") != null) {
            put("enum_tags", buildJsonObject {
                item.enumTags.forEach { (k, v) -> put(k, v) }
                if ("priority" !in item.enumTags && item.priority.isNotBlank()) {
                    put("priority", normalizePriority(item.priority))
                }
            })
        }
    }

    private fun computeBoardCounts(rows: List<JsonObject>): JsonObject {
        val counts = linkedMapOf<String, Int>()
        for (row in rows) {
            val st = (row["state"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            counts[st] = (counts[st] ?: 0) + 1
        }
        return buildJsonObject { counts.forEach { (k, v) -> put(k, v) } }
    }

    private suspend fun syncBoardRowToFirestore(fs: FirestoreClient, item: ItemRecord) {
        val doc = fs.getDocument("boards/${item.project}")
        val existingRows = (doc?.fields?.get("rows") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        var prevRow: JsonObject? = null
        val kept = mutableListOf<JsonObject>()
        for (row in existingRows) {
            val rowId = (row["id"] as? JsonPrimitive)?.contentOrNull
            if (rowId.equals(item.id, ignoreCase = true)) {
                prevRow = row
            } else {
                kept += row
            }
        }
        if (isOpenState(item.state)) {
            kept += buildBoardRowJson(item, prevRow)
        }
        val (isPriv, allowedMembers) = projectAccessFields(item.project)
        val boardFields = buildJsonObject {
            put("rows", JsonArray(kept))
            put("counts", computeBoardCounts(kept))
            put("private", isPriv)
            put("allowed_members", JsonArray(allowedMembers.map(::JsonPrimitive)))
        }
        fs.patchDocument("boards/${item.project}", boardFields)
    }

    private suspend fun removeBoardRowFromFirestore(fs: FirestoreClient, project: String, itemId: String) {
        val doc = fs.getDocument("boards/$project") ?: return
        val existingRows = (doc.fields["rows"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val kept = existingRows.filterNot { row ->
            (row["id"] as? JsonPrimitive)?.contentOrNull.equals(itemId, ignoreCase = true)
        }
        val (isPriv, allowedMembers) = projectAccessFields(project)
        val boardFields = buildJsonObject {
            put("rows", JsonArray(kept))
            put("counts", computeBoardCounts(kept))
            put("private", isPriv)
            put("allowed_members", JsonArray(allowedMembers.map(::JsonPrimitive)))
        }
        fs.patchDocument("boards/$project", boardFields)
    }

    private suspend fun reconcileProjectBoardToFirestore(
        fs: FirestoreClient,
        project: String,
        projectItems: List<ItemRecord>,
    ) {
        val openRows = projectItems
            .filter { isOpenState(it.state) }
            .map { buildBoardRowJson(it) }
        val (isPriv, allowedMembers) = projectAccessFields(project)
        val boardFields = buildJsonObject {
            put("rows", JsonArray(openRows))
            put("counts", computeBoardCounts(openRows))
            put("private", isPriv)
            put("allowed_members", JsonArray(allowedMembers.map(::JsonPrimitive)))
        }
        fs.patchDocument("boards/$project", boardFields)
    }

    private suspend fun projectAccessFields(projectId: String): Pair<Boolean, List<String>> {
        val dtoPriv = projects[projectId]?.private == true
        val ac = accessControl ?: return dtoPriv to emptyList()
        val isPriv = ac.isProjectPrivate(projectId, dtoPriv)
        val allowed = if (isPriv) ac.allowedMembersForProject(projectId) else emptyList()
        return isPriv to allowed
    }

    private suspend fun syncItemDocToFirestore(fs: FirestoreClient, item: ItemRecord) {
        val front = buildJsonObject {
            put("id", item.id)
            put("project", item.project)
            put("title", item.title)
            put("kind", item.kind)
            put("state", item.state)
            put("priority", normalizePriority(item.priority))
            put("reporter", item.createdBy)
            put("created", normalizeTimestamp(item.createdAt))
            put("updated", normalizeTimestamp(item.updatedAt))
            put("roadmap", item.roadmap)
            put("deadline", item.deadline)
            if (item.rank.isNotBlank()) put("rank", item.rank)
            if (item.completedAt.isNotBlank()) put("completed_at", normalizeTimestamp(item.completedAt))
            if (item.stateChangedAt.isNotBlank()) put("state_changed_at", normalizeTimestamp(item.stateChangedAt))
            if (item.phaseHistory.isNotEmpty()) put("phase_history", buildJsonArray { item.phaseHistory.forEach { add(JsonPrimitive(it)) } })
            put("aliases", buildJsonArray { item.aliases.forEach { add(JsonPrimitive(it)) } })
            put("approved", item.approved)
            put("assignees", buildJsonArray { item.assignees.forEach { add(JsonPrimitive(it)) } })
            put("tags", buildJsonArray { item.tags.forEach { add(JsonPrimitive(it)) } })
            put("enum_tags", buildJsonObject { item.enumTags.forEach { (k, v) -> put(k, v) } })
        }
        val fields = buildJsonObject {
            put("id", item.id)
            put("project", item.project)
            put("front", front)
            put("body_md", item.bodyMd)
        }
        fs.patchDocument("items/${item.project}~${item.id}", fields)
    }

    /**
     * Full cache reload + GitHub-to-Firestore reconciliation for all projects (or a single
     * [projectFilter]). Reloads `config/projects.yaml` and the git tree once, fetches item
     * markdown files in bounded batches, rebuilds each project's open `boards/{project}`
     * rows/counts (removing drifted `done`/`wontfix`/`dropped` or deleted items), and updates
     * `items/{project}~{id}` documents.
     */
    suspend fun resyncAll(projectFilter: String? = null): ResyncReport = hydrateMutex.withLock {
        val filter = projectFilter?.trim()?.takeIf { it.isNotEmpty() }
        val errors = mutableListOf<String>()

        if (filter == null) {
            items.clear()
            stubItems.clear()
            hydratedProjects.clear()
            counters.clear()
            allBoardsHydrated = false
            allDoneHydrated = false
        } else {
            val matchingKeys = items.keys.filter { it.first.equals(filter, ignoreCase = true) }
            matchingKeys.forEach { k ->
                items.remove(k)
                stubItems.remove(k)
            }
            hydratedProjects.removeAll { it.equals(filter, ignoreCase = true) }
            counters.keys.filter { it.equals(filter, ignoreCase = true) }.forEach { counters.remove(it) }
        }

        ensureProjectsLoaded(forceReload = true)
        ensureTreeLoaded(forceReload = true)

        val allProjects = (projects.keys + knownItemPaths.keys.map { it.first }).distinct()
        val targetProjects = if (filter == null) {
            allProjects
        } else {
            allProjects.filter { it.equals(filter, ignoreCase = true) }
                .ifEmpty { listOf(filter) }
        }

        var itemsSynced = 0
        for (proj in targetProjects) {
            val paths = knownItemPaths.entries.filter { it.key.first == proj }
            val projectItems = mutableListOf<ItemRecord>()
            for (batch in paths.chunked(8)) {
                val fetched = coroutineScope {
                    batch.map { (key, repoPath) ->
                        async {
                            runCatching {
                                val file = gh.getFile(repoPath) ?: return@runCatching null
                                key to parseItemMarkdown(key.first, key.second, file.sha, file.content)
                            }.onFailure { err ->
                                errors += "fetch $repoPath: ${err.message ?: "unknown error"}"
                            }.getOrNull()
                        }
                    }.awaitAll()
                }
                for (pair in fetched) {
                    if (pair != null) {
                        val (key, record) = pair
                        items[key] = record
                        stubItems.remove(key)
                        projectItems += record
                        itemsSynced++
                        val num = key.second.substringAfterLast('-', "").toIntOrNull()
                        if (num != null && num > (counters[proj] ?: 0)) {
                            counters[proj] = num
                        }
                    }
                }
            }
            hydratedProjects += proj

            firestore?.let { fs ->
                runCatching { reconcileProjectBoardToFirestore(fs, proj, projectItems) }
                    .onFailure { err -> errors += "reconcile board $proj: ${err.message ?: "unknown error"}" }
                for (batch in projectItems.chunked(8)) {
                    coroutineScope {
                        batch.map { record ->
                            async {
                                runCatching { syncItemDocToFirestore(fs, record) }
                                    .onFailure { err ->
                                        errors += "sync item ${record.project}~${record.id}: ${err.message ?: "unknown error"}"
                                    }
                            }
                        }.awaitAll()
                    }
                }
            }
        }
        if (filter == null) allBoardsHydrated = true

        ResyncReport(
            projectsSynced = targetProjects.size,
            itemsSynced = itemsSynced,
            errors = errors,
        )
    }

    /**
     * Lightweight incremental refresh for touched repo paths from a data-repo `push` webhook.
     * Reloads `config/projects.yaml` if touched, refreshes modified/added item files, removes
     * deleted items, and updates Firestore `boards/{project}` + `items/{project}~{id}` immediately.
     */
    suspend fun resyncPaths(paths: List<String>): ResyncReport = hydrateMutex.withLock {
        val cleanPaths = paths.map { it.trimStart('/') }.filter { it.isNotBlank() }.distinct()
        if (cleanPaths.isEmpty()) return@withLock ResyncReport()

        val errors = mutableListOf<String>()
        if (cleanPaths.any { it == PROJECTS_YAML_PATH || it.startsWith("config/icons/") }) {
            ensureProjectsLoaded(forceReload = true)
        }

        val prefix = "${rootPrefix.trimEnd('/')}/"
        val touchedProjects = mutableSetOf<String>()
        var itemsSynced = 0

        for (repoPath in cleanPaths) {
            if (!repoPath.startsWith(prefix) || !repoPath.endsWith(".md", ignoreCase = true)) continue
            val rel = repoPath.removePrefix(prefix).removeSuffix(".md").removeSuffix(".MD")
            val slash = rel.indexOf('/')
            if (slash <= 0 || slash >= rel.lastIndex) continue
            val proj = rel.substring(0, slash)
            val id = rel.substring(slash + 1)
            if ('/' in id) continue

            val key = proj to id
            touchedProjects += proj
            val fileResult = runCatching { gh.getFile(repoPath) }
            if (fileResult.isFailure) {
                errors += "fetch $repoPath: ${fileResult.exceptionOrNull()?.message ?: "unknown error"}"
                continue
            }
            val file = fileResult.getOrNull()
            if (file != null) {
                val parsed = parseItemMarkdown(proj, id, file.sha, file.content)
                items[key] = parsed
                stubItems.remove(key)
                knownItemPaths[key] = repoPath
                val num = id.substringAfterLast('-', "").toIntOrNull()
                if (num != null && num > (counters[proj] ?: 0)) {
                    counters[proj] = num
                }
                itemsSynced++
                firestore?.let { fs ->
                    runCatching { syncBoardRowToFirestore(fs, parsed) }
                        .onFailure { err -> errors += "sync board $proj/$id: ${err.message ?: "unknown error"}" }
                    runCatching { syncItemDocToFirestore(fs, parsed) }
                        .onFailure { err -> errors += "sync item $proj~$id: ${err.message ?: "unknown error"}" }
                }
            } else {
                items.remove(key)
                stubItems.remove(key)
                knownItemPaths.remove(key)
                itemsSynced++
                firestore?.let { fs ->
                    runCatching { removeBoardRowFromFirestore(fs, proj, id) }
                        .onFailure { err -> errors += "remove board row $proj/$id: ${err.message ?: "unknown error"}" }
                    runCatching { fs.deleteDocument("items/$proj~$id") }
                        .onFailure { err -> errors += "delete item $proj~$id: ${err.message ?: "unknown error"}" }
                }
            }
        }

        ResyncReport(
            projectsSynced = touchedProjects.size,
            itemsSynced = itemsSynced,
            errors = errors,
        )
    }

    override suspend fun nextSeq(projectId: String): Int {
        ensureItemsHydrated(projectId)
        ensureTreeLoaded()
        val next = (counters[projectId] ?: 0) + 1
        counters[projectId] = next
        return next
    }

    override suspend fun getProjectIcon(projectId: String): Pair<ByteArray, String>? {
        iconCache[projectId]?.let { return it }
        ensureProjectsLoaded()
        val rawPath = projectIconPaths[projectId]?.takeIf { it.isNotBlank() } ?: return null
        val candidates = if (rawPath.startsWith("config/")) listOf(rawPath) else listOf("config/$rawPath", rawPath)
        val bytes = candidates.firstNotNullOfOrNull { p -> runCatching { gh.getFileBytes(p) }.getOrNull() }
            ?: return null
        val mime = when {
            rawPath.endsWith(".svg", ignoreCase = true) -> "image/svg+xml"
            rawPath.endsWith(".png", ignoreCase = true) -> "image/png"
            rawPath.endsWith(".webp", ignoreCase = true) -> "image/webp"
            rawPath.endsWith(".jpg", ignoreCase = true) || rawPath.endsWith(".jpeg", ignoreCase = true) -> "image/jpeg"
            rawPath.endsWith(".ico", ignoreCase = true) -> "image/x-icon"
            else -> "application/octet-stream"
        }
        val pair = bytes to mime
        iconCache[projectId] = pair
        return pair
    }

    data class ParsedProject(
        val dto: ProjectDto,
        val prefixes: List<String>,
        val hidden: Boolean = false,
        /** Parsed from `private: true` in `config/projects.yaml`; wire to `ProjectDto.private` during integration. */
        val isPrivate: Boolean = false,
        val iconRepoPath: String = "",
    )

    companion object {
        const val PROJECTS_YAML_PATH = "config/projects.yaml"

        private fun <K, V> MutableMap<K, V>.putIfAbsentCompat(key: K, value: V) {
            if (key !in this) this[key] = value
        }

        /**
         * Parses `config/projects.yaml` into [ParsedProject] entries without a JVM YAML library.
         */
        fun parseProjectsYaml(yaml: String): List<ParsedProject> {
            val out = mutableListOf<ParsedProject>()
            var current: MutableMap<String, String>? = null
            var repos = mutableListOf<String>()
            var prefixes = mutableListOf<String>()
            var customFields = linkedMapOf<String, String>()
            var listMode = "" // "" | "repos" | "id_prefixes" | "custom_fields"
            var listKeyIndent = 0

            fun flush() {
                val m = current ?: return
                val id = m["id"].orEmpty().trim()
                if (id.isNotEmpty()) {
                    val key = m["key"].orEmpty().trim().ifEmpty {
                        id.filter { it.isLetterOrDigit() }.take(4).uppercase().ifEmpty { "PRJ" }
                    }
                    val inlineRepos = m["repos"]?.let(::parseInlineList).orEmpty()
                    val allRepos = (inlineRepos + repos).distinct()
                    val allPrefixes = (prefixes + key).map { it.uppercase() }.distinct()
                    val rawIcon = m["icon"].orEmpty().trim()
                    val isImageIcon = rawIcon.isNotEmpty() && (
                        '/' in rawIcon ||
                            rawIcon.endsWith(".png", ignoreCase = true) ||
                            rawIcon.endsWith(".svg", ignoreCase = true) ||
                            rawIcon.endsWith(".webp", ignoreCase = true) ||
                            rawIcon.endsWith(".jpg", ignoreCase = true) ||
                            rawIcon.endsWith(".jpeg", ignoreCase = true) ||
                            rawIcon.endsWith(".ico", ignoreCase = true)
                        )
                    val icon = if (isImageIcon) "" else rawIcon
                    val iconImage = if (isImageIcon) "/api/projects/$id/icon" else ""
                    val iconUrl = m["icon_url"].orEmpty().trim()
                    val iconEmoji = m["icon_emoji"].orEmpty().trim()
                    val isPrivateFlag = m["private"]?.trim()?.equals("true", ignoreCase = true) ?: false
                    val status = m["status"].orEmpty().trim().ifBlank { "active" }
                    out += ParsedProject(
                        dto = ProjectDto(
                            id = id,
                            key = key,
                            name = m["name"].orEmpty().trim().ifEmpty { id },
                            repos = allRepos,
                            shared = m["shared"]?.trim()?.equals("true", ignoreCase = true) ?: false,
                            private = isPrivateFlag,
                            icon = icon,
                            iconImage = iconImage,
                            iconUrl = iconUrl,
                            iconEmoji = iconEmoji,
                            status = status,
                            customFields = customFields.toMap(),
                        ),
                        prefixes = allPrefixes,
                        hidden = m["hidden"]?.trim()?.equals("true", ignoreCase = true) ?: false,
                        isPrivate = isPrivateFlag,
                        iconRepoPath = if (isImageIcon) rawIcon else "",
                    )
                }
                current = null
                repos = mutableListOf()
                prefixes = mutableListOf()
                customFields = linkedMapOf()
                listMode = ""
                listKeyIndent = 0
            }

            for (rawLine in yaml.lineSequence()) {
                val noComment = stripYamlComment(rawLine)
                val trimmed = noComment.trim()
                if (trimmed.isEmpty() || trimmed == "projects:" || trimmed == "projects: []") continue

                val indent = rawLine.takeWhile { it == ' ' }.length
                val inNestedList = listMode.isNotEmpty() &&
                    (indent > listKeyIndent || (indent == listKeyIndent && trimmed.startsWith("- ")))
                if (inNestedList) {
                    if (listMode == "repos" && trimmed.startsWith("- ")) {
                        val item = unquote(trimmed.removePrefix("- ").trim())
                        if (item.isNotEmpty()) repos += item
                        continue
                    }
                    if (listMode == "id_prefixes") {
                        val rest = if (trimmed.startsWith("- ")) trimmed.removePrefix("- ").trim() else trimmed
                        val kv = parseKeyValue(rest)
                        if (kv != null && kv.first == "prefix" && kv.second.isNotEmpty()) {
                            prefixes += kv.second
                        } else if (kv == null && trimmed.startsWith("- ") && rest.isNotEmpty()) {
                            prefixes += unquote(rest)
                        }
                        continue
                    }
                    if (listMode == "custom_fields") {
                        val kv = parseKeyValue(trimmed)
                        if (kv != null && kv.first.isNotEmpty() && kv.second.isNotEmpty()) {
                            customFields[unquote(kv.first)] = kv.second
                        }
                        continue
                    }
                } else if (listMode.isNotEmpty()) {
                    listMode = ""
                }

                if (trimmed.startsWith("- ") && indent <= 2) {
                    flush()
                    current = mutableMapOf()
                    val rest = trimmed.removePrefix("- ").trim()
                    parseKeyValue(rest)?.let { (k, v) ->
                        current!![k] = v
                        if (v.isEmpty() && (k == "repos" || k == "id_prefixes" || k == "custom_fields" || k == "links" || k == "meta")) {
                            listMode = if (k == "links" || k == "meta") "custom_fields" else k
                            listKeyIndent = indent + 2
                        }
                    }
                } else if (trimmed == "-" && indent <= 2) {
                    flush()
                    current = mutableMapOf()
                } else {
                    val map = current ?: continue
                    val kv = parseKeyValue(trimmed) ?: continue
                    val (k, v) = kv
                    map[k] = v
                    if (v.isEmpty() && (k == "repos" || k == "id_prefixes" || k == "custom_fields" || k == "links" || k == "meta")) {
                        listMode = if (k == "links" || k == "meta") "custom_fields" else k
                        listKeyIndent = indent
                    }
                }
            }
            flush()
            return out
        }

        /**
         * Updates an existing project's `name`, `repos`, `private`, `status`, and `custom_fields`
         * inside `config/projects.yaml` (preserving surrounding comments and other projects),
         * or appends a new project block if not yet present.
         */
        fun upsertProjectInYaml(yaml: String, project: ProjectDto): String {
            val lines = yaml.lines().toMutableList()
            // Locate block ranges (`- ...` at indent <= 2).
            val blockStarts = mutableListOf<Int>()
            for (i in lines.indices) {
                val raw = lines[i]
                val trimmed = raw.trim()
                val indent = raw.takeWhile { it == ' ' }.length
                if (indent <= 2 && (trimmed.startsWith("- ") || trimmed == "-")) {
                    blockStarts += i
                }
            }
            var targetRange: IntRange? = null
            for (bi in blockStarts.indices) {
                val start = blockStarts[bi]
                val end = if (bi + 1 < blockStarts.size) blockStarts[bi + 1] - 1 else lines.lastIndex
                val blockText = "projects:\n" + lines.subList(start, end + 1).joinToString("\n")
                val parsed = parseProjectsYaml(blockText).firstOrNull()
                if (parsed != null && parsed.dto.id.equals(project.id, ignoreCase = true)) {
                    targetRange = start..end
                    break
                }
            }
            if (targetRange == null) {
                val prefix = if (yaml.isBlank()) "projects:\n" else yaml.trimEnd() + "\n"
                val added = buildString {
                    appendLine("  - key: ${project.key}")
                    appendLine("    id: ${project.id}")
                    appendLine("    name: ${yamlQuoteIfNeeded(project.name)}")
                    if (project.status.isNotBlank() && project.status != "active") {
                        appendLine("    status: ${yamlQuoteIfNeeded(project.status)}")
                    }
                    if (project.repos.isNotEmpty()) {
                        appendLine("    repos: [${project.repos.joinToString(", ") { yamlQuoteIfNeeded(it) }}]")
                    }
                    if (project.shared) appendLine("    shared: true")
                    if (project.private) appendLine("    private: true")
                    if (project.icon.isNotBlank()) appendLine("    icon: ${yamlQuoteIfNeeded(project.icon)}")
                    if (project.customFields.isNotEmpty()) {
                        appendLine("    custom_fields:")
                        for ((ck, cv) in project.customFields) {
                            appendLine("      ${yamlQuoteIfNeeded(ck)}: ${yamlQuoteIfNeeded(cv)}")
                        }
                    }
                }
                return prefix + added
            }

            // Patch existing block in-place while preserving comments, id_prefixes, icon, shared, etc.
            val block = lines.subList(targetRange.first, targetRange.last + 1).toMutableList()
            val propIndent = run {
                val first = block.first()
                val lead = first.takeWhile { it == ' ' }.length
                " ".repeat(lead + 2)
            }

            fun removeNestedMap(keyName: String) {
                var idx = 0
                while (idx < block.size) {
                    val raw = block[idx]
                    val t = stripYamlComment(raw).trim()
                    val ind = raw.takeWhile { it == ' ' }.length
                    if (ind == propIndent.length && t.startsWith("$keyName:")) {
                        block.removeAt(idx)
                        while (idx < block.size) {
                            val nr = block[idx]
                            val nt = nr.trim()
                            val nind = nr.takeWhile { it == ' ' }.length
                            if (nt.isNotEmpty() && !nt.startsWith("#") && nind <= ind) break
                            if (nt.isEmpty() || nt.startsWith("#")) break
                            block.removeAt(idx)
                        }
                    } else {
                        idx++
                    }
                }
            }

            fun setScalarProp(keyName: String, value: String?) {
                var found = false
                for (i in block.indices) {
                    val raw = block[i]
                    val ind = raw.takeWhile { it == ' ' }.length
                    val isFirstDash = i == 0 && raw.trimStart().startsWith("- ")
                    val content = if (isFirstDash) raw.trimStart().removePrefix("- ").trim() else stripYamlComment(raw).trim()
                    val matches = (isFirstDash || ind == propIndent.length) && content.startsWith("$keyName:")
                    if (matches) {
                        found = true
                        if (value == null) {
                            if (!isFirstDash) block.removeAt(i)
                        } else {
                            val prefixStr = if (isFirstDash) "${" ".repeat(ind)}- " else propIndent
                            block[i] = "$prefixStr$keyName: $value"
                        }
                        break
                    }
                }
                if (!found && value != null) {
                    block.add("$propIndent$keyName: $value")
                }
            }

            setScalarProp("name", yamlQuoteIfNeeded(project.name))
            setScalarProp("status", if (project.status.isBlank() || project.status == "active") null else yamlQuoteIfNeeded(project.status))
            if (project.private) setScalarProp("private", "true") else setScalarProp("private", null)
            if (project.repos.isNotEmpty()) {
                // Only rewrite repos if single-line or missing; if block list, replace cleanly.
                removeNestedMap("repos")
                block.add("${propIndent}repos: [${project.repos.joinToString(", ") { yamlQuoteIfNeeded(it) }}]")
            }
            removeNestedMap("custom_fields")
            if (project.customFields.isNotEmpty()) {
                block.add("${propIndent}custom_fields:")
                for ((ck, cv) in project.customFields) {
                    block.add("$propIndent  ${yamlQuoteIfNeeded(ck)}: ${yamlQuoteIfNeeded(cv)}")
                }
            }

            val out = mutableListOf<String>()
            out.addAll(lines.subList(0, targetRange.first))
            out.addAll(block)
            if (targetRange.last + 1 < lines.size) {
                out.addAll(lines.subList(targetRange.last + 1, lines.size))
            }
            return out.joinToString("\n").trimEnd() + "\n"
        }

        private fun stripYamlComment(line: String): String {
            var inSingle = false
            var inDouble = false
            for (i in line.indices) {
                val c = line[i]
                when {
                    c == '\'' && !inDouble -> inSingle = !inSingle
                    c == '"' && !inSingle -> inDouble = !inDouble
                    c == '#' && !inSingle && !inDouble && (i == 0 || line[i - 1].isWhitespace()) ->
                        return line.substring(0, i)
                }
            }
            return line
        }

        internal fun unquote(raw: String): String {
            val s = raw.trim()
            if (s.length >= 2 && s.startsWith('\'') && s.endsWith('\'')) {
                return s.substring(1, s.length - 1).replace("''", "'")
            }
            if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) {
                val inner = s.substring(1, s.length - 1)
                val sb = StringBuilder(inner.length)
                var i = 0
                while (i < inner.length) {
                    val c = inner[i]
                    if (c == '\\' && i + 1 < inner.length) {
                        when (val next = inner[i + 1]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            else -> {
                                sb.append('\\')
                                sb.append(next)
                            }
                        }
                        i += 2
                    } else {
                        sb.append(c)
                        i++
                    }
                }
                return sb.toString()
            }
            return s
        }

        internal fun normalizePriority(raw: String?): String {
            val t = raw.orEmpty().trim()
            if (t.isEmpty()) return "P2"
            return if (t.length == 2 && (t[0] == 'p' || t[0] == 'P') && t[1] in '0'..'4') {
                t.uppercase()
            } else {
                t
            }
        }

        internal fun yamlQuoteIfNeeded(raw: String): String {
            if (raw.isEmpty()) return "''"
            val hasControl = raw.any { it == '\n' || it == '\r' || it == '\t' }
            val needsQuote = hasControl ||
                raw.first().isWhitespace() ||
                raw.last().isWhitespace() ||
                raw.first() in "-?[]{},&*!|>%@`'\"" ||
                raw.any { it == ':' || it == '\'' || it == '"' || it == '#' } ||
                raw.lowercase() in setOf("true", "false", "null", "~")
            if (!needsQuote) return raw
            if (hasControl) {
                val escaped = buildString(raw.length + 4) {
                    for (c in raw) {
                        when (c) {
                            '\\' -> append("\\\\")
                            '"' -> append("\\\"")
                            '\n' -> append("\\n")
                            '\r' -> append("\\r")
                            '\t' -> append("\\t")
                            else -> append(c)
                        }
                    }
                }
                return "\"$escaped\""
            }
            return "'${raw.replace("'", "''")}'"
        }

        private fun parseKeyValue(line: String): Pair<String, String>? {
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            val key = line.substring(0, colon).trim()
            val value = unquote(line.substring(colon + 1).trim())
            return key to value
        }

        private fun parseInlineList(raw: String): List<String> {
            val t = raw.trim()
            if (!t.startsWith('[') || !t.endsWith(']')) return emptyList()
            val inner = t.substring(1, t.length - 1)
            if (inner.isBlank()) return emptyList()
            val parts = mutableListOf<String>()
            val cur = StringBuilder()
            var inSingle = false
            var inDouble = false
            var i = 0
            while (i < inner.length) {
                val c = inner[i]
                when {
                    c == '\'' && !inDouble -> {
                        cur.append(c)
                        if (inSingle && i + 1 < inner.length && inner[i + 1] == '\'') {
                            cur.append(inner[i + 1])
                            i++
                        } else {
                            inSingle = !inSingle
                        }
                    }
                    c == '"' && !inSingle -> {
                        cur.append(c)
                        inDouble = !inDouble
                    }
                    c == '\\' && inDouble && i + 1 < inner.length -> {
                        cur.append(c).append(inner[i + 1])
                        i++
                    }
                    c == ',' && !inSingle && !inDouble -> {
                        parts += unquote(cur.toString().trim())
                        cur.clear()
                    }
                    else -> cur.append(c)
                }
                i++
            }
            parts += unquote(cur.toString().trim())
            return parts.filter { it.isNotEmpty() }
        }

        private fun sanitizeFrontmatterScalar(raw: String): String =
            raw.replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F\\u2028\\u2029]+"), " ").trim()

        private fun sanitizeFrontmatterListItem(raw: String): String =
            sanitizeFrontmatterScalar(raw).replace(",", "").replace("[", "").replace("]", "").trim()

        fun renderItemMarkdown(item: ItemRecord): String = buildString {
            appendLine("---")
            appendLine("id: ${sanitizeFrontmatterScalar(item.id)}")
            appendLine("project: ${sanitizeFrontmatterScalar(item.project)}")
            appendLine("title: ${yamlQuoteIfNeeded(sanitizeFrontmatterScalar(item.title))}")
            appendLine("kind: ${sanitizeFrontmatterScalar(item.kind)}")
            appendLine("state: ${sanitizeFrontmatterScalar(item.state)}")
            appendLine("priority: ${normalizePriority(sanitizeFrontmatterScalar(item.priority))}")
            val safeRoadmap = sanitizeFrontmatterScalar(item.roadmap)
            if (safeRoadmap.isNotBlank()) appendLine("roadmap: ${yamlQuoteIfNeeded(safeRoadmap)}")
            val safeDeadline = sanitizeFrontmatterScalar(item.deadline)
            // Unquoted ISO YYYY-MM-DD so Obsidian Properties recognizes it as a native Date field.
            if (safeDeadline.isNotBlank()) appendLine("deadline: $safeDeadline")
            val safeRank = sanitizeFrontmatterScalar(item.rank)
            if (safeRank.isNotBlank()) appendLine("rank: ${yamlQuoteIfNeeded(safeRank)}")
            val safeAliases = item.aliases.map(::sanitizeFrontmatterListItem).filter { it.isNotEmpty() }.distinct()
            if (safeAliases.isNotEmpty()) appendLine("aliases: [${safeAliases.joinToString(", ") { yamlQuoteIfNeeded(it) }}]")
            if (!item.approved) appendLine("approved: false")
            val safeCreatedBy = sanitizeFrontmatterScalar(item.createdBy)
            if (safeCreatedBy.isNotBlank()) appendLine("created_by: ${yamlQuoteIfNeeded(safeCreatedBy)}")
            val safeCreatedAt = sanitizeFrontmatterScalar(normalizeTimestamp(item.createdAt))
            if (safeCreatedAt.isNotBlank()) appendLine("created_at: ${yamlQuoteIfNeeded(safeCreatedAt)}")
            val safeUpdatedAt = sanitizeFrontmatterScalar(normalizeTimestamp(item.updatedAt))
            if (safeUpdatedAt.isNotBlank()) appendLine("updated_at: ${yamlQuoteIfNeeded(safeUpdatedAt)}")
            val safeCompletedAt = sanitizeFrontmatterScalar(normalizeTimestamp(item.completedAt))
            if (safeCompletedAt.isNotBlank()) appendLine("completed_at: ${yamlQuoteIfNeeded(safeCompletedAt)}")
            val safeStateChangedAt = sanitizeFrontmatterScalar(normalizeTimestamp(item.stateChangedAt))
            if (safeStateChangedAt.isNotBlank()) appendLine("state_changed_at: ${yamlQuoteIfNeeded(safeStateChangedAt)}")
            val safeHistory = item.phaseHistory.map(::sanitizeFrontmatterScalar).filter { it.isNotEmpty() }
            if (safeHistory.isNotEmpty()) {
                appendLine("phase_history:")
                for (h in safeHistory) appendLine("  - ${yamlQuoteIfNeeded(h)}")
            }
            val safeAssignees = item.assignees.map(::sanitizeFrontmatterListItem).filter { it.isNotEmpty() }
            if (safeAssignees.isNotEmpty()) appendLine("assignees: [${safeAssignees.joinToString(", ") { yamlQuoteIfNeeded(it) }}]")
            val safeTags = item.tags.map(::sanitizeFrontmatterListItem).filter { it.isNotEmpty() }
            if (safeTags.isNotEmpty()) appendLine("tags: [${safeTags.joinToString(", ") { yamlQuoteIfNeeded(it) }}]")
            if (item.enumTags.isNotEmpty()) {
                appendLine("enum_tags:")
                for ((k, v) in item.enumTags) {
                    val sk = sanitizeFrontmatterScalar(k).replace(":", "").trim()
                    val sv = sanitizeFrontmatterScalar(v)
                    if (sk.isNotBlank() && sv.isNotBlank()) {
                        appendLine("  $sk: ${yamlQuoteIfNeeded(sv)}")
                    }
                }
            }
            appendLine("---")
            appendLine()
            append(item.bodyMd)
        }

        fun parseItemMarkdown(project: String, id: String, sha: String, raw: String): ItemRecord {
            val lines = raw.lines()
            if (lines.firstOrNull()?.trim() != "---") {
                return ItemRecord(id = id, project = project, title = id, bodyMd = raw, sha = sha)
            }
            val endIdx = lines.drop(1).indexOfFirst { it.trim() == "---" }
            if (endIdx < 0) {
                return ItemRecord(id = id, project = project, title = id, bodyMd = raw, sha = sha)
            }
            val meta = mutableMapOf<String, String>()
            val blockLists = mutableMapOf<String, MutableList<String>>()
            val enumTags = linkedMapOf<String, String>()
            var activeBlockKey = ""

            for (line in lines.subList(1, endIdx + 1)) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith('#')) continue
                val indent = line.takeWhile { it == ' ' || it == '\t' }.length
                if (indent > 0 && activeBlockKey.isNotEmpty()) {
                    if (activeBlockKey == "enum_tags") {
                        val c = trimmed.indexOf(':')
                        if (c > 0) {
                            val ek = trimmed.substring(0, c).trim()
                            val ev = unquote(trimmed.substring(c + 1).trim())
                            if (ek.isNotEmpty() && ev.isNotEmpty()) enumTags[ek] = ev
                        }
                        continue
                    }
                    if (trimmed.startsWith("- ")) {
                        val item = unquote(trimmed.removePrefix("- ").trim())
                        if (item.isNotEmpty()) {
                            blockLists.getOrPut(activeBlockKey) { mutableListOf() }.add(item)
                        }
                        continue
                    }
                }
                activeBlockKey = ""
                val c = line.indexOf(':')
                if (c > 0) {
                    val key = line.substring(0, c).trim()
                    val rawVal = line.substring(c + 1).trim()
                    if (rawVal.isEmpty()) {
                        activeBlockKey = key
                    } else {
                        meta[key] = rawVal
                    }
                }
            }
            val body = lines.drop(endIdx + 2).joinToString("\n").trimStart('\n')
            fun parseList(key: String): List<String> {
                val inline = meta[key]?.let(::parseInlineList).orEmpty()
                val block = blockLists[key].orEmpty()
                return (inline + block).distinct()
            }
            fun scalar(key: String): String = meta[key]?.let(::unquote).orEmpty()

            val canonicalId = id.trim().ifBlank { scalar("id") }
            val canonicalProject = project.trim().ifBlank { scalar("project") }
            val priority = normalizePriority(scalar("priority").ifBlank { enumTags["priority"] })

            return ItemRecord(
                id = canonicalId,
                project = canonicalProject,
                title = scalar("title").ifBlank { canonicalId },
                kind = scalar("kind").ifBlank { "task" },
                state = scalar("state").ifBlank { "backlog" },
                priority = priority,
                assignees = parseList("assignees"),
                tags = parseList("tags"),
                enumTags = enumTags,
                roadmap = scalar("roadmap"),
                aliases = parseList("aliases"),
                deadline = scalar("deadline").ifBlank { scalar("due") },
                rank = scalar("rank"),
                completedAt = normalizeTimestamp(scalar("completed_at")),
                stateChangedAt = normalizeTimestamp(scalar("state_changed_at")),
                phaseHistory = parseList("phase_history"),
                bodyMd = body,
                sha = sha,
                approved = scalar("approved").lowercase().let { if (it.isEmpty()) true else it != "false" },
                createdBy = scalar("created_by").ifBlank { scalar("reporter") },
                createdAt = normalizeTimestamp(scalar("created_at").ifBlank { scalar("created") }),
                updatedAt = normalizeTimestamp(scalar("updated_at").ifBlank { scalar("updated") }),
            )
        }
    }
}
