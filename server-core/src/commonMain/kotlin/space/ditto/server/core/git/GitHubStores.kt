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

    init {
        scope.launch {
            for (job in queue) {
                runCatching { job() }
            }
        }
    }

    fun enqueue(job: suspend () -> Unit) {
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
        treeLoaded = true
        val prefix = "${rootPrefix.trimEnd('/')}/"
        val entries = runCatching { gh.listTree(prefix) }.getOrDefault(emptyList())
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
        stubPages.remove(key)
        return cache.remove(key) != null
    }
}

/**
 * GitHub data-repo backed [BacklogStore] (`config/projects.yaml` + `items/{project}/{id}.md`)
 * with cold-start lazy hydration, prefix-based project resolution, YAML frontmatter rendering,
 * and write-through caching.
 */
class GitHubBacklogStore(
    private val gh: GitHubClient,
    private val rootPrefix: String = "items",
    private val firestore: FirestoreClient? = null,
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
    private var treeLoaded = false
    private var allBoardsHydrated = false

    private fun itemPath(project: String, id: String): String =
        "${rootPrefix.trimEnd('/')}/$project/$id.md"

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun ensureProjectsLoaded() {
        if (projectsLoaded) return
        projectsLoaded = true
        val file = runCatching { gh.getFile(PROJECTS_YAML_PATH) }.getOrNull() ?: return
        val parsedList = parseProjectsYaml(file.content)
        for (parsed in parsedList) {
            if (parsed.dto.id !in projects) {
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
                if (bytes.size <= 32 * 1024) {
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

    private suspend fun ensureTreeLoaded() {
        if (treeLoaded) return
        treeLoaded = true
        val prefix = "${rootPrefix.trimEnd('/')}/"
        val entries = runCatching { gh.listTree(prefix) }.getOrDefault(emptyList())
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
            val assignees = (obj["assignees"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val enumTags = obj["enum_tags"] as? JsonObject
            val priority = obj.str("priority")
                ?: enumTags?.str("priority")
                ?: "P2"
            val updated = obj.str("updated")
                ?: obj.str("updated_at")
                ?: ""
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
                bodyMd = "",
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
            val assignees = (front["assignees"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val enumTags = (front["enum_tags"] as? JsonObject)
                ?.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull.orEmpty() }
                ?.filterValues { it.isNotBlank() }
                ?: emptyMap()
            items[key] = ItemRecord(
                id = id,
                project = project,
                title = front.str("title") ?: id,
                kind = front.str("kind") ?: "task",
                state = front.str("state") ?: "done",
                priority = front.str("priority") ?: enumTags["priority"] ?: "P2",
                assignees = assignees,
                tags = tags,
                enumTags = enumTags,
                roadmap = front.str("roadmap") ?: "",
                bodyMd = "",
                createdBy = front.str("reporter") ?: "",
                createdAt = front.str("created") ?: "",
                updatedAt = front.str("updated") ?: "",
                approved = front.str("approved")?.toBooleanStrictOrNull() ?: true,
            )
            stubItems += key
        }
    }

    private suspend fun resolveProjectByItemId(id: String): String? {
        ensureProjectsLoaded()
        val dash = id.lastIndexOf('-')
        if (dash <= 0) return null
        val prefix = id.substring(0, dash).uppercase()
        for (proj in projects.values) {
            if (proj.key.equals(prefix, ignoreCase = true)) return proj.id
            val extra = projectPrefixes[proj.id].orEmpty()
            if (extra.any { it.equals(prefix, ignoreCase = true) }) return proj.id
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
    }

    override suspend fun listItems(project: String?): List<ItemRecord> {
        ensureProjectsLoaded()
        ensureItemsHydrated(project)
        return if (project.isNullOrBlank()) items.values.toList()
        else items.values.filter { it.project == project }
    }

    override suspend fun getItem(project: String, id: String): ItemRecord? {
        val resolvedProject = if (project.isBlank()) {
            resolveProjectByItemId(id)
                ?: items.values.firstOrNull { it.id.equals(id, ignoreCase = true) }?.project
                ?: run {
                    ensureTreeLoaded()
                    knownItemPaths.keys.firstOrNull { it.second.equals(id, ignoreCase = true) }?.first
                }
                ?: return null
        } else {
            project
        }
        val key = resolvedProject to id
        if (key in items && key !in stubItems) return items[key]
        val file = gh.getFile(itemPath(resolvedProject, id)) ?: return items[key]
        val parsed = parseItemMarkdown(resolvedProject, id, file.sha, file.content)
        items[key] = parsed
        stubItems.remove(key)
        return parsed
    }

    override suspend fun saveItem(item: ItemRecord) {
        val key = item.project to item.id
        val existingSha = items[key]?.sha
        val rendered = renderItemMarkdown(item)
        items[key] = item
        stubItems.remove(key)
        firestore?.let { fs ->
            runCatching { syncBoardRowToFirestore(fs, item) }
        }
        pusher.enqueue {
            firestore?.let { fs ->
                runCatching { syncItemDocToFirestore(fs, item) }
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
        val isOpen = item.state != "done" && item.state != "wontfix" && item.state != "dropped"
        if (isOpen) {
            val merged = buildJsonObject {
                prevRow?.forEach { (k, v) -> put(k, v) }
                put("id", item.id)
                put("title", item.title)
                put("kind", item.kind)
                put("state", item.state)
                put("priority", item.priority)
                put("updated", item.updatedAt)
                if (item.roadmap.isNotBlank()) put("roadmap", item.roadmap)
                put("assignees", buildJsonArray { item.assignees.forEach { add(JsonPrimitive(it)) } })
                put("tags", buildJsonArray { item.tags.forEach { add(JsonPrimitive(it)) } })
                if (item.enumTags.isNotEmpty() || prevRow?.get("enum_tags") != null) {
                    put("enum_tags", buildJsonObject {
                        item.enumTags.forEach { (k, v) -> put(k, v) }
                        if ("priority" !in item.enumTags && item.priority.isNotBlank()) {
                            put("priority", item.priority)
                        }
                    })
                }
            }
            kept += merged
        }
        val counts = linkedMapOf<String, Int>()
        for (row in kept) {
            val st = (row["state"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            counts[st] = (counts[st] ?: 0) + 1
        }
        val boardFields = buildJsonObject {
            put("rows", JsonArray(kept))
            put("counts", buildJsonObject { counts.forEach { (k, v) -> put(k, v) } })
        }
        fs.patchDocument("boards/${item.project}", boardFields)
    }

    private suspend fun syncItemDocToFirestore(fs: FirestoreClient, item: ItemRecord) {
        val front = buildJsonObject {
            put("id", item.id)
            put("project", item.project)
            put("title", item.title)
            put("kind", item.kind)
            put("state", item.state)
            put("priority", item.priority)
            put("reporter", item.createdBy)
            put("created", item.createdAt)
            put("updated", item.updatedAt)
            put("roadmap", item.roadmap)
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

    override suspend fun nextSeq(projectId: String): Int {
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
            var listMode = "" // "" | "repos" | "id_prefixes"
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
                    out += ParsedProject(
                        dto = ProjectDto(
                            id = id,
                            key = key,
                            name = m["name"].orEmpty().trim().ifEmpty { id },
                            repos = allRepos,
                            shared = m["shared"]?.trim()?.equals("true", ignoreCase = true) ?: false,
                            icon = icon,
                            iconImage = iconImage,
                            iconUrl = iconUrl,
                            iconEmoji = iconEmoji,
                        ),
                        prefixes = allPrefixes,
                        hidden = m["hidden"]?.trim()?.equals("true", ignoreCase = true) ?: false,
                        iconRepoPath = if (isImageIcon) rawIcon else "",
                    )
                }
                current = null
                repos = mutableListOf()
                prefixes = mutableListOf()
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
                } else if (listMode.isNotEmpty()) {
                    listMode = ""
                }

                if (trimmed.startsWith("- ") && indent <= 2) {
                    flush()
                    current = mutableMapOf()
                    val rest = trimmed.removePrefix("- ").trim()
                    parseKeyValue(rest)?.let { (k, v) ->
                        current!![k] = v
                        if (v.isEmpty() && (k == "repos" || k == "id_prefixes")) {
                            listMode = k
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
                    if (v.isEmpty() && (k == "repos" || k == "id_prefixes")) {
                        listMode = k
                        listKeyIndent = indent
                    }
                }
            }
            flush()
            return out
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

        private fun unquote(raw: String): String = when {
            raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"') -> raw.substring(1, raw.length - 1)
            raw.length >= 2 && raw.startsWith('\'') && raw.endsWith('\'') -> raw.substring(1, raw.length - 1)
            else -> raw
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
            return t.substring(1, t.length - 1)
                .split(',')
                .map { unquote(it.trim()) }
                .filter { it.isNotEmpty() }
        }

        fun renderItemMarkdown(item: ItemRecord): String = buildString {
            appendLine("---")
            appendLine("id: ${item.id}")
            appendLine("project: ${item.project}")
            appendLine("title: ${item.title}")
            appendLine("kind: ${item.kind}")
            appendLine("state: ${item.state}")
            appendLine("priority: ${item.priority}")
            if (!item.approved) appendLine("approved: false")
            if (item.assignees.isNotEmpty()) appendLine("assignees: [${item.assignees.joinToString(", ")}]")
            if (item.tags.isNotEmpty()) appendLine("tags: [${item.tags.joinToString(", ")}]")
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
            for (line in lines.subList(1, endIdx + 1)) {
                val c = line.indexOf(':')
                if (c > 0) {
                    meta[line.substring(0, c).trim()] = line.substring(c + 1).trim()
                }
            }
            val body = lines.drop(endIdx + 2).joinToString("\n").trimStart('\n')
            fun parseList(v: String?): List<String> =
                v?.trim()?.removePrefix("[")?.removeSuffix("]")
                    ?.split(',')
                    ?.map { it.trim().trim('"', '\'') }
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList()

            return ItemRecord(
                id = meta["id"].orEmpty().ifBlank { id },
                project = meta["project"].orEmpty().ifBlank { project },
                title = meta["title"].orEmpty().ifBlank { id },
                kind = meta["kind"].orEmpty().ifBlank { "task" },
                state = meta["state"].orEmpty().ifBlank { "backlog" },
                priority = meta["priority"].orEmpty().ifBlank { "p2" },
                assignees = parseList(meta["assignees"]),
                tags = parseList(meta["tags"]),
                bodyMd = body,
                sha = sha,
                approved = meta["approved"]?.trim()?.lowercase()?.let { it != "false" } ?: true,
            )
        }
    }
}
