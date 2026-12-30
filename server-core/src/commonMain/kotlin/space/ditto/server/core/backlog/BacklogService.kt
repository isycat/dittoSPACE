package space.ditto.server.core.backlog

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import space.ditto.core.ChatMentions
import space.ditto.core.ProjectDto
import space.ditto.core.TaskOrder
import space.ditto.server.core.KeyedMutex
import space.ditto.server.core.LoggedCause
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedList
import space.ditto.server.core.SharedMap
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.git.ItemFileParts
import space.ditto.server.core.normalizeTimestamp
import space.ditto.server.core.notifySafely
import space.ditto.server.core.parseIsoDateDays

@Serializable
data class ItemComment(
    val id: String,
    val author: String,
    @SerialName("text_md") val textMd: String,
    val at: String,
    /** How a coordinator wrote it (`agent via claude-1, wake w_8f2c`), from older log entries. */
    val via: String = "",
)

@Serializable
data class ItemLink(
    val type: String = "url",
    val url: String = "",
    val id: String = "",
    val label: String = "",
    /** Live status for linked PRs (`open`, `draft`, `merged`, `closed`), blank for non-PR links. */
    val status: String = "",
)

@Serializable
data class ItemRecord(
    val id: String,
    val project: String,
    val title: String,
    val kind: String = "task",
    val state: String = "backlog",
    val priority: String = "p2",
    val assignees: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    @SerialName("enum_tags") val enumTags: Map<String, String> = emptyMap(),
    val roadmap: String = "",
    val aliases: List<String> = emptyList(),
    /** Optional ISO calendar deadline (`YYYY-MM-DD`), empty when unset. */
    val deadline: String = "",
    /** Optional sortable rank within a priority tier. */
    val rank: String = "",
    /** UTC ISO timestamp when the item was last moved to `done`. */
    @SerialName("completed_at") val completedAt: String = "",
    /** UTC ISO timestamp when the item entered its current `state`. */
    @SerialName("state_changed_at") val stateChangedAt: String = "",
    /** Machine-readable phase transition entries (`<iso>|<from>|<to>|<actor>`). */
    @SerialName("phase_history") val phaseHistory: List<String> = emptyList(),
    @SerialName("body_md") val bodyMd: String = "",
    val comments: List<ItemComment> = emptyList(),
    val links: List<ItemLink> = emptyList(),
    val reactions: Map<String, Map<String, List<String>>> = emptyMap(),
    val sha: String = "v1",
    val approved: Boolean = true,
    /** On the public site, for anybody to read. Never while it is unapproved. */
    @SerialName("public") val isPublic: Boolean = false,
    @SerialName("created_by") val createdBy: String = "",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
    /** Target project id when `kind == "project"`, blank for all other item kinds. */
    @SerialName("linked_project") val linkedProject: String = "",
    /** Front matter lines the server does not use (`area`, `done_when`, ...), written back as they were. */
    @Transient val extraFront: List<String> = emptyList(),
    /** Cached short description preview from a Firestore board row stub (for `kind == "project"` items). */
    @Transient val boardDescription: String = "",
) {
    /** Its place among the items with the same priority. */
    val orderKey: String get() = TaskOrder.key(id, rank)

    companion object {
        /** The first reports from outside were saved without an author. */
        private fun isReportFromOutside(createdBy: String, tags: List<String>): Boolean =
            createdBy.equals("anonymous", ignoreCase = true) || (createdBy.isBlank() && "bug-report" in tags)

        /**
         * Reads a stored `approved` value. Anything but `true` is unapproved. Without a value, an item stored in the old
         * waiting state or from outside is unapproved, and ordinary work is approved. [state] is the stored one, before [readState].
         */
        fun readApproved(stored: String?, createdBy: String, state: String, tags: List<String>): Boolean =
            if (stored.isNullOrBlank()) {
                !state.equals(OLD_WAITING_STATE, ignoreCase = true) && !isReportFromOutside(createdBy, tags)
            } else {
                stored.trim().equals("true", ignoreCase = true)
            }

        /** Reads a stored state. Waiting for approval used to be one; it says nothing about the work, so such an item is in the inbox. */
        fun readState(stored: String): String = if (stored.equals(OLD_WAITING_STATE, ignoreCase = true)) "inbox" else stored

        private const val OLD_WAITING_STATE = "triage"
    }
}

class BacklogException(val code: String, override val message: String) : RuntimeException(message), LoggedCause {
    override val logCause get() = code
}

/**
 * Generic core hook for backlog events. Core knows nothing about AI/wakes;
 * optional plugins (e.g. :server-ai) can subscribe to assignment or comment events.
 */
fun interface BacklogEventListener {
    suspend fun onItemChanged(
        event: String,
        item: ItemRecord,
        actorId: String,
        mentions: List<String>,
        preview: String,
        actorRole: String,
        /** Who this change newly assigned the item to. */
        assigned: List<String>,
    )
}

/**
 * Generic core hook for project creation and metadata/privacy updates.
 */
fun interface ProjectChangeListener {
    suspend fun onProjectChanged(project: ProjectDto)
}

interface BacklogStore {
    /** Every project, deleted ones too. */
    suspend fun listProjects(): List<ProjectDto>

    /** Ids, in lower case, of the deleted ones among the projects read so far. */
    fun deletedProjectIds(): Set<String> = emptySet()
    suspend fun getProject(id: String): ProjectDto?
    suspend fun saveProject(project: ProjectDto)
    suspend fun listItems(project: String? = null): List<ItemRecord>
    suspend fun getItem(project: String, id: String): ItemRecord?
    suspend fun findItem(id: String): ItemRecord? =
        listItems(null).firstOrNull { item ->
            item.id.equals(id, ignoreCase = true) ||
                item.aliases.any { a -> a.equals(id, ignoreCase = true) }
        }
    suspend fun saveItem(item: ItemRecord)
    suspend fun deleteItem(project: String, id: String): Boolean = false
    suspend fun nextSeq(projectId: String): Int
    suspend fun nextSeqForPrefix(project: String, prefix: String): Int {
        val upperPrefix = prefix.trim().uppercase()
        val re = Regex("^${Regex.escape(upperPrefix)}-(\\d+)$", RegexOption.IGNORE_CASE)
        var maxSeq = 0
        for (item in listItems(project)) {
            re.matchEntire(item.id)?.groupValues?.get(1)?.toIntOrNull()?.let { n ->
                if (n > maxSeq) maxSeq = n
            }
            for (alias in item.aliases) {
                re.matchEntire(alias)?.groupValues?.get(1)?.toIntOrNull()?.let { n ->
                    if (n > maxSeq) maxSeq = n
                }
            }
        }
        return maxSeq + 1
    }
    suspend fun migrateItem(project: String, oldId: String, updated: ItemRecord): ItemRecord {
        val mergedAliases = (updated.aliases + oldId)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(updated.id, ignoreCase = true) }
            .distinctBy { it.uppercase() }
        val finalItem = updated.copy(aliases = mergedAliases)
        saveItem(finalItem)
        return finalItem
    }
    suspend fun getProjectIcon(projectId: String): Pair<ByteArray, String>? = null

    /** The file that [ProjectDto.logo] names. */
    suspend fun getProjectLogo(projectId: String): Pair<ByteArray, String>? = null
}

internal fun Collection<ProjectDto>.deletedIds(): Set<String> =
    filter { it.deletedAt.isNotBlank() }.mapTo(HashSet()) { it.id.lowercase() }

class InMemoryBacklogStore : BacklogStore {
    private val projects = SharedMap<String, ProjectDto>()
    private val items = SharedMap<Pair<String, String>, ItemRecord>()
    private val counters = SharedMap<String, Int>()

