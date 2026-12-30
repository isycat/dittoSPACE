package space.ditto.server.core.git

import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import kotlinx.serialization.json.put
import space.ditto.core.ProjectDto
import space.ditto.server.core.KeyedMutex
import space.ditto.server.core.ActorRateLimiter
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedList
import space.ditto.server.core.SharedMap
import space.ditto.server.core.SharedSet
import space.ditto.server.core.SingleFlight
import space.ditto.server.core.backlog.deletedIds
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.BacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.formatTiming
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.FirestoreDocument
import space.ditto.server.core.normalizeTimestamp
import space.ditto.server.core.wiki.WikiChange
import space.ditto.server.core.wiki.WikiException
import space.ditto.server.core.wiki.WikiFile
import space.ditto.server.core.wiki.WikiOrder
import space.ditto.server.core.wiki.WikiOrderFile
import space.ditto.server.core.wiki.WikiPage
import space.ditto.server.core.wiki.WikiRevision
import space.ditto.server.core.wiki.WikiStore
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Commits files of one store in order on [git], and keeps track of the sha each next commit needs. */
private class FilePusher(private val gh: GitHubClient, private val git: GitWorker) {
    private val shas = SharedMap<String, String>()

    /** Changes that are queued but not in the repo yet, per cache key. What is cached for them is newer than the repo. */
    private val pending = SharedMap<Any, Int>()

    /** Counts the changes per key, so that a retry never overwrites a newer change. */
    private val latest = SharedMap<Any, Int>()

    fun isPending(key: Any): Boolean = key in pending

    /** How many changes were made to [key]. A file read before the last of them is out of date. */
    fun changes(key: Any): Int = latest[key] ?: 0

    /** [changes] of every key that has any. */
    fun allChanges(): Map<Any, Int> = latest.toMap()

    /** Whether the file was read from the repo or pushed to it. */
    fun isInRepo(path: String): Boolean = path in shas

    fun remember(path: String, sha: String) {
        if (sha.isNotBlank()) shas[path] = sha
    }

    fun enqueue(key: Any, label: String, work: suspend () -> Unit) {
        pending.update(key) { (it ?: 0) + 1 }
        val change = latest.update(key) { (it ?: 0) + 1 }
        fun settled() {
            pending.update(key) { n -> ((n ?: 1) - 1).takeIf { it > 0 } }
        }
        git.enqueue(label) {
            try {
                work()
            } catch (e: Exception) {
                // Still pending: a pull must not replace the change with the older file from the repo.
                git.retry(label, stillNeeded = { latest[key] == change }, work = work, onEnd = ::settled)
                throw e
            }
            settled()
        }
    }

    suspend fun put(path: String, content: String, message: String): String {
        val newSha = try {
            gh.putFile(path = path, content = content, message = message, sha = shas[path])
        } catch (_: GitHubConflictException) {
            // The file changed or existed without us knowing. Its old content stays in the git history.
            gh.putFile(path = path, content = content, message = message, sha = gh.getFile(path)?.sha)
        }
        remember(path, newSha)
        return newSha
    }

    suspend fun delete(path: String, message: String) {
        val sha = shas[path] ?: gh.getFile(path)?.sha ?: return
        if (!gh.deleteFile(path = path, message = message, sha = sha)) {
            val current = gh.getFile(path)?.sha ?: return
            if (!gh.deleteFile(path = path, message = message, sha = current)) error("GitHub deleteFile failed")
        }
        shas.remove(path)
    }
}

/**
 * GitHub data-repo backed [WikiStore]. The files are described in [WikiFile]. All pages are read once, so that the
 * page list, search and links are complete from the first request on; changes are kept here and pushed in the
 * background.
 */
