package space.ditto.server.core.backlog

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import space.ditto.core.ChatMentions
import space.ditto.core.ProjectDto
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.normalizeTimestamp

@Serializable
data class ItemComment(
    val id: String,
    val author: String,
    @SerialName("text_md") val textMd: String,
    val at: String,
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
    @SerialName("body_md") val bodyMd: String = "",
    val comments: List<ItemComment> = emptyList(),
    val links: List<ItemLink> = emptyList(),
    val reactions: Map<String, Map<String, List<String>>> = emptyMap(),
    val sha: String = "v1",
    val approved: Boolean = true,
    @SerialName("created_by") val createdBy: String = "",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
)

class BacklogException(val code: String, override val message: String) : RuntimeException(message)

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
    )
}

interface BacklogStore {
    suspend fun listProjects(): List<ProjectDto>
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
}

class InMemoryBacklogStore : BacklogStore {
    private val projects = linkedMapOf<String, ProjectDto>()
    private val items = linkedMapOf<Pair<String, String>, ItemRecord>()
    private val counters = mutableMapOf<String, Int>()

    override suspend fun listProjects(): List<ProjectDto> = projects.values.toList()
    override suspend fun getProject(id: String): ProjectDto? = projects[id]
    override suspend fun saveProject(project: ProjectDto) {
        projects[project.id] = project
    }

    override suspend fun listItems(project: String?): List<ItemRecord> =
        if (project.isNullOrBlank()) items.values.toList()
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