    override suspend fun listProjects(): List<ProjectDto> = projects.values
    override fun deletedProjectIds(): Set<String> = projects.values.deletedIds()
    override suspend fun getProject(id: String): ProjectDto? = projects[id]
    override suspend fun saveProject(project: ProjectDto) {
        projects[project.id] = project
    }

    override suspend fun listItems(project: String?): List<ItemRecord> =
        if (project.isNullOrBlank()) items.values
        else items.values.filter { it.project == project }

    override suspend fun getItem(project: String, id: String): ItemRecord? {
        items[project to id]?.let { return it }
        return items.values.firstOrNull { item ->
            item.project.equals(project, ignoreCase = true) && (
                item.id.equals(id, ignoreCase = true) ||
                    item.aliases.any { a -> a.equals(id, ignoreCase = true) }
                )
        }
    }

    override suspend fun findItem(id: String): ItemRecord? =
        items.values.firstOrNull { item ->
            item.id.equals(id, ignoreCase = true) ||
                item.aliases.any { a -> a.equals(id, ignoreCase = true) }
        }

    override suspend fun saveItem(item: ItemRecord) {
        items[item.project to item.id] = item
    }

    override suspend fun deleteItem(project: String, id: String): Boolean {
        val key = items.keys.firstOrNull { (p, itemId) ->
            p.equals(project, ignoreCase = true) && itemId.equals(id, ignoreCase = true)
        } ?: return false
        return items.remove(key) != null
    }

    override suspend fun nextSeq(projectId: String): Int = counters.update(projectId) { (it ?: 0) + 1 } ?: 1

    override suspend fun nextSeqForPrefix(project: String, prefix: String): Int {
        val upperPrefix = prefix.trim().uppercase()
        val re = Regex("^${Regex.escape(upperPrefix)}-(\\d+)$", RegexOption.IGNORE_CASE)
        var maxSeq = 0
        for (item in items.values) {
            if (!item.project.equals(project, ignoreCase = true)) continue
            re.matchEntire(item.id)?.groupValues?.get(1)?.toIntOrNull()?.let { n ->
                if (n > maxSeq) maxSeq = n
            }
            for (alias in item.aliases) {
                re.matchEntire(alias)?.groupValues?.get(1)?.toIntOrNull()?.let { n ->
                    if (n > maxSeq) maxSeq = n
                }
            }
        }
        val counterKey = "${project.lowercase()}:$upperPrefix"
        return counters.update(counterKey) { maxOf(maxSeq, it ?: 0) + 1 } ?: (maxSeq + 1)
    }

    override suspend fun migrateItem(project: String, oldId: String, updated: ItemRecord): ItemRecord {
        val mergedAliases = (updated.aliases + oldId)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(updated.id, ignoreCase = true) }
            .distinctBy { it.uppercase() }
        val finalItem = updated.copy(aliases = mergedAliases)
        val oldKey = items.keys.firstOrNull { (p, id) ->
            p.equals(project, ignoreCase = true) && id.equals(oldId, ignoreCase = true)
        }
        if (oldKey != null) items.remove(oldKey)
        items[finalItem.project to finalItem.id] = finalItem
        return finalItem
    }
}