class GitHubWikiStore(
    private val gh: GitHubClient,
    private val rootPrefix: String = "wiki",
    private val git: GitWorker = GitWorker.shared,
) : WikiStore {
    private val cache = SharedMap<Pair<String, String>, WikiPage>()

    /** Pages that are in the repo but could not be read yet: they have a path and a sha, and no text. */
    private val stubPages = SharedSet<Pair<String, String>>()
    private val pusher = FilePusher(gh, git)
    private val orders = SharedMap<String, WikiOrder>()
    private val load = SingleFlight(git.scope, limit = 30.seconds)

    @Volatile
    private var loaded = false

    private val root = "${rootPrefix.trimEnd('/')}/"

    private fun repoPath(space: String, path: String): String = root + WikiFile.pathOf(space, path)

    private suspend fun ensureLoaded() {
        if (loaded && (stubPages.isEmpty() || load.coolingDown)) return
        val result = if (load.stalledRecently) null else load.run(FIRST_LOAD_WAIT) { if (!loaded || !stubPages.isEmpty()) loadAll() }
        // An empty list would look as if there were no pages.
        if (!loaded) {
            result?.exceptionOrNull()?.let { println("wiki: could not load the pages: ${it.message}") }
            throw WikiException("unavailable", "the wiki could not be loaded from GitHub yet; try again")
        }
    }

    /** Reads every page that changed in the repo since it was last read. */
    private suspend fun loadAll() {
        val changesBefore = pusher.allChanges()
        val known = cache.toMap().keys
        val inRepo = linkedMapOf<Pair<String, String>, GitHubTreeEntry>()
        val orderFiles = linkedMapOf<String, GitHubTreeEntry>()
        for (entry in gh.listTree(root)) {
            if (entry.type != "blob") continue
            WikiFile.orderAt(entry.path.removePrefix(root))?.let { orderFiles[it] = entry }
            val key = WikiFile.pageAt(entry.path.removePrefix(root)) ?: continue
            // A space can have both `_home.md` and an older `home.md`.
            if (key in inRepo && entry.path != repoPath(key.first, key.second)) continue
            inRepo[key] = entry
        }
        val wanted = inRepo.filter { (key, entry) -> !pusher.isPending(key) && (key in stubPages || cache[key]?.sha != entry.sha) }
        val texts = runCatching { gh.getBlobTexts((wanted.values + orderFiles.values).map { it.sha }.distinct()) }.getOrDefault(emptyMap()).toMutableMap()
        for (batch in (wanted.values + orderFiles.values).filter { it.sha !in texts }.chunked(8)) {
            coroutineScope {
                batch.map { entry -> async { runCatching { gh.getFile(entry.path) }.getOrNull()?.let { entry.sha to it.content } } }.awaitAll()
            }.forEach { if (it != null) texts[it.first] = it.second }
        }
        for ((key, entry) in wanted) {
            val text = texts[entry.sha]
            val page = if (text != null) {
                WikiFile.parse(key.first, key.second, entry.sha, text)
            } else {
                WikiPage(space = key.first, path = key.second, title = WikiFile.titleFromPath(key.second), bodyMd = "", sha = entry.sha)
            }
            cacheFromRepo(key, page, entry.path, changesBefore[key] ?: 0, stub = text == null)
        }
        for (space in orders.toMap().keys + orderFiles.keys) {
            if (pusher.isPending(orderKey(space)) || pusher.changes(orderKey(space)) != (changesBefore[orderKey(space)] ?: 0)) continue
            val entry = orderFiles[space]
            if (entry == null) orders.remove(space) else texts[entry.sha]?.let { cacheOrder(space, entry.path, entry.sha, it) }
        }
        for (key in known) {
            if (key !in inRepo && !pusher.isPending(key) && pusher.changes(key) == (changesBefore[key] ?: 0)) forget(key)
        }
        loaded = true
    }

    /** Caches what was read from the repo, unless the page was changed here since [changesBefore]. */
    private fun cacheFromRepo(key: Pair<String, String>, page: WikiPage, repoPath: String, changesBefore: Int, stub: Boolean = false): WikiPage? {
        if (pusher.isPending(key) || pusher.changes(key) != changesBefore) return cache[key]
        if (repoPath == repoPath(key.first, key.second)) pusher.remember(repoPath, page.sha)
        cache[key] = page
        if (stub) stubPages += key else stubPages.remove(key)
        return page
    }

    private fun orderKey(space: String): String = "order:$space"

    private fun cacheOrder(space: String, repoPath: String, sha: String, text: String) {
        pusher.remember(repoPath, sha)
        orders[space] = WikiOrderFile.parse(text)
    }

    override suspend fun getOrder(space: String): WikiOrder {
        ensureLoaded()
        return orders[space].orEmpty()
    }

    override suspend fun saveOrder(space: String, order: WikiOrder, change: WikiChange) {
        orders[space] = order
        pusher.enqueue(orderKey(space), "push wiki order") {
            pusher.put(root + WikiFile.orderPathOf(space), WikiOrderFile.render(order), change.message(space, "pages"))
        }
    }

    override suspend fun history(space: String, path: String): List<WikiRevision> {
        val key = space to path
        // Behind our own pushes, so that a change that was just saved is in it.
        val commits = if (pusher.isPending(key)) {
            git.runQueued("read wiki history", FIRST_LOAD_WAIT) { readHistory(space, path) }?.getOrThrow()
        } else {
            readHistory(space, path)
        }
        return commits ?: throw WikiException("unavailable", "the last change is still on its way to GitHub; try again")
    }

    private suspend fun readHistory(space: String, path: String): List<WikiRevision> {
        val out = mutableListOf<WikiRevision>()
        var at = path
        var from: String? = null
        while (out.size < MAX_REVISIONS) {
            val commits = gh.listCommits(repoPath(space, at), from ?: gh.branch, MAX_REVISIONS - out.size).ifEmpty {
                if (WikiFile.isHome(at)) gh.listCommits("$root$space/home.md", from ?: gh.branch, MAX_REVISIONS - out.size) else emptyList()
            }
            var movedFrom = ""
            for (commit in commits) {
                val change = WikiChange.of(commit.message)
                out += WikiRevision(
                    id = commit.sha,
                    by = change?.by ?: commit.author.takeUnless { it.endsWith("[bot]") }.orEmpty(),
                    at = commit.date,
                    action = change?.action.orEmpty(),
                    path = at,
                    movedFrom = change?.movedFrom.orEmpty(),
                    note = if (change == null) commit.message.lineSequence().first() else "",
                )
                // What was at this path before belongs to another page.
                if (change != null && change.movedFrom.isNotEmpty()) {
                    movedFrom = change.movedFrom
                    from = commit.sha
                    break
                }
            }
            if (movedFrom.isEmpty()) break
            at = movedFrom
        }
        return out
    }

    override suspend fun pageAt(space: String, path: String, revision: WikiRevision): WikiPage? {
        val file = gh.getFile(repoPath(space, revision.path), ref = revision.id)
            ?: (if (WikiFile.isHome(path)) gh.getFile("$root$space/home.md", ref = revision.id) else null)
            ?: return null
        return WikiFile.parse(space, revision.path, file.sha, file.content)
    }

    private fun forget(key: Pair<String, String>) {
        cache.remove(key)
        stubPages.remove(key)
    }

    override suspend fun listPages(space: String?): List<WikiPage> {
        ensureLoaded()
        return if (space.isNullOrBlank()) cache.values
        else cache.values.filter { it.space == space }
    }

    override suspend fun getPage(space: String, path: String): WikiPage? {
        ensureLoaded()
        val key = space to path
        if (key !in stubPages) cache[key]?.let { return it }
        if (key !in cache && pusher.isPending(key)) return null // deleted here, not in the repo yet
        return readPage(key)
    }

    private suspend fun readPage(key: Pair<String, String>): WikiPage? {
        val (space, path) = key
        val changesBefore = pusher.changes(key)
        val file = gh.getFile(repoPath(space, path))
            ?: (if (WikiFile.isHome(path)) gh.getFile("$root$space/home.md") else null)
        if (file == null) {
            if (!pusher.isPending(key) && pusher.changes(key) == changesBefore) forget(key)
            return cache[key]
        }
        return cacheFromRepo(key, WikiFile.parse(space, path, file.sha, file.content), file.path, changesBefore)
    }

    override suspend fun savePage(page: WikiPage, change: WikiChange) {
        val key = page.space to page.path
        val content = WikiFile.render(page)
        cache[key] = page
        stubPages.remove(key)
        pusher.enqueue(key, "push wiki page") {
            pusher.put(repoPath(page.space, page.path), content, change.message(page.space, page.path))
        }
    }

    override suspend fun deletePage(space: String, path: String, change: WikiChange): Boolean {
        val key = space to path
        stubPages.remove(key)
        cache.remove(key) ?: return false
        pusher.enqueue(key, "delete wiki page") {
            val message = change.message(space, path)
            pusher.delete(repoPath(space, path), message)
            if (WikiFile.isHome(path)) pusher.delete("$root$space/home.md", message)
        }
        return true
    }

    /** Reads the pages among [paths], the files a push to the data repo touched. */
    suspend fun refreshPaths(paths: List<String>) {
        if (!loaded) return
        for (repoPath in paths) {
            if (!repoPath.startsWith(root)) continue
            val rel = repoPath.removePrefix(root)
            WikiFile.orderAt(rel)?.let { refreshOrder(it, repoPath) }
            readPage(WikiFile.pageAt(rel) ?: continue)
        }
    }

    private suspend fun refreshOrder(space: String, repoPath: String) {
        val changesBefore = pusher.changes(orderKey(space))
        val file = gh.getFile(repoPath)
        if (pusher.isPending(orderKey(space)) || pusher.changes(orderKey(space)) != changesBefore) return
        if (file == null) orders.remove(space) else cacheOrder(space, repoPath, file.sha, file.content)
    }

    /** Reads what changed in the repo, for a resync that a person asked for. */
    suspend fun reload() {
        load.run { loadAll() }?.getOrThrow()
    }

    private companion object {
        const val MAX_REVISIONS = 100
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
    private val git: GitWorker = GitWorker.shared,
) : BacklogStore {
    private val projects = SharedMap<String, ProjectDto>()
    private val projectPrefixes = SharedMap<String, List<String>>()
    private val projectIconPaths = SharedMap<String, String>()
    private val iconCache = SharedMap<String, Pair<ByteArray, String>>()

    /** By path. */
    private val logoCache = SharedMap<String, Pair<ByteArray, String>>()
    private val items = SharedMap<Pair<String, String>, ItemRecord>()
    private val stubItems = SharedSet<Pair<String, String>>()
    private val knownItemPaths = SharedMap<Pair<String, String>, String>()
    private val hydratedProjects = SharedSet<String>()

    /**
     * Items whose only copy is their Firestore document. Strangers can send in reports, and everyone with
     * access to the repo reads its files and its history, so an item goes there once it is approved. It
     * stays in here until that push has succeeded.
     */
    private val held = SharedSet<Pair<String, String>>()
    private val counters = SharedMap<String, Int>()
    private val pusher = FilePusher(gh, git)

    /** First load of a project's items (all projects: ""), so parallel requests do not all fetch them. */
    private val hydration = KeyedMutex<String>()
    private val resyncMutex = Mutex()

    /** A project's board document is read, changed and written back, so one change at a time. */
    private val boardWrites = KeyedMutex<String>()
    private val projectsLoad = SingleFlight(git.scope, limit = 20.seconds)

    @Volatile
    private var projectsLoaded = false

    @Volatile
    private var treeLoaded = false

    @Volatile
    private var allBoardsHydrated = false

    @Volatile
    private var allDoneHydrated = false

    @Volatile
    private var heldLoaded = false

    init {
        accessControl?.addOnProjectAccessChangedListener { affectedProjects ->
            syncProjectsAccessToFirestore(affectedProjects)
        }
    }

    private fun raiseCounter(key: String, to: Int?) {
        if (to != null) counters.update(key) { maxOf(it ?: 0, to) }
    }

    /**
     * Caches what was read from the repo, unless a newer change of ours is cached or waiting to be pushed.
     * [changesBefore] is [FilePusher.changes] from before the file was read.
     */
    private fun cacheFromRepo(record: ItemRecord, path: String, replace: Boolean, changesBefore: Int? = null): ItemRecord? {
        val key = record.project to record.id
        // Changed and pushed while the file was being read: the push has its own pull.
        if (changesBefore != null && pusher.changes(key) != changesBefore) return items[key]
        pusher.remember(path, record.sha)
        val stored = items.update(key) { cur ->
            when {
                pusher.isPending(key) -> cur
                cur == null || replace || key in stubItems -> record
                else -> cur
            }
        }
        if (stored === record) stubItems.remove(key)
        return stored
    }

    private fun itemPath(project: String, id: String): String =
        "${rootPrefix.trimEnd('/')}/$project/$id.md"

    /** Caches what the board or item list shows of an item, unless the full item is cached or was deleted here. */
    private fun cacheStub(key: Pair<String, String>, make: (ItemRecord?) -> ItemRecord) {
        items.update(key) { cur ->
            when {
                cur == null && pusher.isPending(key) -> null
                cur != null && key !in stubItems -> cur
                else -> make(cur).also { stubItems += key }
            }
        }
    }

    /** Caches a change of ours. */
    private fun cacheChange(item: ItemRecord) {
        val key = item.project to item.id
        items.update(key) {
            stubItems.remove(key)
            item
        }
    }

    private suspend fun ensureProjectsLoaded() {
        if (projectsLoaded) return
        val result = if (projectsLoad.stalledRecently) null else projectsLoad.run(FIRST_LOAD_WAIT) { if (!projectsLoaded) loadProjects() }
        // An empty list would hide projects and lose which of them are private.
        if (!projectsLoaded) throw IllegalStateException("the project list could not be loaded from GitHub yet; try again", result?.exceptionOrNull())
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun loadProjects() {
        val file = gh.getFile(PROJECTS_YAML_PATH)
        if (file == null) {
            projectsLoaded = true
            return
        }
        pusher.remember(PROJECTS_YAML_PATH, file.sha)
        val parsedList = parseProjectsYaml(file.content)
        val unsaved = projects.toMap().filterKeys { !projectsLoaded || pusher.isPending(projectKey(it)) }
        projectPrefixes.replaceAll(projectPrefixes.toMap().filterKeys { it in unsaved } + parsedList.associate { it.dto.id to it.prefixes })
        projectIconPaths.replaceAll(parsedList.filter { it.iconRepoPath.isNotBlank() }.associate { it.dto.id to it.iconRepoPath })
        projects.replaceAll(parsedList.associate { it.dto.id to it.dto } + unsaved)
        iconCache.clear()
        logoCache.clear()
        projectsLoaded = true
        // Pre-warm small project icons in parallel and inline <= 32KB as data: URLs to avoid N separate fetches.
        coroutineScope {
            for ((projId, rawPath) in projectIconPaths.entries) {
                launch {
                    val candidates = if (rawPath.startsWith("config/")) listOf(rawPath) else listOf("config/$rawPath", rawPath)
                    val bytes = candidates.firstNotNullOfOrNull { p -> runCatching { gh.getFileBytes(p) }.getOrNull() } ?: return@launch
                    val mime = mimeForIconPath(rawPath)
                    iconCache[projId] = bytes to mime
                    if (bytes.size <= 32 * 1024 && space.ditto.server.core.SecurityValidators.isAllowedImageMime(mime)) {
                        val dataUrl = "data:$mime;base64,${Base64.encode(bytes)}"
                        projects.update(projId) { it?.copy(iconImage = dataUrl) }
                    }
                }
            }
        }
    }

    private fun projectKey(id: String): String = "project:$id"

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
        val prefix = "${rootPrefix.trimEnd('/')}/"
        val entries = runCatching { gh.listTree(prefix) }.getOrNull() ?: return
        val paths = linkedMapOf<Pair<String, String>, String>()
        for (entry in entries) {
            if (entry.type != "blob" || !entry.path.endsWith(".md", ignoreCase = true)) continue
            val rel = entry.path.removePrefix(prefix).removeSuffix(".md").removeSuffix(".MD")
            val slash = rel.indexOf('/')
            if (slash <= 0 || slash >= rel.lastIndex) continue
            val proj = rel.substring(0, slash)
            val id = rel.substring(slash + 1)
            if ('/' in id) continue
            paths[proj to id] = entry.path
            raiseCounter(proj, id.substringAfterLast('-', "").toIntOrNull())
        }
        // Moves and deletes of ours that are not in the repo yet.
        val ours = knownItemPaths.toMap().filterKeys(pusher::isPending)
        knownItemPaths.replaceAll(paths.filterKeys { !pusher.isPending(it) } + ours)
        if (entries.isNotEmpty()) treeLoaded = true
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
            raiseCounter(proj, num)
            if (obj.str("held") == "true") continue // [loadHeld] reads it with its text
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
            val state = obj.str("state") ?: "backlog"
            val kind = obj.str("kind") ?: "task"
            val rawTitle = (obj["title"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val title = if (rawTitle.isBlank() && !kind.equals("project", ignoreCase = true)) id else rawTitle
            val createdBy = obj.str("reporter") ?: obj.str("created_by") ?: ""
            val row = ItemRecord(
                id = id,
                project = proj,
                title = title,
                kind = kind,
                state = ItemRecord.readState(state),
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
                createdBy = createdBy,
                updatedAt = updated,
                approved = ItemRecord.readApproved(obj.str("approved"), createdBy, state, tags),
                isPublic = obj.str("public") == "true",
                linkedProject = obj.str("linked_project") ?: "",
                boardDescription = obj.str("description") ?: "",
            )
            cacheStub(key) { row }
        }
        return true
    }

    private suspend fun ensureItemsHydrated(project: String?) {
        try {
            ensureHeldLoaded()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // The other items are still there, and the next call tries again.
            println(formatTiming("firestore", "load held items", Duration.ZERO, "failed ${e::class.simpleName}"))
        }
        if (project.isNullOrBlank()) {
            if (!allBoardsHydrated) hydration.withLock("") { if (!allBoardsHydrated) hydrateAll() }
        } else if (project !in hydratedProjects) {
            hydration.withLock(project) { if (project !in hydratedProjects) hydrateProject(project) }
        }
    }

    private suspend fun ensureHeldLoaded() {
        val fs = firestore ?: return
        if (!heldLoaded) hydration.withLock("held:") { if (!heldLoaded) loadHeld(fs) }
    }

    private suspend fun loadHeld(fs: FirestoreClient) {
        val query = buildJsonObject {
            put("from", buildJsonArray {
                add(buildJsonObject { put("collectionId", "items") })
            })
            put("where", buildJsonObject {
                put("fieldFilter", buildJsonObject {
                    put("field", buildJsonObject { put("fieldPath", "held") })
                    put("op", "EQUAL")
                    put("value", buildJsonObject { put("booleanValue", true) })
                })
            })
        }
        for (doc in fs.runQuery("", query)) ingestHeldDoc(doc)
        heldLoaded = true
    }

    private suspend fun ingestHeldDoc(doc: FirestoreDocument) {
        fun str(k: String): String = (doc.fields[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val project = str("project")
        val id = str("id")
        val text = str("file_md")
        if (str("held") != "true" || project.isBlank() || id.isBlank() || text.isBlank()) return
        val key = project to id
        if (key in held) return
        val item = parseItemMarkdown(project, id, str("sha"), text)
        val path = itemPath(project, id)
        // Approved, and the server stopped before the push was confirmed.
        val file = if (item.approved) gh.getFile(path) else null
        raiseCounter(project, id.substringAfterLast('-', "").toIntOrNull())
        if (file != null) {
            cacheFromRepo(parseItemMarkdown(project, id, file.sha, file.content), path, replace = false)
            syncItemToFirestore(key)
            return
        }
        held += key
        cacheChange(item)
        if (item.approved) pushItem(item, "update $id")
    }

    private suspend fun hydrateAll() {
        val fs = firestore
        val docs = if (fs != null) runCatching { fs.listDocuments("boards") }.getOrDefault(emptyList()) else emptyList()
        if (fs != null && docs.isNotEmpty()) {
            for (doc in docs) ingestBoardDoc(doc)
            if (!allDoneHydrated) {
                hydrateAllDoneItemsFromFirestore(fs)
                allDoneHydrated = true
            }
            for (doc in docs) removeUnapprovedBoardRows(fs, doc)
            for (doc in docs) hydratedProjects += doc.id
            allBoardsHydrated = true
            return
        }
        ensureTreeLoaded()
        for (proj in knownItemPaths.keys.map { it.first }.distinct()) {
            if (proj !in hydratedProjects) hydrateFromRepo(proj)
        }
        if (treeLoaded) allBoardsHydrated = true
    }

    private suspend fun hydrateProject(project: String) {
        val fs = firestore
        val doc = if (fs != null) runCatching { fs.getDocument("boards/$project") }.getOrNull() else null
        if (fs != null && doc != null && ingestBoardDoc(doc)) {
            hydrateDoneItemsFromFirestore(fs, project)
            removeUnapprovedBoardRows(fs, doc)
            hydratedProjects += project
            return
        }
        ensureTreeLoaded()
        hydrateFromRepo(project)
    }

    private suspend fun hydrateFromRepo(project: String) {
        val paths = knownItemPaths.entries.filter { (key, _) -> key.first == project && key !in items }
        for (batch in paths.chunked(8)) {
            val files = coroutineScope {
                batch.map { (_, repoPath) -> async { runCatching { gh.getFile(repoPath) }.getOrNull() } }.awaitAll()
            }
            // Cached one by one: the order of the items is the order in the repo.
            batch.zip(files) { (key, repoPath), file ->
                if (file != null) cacheFromRepo(parseItemMarkdown(key.first, key.second, file.sha, file.content), repoPath, replace = false)
            }
        }
        hydratedProjects += project
    }

    private suspend fun hydrateDoneItemsFromFirestore(fs: FirestoreClient, project: String) {
        val query = buildJsonObject {
            put("select", buildJsonObject {
                put("fields", buildJsonArray {
                    add(buildJsonObject { put("fieldPath", "id") })
                    add(buildJsonObject { put("fieldPath", "project") })
                    add(buildJsonObject { put("fieldPath", "front") })
                    add(buildJsonObject { put("fieldPath", "held") })
                })
            })
            put("from", buildJsonArray {
                add(buildJsonObject { put("collectionId", "items") })
            })
            put("where", buildJsonObject {
                put("fieldFilter", buildJsonObject {
                    put("field", buildJsonObject { put("fieldPath", "project") })
                    put("op", "EQUAL")
                    put("value", buildJsonObject { put("stringValue", project) })
                })
            })
        }
        ingestFrontDocs(fs.runQuery("", query), fallbackProject = project)
    }

    private suspend fun hydrateAllDoneItemsFromFirestore(fs: FirestoreClient) {
        val query = buildJsonObject {
            put("select", buildJsonObject {
                put("fields", buildJsonArray {
                    add(buildJsonObject { put("fieldPath", "id") })
                    add(buildJsonObject { put("fieldPath", "project") })
                    add(buildJsonObject { put("fieldPath", "front") })
                    add(buildJsonObject { put("fieldPath", "held") })
                })
            })
            put("from", buildJsonArray {
                add(buildJsonObject { put("collectionId", "items") })
            })
        }
        ingestFrontDocs(fs.runQuery("", query), fallbackProject = null)
    }

    private fun ingestFrontDocs(docs: List<FirestoreDocument>, fallbackProject: String?) {
        fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        for (doc in docs) {
            if ((doc.fields["held"] as? JsonPrimitive)?.contentOrNull == "true") continue // [loadHeld] reads it with its text
            val front = doc.fields["front"] as? JsonObject ?: continue
            val project = fallbackProject
                ?: doc.fields.str("project")
                ?: front.str("project")
                ?: doc.id.substringBefore('~', "")
            val id = doc.fields.str("id") ?: front.str("id") ?: doc.id.substringAfter('~', "")
            if (project.isBlank() || id.isBlank()) continue
            val key = project to id
            val num = id.substringAfterLast('-', "").toIntOrNull()
            raiseCounter(project, num)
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
            val frontCreatedBy = front.str("reporter") ?: front.str("created_by") ?: ""
            val frontCreatedAt = normalizeTimestamp(front.str("created") ?: front.str("created_at") ?: "")
            val frontUpdatedAt = normalizeTimestamp(front.str("updated") ?: front.str("updated_at") ?: "")
            val frontCompletedAt = normalizeTimestamp(front.str("completed_at") ?: "")
            val frontStateChangedAt = normalizeTimestamp(front.str("state_changed_at") ?: "")
            val frontState = front.str("state") ?: "done"
            val frontKind = front.str("kind") ?: "task"
            val frontRawTitle = (front["title"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val frontTitle = if (frontRawTitle.isBlank() && !frontKind.equals("project", ignoreCase = true)) id else frontRawTitle
            val frontLinkedProject = front.str("linked_project") ?: ""
            val isPublic = front.str("public") == "true"
            val approved = ItemRecord.readApproved(front.str("approved"), frontCreatedBy, frontState, tags)
            cacheStub(key) { existing ->
                existing?.copy(
                    // Older board rows do not say it.
                    approved = existing.approved && approved,
                    // Only when both say so: a mark that was just taken off must not come back.
                    isPublic = existing.isPublic && isPublic,
                    createdBy = existing.createdBy.ifBlank { frontCreatedBy },
                    createdAt = existing.createdAt.ifBlank { frontCreatedAt },
                    updatedAt = existing.updatedAt.ifBlank { frontUpdatedAt },
                    completedAt = existing.completedAt.ifBlank { frontCompletedAt },
                    stateChangedAt = existing.stateChangedAt.ifBlank { frontStateChangedAt },
                    phaseHistory = existing.phaseHistory.ifEmpty { phaseHistory },
                    enumTags = existing.enumTags.ifEmpty { enumTags },
                    assignees = existing.assignees.ifEmpty { assignees },
                    linkedProject = existing.linkedProject.ifBlank { frontLinkedProject },
                ) ?: ItemRecord(
                    id = id,
                    project = project,
                    title = frontTitle,
                    kind = frontKind,
                    state = ItemRecord.readState(frontState),
                    priority = normalizePriority(front.str("priority") ?: enumTags["priority"]),
                    assignees = assignees,
                    tags = tags,
                    enumTags = enumTags,
                    roadmap = front.str("roadmap") ?: "",
                    aliases = aliases,
                    deadline = front.str("deadline") ?: front.str("due") ?: "",
                    rank = front.str("rank") ?: "",
                    completedAt = frontCompletedAt,
                    stateChangedAt = frontStateChangedAt,
                    phaseHistory = phaseHistory,
                    bodyMd = "",
                    createdBy = frontCreatedBy,
                    createdAt = frontCreatedAt,
                    updatedAt = frontUpdatedAt,
                    approved = approved,
                    isPublic = isPublic,
                    linkedProject = frontLinkedProject,
                )
            }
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
        return projects.values
    }

    override fun deletedProjectIds(): Set<String> = projects.values.deletedIds()

    override suspend fun getProject(id: String): ProjectDto? {
        ensureProjectsLoaded()
        return projects[id]
            ?: projects.values.firstOrNull { it.id.equals(id, ignoreCase = true) || it.key.equals(id, ignoreCase = true) }
    }

    override suspend fun saveProject(project: ProjectDto) {
        ensureProjectsLoaded()
        val prevPrivate = projects[project.id]?.private
        projects[project.id] = project
        projectPrefixes.putIfAbsent(project.id, listOf(project.key))
        if (prevPrivate != null && prevPrivate != project.private) {
            syncProjectAccessToFirestore(project.id)
        }
        pusher.enqueue(projectKey(project.id), "push project") {
            // Changed on top of the current file, which people also edit by hand.
            val file = gh.getFile(PROJECTS_YAML_PATH)
            file?.let { pusher.remember(PROJECTS_YAML_PATH, it.sha) }
            val currentYaml = file?.content ?: "projects:\n"
            val updatedYaml = upsertProjectInYaml(currentYaml, project)
            if (updatedYaml != currentYaml) {
                pusher.put(
                    path = PROJECTS_YAML_PATH,
                    content = updatedYaml,
                    message = "projects: update ${project.id}",
                )
            }
        }
    }

    override suspend fun listItems(project: String?): List<ItemRecord> {
        ensureProjectsLoaded()
        ensureItemsHydrated(project)
        return if (project.isNullOrBlank()) items.values
        else items.values.filter { it.project == project }
    }

    /** Asking for ids that don't exist must not use up what GitHub allows the server in an hour (5,000 requests). */
    private val unknownIds = ActorRateLimiter(windowMillis = 3_600_000L, maxCount = 500)

    private suspend fun hydrateCanonicalRecord(record: ItemRecord): ItemRecord {
        val canonKey = record.project to record.id
        if (canonKey !in stubItems) return record
        // Not a fallback to the row without its text: a change to that would save the item without it.
        val file = gh.getFile(itemPath(record.project, record.id)) ?: return record
        val parsed = parseItemMarkdown(record.project, record.id, file.sha, file.content)
        return cacheFromRepo(parsed, itemPath(record.project, record.id), replace = false) ?: record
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
        if (key !in stubItems) items[key]?.let { return it }
        if (key !in items && pusher.isPending(key)) return null // deleted here, not in the repo yet
        findCachedMatch(resolvedProject, safeId)?.let { return hydrateCanonicalRecord(it) }

        val file = if (unknownIds.tryAcquire("all") == 0L) runCatching { gh.getFile(itemPath(resolvedProject, safeId)) }.getOrNull() else null
        if (file != null) {
            val parsed = parseItemMarkdown(resolvedProject, safeId, file.sha, file.content)
            return cacheFromRepo(parsed, itemPath(resolvedProject, safeId), replace = false)
        }
        ensureItemsHydrated(resolvedProject)
        findCachedMatch(resolvedProject, safeId)?.let { return hydrateCanonicalRecord(it) }
        // Saved by the previous revision after this one had loaded the held items.
        val doc = firestore?.let { fs -> runCatching { fs.getDocument("items/$resolvedProject~$safeId") }.getOrNull() } ?: return null
        ingestHeldDoc(doc)
        return items[key]?.takeIf { key in held }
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
        ensureHeldLoaded() // their numbers are not in the repo
        ensureItemsHydrated(project)
        ensureTreeLoaded()
        val upperPrefix = prefix.trim().uppercase()
        val re = Regex("^${Regex.escape(upperPrefix)}-(\\d+)$", RegexOption.IGNORE_CASE)
        var maxSeq = 0
        for ((key, item) in items.entries) {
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
        while (true) {
            val next = counters.update(counterKey) { maxOf(maxSeq, it ?: 0) + 1 } ?: (maxSeq + 1)
            if (!isStoredInFirestore(project, "$upperPrefix-$next")) return next
        }
    }

    /**
     * An item whose commit failed before a restart is in Firestore but not in the repo. Its number must
     * not go to a new item, which would replace it. When Firestore cannot be read, the repo alone decides.
     */
    private suspend fun isStoredInFirestore(project: String, id: String): Boolean {
        val fs = firestore ?: return false
        return try {
            fs.getDocument("items/$project~$id") != null
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            println(formatTiming("firestore", "check item number", Duration.ZERO, "failed ${e::class.simpleName}"))
            false
        }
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
        val newKey = finalItem.project to finalItem.id
        val oldPath = itemPath(project, oldId)
        val newPath = itemPath(finalItem.project, finalItem.id)
        val wasHeld = oldKey in held
        if (wasHeld) saveHeld(finalItem) else pushItem(finalItem, "migrate $oldId -> ${finalItem.id}")
        if (!wasHeld || finalItem.approved) {
            pusher.enqueue(oldKey, "delete migrated item") {
                pusher.delete(oldPath, "backlog(${finalItem.project}): remove migrated $oldId (now ${finalItem.id})")
            }
        }
        if (!wasHeld) cacheChange(finalItem)
        knownItemPaths[newKey] = newPath
        items.remove(oldKey)
        held.remove(oldKey)
        stubItems.remove(oldKey)
        knownItemPaths.remove(oldKey)
        syncItemToFirestore(oldKey)
        syncItemToFirestore(newKey)
        return finalItem
    }

    private fun pushItem(item: ItemRecord, action: String) {
        val key = item.project to item.id
        val rendered = renderItemMarkdown(item)
        pusher.enqueue(key, "push item") {
            val newSha = pusher.put(
                path = itemPath(item.project, item.id),
                content = rendered,
                message = "backlog(${item.project}): $action",
            )
            if (newSha.isNotBlank()) {
                items.update(key) { cur -> if (cur === item) item.copy(sha = newSha) else cur }
            }
            if (key in held) {
                held.remove(key)
                syncItemToFirestore(key)
            }
        }
    }

    /**
     * Saves an item to Firestore only, and fails when that fails: there is no other copy. An approved one is
     * then pushed. Its approval is stored first, so that a restart before the push repeats it.
     */
    private suspend fun saveHeld(item: ItemRecord) {
        val key = item.project to item.id
        val fs = firestore ?: throw BacklogException("unavailable", "${item.id} cannot be saved: unapproved items need Firestore")
        boardWrites.withLock(item.project) {
            val isNew = key !in held
            held += key
            try {
                syncItemDocToFirestore(fs, item)
            } catch (e: Exception) {
                if (isNew) held.remove(key)
                currentCoroutineContext().ensureActive()
                println(formatTiming("firestore", "save held item", Duration.ZERO, "failed ${e::class.simpleName}"))
                throw BacklogException("unavailable", "${item.id} could not be saved; try again")
            }
            cacheChange(item)
        }
        syncItemToFirestore(key) // the board row
        if (item.approved) pushItem(item, "update ${item.id}")
    }

    /** Writes the cached state of an item, or its removal, to its board row and its document. */
    private suspend fun syncItemToFirestore(key: Pair<String, String>): Result<Unit> {
        val fs = firestore ?: return Result.success(Unit)
        val (project, id) = key
        return runCatching {
            boardWrites.withLock(project) {
                val item = items[key]
                if (item != null) {
                    syncBoardRowToFirestore(fs, item)
                    syncItemDocToFirestore(fs, item)
                } else {
                    removeBoardRowFromFirestore(fs, project, id)
                    fs.deleteDocument("items/$project~$id")
                }
                Unit
            }
        }.onFailure { println(formatTiming("firestore", "sync item", Duration.ZERO, "failed ${it::class.simpleName}")) }
    }

    override suspend fun saveItem(item: ItemRecord) {
        val key = item.project to item.id
        if (key in held || (!item.approved && !pusher.isInRepo(itemPath(item.project, item.id)))) {
            saveHeld(item)
            return
        }
        cacheChange(item)
        pushItem(item, "update ${item.id}")
        syncItemToFirestore(key)
    }

    override suspend fun deleteItem(project: String, id: String): Boolean {
        ensureItemsHydrated(project)
        val key = items.keys.firstOrNull { (p, itemId) ->
            p.equals(project, ignoreCase = true) && itemId.equals(id, ignoreCase = true)
        } ?: (project to id)
        if (key !in items) {
            stubItems.remove(key)
            knownItemPaths.remove(key)
            return false
        }
        if (key in held && items[key]?.approved == false) {
            // The only copy, so it is gone once Firestore says so.
            firestore?.deleteDocument("items/${key.first}~${key.second}")
        } else {
            val repoPath = knownItemPaths[key] ?: itemPath(key.first, key.second)
            pusher.enqueue(key, "delete item") {
                pusher.delete(repoPath, "backlog(${key.first}): delete ${key.second}")
            }
        }
        held.remove(key)
        items.remove(key)
        stubItems.remove(key)
        knownItemPaths.remove(key)
        syncItemToFirestore(key)
        return true
    }

    private fun isOpenState(state: String): Boolean {
        val s = state.trim().lowercase()
        return s != "done" && s != "wontfix" && s != "dropped"
    }

    private fun buildBoardRowJson(item: ItemRecord, prevRow: JsonObject? = null): JsonObject = buildJsonObject {
        prevRow?.forEach { (k, v) ->
            if (k != "roadmap" && k != "deadline" && k != "rank" && k != "state_changed_at" && k != "held" && k != "linked_project" && k != "description" && k != "public") put(k, v)
        }
        put("id", item.id)
        put("title", item.title)
        put("kind", item.kind)
        put("state", item.state)
        put("approved", item.approved)
        if (item.isPublic) put("public", true)
        if ((item.project to item.id) in held) put("held", true)
        put("priority", normalizePriority(item.priority))
        if (item.createdBy.isNotBlank()) put("reporter", item.createdBy)
        if (item.createdAt.isNotBlank()) put("created", normalizeTimestamp(item.createdAt))
        put("updated", normalizeTimestamp(item.updatedAt))
        if (item.roadmap.isNotBlank()) put("roadmap", item.roadmap)
        if (item.deadline.isNotBlank()) put("deadline", item.deadline)
        if (item.rank.isNotBlank()) put("rank", item.rank)
        if (item.linkedProject.isNotBlank()) put("linked_project", item.linkedProject)
        if (item.kind.equals("project", ignoreCase = true)) {
            val preview = if (item.bodyMd.isNotBlank()) {
                BacklogService.projectItemDescriptionPreview(item.bodyMd)
            } else if ((item.project to item.id) in stubItems) {
                item.boardDescription
            } else {
                ""
            }
            put("description", preview)
        }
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

    private fun isApprovedRow(project: String, row: JsonObject): Boolean {
        fun str(k: String): String = (row[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return items[project to str("id")]?.approved ?: ItemRecord.readApproved(
            stored = str("approved"),
            createdBy = str("reporter").ifBlank { str("created_by") },
            state = str("state"),
            tags = (row["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
        )
    }

    /**
     * Writes a board document. Everyone who may read the project's backlog reads it straight from Firestore,
     * so it holds approved items only: the website asks the server for the others, which answers by permission
     * (`GET /api/items?approval=waiting`). A new [waitingRev] tells open boards to ask again.
     */
    private suspend fun writeBoard(fs: FirestoreClient, project: String, rows: List<JsonObject>, waitingRev: String) {
        val visible = rows.filter { isApprovedRow(project, it) }.map { row ->
            val state = (row["state"] as? JsonPrimitive)?.contentOrNull ?: return@map row
            JsonObject(row + ("state" to JsonPrimitive(ItemRecord.readState(state))))
        }
        val (isPriv, allowedMembers) = projectAccessFields(project)
        val boardFields = buildJsonObject {
            put("rows", JsonArray(visible))
            put("counts", computeBoardCounts(visible))
            put("waiting_rev", waitingRev)
            put("private", isPriv)
            put("allowed_members", JsonArray(allowedMembers.map(::JsonPrimitive)))
        }
        fs.patchDocument("boards/$project", boardFields)
    }

    private fun newWaitingRev(): String = Random.nextLong().toString(36)

    /** Boards saved by older versions listed unapproved items too. */
    private suspend fun removeUnapprovedBoardRows(fs: FirestoreClient, read: FirestoreDocument) {
        fun rowsOf(doc: FirestoreDocument) = (doc.fields["rows"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val project = read.id
        if (rowsOf(read).all { isApprovedRow(project, it) }) return
        try {
            boardWrites.withLock(project) {
                val doc = fs.getDocument("boards/$project") ?: return@withLock
                writeBoard(fs, project, rowsOf(doc), newWaitingRev())
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            println(formatTiming("firestore", "remove unapproved board rows", Duration.ZERO, "failed ${e::class.simpleName}"))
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
        if (isOpenState(item.state)) {
            kept += buildBoardRowJson(item, prevRow)
        }
        // An item without a row can be one that was just approved.
        val rev = if (item.approved && prevRow != null) (doc?.fields?.get("waiting_rev") as? JsonPrimitive)?.contentOrNull else null
        writeBoard(fs, item.project, kept, rev ?: newWaitingRev())
    }

    private suspend fun removeBoardRowFromFirestore(fs: FirestoreClient, project: String, itemId: String) {
        val doc = fs.getDocument("boards/$project") ?: return
        val existingRows = (doc.fields["rows"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val kept = existingRows.filterNot { row ->
            (row["id"] as? JsonPrimitive)?.contentOrNull.equals(itemId, ignoreCase = true)
        }
        writeBoard(fs, project, kept, newWaitingRev())
    }

    private suspend fun reconcileProjectBoardToFirestore(
        fs: FirestoreClient,
        project: String,
        projectItems: List<ItemRecord>,
    ) {
        val openRows = projectItems
            .filter { isOpenState(it.state) }
            .map { buildBoardRowJson(it) }
        writeBoard(fs, project, openRows, newWaitingRev())
    }

    /**
     * Immediately updates the live Firestore `boards/{project}` access fields (`private` and
     * `allowed_members`) for [projectId] without waiting for another backlog write.
     */
    suspend fun syncProjectAccessToFirestore(projectId: String) {
        syncProjectsAccessToFirestore(setOf(projectId))
    }

    /**
     * Immediately updates the live Firestore `boards/{project}` access fields (`private` and
     * `allowed_members`) for every project in [affectedProjects], preserving existing rows/counts.
     */
    suspend fun syncProjectsAccessToFirestore(affectedProjects: Set<String>) {
        val fs = firestore ?: return
        val normProjects = affectedProjects.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (normProjects.isEmpty()) return
        if (!projectsLoaded) {
            runCatching { ensureProjectsLoaded() }.onFailure { currentCoroutineContext().ensureActive() }
        }
        for (norm in normProjects) {
            val canonical = projects.values.firstOrNull { it.id.equals(norm, ignoreCase = true) }?.id ?: norm
            boardWrites.withLock(canonical) {
                val (isPriv, allowedMembers) = projectAccessFields(canonical)
                val fields = buildJsonObject {
                    put("private", isPriv)
                    put("allowed_members", JsonArray(allowedMembers.map(::JsonPrimitive)))
                }
                fs.patchDocument(
                    path = "boards/$canonical",
                    fields = fields,
                    updateMask = listOf("private", "allowed_members"),
                )
            }
        }
    }

    internal suspend fun projectAccessFields(projectId: String): Pair<Boolean, List<String>> {
        if (!projectsLoaded) {
            runCatching { ensureProjectsLoaded() }.onFailure { currentCoroutineContext().ensureActive() }
        }
        val proj = projects[projectId]
            ?: projects.values.firstOrNull { it.id.equals(projectId, ignoreCase = true) }
        // Fail closed: if project visibility metadata cannot be read or is missing, treat as private.
        val dtoPriv = if (!projectsLoaded || proj == null) true else proj.private
        val ac = accessControl ?: return dtoPriv to emptyList()
        return try {
            val isPriv = ac.isProjectPrivate(projectId, dtoPriv)
            val allowed = if (isPriv) ac.allowedMembersForProject(projectId) else emptyList()
            isPriv to allowed
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            true to emptyList()
        }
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
            if (item.linkedProject.isNotBlank()) put("linked_project", item.linkedProject)
            if (item.rank.isNotBlank()) put("rank", item.rank)
            if (item.completedAt.isNotBlank()) put("completed_at", normalizeTimestamp(item.completedAt))
            if (item.stateChangedAt.isNotBlank()) put("state_changed_at", normalizeTimestamp(item.stateChangedAt))
            if (item.phaseHistory.isNotEmpty()) put("phase_history", buildJsonArray { item.phaseHistory.forEach { add(JsonPrimitive(it)) } })
            put("aliases", buildJsonArray { item.aliases.forEach { add(JsonPrimitive(it)) } })
            put("approved", item.approved)
            if (item.isPublic) put("public", true)
            put("assignees", buildJsonArray { item.assignees.forEach { add(JsonPrimitive(it)) } })
            put("tags", buildJsonArray { item.tags.forEach { add(JsonPrimitive(it)) } })
            put("enum_tags", buildJsonObject { item.enumTags.forEach { (k, v) -> put(k, v) } })
        }
        val fields = buildJsonObject {
            put("id", item.id)
            put("project", item.project)
            put("front", front)
            if ((item.project to item.id) in held) {
                put("held", true)
                put("sha", item.sha)
                put("file_md", renderItemMarkdown(item))
            } else {
                put("body_md", item.bodyMd)
            }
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
    suspend fun resyncAll(projectFilter: String? = null): ResyncReport = resyncMutex.withLock {
        val filter = projectFilter?.trim()?.takeIf { it.isNotEmpty() }
        val errors = SharedList<String>()
        // Without them the boards would be written without their rows.
        runCatching { ensureHeldLoaded() }.onFailure { err ->
            return@withLock ResyncReport(errors = listOf("load held items: ${err.message ?: "unknown error"}"))
        }

        runCatching { loadProjects() }.onFailure { err -> errors += "load $PROJECTS_YAML_PATH: ${err.message ?: "unknown error"}" }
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
            val paths = knownItemPaths.entries.filter { it.first.first == proj }
            val fetched = mutableListOf<Pair<String, String>>()
            for (batch in paths.chunked(8)) {
                val changesBefore = batch.associate { (key, _) -> key to pusher.changes(key) }
                val files = coroutineScope {
                    batch.map { (_, repoPath) -> async { runCatching { gh.getFile(repoPath) } } }.awaitAll()
                }
                batch.zip(files) { (key, repoPath), result ->
                    result.mapCatching { file ->
                        if (file != null) {
                            cacheFromRepo(
                                parseItemMarkdown(key.first, key.second, file.sha, file.content), repoPath,
                                replace = true, changesBefore = changesBefore[key],
                            )
                            fetched += key
                        }
                    }.onFailure { err -> errors += "fetch $repoPath: ${err.message ?: "unknown error"}" }
                }
            }
            itemsSynced += fetched.size
            for ((_, id) in fetched) raiseCounter(proj, id.substringAfterLast('-', "").toIntOrNull())
            if (treeLoaded) {
                // Gone from the repo.
                val inRepo = paths.mapTo(mutableSetOf()) { it.first }
                items.removeIf { key, _ -> key.first == proj && key !in inRepo && key !in held && !pusher.isPending(key) }
                stubItems.removeIf { it.first == proj && it !in inRepo && !pusher.isPending(it) }
            }
            hydratedProjects += proj

            firestore?.let { fs ->
                runCatching {
                    boardWrites.withLock(proj) {
                        reconcileProjectBoardToFirestore(fs, proj, items.values.filter { it.project == proj })
                    }
                }.onFailure { err -> errors += "reconcile board $proj: ${err.message ?: "unknown error"}" }
                for (batch in fetched.chunked(8)) {
                    coroutineScope {
                        for (key in batch) {
                            launch {
                                val record = items[key] ?: return@launch
                                runCatching { syncItemDocToFirestore(fs, record) }
                                    .onFailure { err ->
                                        errors += "sync item ${record.project}~${record.id}: ${err.message ?: "unknown error"}"
                                    }
                            }
                        }
                    }
                }
            }
        }
        if (filter == null && treeLoaded) allBoardsHydrated = true

        ResyncReport(
            projectsSynced = targetProjects.size,
            itemsSynced = itemsSynced,
            errors = errors.toList(),
        )
    }

    /**
     * Lightweight incremental refresh for touched repo paths from a data-repo `push` webhook.
     * Reloads `config/projects.yaml` if touched, refreshes modified/added item files, removes
     * deleted items, and updates Firestore `boards/{project}` + `items/{project}~{id}` immediately.
     */
    suspend fun resyncPaths(paths: List<String>): ResyncReport = resyncMutex.withLock {
        val cleanPaths = paths.map { it.trimStart('/') }.filter { it.isNotBlank() }.distinct()
        if (cleanPaths.isEmpty()) return@withLock ResyncReport()

        val errors = mutableListOf<String>()
        if (cleanPaths.any { it == PROJECTS_YAML_PATH || it.startsWith("config/icons/") }) {
            runCatching { loadProjects() }.onFailure { err -> errors += "load $PROJECTS_YAML_PATH: ${err.message ?: "unknown error"}" }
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
            val changesBefore = pusher.changes(key)
            val fileResult = runCatching { gh.getFile(repoPath) }
            if (fileResult.isFailure) {
                errors += "fetch $repoPath: ${fileResult.exceptionOrNull()?.message ?: "unknown error"}"
                continue
            }
            val file = fileResult.getOrNull()
            if (file != null) {
                cacheFromRepo(
                    parseItemMarkdown(proj, id, file.sha, file.content), repoPath,
                    replace = true, changesBefore = changesBefore,
                )
                if (!pusher.isPending(key)) {
                    knownItemPaths[key] = repoPath
                    held.remove(key)
                }
                raiseCounter(proj, id.substringAfterLast('-', "").toIntOrNull())
            } else if (key !in held && !pusher.isPending(key) && pusher.changes(key) == changesBefore) {
                items.remove(key)
                stubItems.remove(key)
                knownItemPaths.remove(key)
            }
            itemsSynced++
            syncItemToFirestore(key).onFailure { err -> errors += "sync item $proj~$id: ${err.message ?: "unknown error"}" }
        }

        ResyncReport(
            projectsSynced = touchedProjects.size,
            itemsSynced = itemsSynced,
            errors = errors,
        )
    }

    override suspend fun nextSeq(projectId: String): Int {
        ensureHeldLoaded()
        ensureItemsHydrated(projectId)
        ensureTreeLoaded()
        return counters.update(projectId) { (it ?: 0) + 1 } ?: 1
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

    override suspend fun getProjectLogo(projectId: String): Pair<ByteArray, String>? {
        ensureProjectsLoaded()
        val path = projects[projectId]?.logo?.takeIf { it.isNotEmpty() } ?: return null
        logoCache[path]?.let { return it }
        val bytes = runCatching { gh.getFileBytes(path) }.getOrNull()?.takeIf { it.size <= BacklogService.LOGO_BYTES } ?: return null
        return (bytes to mimeForIconPath(path)).also { logoCache[path] = it }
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

        /**
         * Parses `config/projects.yaml` into [ParsedProject] entries without a JVM YAML library.
         */
        fun parseProjectsYaml(yaml: String): List<ParsedProject> {
            val out = mutableListOf<ParsedProject>()
            var current: MutableMap<String, String>? = null
            var repos = mutableListOf<String>()
            var branches = mutableListOf<String>()
            var releaseTags = mutableListOf<String>()
            var tags = mutableListOf<String>()
            var descLines = mutableListOf<String>()
            var descBlockStyle = "" // "" | "literal" | "folded"
            var prefixes = mutableListOf<String>()
            var customFields = linkedMapOf<String, String>()
            var listMode = "" // "" | "repos" | "tracked_branches" | "tracked_tags" | "tags" | "id_prefixes" | "custom_fields" | "description"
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
                    val inlineBranches = m["tracked_branches"]?.let(::parseInlineList).orEmpty()
                    val inlineReleaseTags = m["tracked_tags"]?.let(::parseInlineList).orEmpty()
                    val inlineTags = m["tags"]?.let(::parseInlineList).orEmpty()
                    val allTags = BacklogService.sanitizeProjectTags(inlineTags + tags)
                    val description = if (descLines.isNotEmpty()) {
                        val joined = if (descBlockStyle == "folded") descLines.joinToString(" ") else descLines.joinToString("\n")
                        BacklogService.sanitizeProjectDescription(joined)
                    } else {
                        BacklogService.sanitizeProjectDescription(m["description"].orEmpty())
                    }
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
                    val roadmapEnabled = !(m["roadmap_enabled"]?.trim()?.equals("false", ignoreCase = true) ?: false)
                    val status = m["status"].orEmpty().trim().ifBlank { "active" }
                    out += ParsedProject(
                        dto = ProjectDto(
                            id = id,
                            key = key,
                            name = m["name"].orEmpty().trim().ifEmpty { id },
                            repos = allRepos,
                            trackedBranches = (inlineBranches + branches).distinct(),
                            trackedTags = (inlineReleaseTags + releaseTags).distinct(),
                            prMergeCloses = m["pr_merge_closes"]?.trim()?.equals("true", ignoreCase = true) ?: false,
                            shared = m["shared"]?.trim()?.equals("true", ignoreCase = true) ?: false,
                            private = isPrivateFlag,
                            icon = icon,
                            iconImage = iconImage,
                            iconUrl = iconUrl,
                            iconEmoji = iconEmoji,
                            logo = BacklogService.logoPath(m["logo"].orEmpty()),
                            status = status,
                            customFields = customFields.toMap(),
                            description = description,
                            tags = allTags,
                            roadmapEnabled = roadmapEnabled,
                            publicSite = m["public_site"]?.trim()?.equals("true", ignoreCase = true) ?: false,
                            deletedAt = m["deleted_at"].orEmpty().trim(),
                            deletedBy = m["deleted_by"].orEmpty().trim(),
                        ),
                        prefixes = allPrefixes,
                        hidden = m["hidden"]?.trim()?.equals("true", ignoreCase = true) ?: false,
                        isPrivate = isPrivateFlag,
                        iconRepoPath = if (isImageIcon) rawIcon else "",
                    )
                }
                current = null
                repos = mutableListOf()
                branches = mutableListOf()
                releaseTags = mutableListOf()
                tags = mutableListOf()
                descLines = mutableListOf()
                descBlockStyle = ""
                prefixes = mutableListOf()
                customFields = linkedMapOf()
                listMode = ""
                listKeyIndent = 0
            }

            for (rawLine in yaml.lineSequence()) {
                val indent = rawLine.takeWhile { it == ' ' }.length
                if (listMode == "description") {
                    if (rawLine.isBlank()) {
                        if (descLines.isNotEmpty()) descLines += ""
                        continue
                    }
                    if (indent > listKeyIndent) {
                        descLines += rawLine.trim()
                        continue
                    }
                    listMode = ""
                }

                val noComment = stripYamlComment(rawLine)
                val trimmed = noComment.trim()
                if (trimmed.isEmpty() || trimmed == "projects:" || trimmed == "projects: []") continue

                val inNestedList = listMode.isNotEmpty() &&
                    (indent > listKeyIndent || (indent == listKeyIndent && trimmed.startsWith("- ")))
                if (inNestedList) {
                    if (listMode == "repos" && trimmed.startsWith("- ")) {
                        val item = unquote(trimmed.removePrefix("- ").trim())
                        if (item.isNotEmpty()) repos += item
                        continue
                    }
                    if (listMode == "tracked_branches" && trimmed.startsWith("- ")) {
                        val item = unquote(trimmed.removePrefix("- ").trim())
                        if (item.isNotEmpty()) branches += item
                        continue
                    }
                    if (listMode == "tracked_tags" && trimmed.startsWith("- ")) {
                        val item = unquote(trimmed.removePrefix("- ").trim())
                        if (item.isNotEmpty()) releaseTags += item
                        continue
                    }
                    if (listMode == "tags" && trimmed.startsWith("- ")) {
                        val item = unquote(trimmed.removePrefix("- ").trim())
                        if (item.isNotEmpty()) tags += item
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
                        if (k == "description" && v in setOf("|", "|-", ">", ">-")) {
                            listMode = "description"
                            descBlockStyle = if (v.startsWith(">")) "folded" else "literal"
                            listKeyIndent = indent + 2
                        } else {
                            current!![k] = v
                            if (v.isEmpty() && (k == "repos" || k == "tracked_branches" || k == "tracked_tags" || k == "tags" || k == "id_prefixes" || k == "custom_fields" || k == "links" || k == "meta")) {
                                listMode = if (k == "links" || k == "meta") "custom_fields" else k
                                listKeyIndent = indent + 2
                            }
                        }
                    }
                } else if (trimmed == "-" && indent <= 2) {
                    flush()
                    current = mutableMapOf()
                } else {
                    val map = current ?: continue
                    val kv = parseKeyValue(trimmed) ?: continue
                    val (k, v) = kv
                    if (k == "description" && v in setOf("|", "|-", ">", ">-")) {
                        map.remove("description")
                        listMode = "description"
                        descBlockStyle = if (v.startsWith(">")) "folded" else "literal"
                        listKeyIndent = indent
                    } else {
                        map[k] = v
                        if (v.isEmpty() && (k == "repos" || k == "tracked_branches" || k == "tracked_tags" || k == "tags" || k == "id_prefixes" || k == "custom_fields" || k == "links" || k == "meta")) {
                            listMode = if (k == "links" || k == "meta") "custom_fields" else k
                            listKeyIndent = indent
                        }
                    }
                }
            }
            flush()
            return out
        }

        /**
         * Updates an existing project's `name`, `description`, `tags`, `repos`, `tracked_branches`, `tracked_tags`,
         * `pr_merge_closes`, `private`, `status`,
         * and `custom_fields` inside `config/projects.yaml` (preserving surrounding comments and
         * other projects), or appends a new project block if not yet present.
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
            val cleanDesc = BacklogService.sanitizeProjectDescription(project.description)
            val cleanTags = BacklogService.sanitizeProjectTags(project.tags)
            if (targetRange == null) {
                val prefix = if (yaml.isBlank()) "projects:\n" else yaml.trimEnd() + "\n"
                val added = buildString {
                    appendLine("  - key: ${project.key}")
                    appendLine("    id: ${project.id}")
                    appendLine("    name: ${yamlQuoteIfNeeded(project.name)}")
                    if (cleanDesc.isNotEmpty()) {
                        appendLine("    description: ${yamlQuoteIfNeeded(cleanDesc)}")
                    }
                    if (cleanTags.isNotEmpty()) {
                        appendLine("    tags: [${cleanTags.joinToString(", ") { yamlQuoteFlowItem(it) }}]")
                    }
                    if (project.status.isNotBlank() && project.status != "active") {
                        appendLine("    status: ${yamlQuoteIfNeeded(project.status)}")
                    }
                    if (project.repos.isNotEmpty()) {
                        appendLine("    repos: [${project.repos.joinToString(", ") { yamlQuoteFlowItem(it) }}]")
                    }
                    if (project.trackedBranches.isNotEmpty()) {
                        appendLine("    tracked_branches: [${project.trackedBranches.joinToString(", ") { yamlQuoteFlowItem(it) }}]")
                    }
                    if (project.trackedTags.isNotEmpty()) {
                        appendLine("    tracked_tags: [${project.trackedTags.joinToString(", ") { yamlQuoteFlowItem(it) }}]")
                    }
                    if (project.prMergeCloses) appendLine("    pr_merge_closes: true")
                    if (project.shared) appendLine("    shared: true")
                    if (project.private) appendLine("    private: true")
                    if (!project.roadmapEnabled) appendLine("    roadmap_enabled: false")
                    if (project.publicSite) appendLine("    public_site: true")
                    if (project.deletedAt.isNotBlank()) {
                        appendLine("    deleted_at: ${yamlQuoteIfNeeded(project.deletedAt)}")
                        appendLine("    deleted_by: ${yamlQuoteIfNeeded(project.deletedBy)}")
                    }
                    if (project.logo.isNotEmpty()) appendLine("    logo: ${yamlQuoteIfNeeded(project.logo)}")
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
                            if (nt.isEmpty() || nt.startsWith("#")) break
                            if (nind < ind || (nind == ind && !nt.startsWith("- "))) break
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
            val hasBlockDescription = block.any { raw ->
                val ind = raw.takeWhile { it == ' ' }.length
                val t = stripYamlComment(raw).trim()
                ind == propIndent.length && t.startsWith("description:") &&
                    t.substringAfter(':').trim() in setOf("|", "|-", ">", ">-")
            }
            if (hasBlockDescription) {
                removeNestedMap("description")
            }
            setScalarProp("description", if (cleanDesc.isEmpty()) null else yamlQuoteIfNeeded(cleanDesc))
            removeNestedMap("tags")
            if (cleanTags.isNotEmpty()) {
                block.add("${propIndent}tags: [${cleanTags.joinToString(", ") { yamlQuoteFlowItem(it) }}]")
            }
            setScalarProp("status", if (project.status.isBlank() || project.status == "active") null else yamlQuoteIfNeeded(project.status))
            if (project.private) setScalarProp("private", "true") else setScalarProp("private", null)
            if (!project.roadmapEnabled) setScalarProp("roadmap_enabled", "false") else setScalarProp("roadmap_enabled", null)
            setScalarProp("public_site", if (project.publicSite) "true" else null)
            setScalarProp("deleted_at", project.deletedAt.ifBlank { null }?.let(::yamlQuoteIfNeeded))
            setScalarProp("deleted_by", project.deletedAt.ifBlank { null }?.let { yamlQuoteIfNeeded(project.deletedBy) })
            setScalarProp("pr_merge_closes", if (project.prMergeCloses) "true" else null)
            removeNestedMap("tracked_tags")
            if (project.trackedTags.isNotEmpty()) {
                block.add("${propIndent}tracked_tags: [${project.trackedTags.joinToString(", ") { yamlQuoteFlowItem(it) }}]")
            }
            removeNestedMap("tracked_branches")
            if (project.trackedBranches.isNotEmpty()) {
                block.add("${propIndent}tracked_branches: [${project.trackedBranches.joinToString(", ") { yamlQuoteFlowItem(it) }}]")
            }
            removeNestedMap("repos")
            if (project.repos.isNotEmpty()) {
                block.add("${propIndent}repos: [${project.repos.joinToString(", ") { yamlQuoteFlowItem(it) }}]")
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

        private fun yamlQuoteFlowItem(raw: String): String {
            val base = yamlQuoteIfNeeded(raw)
            if (base != raw) return base
            return if (raw.any { it == ',' || it == '[' || it == ']' || it == '{' || it == '}' }) {
                "'${raw.replace("'", "''")}'"
            } else {
                base
            }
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
            val safeLinkedProject = sanitizeFrontmatterScalar(item.linkedProject)
            if (safeLinkedProject.isNotBlank()) appendLine("linked_project: ${yamlQuoteIfNeeded(safeLinkedProject)}")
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
            // Written out where a missing value means unapproved.
            if (!item.approved || !ItemRecord.readApproved(null, item.createdBy, item.state, item.tags)) {
                appendLine("approved: ${item.approved}")
            }
            if (item.isPublic) appendLine("public: true")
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
            append(ItemFileParts.renderLinks(item.links))
            append(ItemFileParts.renderReactions(item.reactions))
            for (line in item.extraFront) appendLine(line)
            appendLine("---")
            appendLine()
            append(ItemFileParts.bodyWithComments(item))
        }

        /** Front matter keys that [parseItemMarkdown] reads. `links` and `reactions` are read by [ItemFileParts]. */
        private val FRONT_KEYS = setOf(
            "id", "project", "title", "kind", "linked_project", "state", "priority", "roadmap", "deadline", "due", "rank", "aliases", "approved", "public",
            "created_by", "reporter", "created_at", "created", "updated_at", "updated", "completed_at", "state_changed_at",
            "phase_history", "assignees", "tags", "enum_tags",
        )

        /** The lines of each front matter key: its own line and those under it. */
        internal fun frontMatterBlocks(front: List<String>): Map<String, List<String>> {
            val blocks = linkedMapOf<String, MutableList<String>>()
            var current: MutableList<String>? = null
            for (line in front) {
                val top = line.isNotBlank() && line[0] !in " \t-#" && ':' in line
                if (top) current = blocks.getOrPut(line.substringBefore(':').trim()) { mutableListOf() }
                current?.add(line)
            }
            return blocks
        }

        fun parseItemMarkdown(project: String, id: String, sha: String, raw: String): ItemRecord {
            val lines = raw.lines()
            // Without readable front matter nothing says who wrote it, so it counts as unapproved.
            if (lines.firstOrNull()?.trim() != "---") {
                return ItemRecord(id = id, project = project, title = id, bodyMd = raw, sha = sha, approved = false)
            }
            val endIdx = lines.drop(1).indexOfFirst { it.trim() == "---" }
            if (endIdx < 0) {
                return ItemRecord(id = id, project = project, title = id, bodyMd = raw, sha = sha, approved = false)
            }
            val meta = mutableMapOf<String, String>()
            val blockLists = mutableMapOf<String, MutableList<String>>()
            val enumTags = linkedMapOf<String, String>()
            var activeBlockKey = ""
            var enumListKey = ""
            val front = lines.subList(1, endIdx + 1)
            val blocks = frontMatterBlocks(front)
            val links = blocks["links"]?.let(ItemFileParts::parseLinks)
            val reactions = blocks["reactions"]?.let(ItemFileParts::parseReactions)
            // A key this server does not read stays in the file as it is.
            val extraFront = blocks.filterKeys {
                it !in FRONT_KEYS && !(it == "links" && links != null) && !(it == "reactions" && reactions != null)
            }.values.flatten()

            for (line in front) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith('#')) continue
                val indent = line.takeWhile { it == ' ' || it == '\t' }.length
                if (indent > 0 && activeBlockKey.isNotEmpty()) {
                    if (activeBlockKey == "enum_tags") {
                        val c = trimmed.indexOf(':')
                        if (c > 0) {
                            val ek = trimmed.substring(0, c).trim()
                            val ev = unquote(trimmed.substring(c + 1).trim())
                            enumListKey = ek.takeIf { ev.isEmpty() }.orEmpty()
                            if (ek.isNotEmpty() && ev.isNotEmpty()) enumTags[ek] = ev
                        } else if (enumListKey.isNotEmpty() && trimmed.startsWith("- ")) {
                            // A list of values, kept as `[a, b]`.
                            val value = unquote(trimmed.removePrefix("- ").trim())
                            enumTags[enumListKey] = enumTags[enumListKey]?.let { "${it.dropLast(1)}, $value]" } ?: "[$value]"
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
                // Lines under a key such as `legacy` are not keys of the item.
                if (indent > 0) continue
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
            val (body, comments) = ItemFileParts.takeComments(lines.drop(endIdx + 2).joinToString("\n").trimStart('\n'))
            fun parseList(key: String): List<String> {
                val inline = meta[key]?.let(::parseInlineList).orEmpty()
                val block = blockLists[key].orEmpty()
                return (inline + block).distinct()
            }
            fun scalar(key: String): String = meta[key]?.let(::unquote).orEmpty()

            val canonicalId = id.trim().ifBlank { scalar("id") }
            val canonicalProject = project.trim().ifBlank { scalar("project") }
            val priority = normalizePriority(scalar("priority").ifBlank { enumTags["priority"] })

            val state = scalar("state").ifBlank { "backlog" }
            val kind = scalar("kind").ifBlank { "task" }
            val rawTitle = scalar("title")
            val title = if (rawTitle.isBlank() && !kind.equals("project", ignoreCase = true)) canonicalId else rawTitle
            val tags = parseList("tags")
            val createdBy = scalar("created_by").ifBlank { scalar("reporter") }

            return ItemRecord(
                id = canonicalId,
                project = canonicalProject,
                title = title,
                kind = kind,
                state = ItemRecord.readState(state),
                priority = priority,
                assignees = parseList("assignees"),
                tags = tags,
                enumTags = enumTags,
                roadmap = scalar("roadmap"),
                aliases = parseList("aliases"),
                deadline = scalar("deadline").ifBlank { scalar("due") },
                rank = scalar("rank"),
                completedAt = normalizeTimestamp(scalar("completed_at")),
                stateChangedAt = normalizeTimestamp(scalar("state_changed_at")),
                phaseHistory = parseList("phase_history"),
                bodyMd = body,
                comments = comments,
                links = links.orEmpty(),
                reactions = reactions.orEmpty(),
                extraFront = extraFront,
                sha = sha,
                approved = "approved" !in blockLists && ItemRecord.readApproved(scalar("approved"), createdBy, state, tags),
                isPublic = scalar("public").equals("true", ignoreCase = true),
                createdBy = createdBy,
                createdAt = normalizeTimestamp(scalar("created_at").ifBlank { scalar("created") }),
                updatedAt = normalizeTimestamp(scalar("updated_at").ifBlank { scalar("updated") }),
                linkedProject = scalar("linked_project"),
            )
        }
    }
}