    override suspend fun nextSeq(projectId: String): Int {
        val next = (counters[projectId] ?: 0) + 1
        counters[projectId] = next
        return next
    }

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
    private val listeners: MutableList<BacklogEventListener> = mutableListOf(),
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl = AccessControl(),
    private var roadmapSubPrefixResolver: (suspend (project: String, slug: String) -> String?)? = null,
) {
    private val allowedStates = setOf("triage", "backlog", "ready", "in_progress", "review", "blocked", "done", "wontfix")
    private val allowedKinds = setOf("task", "bug", "feature", "spec", "epic", "chore", "spike", "decision")

    fun setRoadmapSubPrefixResolver(resolver: suspend (project: String, slug: String) -> String?) {
        roadmapSubPrefixResolver = resolver
    }

    fun addListener(listener: BacklogEventListener) {
        listeners += listener
    }

    suspend fun listProjects(): List<ProjectDto> = store.listProjects()

    suspend fun getProjectIcon(projectId: String): Pair<ByteArray, String>? = store.getProjectIcon(projectId)

    suspend fun createProject(
        name: String,
        key: String = "",
        repos: List<String> = emptyList(),
        shared: Boolean = false,
        icon: String = "",
    ): ProjectDto {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) throw BacklogException("invalid", "project name is required")
        val id = cleanName.lowercase().replace(Regex("[^a-z0-9_-]"), "-").trim('-')
        if (id.isEmpty()) throw BacklogException("invalid", "invalid project id")
        if (store.getProject(id) != null) throw BacklogException("invalid", "project $id already exists")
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
        // Every project reserves `#<projectid>` as its primary channel handle.
        val dto = ProjectDto(id = id, key = derivedKey, name = cleanName, repos = repos, shared = shared, icon = cleanIcon)
        store.saveProject(dto)
        return dto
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

    suspend fun listItemsWithTotal(
        project: String? = null,
        q: String? = null,
        state: String? = null,
        kind: String? = null,
        assignee: String? = null,
        limit: Int = 50,
    ): Pair<List<ItemRecord>, Int> {
        val rawTokens = q?.trim().orEmpty().split(Regex("\\s+")).filter { it.isNotEmpty() }
        var sortBy = ""
        val terms = mutableListOf<String>()
        for (tok in rawTokens) {
            if (tok.startsWith("sort:", ignoreCase = true)) {
                sortBy = tok.substring(5).lowercase()
            } else {
                terms += tok.lowercase()
            }
        }
        val filtered = store.listItems(project)
            .asSequence()
            .map(::normalizeItem)
            .filter { state.isNullOrBlank() || it.state.equals(state, ignoreCase = true) }
            .filter { kind.isNullOrBlank() || it.kind.equals(kind, ignoreCase = true) }
            .filter { assignee.isNullOrBlank() || assignee in it.assignees }
            .filter { item ->
                terms.all { term ->
                    item.id.lowercase().contains(term) ||
                        item.aliases.any { a -> a.lowercase().contains(term) } ||
                        item.title.lowercase().contains(term) ||
                        item.bodyMd.lowercase().contains(term) ||
                        item.tags.any { t -> t.lowercase().contains(term) }
                }
            }
            .toList()
        val sorted = when (sortBy) {
            "updated" -> filtered.sortedByDescending { it.updatedAt }
            "created" -> filtered.sortedByDescending { it.createdAt }
            else -> filtered
        }
        return sorted.take(limit.coerceIn(1, 200)) to sorted.size
    }

    suspend fun listItems(
        project: String? = null,
        q: String? = null,
        state: String? = null,
        kind: String? = null,
        assignee: String? = null,
        limit: Int = 50,
    ): List<ItemRecord> = listItemsWithTotal(project, q, state, kind, assignee, limit).first

    suspend fun getItem(project: String, id: String): ItemRecord =
        store.getItem(project, id)?.let(::normalizeItem)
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
        actorRole: String = "owner",
        roadmap: String = "",
    ): ItemRecord {
        val proj = store.getProject(project)
        val projectKey = proj?.id ?: project.trim().lowercase()
        accessControl.require(actorId, actorRole, Permission.ITEMS_CREATE, project = projectKey)
        if (proj == null) throw BacklogException("not_found", "project $project not found")
        val cleanTitle = title.replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F\\u2028\\u2029]+"), " ").trim()
        if (cleanTitle.isEmpty()) throw BacklogException("invalid", "title is required")
        if (state !in allowedStates) throw BacklogException("bad_enum", "invalid state: $state")
        if (kind !in allowedKinds) throw BacklogException("bad_enum", "invalid kind: $kind")

        val cleanRoadmap = roadmap.trim()
        val subPrefix = if (cleanRoadmap.isNotEmpty() && !cleanRoadmap.startsWith("ditto/", ignoreCase = true)) {
            roadmapSubPrefixResolver?.invoke(proj.id, cleanRoadmap)?.trim()?.uppercase().orEmpty()
        } else {
            ""
        }
        val prefix = if (subPrefix.isNotEmpty()) "${proj.key}-$subPrefix" else proj.key
        val seq = store.nextSeqForPrefix(proj.id, prefix)
        val id = "$prefix-$seq"
        val now = formatEpochMillisIso(nowMillis())
        val preApproved = accessControl.can(actorId, actorRole, Permission.ITEMS_CREATE_APPROVED, project = proj.id)
        val item = ItemRecord(
            id = id,
            project = proj.id,
            title = cleanTitle,
            kind = kind,
            state = state,
            priority = priority.lowercase(),
            assignees = assignees.distinct(),
            tags = tags.distinct(),
            roadmap = cleanRoadmap,
            bodyMd = bodyMd,
            sha = "v1-$now",
            approved = preApproved,
            createdBy = actorId,
            createdAt = now,
            updatedAt = now,
        )
        store.saveItem(item)
        val mentions = extractMentions(item.bodyMd)
        notify("created", item, actorId, mentions, "${item.id}: ${item.title}", actorRole)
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
        actorRole: String = "owner",
    ): Pair<String, ItemRecord> {
        val proj = store.getProject(project) ?: throw BacklogException("not_found", "project $project not found")
        val cleanExplicit = explicitPrefix?.trim().orEmpty()
        val cleanRoadmap = roadmap?.trim()
        val targetPrefix = when {
            cleanExplicit.isNotEmpty() -> {
                accessControl.require(actorId, actorRole, Permission.ADMIN, project = proj.id)
                validateMigrationPrefix(cleanExplicit)
            }
            cleanRoadmap != null -> {
                accessControl.require(actorId, actorRole, Permission.ITEMS_WRITE, project = proj.id)
                val sub = if (cleanRoadmap.isNotEmpty() && !cleanRoadmap.startsWith("ditto/", ignoreCase = true)) {
                    roadmapSubPrefixResolver?.invoke(proj.id, cleanRoadmap)?.trim()?.uppercase().orEmpty()
                } else {
                    ""
                }
                if (sub.isNotEmpty()) "${proj.key}-$sub" else proj.key
            }
            else -> throw BacklogException("invalid", "roadmap or prefix is required")
        }

        val cur = getItem(proj.id, id)
        val alreadyMatches = Regex("^${Regex.escape(targetPrefix)}-\\d+$", RegexOption.IGNORE_CASE).matches(cur.id)
        if (alreadyMatches) {
            return cur.id to cur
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
        notify("updated", migrated, actorId, emptyList(), "${cur.id} -> ${migrated.id}: ${migrated.title}", actorRole)
        return cur.id to migrated
    }

    suspend fun approveItem(
        project: String,
        id: String,
        actorId: String,
        actorRole: String = "owner",
    ): ItemRecord {
        accessControl.require(actorId, actorRole, Permission.ITEMS_APPROVE, project = project)
        val cur = getItem(project, id)
        if (cur.approved) return cur
        val now = formatEpochMillisIso(nowMillis())
        val next = cur.copy(
            approved = true,
            sha = "v-$now-${cur.comments.size}",
            updatedAt = now,
        )
        store.saveItem(next)
        return next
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
        bodyMd: String? = null,
        actorRole: String = "owner",
    ): ItemRecord {
        accessControl.require(actorId, actorRole, Permission.ITEMS_WRITE, project = project)
        val cur = getItem(project, id)
        if (!baseSha.isNullOrBlank() && baseSha != cur.sha) {
            throw BacklogException("stale", "item changed since $baseSha (current: ${cur.sha})")
        }
        if (state != null && state !in allowedStates) throw BacklogException("bad_enum", "invalid state: $state")
        if (kind != null && kind !in allowedKinds) throw BacklogException("bad_enum", "invalid kind: $kind")

        val nextAssignees = run {
            val base = (assignees ?: cur.assignees).toMutableList()
            if (!assignRemove.isNullOrEmpty()) base.removeAll(assignRemove.toSet())
            if (!assignAdd.isNullOrEmpty()) {
                for (a in assignAdd) if (a.isNotBlank() && a !in base) base += a
            }
            base.distinct()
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
        val nextTitle = title
            ?.replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F\\u2028\\u2029]+"), " ")
            ?.trim()
            ?.ifEmpty { cur.title }
            ?: cur.title
        val next = cur.copy(
            title = nextTitle,
            state = state ?: cur.state,
            kind = kind ?: cur.kind,
            priority = priority?.lowercase() ?: cur.priority,
            assignees = nextAssignees,
            tags = nextTags,
            enumTags = nextEnumTags,
            roadmap = roadmap?.trim() ?: cur.roadmap,
            bodyMd = bodyMd ?: cur.bodyMd,
            sha = "v-${now}-${cur.comments.size}",
            updatedAt = now,
        )
        store.saveItem(next)
        val newMentions = if (bodyMd != null && bodyMd != cur.bodyMd) {
            val prev = extractMentions(cur.bodyMd).toSet()
            extractMentions(next.bodyMd).filterNot { it in prev }
        } else {
            emptyList()
        }
        notify("updated", next, actorId, newMentions, "${next.id}: ${next.title}", actorRole)
        return next
    }

    suspend fun addComment(
        project: String,
        id: String,
        actorId: String,
        textMd: String,
        actorRole: String = "owner",
    ): ItemRecord {
        accessControl.require(actorId, actorRole, Permission.ITEMS_WRITE, project = project)
        val cur = getItem(project, id)
        val clean = textMd.trim()
        if (clean.isEmpty()) throw BacklogException("invalid", "comment text is required")
        val now = formatEpochMillisIso(nowMillis())
        val c = ItemComment(id = "c-${cur.comments.size + 1}", author = actorId, textMd = clean, at = now)
        val next = cur.copy(
            comments = cur.comments + c,
            sha = "v-${now}-${cur.comments.size + 1}",
            updatedAt = now,
        )
        store.saveItem(next)
        val mentions = extractMentions(clean)
        notify("commented", next, actorId, mentions, "${next.id}: ${clean.take(200)}", actorRole)
        return next
    }

    suspend fun toggleReaction(project: String, id: String, actorId: String, part: String, emoji: String, on: Boolean): ItemRecord {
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
        return next
    }

    suspend fun addLink(project: String, id: String, link: ItemLink): ItemRecord {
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

    suspend fun removeLink(project: String, id: String, url: String): ItemRecord {
        val cur = getItem(project, id)
        val next = cur.copy(links = cur.links.filterNot { it.url == url }, updatedAt = formatEpochMillisIso(nowMillis()))
        store.saveItem(next)
        return next
    }

    suspend fun findItemById(id: String): ItemRecord? =
        store.findItem(id)?.let(::normalizeItem)

    private suspend fun notify(
        event: String,
        item: ItemRecord,
        actorId: String,
        mentions: List<String> = emptyList(),
        preview: String = "${item.id}: ${item.title}",
        actorRole: String = "owner",
    ) {
        for (l in listeners) l.onItemChanged(event, item, actorId, mentions, preview, actorRole)
    }

    companion object {
        private val MENTION_ID_RE = Regex("^[a-z0-9][a-z0-9-]*$")
        private val PROJECT_PREFIX_RE = Regex("^[A-Z][A-Z0-9]{1,11}$")
        private val MIGRATION_PREFIX_RE = Regex("^[A-Z][A-Z0-9]{1,11}(-[A-Z][A-Z0-9]{1,7})?$")

        /** Generic words banned as project item-ID prefixes (DS-31). */
        val BANNED_PROJECT_PREFIXES: Set<String> = setOf(
            "TEST", "UX", "UI", "DEV", "APP", "WEB", "API",
            "DOC", "DOCS", "MISC", "SHARED", "PUBLIC",
        )

        /**
         * Validates and normalizes a project item-ID prefix (DS-31 / DS-41):
         * - 2..12 uppercase alphanumeric characters starting with a letter (no spaces, hyphens, or symbols)
         * - Must not be a generic banned word (TEST, UX, UI, DEV, APP, WEB, API, DOC, DOCS, MISC, SHARED, PUBLIC)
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
            if (upper in BANNED_PROJECT_PREFIXES) {
                throw BacklogException("invalid", "project prefix '$upper' is too generic and not allowed")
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
            val base = upper.substringBefore('-')
            if (base in BANNED_PROJECT_PREFIXES) {
                throw BacklogException("invalid", "project prefix '$base' is too generic and not allowed")
            }
            return upper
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