class BacklogService(
    private val store: BacklogStore,
    listeners: List<BacklogEventListener> = emptyList(),
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl = AccessControl(),
    private var roadmapSubPrefixResolver: (suspend (project: String, slug: String) -> String?)? = null,
) {
    private val listeners = SharedList(listeners)
    private val projectListeners = SharedList<ProjectChangeListener>()

    /**
     * Changes in one project run one after the other, so none is lost and no id is given out twice.
     * Reads never wait. Listeners run after the change, outside the lock.
     */
    private val projectWrites = KeyedMutex<String>()

    private suspend fun <T> changing(project: String, action: suspend () -> T): T =
        projectWrites.withLock(project.trim().lowercase()) {
            if (isDeleted(project)) throw BacklogException("not_found", "project $project not found")
            action()
        }

    /** What is in a deleted project is kept, but in here it does not exist until the project is restored. */
    private suspend fun isDeleted(project: String): Boolean = project.trim().lowercase() in store.listProjects().deletedIds()

    private suspend fun storedItems(project: String?): List<ItemRecord> {
        val items = store.listItems(project)
        val deleted = store.listProjects().deletedIds()
        return if (deleted.isEmpty()) items else items.filterNot { it.project.lowercase() in deleted }
    }

    init {
        accessControl.setDeletedProjectsProvider(store::deletedProjectIds)
    }

    private val allowedStates = setOf("inbox", "backlog", "ready", "in_progress", "review", "blocked", "done", "dropped", "wontfix")
    private val allowedKinds = setOf("task", "bug", "feature", "spec", "project", "epic", "chore", "spike", "decision")

    private fun requireState(state: String) {
        if (state in allowedStates) return
        val hint = if (state.equals("triage", ignoreCase = true)) ". Approval is separate from the state; new reports are in inbox" else ""
        throw BacklogException("bad_enum", "invalid state: $state$hint")
    }

    fun setRoadmapSubPrefixResolver(resolver: suspend (project: String, slug: String) -> String?) {
        roadmapSubPrefixResolver = resolver
    }

    fun addListener(listener: BacklogEventListener) {
        listeners += listener
    }

    fun addProjectListener(listener: ProjectChangeListener) {
        projectListeners += listener
    }

    suspend fun listProjects(): List<ProjectDto> = store.listProjects().filter { it.deletedAt.isBlank() }

    suspend fun listDeletedProjects(): List<ProjectDto> =
        store.listProjects().filter { it.deletedAt.isNotBlank() }.sortedByDescending { it.deletedAt }

    /**
     * Hides the project and all that is in it from everybody. Nothing is erased: its items, chat, wiki pages and
     * roadmap come back with [restoreProject], and its id and item prefix stay taken.
     */
    suspend fun deleteProject(id: String, actorId: String): ProjectDto {
        val deleted = changing(id) {
            val existing = store.getProject(id) ?: throw BacklogException("not_found", "project $id not found")
            existing.copy(deletedAt = formatEpochMillisIso(nowMillis()), deletedBy = actorId).also { store.saveProject(it) }
        }
        accessControl.projectDeletionChanged(deleted.id)
        return deleted
    }

    suspend fun restoreProject(id: String): ProjectDto {
        val restored = projectWrites.withLock(id.trim().lowercase()) {
            val existing = store.getProject(id)?.takeIf { it.deletedAt.isNotBlank() }
                ?: throw BacklogException("not_found", "no deleted project $id")
            existing.copy(deletedAt = "", deletedBy = "").also { store.saveProject(it) }
        }
        accessControl.projectDeletionChanged(restored.id)
        notifyProjectChanged(restored)
        return restored
    }

    suspend fun getProjectIcon(projectId: String): Pair<ByteArray, String>? = store.getProjectIcon(projectId)

    suspend fun getProjectLogo(projectId: String): Pair<ByteArray, String>? = store.getProjectLogo(projectId)

    suspend fun createProject(
        name: String,
        key: String = "",
        repos: List<String> = emptyList(),
        shared: Boolean = false,
        icon: String = "",
        status: String = "active",
        customFields: Map<String, String> = emptyMap(),
        description: String = "",
        tags: List<String> = emptyList(),
        private: Boolean = false,
        actorId: String = "",
        roadmapEnabled: Boolean = true,
    ): ProjectDto {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) throw BacklogException("invalid", "project name is required")
        val id = cleanName.lowercase().replace(Regex("[^a-z0-9_-]"), "-").trim('-')
        if (id.isEmpty()) throw BacklogException("invalid", "invalid project id")
        store.getProject(id)?.let {
            throw BacklogException("invalid", if (it.deletedAt.isBlank()) "project $id already exists" else "a deleted project is called $id. Restore it, or pick another name")
        }
        val rawKey = key.trim().ifEmpty {
            id.filter { it.isLetterOrDigit() }.take(4).ifEmpty { "PRJ" }
        }
        val derivedKey = validateProjectPrefix(rawKey)
        if (store.listProjects().any { it.key.equals(derivedKey, ignoreCase = true) }) {
            throw BacklogException("invalid", "project prefix $derivedKey is already in use")
        }
        val cleanIcon = icon.trim()
        val lowerIcon = cleanIcon.lowercase()
        if (lowerIcon.startsWith("data:") || lowerIcon.startsWith("javascript:") ||
            lowerIcon.startsWith("vbscript:") || lowerIcon.contains("://") || cleanIcon.startsWith("/")
        ) {
            if (SecurityValidators.safeImageUrl(cleanIcon) == null) {
                throw BacklogException("invalid", "unsafe project icon url")
            }
        }
        val cleanStatus = sanitizeProjectStatus(status)
        val cleanCustom = sanitizeCustomFields(customFields)
        val cleanDescription = sanitizeProjectDescription(description)
        val cleanTags = sanitizeProjectTags(tags)
        // Every project reserves `#<projectid>` as its primary channel handle.
        val dto = ProjectDto(
            id = id,
            key = derivedKey,
            name = cleanName,
            repos = sanitizeRepos(repos),
            shared = shared,
            private = private,
            icon = cleanIcon,
            status = cleanStatus,
            customFields = cleanCustom,
            description = cleanDescription,
            tags = cleanTags,
            roadmapEnabled = roadmapEnabled,
        )
        val created = changing(id) {
            if (store.getProject(id) != null) throw BacklogException("invalid", "project $id already exists")
            // Record private visibility BEFORE saving the project or creating its channel so there is
            // never a window where a newly created private project is publicly readable.
            if (private) {
                accessControl.setProjectPrivate(id, true, actorId.ifBlank { "system" })
            }
            store.saveProject(dto)
            dto
        }
        notifyProjectChanged(created)
        return created
    }

    suspend fun updateProject(
        id: String,
        name: String? = null,
        repos: List<String>? = null,
        trackedBranches: List<String>? = null,
        trackedTags: List<String>? = null,
        prMergeCloses: Boolean? = null,
        private: Boolean? = null,
        icon: String? = null,
        status: String? = null,
        customFields: Map<String, String>? = null,
        description: String? = null,
        tags: List<String>? = null,
        roadmapEnabled: Boolean? = null,
        publicSite: Boolean? = null,
    ): ProjectDto {
        val updated = changing(id) {
            val existing = store.getProject(id)
                ?: throw BacklogException("not_found", "project $id not found")
            val nextName = name?.trim()?.also {
                if (it.isEmpty()) throw BacklogException("invalid", "project name cannot be blank")
            } ?: existing.name
            val nextRepos = if (repos != null) sanitizeRepos(repos, keep = existing.repos) else existing.repos
            val nextIcon = if (icon != null) {
                val cleanIcon = icon.trim()
                val lowerIcon = cleanIcon.lowercase()
                if (lowerIcon.startsWith("data:") || lowerIcon.startsWith("javascript:") ||
                    lowerIcon.startsWith("vbscript:") || lowerIcon.contains("://") || cleanIcon.startsWith("/")
                ) {
                    if (SecurityValidators.safeImageUrl(cleanIcon) == null) {
                        throw BacklogException("invalid", "unsafe project icon url")
                    }
                }
                cleanIcon
            } else {
                existing.icon
            }
            val nextStatus = if (status != null) sanitizeProjectStatus(status) else existing.status
            val nextCustom = if (customFields != null) {
                sanitizeCustomFields(customFields)
            } else {
                existing.customFields
            }
            val nextDescription = if (description != null) sanitizeProjectDescription(description) else existing.description
            val nextTags = if (tags != null) sanitizeProjectTags(tags) else existing.tags
            val next = existing.copy(
                name = nextName,
                repos = nextRepos,
                trackedBranches = trackedBranches?.let(::sanitizeBranches) ?: existing.trackedBranches,
                trackedTags = trackedTags?.let(::sanitizeTagPatterns) ?: existing.trackedTags,
                prMergeCloses = prMergeCloses ?: existing.prMergeCloses,
                private = private ?: existing.private,
                icon = nextIcon,
                status = nextStatus,
                customFields = nextCustom,
                description = nextDescription,
                tags = nextTags,
                roadmapEnabled = roadmapEnabled ?: existing.roadmapEnabled,
                // What was made private does not come back to the public site by itself.
                publicSite = (publicSite ?: existing.publicSite) && !(private ?: existing.private),
            )
            store.saveProject(next)
            next
        }
        notifyProjectChanged(updated)
        return updated
    }

    /** Returns true when [ref] (with or without leading `#`) matches a project's reserved `#<projectid>` handle. */
    suspend fun isReservedProjectHandle(ref: String): Boolean {
        val clean = ref.trim().removePrefix("#").lowercase()
        if (clean.isEmpty()) return false
        return store.listProjects().any { it.id.equals(clean, ignoreCase = true) }
    }

    private fun normalizeItem(item: ItemRecord): ItemRecord {
        val normCreated = normalizeTimestamp(item.createdAt)
        val normUpdated = normalizeTimestamp(item.updatedAt)
        var commentsChanged = false
        val normComments = item.comments.map { c ->
            val na = normalizeTimestamp(c.at)
            if (na != c.at) {
                commentsChanged = true
                c.copy(at = na)
            } else {
                c
            }
        }
        return if (normCreated != item.createdAt || normUpdated != item.updatedAt || commentsChanged) {
            item.copy(createdAt = normCreated, updatedAt = normUpdated, comments = normComments)
        } else {
            item
        }
    }

    private suspend fun resolveLinkedProject(
        rawRef: String,
        actorId: String,
        actorRole: String,
    ): String {
        val clean = rawRef.trim()
        if (clean.isEmpty()) {
            throw BacklogException("invalid", "linked_project is required for project items")
        }
        val allProjects = store.listProjects()
        if (allProjects.isEmpty()) {
            return SecurityValidators.safePathSegment(clean)
                ?: throw BacklogException("invalid", "invalid linked_project: $clean")
        }
        val match = store.getProject(clean) ?: allProjects.firstOrNull {
            it.id.equals(clean, ignoreCase = true) || it.key.equals(clean, ignoreCase = true)
        } ?: throw BacklogException("invalid", "linked_project '$clean' not found")
        val isPriv = accessControl.isProjectPrivate(match.id, match.private)
        if (!accessControl.canViewProject(actorId, actorRole, match.id, isPriv)) {
            throw BacklogException("invalid", "linked_project '$clean' not found")
        }
        return match.id
    }

    suspend fun listItemsWithTotal(
        project: String? = null,
        q: String? = null,
        state: String? = null,
        kind: String? = null,
        assignee: String? = null,
        limit: Int = 50,
        tag: String? = null,
        visible: (ItemRecord) -> Boolean = { true },
    ): Pair<List<ItemRecord>, Int> {
        // An empty list would read as "nothing waits".
        if (state?.trim().equals("triage", ignoreCase = true)) requireState("triage")
        val rawTokens = q?.trim().orEmpty().split(Regex("\\s+")).filter { it.isNotEmpty() }
        var sortBy = ""
        var roadmapSlug: String? = null
        val terms = mutableListOf<String>()
        for (tok in rawTokens) {
            if (tok.startsWith("sort:", ignoreCase = true)) {
                sortBy = tok.substring(5).lowercase()
            } else if (tok.startsWith("roadmap:", ignoreCase = true)) {
                roadmapSlug = tok.substring(8).lowercase().let { if (it == "none") "" else it }
            } else {
                terms += tok.lowercase()
            }
        }
        val cleanTag = tag?.trim()?.takeIf { it.isNotEmpty() }
        val candidates = storedItems(project)
            .asSequence()
            .filter(visible)
            .map(::normalizeItem)
            .filter { state.isNullOrBlank() || it.state.equals(state.trim(), ignoreCase = true) }
            .filter { kind.isNullOrBlank() || it.kind.equals(kind, ignoreCase = true) }
            .filter { assignee.isNullOrBlank() || assignee in it.assignees }
            .filter { roadmapSlug == null || it.roadmap.equals(roadmapSlug, ignoreCase = true) }
            .toList()
        val projectsById = if ((cleanTag != null || terms.isNotEmpty()) &&
            candidates.any { it.kind.equals("project", ignoreCase = true) && it.linkedProject.isNotBlank() }
        ) {
            listProjects().associateBy { it.id.lowercase() }
        } else {
            emptyMap()
        }
        val filtered = candidates.filter { item ->
            val linkedProj = if (item.kind.equals("project", ignoreCase = true) && item.linkedProject.isNotBlank()) {
                projectsById[item.linkedProject.lowercase()]
            } else {
                null
            }
            val effectiveTags = if (linkedProj != null && linkedProj.tags.isNotEmpty()) {
                item.tags + linkedProj.tags
            } else {
                item.tags
            }
            if (cleanTag != null && effectiveTags.none { it.equals(cleanTag, ignoreCase = true) }) {
                return@filter false
            }
            terms.all { term ->
                item.id.lowercase().contains(term) ||
                    item.aliases.any { a -> a.lowercase().contains(term) } ||
                    item.title.lowercase().contains(term) ||
                    item.bodyMd.lowercase().contains(term) ||
                    item.linkedProject.lowercase().contains(term) ||
                    effectiveTags.any { t -> t.lowercase().contains(term) } ||
                    (linkedProj != null && (
                        linkedProj.name.lowercase().contains(term) ||
                            linkedProj.description.lowercase().contains(term)
                        ))
            }
        }
        val sorted = when (sortBy) {
            "updated" -> filtered.sortedByDescending { it.updatedAt }
            "created" -> filtered.sortedByDescending { it.createdAt }
            else -> filtered
        }
        return sorted.take(limit.coerceIn(1, 5000)) to sorted.size
    }

    suspend fun listItems(
        project: String? = null,
        q: String? = null,
        state: String? = null,
        kind: String? = null,
        assignee: String? = null,
        limit: Int = 50,
        tag: String? = null,
    ): List<ItemRecord> = listItemsWithTotal(project, q, state, kind, assignee, limit, tag).first

    /** The backlog as [actorId] may see it. What answers a person or a robot reads and changes items through this. */
    fun seenBy(actorId: String, actorRole: String): BacklogView = BacklogView(this, accessControl, actorId, actorRole)

    /** Unapproved items as they are listed, which can be without their text. */
    suspend fun unapprovedItems(project: String? = null): List<ItemRecord> = storedItems(project).filterNot { it.approved }

    suspend fun getItem(project: String, id: String): ItemRecord =
        store.getItem(project, id)?.takeUnless { isDeleted(it.project) }?.let(::normalizeItem)
            ?: throw BacklogException("not_found", "item $project/$id not found")

    suspend fun createItem(
        project: String,
        title: String,
        actorId: String,
        kind: String = "task",
        state: String = "backlog",
        priority: String = "p2",
        assignees: List<String> = emptyList(),
        tags: List<String> = emptyList(),
        bodyMd: String = "",
        actorRole: String,
        roadmap: String = "",
        deadline: String = "",
        linkedProject: String = "",
    ): ItemRecord {
        val proj = store.getProject(project)?.takeIf { it.deletedAt.isBlank() }
        val projectKey = proj?.id ?: project.trim().lowercase()
        accessControl.require(actorId, actorRole, Permission.ITEMS_CREATE, project = projectKey)
        if (proj == null) throw BacklogException("not_found", "project $project not found")
        val cleanKind = kind.trim().lowercase()
        if (cleanKind !in allowedKinds) throw BacklogException("bad_enum", "invalid kind: $kind")
        requireState(state)
        if (!accessControl.can(actorId, actorRole, Permission.ITEMS_WRITE, project = proj.id)) {
            // Planning an item is changing it: who does it, when, and how soon is not for the sender to say.
            val planned = assignees.any { it.isNotBlank() } || roadmap.isNotBlank() || deadline.isNotBlank() ||
                priority.lowercase() != "p2" || cleanKind == "project"
            if (planned) accessControl.require(actorId, actorRole, Permission.ITEMS_WRITE, project = proj.id)
        }
        val cleanTitle = title.replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F\\u2028\\u2029]+"), " ").trim()
        if (cleanKind != "project" && cleanTitle.isEmpty()) throw BacklogException("invalid", "title is required")
        val cleanAssignees = assignees.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanKind == "project" && cleanAssignees.isNotEmpty()) {
            throw BacklogException("invalid", "Project items cannot be assigned")
        }
        val cleanLinkedProject = if (cleanKind == "project") {
            resolveLinkedProject(linkedProject, actorId, actorRole)
        } else {
            ""
        }
        val cleanDeadline = validateDeadline(deadline)

        val cleanRoadmap = roadmap.trim()
        val subPrefix = if (cleanRoadmap.isNotEmpty()) {
            roadmapSubPrefixResolver?.invoke(proj.id, cleanRoadmap)?.trim()?.uppercase().orEmpty()
        } else {
            ""
        }
        val prefix = if (subPrefix.isNotEmpty()) "${proj.key}-$subPrefix" else proj.key
        val now = formatEpochMillisIso(nowMillis())
        val preApproved = accessControl.can(actorId, actorRole, Permission.ITEMS_CREATE_APPROVED, project = proj.id)
        val draft = ItemRecord(
            id = prefix,
            project = proj.id,
            title = cleanTitle,
            kind = cleanKind,
            state = state,
            priority = priority.lowercase(),
            assignees = cleanAssignees,
            tags = tags.distinct(),
            roadmap = cleanRoadmap,
            deadline = cleanDeadline,
            completedAt = if (state == "done") now else "",
            stateChangedAt = now,
            phaseHistory = listOf("$now||$state|$actorId"),
            bodyMd = bodyMd,
            sha = "v1-$now",
            approved = preApproved,
            createdBy = actorId,
            createdAt = now,
            updatedAt = now,
            linkedProject = cleanLinkedProject,
        )
        val item = changing(proj.id) {
            draft.copy(id = "$prefix-${store.nextSeqForPrefix(proj.id, prefix)}").also { store.saveItem(it) }
        }
        val mentions = extractMentions(item.bodyMd)
        val displayTitle = item.title.ifBlank { item.linkedProject }
        notify("created", item, actorId, mentions, "${item.id}: $displayTitle", actorRole, item.assignees)
        return item
    }

    /**
     * Migrates an item's canonical ID to a new target prefix (either from a roadmap epic's `subPrefix`
     * or an owner/admin-only `explicitPrefix`), recording the previous canonical ID in `aliases` so
     * all historical links and API/MCP calls keep resolving seamlessly.
     */
    suspend fun migrateItemId(
        project: String,
        id: String,
        roadmap: String? = null,
        explicitPrefix: String? = null,
        actorId: String,
        actorRole: String,
    ): Pair<String, ItemRecord> {
        val proj = store.getProject(project) ?: throw BacklogException("not_found", "project $project not found")
        val cleanExplicit = explicitPrefix?.trim().orEmpty()
        val cleanRoadmap = roadmap?.trim()
        val targetPrefix = when {
            cleanExplicit.isNotEmpty() -> {
                accessControl.require(actorId, actorRole, Permission.ITEMS_PREFIX_WRITE, project = proj.id)
                validateMigrationPrefix(cleanExplicit)
            }
            cleanRoadmap != null -> {
                accessControl.require(actorId, actorRole, Permission.ITEMS_WRITE, project = proj.id)
                val sub = if (cleanRoadmap.isNotEmpty()) {
                    roadmapSubPrefixResolver?.invoke(proj.id, cleanRoadmap)?.trim()?.uppercase().orEmpty()
                } else {
                    ""
                }
                if (sub.isNotEmpty()) "${proj.key}-$sub" else proj.key
            }
            else -> throw BacklogException("invalid", "roadmap or prefix is required")
        }

        val (oldId, migrated, changed) = changing(proj.id) { migrateItemIdLocked(proj, id, targetPrefix, cleanRoadmap) }
        if (changed) {
            notify("updated", migrated, actorId, emptyList(), "$oldId -> ${migrated.id}: ${migrated.title}", actorRole)
        }
        return oldId to migrated
    }

    private suspend fun migrateItemIdLocked(
        proj: ProjectDto,
        id: String,
        targetPrefix: String,
        cleanRoadmap: String?,
    ): Triple<String, ItemRecord, Boolean> {
        val cur = getItem(proj.id, id)
        val alreadyMatches = Regex("^${Regex.escape(targetPrefix)}-\\d+$", RegexOption.IGNORE_CASE).matches(cur.id)
        if (alreadyMatches) {
            return Triple(cur.id, cur, false)
        }

        val newSeq = store.nextSeqForPrefix(proj.id, targetPrefix)
        val newId = "$targetPrefix-$newSeq"
        val now = formatEpochMillisIso(nowMillis())
        val nextAliases = (cur.aliases + cur.id)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(newId, ignoreCase = true) }
            .distinctBy { it.uppercase() }
        val nextRoadmap = if (!cleanRoadmap.isNullOrEmpty() && cur.roadmap.isBlank()) cleanRoadmap else cur.roadmap
        val updated = cur.copy(
            id = newId,
            aliases = nextAliases,
            roadmap = nextRoadmap,
            sha = "v-$now-${cur.comments.size}",
            updatedAt = now,
        )
        val migrated = store.migrateItem(proj.id, cur.id, updated)
        return Triple(cur.id, migrated, true)
    }

    suspend fun approveItem(
        project: String,
        id: String,
        actorId: String,
        actorRole: String,
        /** The [reviewVersion] the person read. Any other version is refused, so nothing unread is approved. */
        version: String? = null,
    ): ItemRecord {
        requireReviewer(actorId, actorRole, project)
        val (cur, next) = changing(project) {
            val cur = getItem(project, id)
            if (cur.approved) return@changing cur to cur
            if (version != null && version != reviewVersion(cur)) {
                throw BacklogException("stale", "${cur.id} changed after you opened it. Read it again.")
            }
            val next = moved(cur, state = cur.state, actorId = actorId, approved = true)
            store.saveItem(next)
            cur to next
        }
        if (next !== cur) notify("updated", next, actorId, actorRole = actorRole)
        return next
    }

    /** Puts an item on the public site, or takes it off. Nobody is told: nothing about the work changed. */
    suspend fun setItemPublic(project: String, id: String, isPublic: Boolean, actorId: String, actorRole: String): ItemRecord {
        accessControl.require(actorId, actorRole, Permission.ITEMS_PUBLISH, project = project)
        return changing(project) {
            val cur = getItem(project, id)
            if (cur.isPublic == isPublic) return@changing cur
            if (isPublic && !cur.approved) throw BacklogException("invalid", "${cur.id} waits for approval and can't be public")
            val now = formatEpochMillisIso(nowMillis())
            cur.copy(isPublic = isPublic, sha = "v-$now-${cur.comments.size}", updatedAt = now).also { store.saveItem(it) }
        }
    }

    /** What anybody may read, as it is listed, which can be without its text. */
    suspend fun publicItems(project: String): List<ItemRecord> = storedItems(project).filter { it.isPublic && it.approved }

    /** An unapproved item for the person who reviews it. */
    suspend fun itemForReview(project: String, id: String, actorId: String, actorRole: String): ItemRecord {
        requireReviewer(actorId, actorRole, project)
        return getItem(project, id)
    }

    /** Nobody approves what they may not read. */
    private suspend fun requireReviewer(actorId: String, actorRole: String, project: String) {
        accessControl.require(actorId, actorRole, Permission.ITEMS_APPROVE, project = project)
        accessControl.require(actorId, actorRole, Permission.ITEMS_READ_UNAPPROVED, project = project)
    }

    /** Turns down an unapproved item: it moves to `dropped` and stays unapproved. */
    suspend fun dismissItem(
        project: String,
        id: String,
        actorId: String,
        actorRole: String,
    ): ItemRecord {
        requireReviewer(actorId, actorRole, project)
        val (cur, next) = changing(project) {
            val cur = getItem(project, id)
            if (cur.state == "dropped" && !cur.approved) return@changing cur to cur
            if (cur.approved) throw BacklogException("invalid", "${cur.id} is already approved")
            val next = moved(cur, state = "dropped", actorId = actorId, approved = false)
            store.saveItem(next)
            cur to next
        }
        if (next !== cur) notify("updated", next, actorId, actorRole = actorRole)
        return next
    }

    /** [cur] in [state], with the move in its history. */
    private fun moved(cur: ItemRecord, state: String, actorId: String, approved: Boolean = cur.approved): ItemRecord {
        val now = formatEpochMillisIso(nowMillis())
        val moved = state != cur.state
        return cur.copy(
            approved = approved,
            state = state,
            completedAt = if (!moved) cur.completedAt else if (state == "done") now else "",
            stateChangedAt = if (moved) now else cur.stateChangedAt,
            phaseHistory = if (moved) (cur.phaseHistory + "$now|${cur.state}|$state|$actorId").takeLast(64) else cur.phaseHistory,
            sha = "v-$now-${cur.comments.size}",
            updatedAt = now,
        )
    }

    suspend fun updateItem(
        project: String,
        id: String,
        actorId: String,
        baseSha: String? = null,
        title: String? = null,
        state: String? = null,
        kind: String? = null,
        priority: String? = null,
        assignees: List<String>? = null,
        assignAdd: List<String>? = null,
        assignRemove: List<String>? = null,
        tags: List<String>? = null,
        tagsAdd: List<String>? = null,
        tagsRemove: List<String>? = null,
        enumTags: Map<String, String>? = null,
        roadmap: String? = null,
        deadline: String? = null,
        bodyMd: String? = null,
        actorRole: String,
        /** Puts the item right before or after this item, in the order of the items with the same state and priority. */
        rankBefore: String? = null,
        rankAfter: String? = null,
        linkedProject: String? = null,
    ): ItemRecord {
        accessControl.require(actorId, actorRole, Permission.ITEMS_WRITE, project = project)
        val (cur, next) = changing(project) {
            val cur = getItem(project, id)
            if (!baseSha.isNullOrBlank() && baseSha != cur.sha) {
                throw BacklogException("stale", "item changed since $baseSha (current: ${cur.sha})")
            }
            val cleanState = state?.trim()?.lowercase()
            if (cleanState != null) requireState(cleanState)
            val cleanKind = kind?.trim()?.lowercase()
            if (cleanKind != null && cleanKind !in allowedKinds) throw BacklogException("bad_enum", "invalid kind: $kind")
            val nextKind = cleanKind ?: cur.kind
            val nextDeadline = if (deadline != null) validateDeadline(deadline) else cur.deadline

            val nextAssignees = run {
                val base = (assignees ?: cur.assignees).toMutableList()
                if (!assignRemove.isNullOrEmpty()) base.removeAll(assignRemove.toSet())
                if (!assignAdd.isNullOrEmpty()) {
                    for (a in assignAdd) if (a.isNotBlank() && a !in base) base += a
                }
                base.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            }
            if (nextKind == "project" && nextAssignees.isNotEmpty()) {
                throw BacklogException("invalid", "Project items cannot be assigned")
            }
            val nextLinkedProject = if (nextKind == "project") {
                resolveLinkedProject(linkedProject ?: cur.linkedProject, actorId, actorRole)
            } else {
                ""
            }
            val nextTags = run {
                val base = (tags ?: cur.tags).toMutableList()
                if (!tagsRemove.isNullOrEmpty()) base.removeAll(tagsRemove.toSet())
                if (!tagsAdd.isNullOrEmpty()) {
                    for (t in tagsAdd) if (t.isNotBlank() && t !in base) base += t
                }
                base.distinct()
            }
            val nextEnumTags = if (enumTags != null) {
                cur.enumTags.toMutableMap().apply {
                    for ((k, v) in enumTags) {
                        if (v.isBlank()) remove(k) else put(k, v)
                    }
                }
            } else {
                cur.enumTags
            }

            val now = formatEpochMillisIso(nowMillis())
            val nextTitle = if (title != null) {
                val cleaned = title
                    .replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F\\u2028\\u2029]+"), " ")
                    .trim()
                if (nextKind == "project") cleaned else cleaned.ifEmpty { cur.title }
            } else {
                cur.title
            }
            if (nextKind != "project" && nextTitle.isBlank()) {
                throw BacklogException("invalid", "title is required")
            }
            val nextState = cleanState ?: cur.state
            val stateChanged = nextState != cur.state
            val nextCompletedAt = when {
                stateChanged && nextState == "done" -> now
                stateChanged && cur.state == "done" && nextState != "done" -> ""
                else -> cur.completedAt
            }
            val nextStateChangedAt = if (stateChanged) now else cur.stateChangedAt
            val nextPhaseHistory = if (stateChanged) {
                (cur.phaseHistory + "$now|${cur.state}|$nextState|$actorId").takeLast(64)
            } else {
                cur.phaseHistory
            }
            val nextPriority = priority?.lowercase() ?: cur.priority
            val next = cur.copy(
                title = nextTitle,
                state = nextState,
                kind = nextKind,
                priority = nextPriority,
                rank = placeBeside(cur, nextState, nextPriority, rankBefore, rankAfter) ?: cur.rank,
                assignees = nextAssignees,
                tags = nextTags,
                enumTags = nextEnumTags,
                roadmap = roadmap?.trim() ?: cur.roadmap,
                deadline = nextDeadline,
                completedAt = nextCompletedAt,
                stateChangedAt = nextStateChangedAt,
                phaseHistory = nextPhaseHistory,
                bodyMd = bodyMd ?: cur.bodyMd,
                sha = "v-${now}-${cur.comments.size}",
                updatedAt = now,
                linkedProject = nextLinkedProject,
                boardDescription = if (bodyMd != null) "" else cur.boardDescription,
            )
            store.saveItem(next)
            cur to next
        }
        val newMentions = if (bodyMd != null && bodyMd != cur.bodyMd) {
            val prev = extractMentions(cur.bodyMd).toSet()
            extractMentions(next.bodyMd).filterNot { it in prev }
        } else {
            emptyList()
        }
        val assigned = next.assignees.filterNot { it in cur.assignees }
        val displayTitle = next.title.ifBlank { next.linkedProject }
        notify("updated", next, actorId, newMentions, "${next.id}: $displayTitle", actorRole, assigned)
        return next
    }

    /**
     * The rank that puts [moved] right before item [before], or right after item [after], among the items in [state] with
     * [priority]. Other items get a new rank only when two of them share one. Null when neither is given.
     */
    private suspend fun placeBeside(moved: ItemRecord, state: String, priority: String, before: String?, after: String?): String? {
        val anchor = (before?.trim().orEmpty().ifEmpty { after?.trim().orEmpty() }).ifEmpty { return null }
        val others = store.listItems(moved.project)
            .filter { it.id != moved.id && (it.id.equals(anchor, ignoreCase = true) || it.state == state && it.priority.equals(priority, ignoreCase = true)) }
            .sortedWith(compareBy<ItemRecord> { it.orderKey }.thenBy { it.id })
        val at = others.indexOfFirst { it.id.equals(anchor, ignoreCase = true) }
        if (at < 0) throw BacklogException("not_found", "item ${moved.project}/$anchor not found")
        val index = if (before.isNullOrBlank()) at + 1 else at
        val above = others.getOrNull(index - 1)?.orderKey
        val twins = others.drop(index).takeWhile { it.orderKey == above }
        val below = others.getOrNull(index + twins.size)?.orderKey
        val rank = TaskOrder.between(above, below)
        var last = rank
        for (twin in twins) {
            last = TaskOrder.between(last, below)
            store.saveItem(twin.copy(rank = last, sha = "v-${formatEpochMillisIso(nowMillis())}-${twin.comments.size}"))
        }
        return rank
    }

    suspend fun deleteItem(
        project: String,
        id: String,
        actorId: String,
        actorRole: String,
    ): ItemRecord {
        accessControl.require(actorId, actorRole, Permission.ITEMS_DELETE, project = project)
        val cur = changing(project) {
            getItem(project, id).also {
                if (!store.deleteItem(it.project, it.id)) throw BacklogException("not_found", "item ${it.id} not found")
            }
        }
        notify("deleted", cur, actorId, emptyList(), "deleted ${cur.id}: ${cur.title}", actorRole)
        return cur
    }

    suspend fun addComment(
        project: String,
        id: String,
        actorId: String,
        textMd: String,
        actorRole: String,
    ): ItemRecord {
        accessControl.require(actorId, actorRole, Permission.ITEMS_WRITE, project = project)
        val clean = textMd.trim()
        if (clean.isEmpty()) throw BacklogException("invalid", "comment text is required")
        val now = formatEpochMillisIso(nowMillis())
        val next = changing(project) {
            val cur = getItem(project, id)
            val c = ItemComment(id = "c${ItemFileParts.nextNumber(cur)}", author = actorId, textMd = clean, at = now)
            cur.copy(
                comments = cur.comments + c,
                sha = "v-${now}-${cur.comments.size + 1}",
                updatedAt = now,
            ).also { store.saveItem(it) }
        }
        val mentions = extractMentions(clean)
        notify("commented", next, actorId, mentions, "${next.id}: $clean", actorRole)
        return next
    }

    suspend fun toggleReaction(project: String, id: String, actorId: String, part: String, emoji: String, on: Boolean): ItemRecord = changing(project) {
        val cur = getItem(project, id)
        val partKey = part.ifBlank { "body" }
        val emojiKey = emoji.trim()
        if (emojiKey.isEmpty()) throw BacklogException("invalid", "emoji is required")
        val outer = cur.reactions.mapValues { (_, m) -> m.mapValues { it.value.toMutableList() }.toMutableMap() }.toMutableMap()
        val inner = outer.getOrPut(partKey) { mutableMapOf() }
        val users = inner.getOrPut(emojiKey) { mutableListOf() }
        if (on) {
            if (actorId !in users) users.add(actorId)
        } else {
            users.remove(actorId)
            if (users.isEmpty()) inner.remove(emojiKey)
        }
        val next = cur.copy(reactions = outer)
        store.saveItem(next)
        next
    }

    suspend fun addLink(project: String, id: String, link: ItemLink): ItemRecord = changing(project) { addLinkLocked(project, id, link) }

    private suspend fun addLinkLocked(project: String, id: String, link: ItemLink): ItemRecord {
        val cur = getItem(project, id)
        if (link.url.isBlank() && link.id.isBlank()) throw BacklogException("invalid", "link url or id required")
        val validatedLink = if (link.url.isNotBlank()) {
            val safe = SecurityValidators.safeUrl(link.url, allowRelative = false)
                ?: throw BacklogException("invalid", "unsafe link url")
            link.copy(url = safe)
        } else {
            link
        }
        val existingIdx = if (validatedLink.url.isNotBlank()) {
            cur.links.indexOfFirst { it.url.isNotBlank() && it.url == validatedLink.url }
        } else {
            -1
        }
        if (existingIdx >= 0) {
            val prev = cur.links[existingIdx]
            val merged = prev.copy(
                type = validatedLink.type.ifBlank { prev.type },
                id = validatedLink.id.ifBlank { prev.id },
                label = validatedLink.label.ifBlank { prev.label },
                status = validatedLink.status.ifBlank { prev.status },
            )
            if (merged == prev) return cur
            val updatedLinks = cur.links.toMutableList().apply { this[existingIdx] = merged }
            val next = cur.copy(links = updatedLinks, updatedAt = formatEpochMillisIso(nowMillis()))
            store.saveItem(next)
            return next
        }
        val next = cur.copy(links = cur.links + validatedLink, updatedAt = formatEpochMillisIso(nowMillis()))
        store.saveItem(next)
        return next
    }

    /**
     * Moves an approved item to [to] when it is in one of the states [from], for an event outside dittoSPACE that the caller
     * trusts. [by] is not a member. Returns null when nothing moved.
     */
    suspend fun advanceItem(project: String, id: String, from: Set<String>, to: String, by: String): ItemRecord? {
        requireState(to)
        val next = changing(project) {
            val cur = getItem(project, id)
            if (!cur.approved || cur.state == to || cur.state !in from) return@changing null
            moved(cur, to, by).also { store.saveItem(it) }
        } ?: return null
        notify("updated", next, by, actorRole = "")
        return next
    }

    suspend fun removeLink(project: String, id: String, url: String): ItemRecord = changing(project) {
        val cur = getItem(project, id)
        val next = cur.copy(links = cur.links.filterNot { it.url == url }, updatedAt = formatEpochMillisIso(nowMillis()))
        store.saveItem(next)
        next
    }

    suspend fun findItemById(id: String): ItemRecord? =
        store.findItem(id)?.takeUnless { isDeleted(it.project) }?.let(::normalizeItem)

    private suspend fun notifyProjectChanged(project: ProjectDto) {
        for (l in projectListeners) {
            notifySafely("project listener") { l.onProjectChanged(project) }
        }
    }

    private suspend fun notify(
        event: String,
        item: ItemRecord,
        actorId: String,
        mentions: List<String> = emptyList(),
        preview: String = "${item.id}: ${item.title}",
        actorRole: String,
        assigned: List<String> = emptyList(),
    ) {
        // The change is saved: a listener that fails must not make the author do it again.
        for (l in listeners) {
            notifySafely("item listener") { l.onItemChanged(event, item, actorId, mentions, preview, actorRole, assigned) }
        }
    }

    companion object {
        /** Identifies everything a robot would get for [item], as `task_get` sends it. `sha` is not content. */
        fun reviewVersion(item: ItemRecord): String =
            Rs256Verifier.sha256(CoreJson.encodeToString(item.copy(sha = "")).encodeToByteArray())
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

        private val MENTION_ID_RE = Regex("^[a-z0-9][a-z0-9-]*$")
        private val PROJECT_PREFIX_RE = Regex("^[A-Z][A-Z0-9]{1,11}$")
        private val MIGRATION_PREFIX_RE = Regex("^[A-Z][A-Z0-9]{1,11}(-[A-Z][A-Z0-9]{1,7})?$")

        /**
         * Validates and normalizes a project item-ID prefix:
         * - 2..12 uppercase alphanumeric characters starting with a letter (no spaces, hyphens, or symbols)
         */
        fun validateProjectPrefix(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) throw BacklogException("invalid", "project prefix is required")
            if (trimmed.any { it.isWhitespace() || it == '-' || it == '_' }) {
                throw BacklogException("invalid", "project prefix must be a single alphanumeric word without hyphens or spaces: $trimmed")
            }
            val upper = trimmed.uppercase()
            if (upper.length !in 2..12 || !PROJECT_PREFIX_RE.matches(upper)) {
                throw BacklogException("invalid", "project prefix must be 2 to 12 uppercase alphanumeric characters starting with a letter: $upper")
            }
            return upper
        }

        /** Validates an owner/admin direct migration prefix (`PROJ` or `PROJ-SUB`). */
        fun validateMigrationPrefix(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) throw BacklogException("invalid", "prefix is required")
            val upper = trimmed.uppercase()
            if (!MIGRATION_PREFIX_RE.matches(upper)) {
                throw BacklogException("invalid", "invalid migration prefix: $trimmed")
            }
            return upper
        }

        /** Validates optional ISO calendar date (`YYYY-MM-DD`); blank returns `""`. */
        fun validateDeadline(raw: String): String {
            val clean = raw.trim()
            if (clean.isEmpty()) return ""
            if (parseIsoDateDays(clean) == null) {
                throw BacklogException("invalid", "deadline must be a valid YYYY-MM-DD date")
            }
            return clean
        }

        private val REPO_RE = Regex("^[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9._-]+$")

        /** GitHub repositories as `owner/repo`, also when given as an address. Ones in [keep] stay as they are. */
        fun sanitizeRepos(raw: List<String>, keep: List<String> = emptyList()): List<String> =
            raw.map { it.trim() }.filter { it.isNotEmpty() }.map { given ->
                if (given in keep) return@map given
                val name = given.replace(Regex("^(https?://)?(www\\.)?github\\.com/", RegexOption.IGNORE_CASE), "")
                    .trimEnd('/').removeSuffix(".git")
                if (!REPO_RE.matches(name)) throw BacklogException("invalid", "\"${given.take(80)}\" is not a GitHub repository. Write it as owner/repo")
                name
            }.distinctBy { it.lowercase() }

        /** Not allowed in a branch name (git check-ref-format): blanks, control characters and `~^:?*[\\`. */
        private val BRANCH_RE = Regex("^[^\\s\\u0000-\\u001F\\u007F~^:?*\\[\\\\]{1,200}$")

        private fun isRefName(name: String): Boolean = BRANCH_RE.matches(name) && ".." !in name && name.first() !in "-/"

        fun sanitizeBranches(raw: List<String>): List<String> =
            raw.map { it.trim().removePrefix("refs/heads/") }.filter { it.isNotEmpty() }.onEach { name ->
                if (!isRefName(name)) throw BacklogException("invalid", "\"${name.take(80)}\" is not a branch name. Write one whole name, such as main")
            }.distinct().also { if (it.size > 50) throw BacklogException("invalid", "at most 50 tracked branches") }

        /** Names of tags, in which `*` stands for any text. Only `*` is refused: GitHub doesn't say whether a build ran on a tag or a branch. */
        fun sanitizeTagPatterns(raw: List<String>): List<String> =
            raw.map { it.trim().removePrefix("refs/tags/") }.filter { it.isNotEmpty() }.onEach { name ->
                if (name.all { it == '*' } || !isRefName(name.replace('*', 'x'))) {
                    throw BacklogException("invalid", "\"${name.take(80)}\" is not a tag. Write how your release tags start, such as v*")
                }
            }.distinct().also { if (it.size > 50) throw BacklogException("invalid", "at most 50 release tags") }

        /**
         * Canonical project status presets. Custom values (e.g. "Idea", "Parked", "Retired")
         * are also allowed because projects live in human-editable YAML/Markdown source.
         */
        val PROJECT_STATUS_PRESETS: List<String> = listOf(
            "planning", "active", "paused", "done", "archived", "cancelled",
        )

        fun sanitizeProjectStatus(raw: String): String {
            val clean = raw.replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F\\u2028\\u2029]+"), " ")
                .trim()
                .take(40)
            if (clean.isEmpty()) return "active"
            val lower = clean.lowercase()
            return if (lower in PROJECT_STATUS_PRESETS) lower else clean
        }

        private val CUSTOM_FIELD_MD_LINK_RE = Regex("^\\[([^\\]]+)\\]\\(([^)\\s]+)\\)$")
        private val DANGEROUS_SCHEME_RE = Regex("(?i)(?:javascript|data|vbscript)\\s*:")

        /**
         * Validates optional per-project custom properties / links (e.g. `Azure DevOps` -> `https://...`
         * or `[Board](https://...)`). Rejects dangerous URL schemes (`javascript:`, `data:`, `vbscript:`)
         * and control chars.
         */
        fun sanitizeCustomFields(raw: Map<String, String>): Map<String, String> {
            val out = linkedMapOf<String, String>()
            for ((k, v) in raw) {
                if (out.size >= 24) break
                val cleanKey = k.replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F\\u2028\\u2029:]+"), " ")
                    .trim()
                    .take(48)
                val cleanVal = v.replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F\\u2028\\u2029]+"), " ")
                    .trim()
                    .take(512)
                if (cleanKey.isEmpty() || cleanVal.isEmpty()) continue
                if (DANGEROUS_SCHEME_RE.containsMatchIn(cleanVal)) {
                    throw BacklogException("invalid", "unsafe url in project property '$cleanKey'")
                }
                val mdMatch = CUSTOM_FIELD_MD_LINK_RE.matchEntire(cleanVal)
                if (mdMatch != null) {
                    val rawHref = mdMatch.groupValues[2].trim()
                    val candidate = if (rawHref.startsWith("www.", ignoreCase = true)) "https://$rawHref" else rawHref
                    if (SecurityValidators.safeUrl(candidate, allowRelative = false) == null) {
                        throw BacklogException("invalid", "unsafe url in project property '$cleanKey'")
                    }
                } else if ("://" in cleanVal && SecurityValidators.safeUrl(cleanVal, allowRelative = false) == null) {
                    throw BacklogException("invalid", "unsafe url in project property '$cleanKey'")
                }
                out[cleanKey] = cleanVal
            }
            return out
        }

        /** Sanitizes optional project description text. */
        fun sanitizeProjectDescription(raw: String): String =
            raw.replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F\\u2028\\u2029]+"), " ")
                .trim()
                .take(2000)

        const val LOGO_BYTES = 1024 * 1024
        private val LOGO_PATH = Regex("config/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*(?:\\.[A-Za-z0-9_-]+)*\\.(?:png|webp|svg)")

        /** [raw] when it names a picture under `config/`, else nothing: whatever it names can be read by anybody. */
        fun logoPath(raw: String): String = raw.trim().takeIf(LOGO_PATH::matches).orEmpty()

        /**
         * Normalizes project-level tags: trims each tag, strips control chars, drops blanks,
         * and deduplicates case-insensitively while preserving clean trimmed casing.
         */
        fun sanitizeProjectTags(raw: List<String>): List<String> =
            raw.asSequence()
                .map { it.replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F\\u2028\\u2029]+"), " ").trim().take(64) }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase() }
                .take(32)
                .toList()

        private val PREVIEW_IMG_RE = Regex("!\\[([^\\]]*)\\]\\([^)]*\\)")
        private val PREVIEW_LINK_RE = Regex("\\[([^\\]]+)\\]\\([^)]*\\)")
        private val PREVIEW_FENCE_RE = Regex("```[^\\n]*")
        private val PREVIEW_HEADING_RE = Regex("^\\s{0,3}#{1,6}\\s+", RegexOption.MULTILINE)
        private val PREVIEW_QUOTE_RE = Regex("^\\s{0,3}>\\s?", RegexOption.MULTILINE)
        private val PREVIEW_BULLET_RE = Regex("^\\s*[-*+]\\s+", RegexOption.MULTILINE)
        private val PREVIEW_NUM_RE = Regex("^\\s*\\d+\\.\\s+", RegexOption.MULTILINE)
        private val PREVIEW_BOLD_STAR_RE = Regex("\\*\\*([^*]+)\\*\\*")
        private val PREVIEW_BOLD_UNDER_RE = Regex("__([^_]+)__")
        private val PREVIEW_STRIKE_RE = Regex("~~([^~]+)~~")
        private val PREVIEW_CODE_RE = Regex("`([^`]+)`")
        private val PREVIEW_WS_RE = Regex("\\s+")

        /**
         * Produces a short trimmed plain-text preview (up to [maxChars] characters) from an item's Markdown
         * body so `kind == "project"` board cards can display an optional custom description without N+1 fetches.
         */
        fun projectItemDescriptionPreview(bodyMd: String, maxChars: Int = 280): String {
            if (bodyMd.isBlank() || maxChars <= 0) return ""
            var text = bodyMd.replace("\r\n", "\n").replace('\r', '\n')
            val logIdx = text.indexOf("\n## Log\n")
            if (logIdx >= 0) text = text.substring(0, logIdx)
            text = PREVIEW_IMG_RE.replace(text, "$1")
            text = PREVIEW_LINK_RE.replace(text, "$1")
            text = PREVIEW_FENCE_RE.replace(text, "")
            text = PREVIEW_HEADING_RE.replace(text, "")
            text = PREVIEW_QUOTE_RE.replace(text, "")
            text = PREVIEW_BULLET_RE.replace(text, "")
            text = PREVIEW_NUM_RE.replace(text, "")
            text = PREVIEW_BOLD_STAR_RE.replace(text, "$1")
            text = PREVIEW_BOLD_UNDER_RE.replace(text, "$1")
            text = PREVIEW_STRIKE_RE.replace(text, "$1")
            text = PREVIEW_CODE_RE.replace(text, "$1")
            text = PREVIEW_WS_RE.replace(text, " ").trim()
            if (text.length <= maxChars) return text
            if (maxChars == 1) return "…"
            return text.substring(0, maxChars - 1).trimEnd() + "…"
        }

        /** Reserved channel handle for a project (`#<projectid>`). */
        fun reservedChannelHandle(projectId: String): String = "#${projectId.trim().lowercase()}"

        fun extractMentions(text: String): List<String> =
            ChatMentions.parse(text) { raw ->
                val lc = raw.lowercase()
                if (MENTION_ID_RE.matches(lc)) lc else null
            }
    }
}
