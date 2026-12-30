package space.ditto.server.core.local

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import space.ditto.core.ChatMentions
import space.ditto.core.ChatMessageDto
import space.ditto.core.ProjectDto
import space.ditto.server.core.ClientConfig
import space.ditto.server.core.CoreJson
import space.ditto.server.core.CoreRuntime
import space.ditto.server.core.CoreServerConfig
import space.ditto.server.core.OverviewRoutes
import space.ditto.server.core.PhaseTimeRoutes
import space.ditto.server.core.SharedMap
import space.ditto.server.core.WorkspaceButtonsService
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SignInInfo
import space.ditto.server.core.auth.UnauthenticatedSessionVerifier
import space.ditto.server.core.backlog.deletedIds
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.BacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.chat.ChannelRecord
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.ChatStore
import space.ditto.server.core.chat.ReadCursorRecord
import space.ditto.server.core.createHttpClient
import space.ditto.server.core.deleteFile
import space.ditto.server.core.ensureDir
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubSyncRoutes
import space.ditto.server.core.git.ResyncReport
import space.ditto.server.core.git.gitBlobSha
import space.ditto.server.core.images.ImageStore
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.images.StoredObject
import space.ditto.server.core.listFilesRecursive
import space.ditto.server.core.profile.MemberProfile
import space.ditto.server.core.profile.PrivacyFacts
import space.ditto.server.core.profile.ProfileRoutes
import space.ditto.server.core.profile.ProfileStore
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.reports.BugReportRoutes
import space.ditto.server.core.wiki.WikiChange
import space.ditto.server.core.wiki.WikiFile
import space.ditto.server.core.wiki.WikiOrder
import space.ditto.server.core.wiki.WikiOrderFile
import space.ditto.server.core.wiki.WikiPage
import space.ditto.server.core.wiki.WikiRevision
import space.ditto.server.core.wiki.WikiRevisionLog
import space.ditto.server.core.subscriptions.LocalVaultSubscriptionStore
import space.ditto.server.core.subscriptions.SubscriptionService
import space.ditto.server.core.wiki.WikiService
import space.ditto.server.core.wiki.WikiStore
import space.ditto.server.core.writeFileBytes
import kotlin.concurrent.Volatile

/**
 * Auto-authenticated owner verifier used ONLY by the companion app's localhost-only
 * (`127.0.0.1`) vault server. Never installed on network-facing deployments.
 */
class LocalNoAuthSessionVerifier(
    private val owner: suspend () -> Member,
) : UnauthenticatedSessionVerifier {
    override suspend fun verify(cookieValue: String): MemberPrincipal = MemberPrincipal(
        member = owner(),
        signIn = SignInInfo(),
    )
}

/**
 * Local directory vault backed [BacklogStore] compatible with `dittoSPACE-data` and Obsidian vaults:
 * - `<vaultDir>/config/projects.yaml`
 * - `<vaultDir>/items/<project>/<id>.md`
 * - `<vaultDir>/config/<icon>` or `<vaultDir>/<icon>`
 */
class LocalVaultBacklogStore(
    rawVaultDir: String,
    private val rootPrefix: String = "items",
) : BacklogStore {
    private val vaultDir: String = rawVaultDir.trimEnd('/', '\\')
    private val mutex = Mutex()
    private val projects = SharedMap<String, ProjectDto>()
    private val projectIconPaths = SharedMap<String, String>()
    private val items = SharedMap<Pair<String, String>, ItemRecord>()
    private val counters = SharedMap<String, Int>()

    @Volatile
    private var loaded = false

    private fun projectsPath(): String = "$vaultDir/config/projects.yaml"

    private fun itemPath(project: String, id: String): String =
        "$vaultDir/${rootPrefix.trimEnd('/')}/$project/$id.md"

    private suspend fun ensureLoaded(forceReload: Boolean = false) {
        if (loaded && !forceReload) return
        mutex.withLock {
            if (loaded && !forceReload) return
            ensureDir(vaultDir)
            // Built aside, so reads during a reload still see the old content.
            val projects = linkedMapOf<String, ProjectDto>()
            val projectIconPaths = mutableMapOf<String, String>()
            val items = linkedMapOf<Pair<String, String>, ItemRecord>()
            val counters = mutableMapOf<String, Int>()

            val yamlBytes = readFileBytes(projectsPath())
            if (yamlBytes != null) {
                val parsed = GitHubBacklogStore.parseProjectsYaml(yamlBytes.decodeToString())
                for (p in parsed) {
                    if (p.hidden) continue
                    projects[p.dto.id] = p.dto
                    if (p.iconRepoPath.isNotBlank()) {
                        projectIconPaths[p.dto.id] = p.iconRepoPath
                    }
                }
            }

            val itemsRoot = "$vaultDir/${rootPrefix.trimEnd('/')}"
            for (rel in listFilesRecursive(itemsRoot)) {
                if (!rel.endsWith(".md", ignoreCase = true)) continue
                val clean = rel.removeSuffix(".md").removeSuffix(".MD")
                val slash = clean.indexOf('/')
                if (slash <= 0 || slash >= clean.lastIndex) continue
                val proj = clean.substring(0, slash)
                val id = clean.substring(slash + 1)
                if ('/' in id) continue
                val raw = readFileBytes("$itemsRoot/$rel")?.decodeToString() ?: continue
                val rec = GitHubBacklogStore.parseItemMarkdown(proj, id, "local-${raw.hashCode()}", raw)
                items[proj to rec.id] = rec
                val num = rec.id.substringAfterLast('-', "").toIntOrNull()
                if (num != null && num > (counters[proj] ?: 0)) {
                    counters[proj] = num
                }
                if (proj !in projects) {
                    val key = proj.filter { it.isLetterOrDigit() }.take(4).uppercase().ifEmpty { "PRJ" }
                    projects[proj] = ProjectDto(id = proj, key = key, name = proj)
                }
            }
            this.projects.replaceAll(projects)
            this.projectIconPaths.replaceAll(projectIconPaths)
            this.items.replaceAll(items)
            this.counters.replaceAll(counters)
            loaded = true
        }
    }

    override suspend fun listProjects(): List<ProjectDto> {
        ensureLoaded()
        return projects.values
    }

    override fun deletedProjectIds(): Set<String> = projects.values.deletedIds()

    override suspend fun getProject(id: String): ProjectDto? {
        ensureLoaded()
        return projects[id] ?: projects.values.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }

    override suspend fun saveProject(project: ProjectDto) {
        ensureLoaded()
        mutex.withLock {
            projects[project.id] = project
            val existingYaml = readFileBytes(projectsPath())?.decodeToString().orEmpty()
            val updatedYaml = GitHubBacklogStore.upsertProjectInYaml(existingYaml, project)
            writeFileBytes(projectsPath(), updatedYaml.encodeToByteArray())
        }
    }

    override suspend fun listItems(project: String?): List<ItemRecord> {
        ensureLoaded()
        return if (project.isNullOrBlank()) {
            items.values
        } else {
            items.values.filter { it.project.equals(project, ignoreCase = true) }
        }
    }

    override suspend fun getItem(project: String, id: String): ItemRecord? {
        ensureLoaded()
        items[project to id]?.let { return it }
        return items.values.firstOrNull { item ->
            item.project.equals(project, ignoreCase = true) && (
                item.id.equals(id, ignoreCase = true) ||
                    item.aliases.any { a -> a.equals(id, ignoreCase = true) }
                )
        }
    }

    override suspend fun findItem(id: String): ItemRecord? {
        ensureLoaded()
        return items.values.firstOrNull { item ->
            item.id.equals(id, ignoreCase = true) ||
                item.aliases.any { a -> a.equals(id, ignoreCase = true) }
        }
    }

    override suspend fun saveItem(item: ItemRecord) {
        ensureLoaded()
        mutex.withLock {
            val rendered = GitHubBacklogStore.renderItemMarkdown(item)
            val saved = item.copy(sha = "local-${rendered.hashCode()}")
            items[saved.project to saved.id] = saved
            val num = saved.id.substringAfterLast('-', "").toIntOrNull()
            if (num != null) counters.update(saved.project) { maxOf(it ?: 0, num) }
            writeFileBytes(itemPath(saved.project, saved.id), rendered.encodeToByteArray())
        }
    }

    override suspend fun deleteItem(project: String, id: String): Boolean {
        ensureLoaded()
        return mutex.withLock {
            val key = items.keys.firstOrNull { (p, itemId) ->
                p.equals(project, ignoreCase = true) && itemId.equals(id, ignoreCase = true)
            } ?: return@withLock false
            items.remove(key)
            deleteFile(itemPath(key.first, key.second))
            true
        }
    }

    override suspend fun migrateItem(project: String, oldId: String, updated: ItemRecord): ItemRecord {
        ensureLoaded()
        return mutex.withLock {
            val mergedAliases = (updated.aliases + oldId)
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(updated.id, ignoreCase = true) }
                .distinctBy { it.uppercase() }
            val rendered = GitHubBacklogStore.renderItemMarkdown(updated.copy(aliases = mergedAliases))
            val finalItem = updated.copy(aliases = mergedAliases, sha = "local-${rendered.hashCode()}")
            val oldKey = items.keys.firstOrNull { (p, id) ->
                p.equals(project, ignoreCase = true) && id.equals(oldId, ignoreCase = true)
            } ?: (project to oldId)
            items.remove(oldKey)
            items[finalItem.project to finalItem.id] = finalItem
            writeFileBytes(itemPath(finalItem.project, finalItem.id), rendered.encodeToByteArray())
            if (!oldId.equals(finalItem.id, ignoreCase = true)) {
                deleteFile(itemPath(project, oldId))
            }
            finalItem
        }
    }

    override suspend fun nextSeq(projectId: String): Int {
        ensureLoaded()
        return counters.update(projectId) { (it ?: 0) + 1 } ?: 1
    }

    override suspend fun getProjectIcon(projectId: String): Pair<ByteArray, String>? {
        ensureLoaded()
        val rawPath = projectIconPaths[projectId]?.takeIf { it.isNotBlank() } ?: return null
        val candidates = if (rawPath.startsWith("config/")) {
            listOf("$vaultDir/$rawPath")
        } else {
            listOf("$vaultDir/config/$rawPath", "$vaultDir/$rawPath")
        }
        val bytes = candidates.firstNotNullOfOrNull { readFileBytes(it) } ?: return null
        val mime = when {
            rawPath.endsWith(".svg", ignoreCase = true) -> "image/svg+xml"
            rawPath.endsWith(".png", ignoreCase = true) -> "image/png"
            rawPath.endsWith(".webp", ignoreCase = true) -> "image/webp"
            rawPath.endsWith(".jpg", ignoreCase = true) || rawPath.endsWith(".jpeg", ignoreCase = true) -> "image/jpeg"
            rawPath.endsWith(".ico", ignoreCase = true) -> "image/x-icon"
            else -> "application/octet-stream"
        }
        return bytes to mime
    }

    /** Puts [to] wherever an item names the member [from]. */
    suspend fun renameMember(from: String, to: String) {
        ensureLoaded()
        mutex.withLock {
            for ((key, item) in items.entries) {
                val renamed = item.withMemberRenamed(from, to)
                if (renamed == item) continue
                val rendered = GitHubBacklogStore.renderItemMarkdown(renamed)
                val path = itemPath(item.project, item.id)
                check(writeFileBytes(path, rendered.encodeToByteArray())) { "could not write $path" }
                items[key] = renamed.copy(sha = "local-${rendered.hashCode()}")
            }
        }
    }

    private fun ItemRecord.withMemberRenamed(from: String, to: String): ItemRecord = copy(
        assignees = assignees.renamed(from, to),
        createdBy = if (createdBy == from) to else createdBy,
        phaseHistory = phaseHistory.map { if (it.endsWith("|$from")) it.removeSuffix(from) + to else it },
        bodyMd = ChatMentions.rename(bodyMd, from, to),
        comments = comments.map {
            it.copy(author = if (it.author == from) to else it.author, textMd = ChatMentions.rename(it.textMd, from, to))
        },
        reactions = reactions.mapValues { (_, byEmoji) -> byEmoji.mapValues { (_, who) -> who.renamed(from, to) } },
    )

    suspend fun reload(): ResyncReport {
        ensureLoaded(forceReload = true)
        return ResyncReport(projectsSynced = projects.size, itemsSynced = items.size)
    }
}

/**
 * Local directory vault backed [WikiStore] with the files of [WikiFile] in `<vaultDir>/wiki/`.
 */
class LocalVaultWikiStore(rawVaultDir: String) : WikiStore {
    private val vaultDir: String = rawVaultDir.trimEnd('/', '\\')
    private val wikiRoot = "$vaultDir/wiki"
    private val mutex = Mutex()
    private val pages = SharedMap<Pair<String, String>, WikiPage>()

    /** Where a page was read from, when that is not where it is written: older versions kept some elsewhere. */
    private val oldFiles = SharedMap<Pair<String, String>, String>()

    private val orders = SharedMap<String, WikiOrder>()
    private val historyRoot = "$vaultDir/.dittospace-local/wiki-history"
    private val log = WikiRevisionLog(
        read = { (space, path) -> readFileBytes("$historyRoot/${WikiFile.pathOf(space, path)}.json") },
        write = { (space, path), content -> writeFileBytes("$historyRoot/${WikiFile.pathOf(space, path)}.json", content) },
    )

    @Volatile
    private var loaded = false

    private suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            pages.clear()
            oldFiles.clear()
            orders.clear()
            for (rel in listFilesRecursive(wikiRoot).map { it.replace('\\', '/') }) {
                WikiFile.orderAt(rel)?.let { space ->
                    readFileBytes("$wikiRoot/$rel")?.let { orders[space] = WikiOrderFile.parse(it.decodeToString()) }
                }
                val key = WikiFile.pageAt(rel) ?: continue
                val current = rel == WikiFile.pathOf(key.first, key.second)
                if (!current) oldFiles[key] = rel
                if (key in pages && !current) continue
                val raw = readFileBytes("$wikiRoot/$rel")?.decodeToString() ?: continue
                pages[key] = WikiFile.parse(key.first, key.second, gitBlobSha(raw), raw)
            }
            loaded = true
        }
    }

    /** Reads the files again, for a resync that a person asked for. */
    suspend fun reload() {
        loaded = false
        ensureLoaded()
    }

    override suspend fun listPages(space: String?): List<WikiPage> {
        ensureLoaded()
        return if (space.isNullOrBlank()) pages.values
        else pages.values.filter { it.space == space }
    }

    override suspend fun getPage(space: String, path: String): WikiPage? {
        ensureLoaded()
        return pages[space to path]
    }

    override suspend fun savePage(page: WikiPage, change: WikiChange) {
        ensureLoaded()
        mutex.withLock {
            val key = page.space to page.path
            val file = "$wikiRoot/${WikiFile.pathOf(page.space, page.path)}"
            val before = pages[page.space to change.movedFrom.ifEmpty { page.path }]
            check(writeFileBytes(file, WikiFile.render(page).encodeToByteArray())) { "could not write $file" }
            pages[key] = page
            log.add(key, before, page, change)
            oldFiles.remove(key)?.let { deleteFile("$wikiRoot/$it") }
        }
    }

    override suspend fun deletePage(space: String, path: String, change: WikiChange): Boolean {
        ensureLoaded()
        return mutex.withLock {
            val key = space to path
            val old = pages.remove(key)
            if (old != null) {
                log.add(key, old, null, change)
                deleteFile("$wikiRoot/${WikiFile.pathOf(space, path)}")
                oldFiles.remove(key)?.let { deleteFile("$wikiRoot/$it") }
            }
            old != null
        }
    }

    override suspend fun history(space: String, path: String): List<WikiRevision> {
        ensureLoaded()
        return mutex.withLock { log.list(space to path, pages[space to path]) }
    }

    override suspend fun pageAt(space: String, path: String, revision: WikiRevision): WikiPage? {
        ensureLoaded()
        return mutex.withLock { log.page(space to path, revision, pages[space to path]) }
    }

    override suspend fun getOrder(space: String): WikiOrder {
        ensureLoaded()
        return orders[space].orEmpty()
    }

    override suspend fun saveOrder(space: String, order: WikiOrder, change: WikiChange) {
        ensureLoaded()
        mutex.withLock {
            val file = "$wikiRoot/${WikiFile.orderPathOf(space)}"
            check(writeFileBytes(file, WikiOrderFile.render(order).encodeToByteArray())) { "could not write $file" }
            orders[space] = order
        }
    }

    /** Puts [to] wherever a page or its history names the member [from]. */
    suspend fun renameMember(from: String, to: String) {
        ensureLoaded()
        mutex.withLock {
            for ((key, page) in pages.entries) {
                val renamed = page.copy(
                    authors = page.authors.renamed(from, to),
                    updatedBy = if (page.updatedBy == from) to else page.updatedBy,
                    bodyMd = ChatMentions.rename(page.bodyMd, from, to),
                )
                if (renamed == page) continue
                val file = "$wikiRoot/${WikiFile.pathOf(key.first, key.second)}"
                check(writeFileBytes(file, WikiFile.render(renamed).encodeToByteArray())) { "could not write $file" }
                oldFiles.remove(key)?.let { deleteFile("$wikiRoot/$it") }
                pages[key] = WikiFile.withSha(renamed)
            }
            for (rel in listFilesRecursive(historyRoot)) {
                val content = readFileBytes("$historyRoot/$rel") ?: continue
                log.renamed(content, from, to)?.let { writeFileBytes("$historyRoot/$rel", it) }
            }
        }
    }
}

/** This list of member ids with [to] in place of [from]. */
private fun List<String>.renamed(from: String, to: String): List<String> =
    if (from in this) map { if (it == from) to else it }.distinct() else this

@Serializable
private data class LocalChatSnapshot(
    val channels: List<ChannelRecord> = emptyList(),
    val messages: Map<String, List<ChatMessageDto>> = emptyMap(),
    val cursors: Map<String, ReadCursorRecord> = emptyMap(),
)

/**
 * Local JSON-persisted [ChatStore] under `<vaultDir>/.dittospace-local/chat.json`. Each of [projects] has a channel
 * with its id.
 */
class LocalVaultChatStore(
    rawVaultDir: String,
    private val projects: suspend () -> List<ProjectDto> = { emptyList() },
) : ChatStore {
    private val stateFile: String = "${rawVaultDir.trimEnd('/', '\\')}/.dittospace-local/chat.json"
    private val mutex = Mutex()
    private val channels = SharedMap<String, ChannelRecord>()
    private val messages = SharedMap<String, List<ChatMessageDto>>()
    private val cursors = SharedMap<Pair<String, String>, ReadCursorRecord>()

    @Volatile
    private var loaded = false

    private suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            val raw = readFileBytes(stateFile)?.decodeToString()
            if (!raw.isNullOrBlank()) {
                val snap = runCatching { CoreJson.decodeFromString<LocalChatSnapshot>(raw) }.getOrNull()
                if (snap != null) {
                    snap.channels.forEach { channels[it.id] = it }
                    snap.messages.forEach { (k, v) -> messages[k] = v }
                    snap.cursors.forEach { (k, v) ->
                        val sep = k.indexOf('|')
                        if (sep > 0) cursors[k.substring(0, sep) to k.substring(sep + 1)] = v
                    }
                }
            }
            if (channels.size == 0) {
                channels["general"] = ChannelRecord(
                    id = "general",
                    name = "general",
                    kind = "channel",
                    topic = "Local vault chat",
                    public = true,
                )
            }
            loaded = true
        }
    }

    /** Puts [to] wherever a channel or message names the member [from]. Direct messages get the id their new names give. */
    suspend fun renameMember(from: String, to: String) {
        ensureLoaded()
        mutex.withLock {
            for (old in channels.values) {
                messages.update(old.id) { list -> list?.map { it.withMemberRenamed(from, to) } }
                val renamed = old.withMemberRenamed(from, to)
                val channel = if (renamed.id in channels) renamed.copy(id = old.id) else renamed
                if (channel.id != old.id) {
                    channels.remove(old.id)
                    messages.remove(old.id)?.let { messages[channel.id] = it }
                    for ((key, cursor) in cursors.entries) {
                        if (key.first != old.id) continue
                        cursors.remove(key)
                        cursors[channel.id to key.second] = cursor
                    }
                }
                channels[channel.id] = channel
            }
            for ((key, cursor) in cursors.entries) {
                if (key.second != from) continue
                cursors.remove(key)
                cursors[key.first to to] = cursor
            }
            check(persistLocked()) { "could not write $stateFile" }
        }
    }

    private fun ChannelRecord.withMemberRenamed(from: String, to: String): ChannelRecord {
        if (from !in owners) return this
        val next = owners.renamed(from, to).let { if (isDm) it.sorted() else it }
        if (!isDm) return copy(owners = next)
        return copy(
            id = if (id == ChatExtensions.dmId(owners)) ChatExtensions.dmId(next) else id,
            name = if (name == ChatExtensions.dmName(owners)) ChatExtensions.dmName(next) else name,
            owners = next,
        )
    }

    private fun ChatMessageDto.withMemberRenamed(from: String, to: String): ChatMessageDto = copy(
        author = if (author == from && kind == "member") to else author,
        text = ChatMentions.rename(text, from, to),
        mentions = mentions.renamed(from, to),
        reactions = reactions.mapValues { (_, who) -> who.renamed(from, to) },
        subscription = subscription?.let { if (it.mention == from) it.copy(mention = to) else it },
    )

    private fun persistLocked(): Boolean {
        val snap = LocalChatSnapshot(
            channels = channels.values,
            messages = messages.toMap(),
            cursors = cursors.entries.associate { (k, v) -> "${k.first}|${k.second}" to v },
        )
        return writeFileBytes(stateFile, CoreJson.encodeToString(snap).encodeToByteArray())
    }

    private suspend fun ensureProjectChannels() {
        ensureLoaded()
        for (p in projects()) channels.putIfAbsent(p.id, ChannelRecord(id = p.id, name = p.id, project = p.id))
    }

    override suspend fun listChannels(): List<ChannelRecord> {
        ensureProjectChannels()
        return channels.values
    }

    override suspend fun getChannel(id: String): ChannelRecord? {
        ensureProjectChannels()
        return channels[id]
    }

    override suspend fun saveChannel(channel: ChannelRecord) {
        ensureLoaded()
        mutex.withLock {
            channels[channel.id] = channel
            persistLocked()
        }
    }

    override suspend fun deleteChannel(id: String): Boolean {
        ensureLoaded()
        return mutex.withLock {
            messages.remove(id)
            cursors.removeIf { key, _ -> key.first == id }
            val ok = channels.remove(id) != null
            if (ok) persistLocked()
            ok
        }
    }

    override suspend fun listMessages(channelId: String): List<ChatMessageDto> {
        ensureLoaded()
        return messages[channelId].orEmpty()
    }

    override suspend fun saveMessage(channelId: String, message: ChatMessageDto) {
        ensureLoaded()
        mutex.withLock {
            messages.update(channelId) { cur ->
                val list = cur.orEmpty()
                if (list.any { it.seq == message.seq }) list.map { if (it.seq == message.seq) message else it } else list + message
            }
            persistLocked()
        }
    }

    override suspend fun getCursor(channelId: String, actorId: String): ReadCursorRecord {
        ensureLoaded()
        return cursors[channelId to actorId] ?: ReadCursorRecord()
    }

    override suspend fun saveCursor(channelId: String, actorId: String, cursor: ReadCursorRecord) {
        ensureLoaded()
        mutex.withLock {
            cursors[channelId to actorId] = cursor
            persistLocked()
        }
    }
}

/** Local JSON-persisted [ProfileStore] under `<vaultDir>/.dittospace-local/profiles.json`. */
class LocalVaultProfileStore(rawVaultDir: String) : ProfileStore {
    private val stateFile: String = "${rawVaultDir.trimEnd('/', '\\')}/.dittospace-local/profiles.json"
    private val mutex = Mutex()
    private val profiles = SharedMap<String, MemberProfile>()

    @Volatile
    private var loaded = false

    private suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            val raw = readFileBytes(stateFile)?.decodeToString()
            if (!raw.isNullOrBlank()) {
                runCatching { CoreJson.decodeFromString<Map<String, MemberProfile>>(raw) }
                    .getOrNull()
                    ?.let { profiles.replaceAll(it) }
            }
            loaded = true
        }
    }

    override suspend fun getProfile(memberId: String): MemberProfile {
        ensureLoaded()
        return profiles[memberId] ?: MemberProfile()
    }

    /** Gives the profile of [from] to [to], unless [to] has one. */
    suspend fun renameMember(from: String, to: String) {
        ensureLoaded()
        mutex.withLock {
            val profile = profiles[from] ?: return
            profiles.putIfAbsent(to, profile)
            profiles.remove(from)
            check(writeFileBytes(stateFile, CoreJson.encodeToString(profiles.toMap()).encodeToByteArray())) { "could not write $stateFile" }
        }
    }

    override suspend fun saveProfile(memberId: String, profile: MemberProfile) {
        ensureLoaded()
        mutex.withLock {
            profiles[memberId] = profile
            writeFileBytes(stateFile, CoreJson.encodeToString(profiles.toMap()).encodeToByteArray())
        }
    }

    override suspend fun deleteProfile(memberId: String): Boolean {
        ensureLoaded()
        return mutex.withLock {
            val removed = profiles.remove(memberId) != null
            if (removed) writeFileBytes(stateFile, CoreJson.encodeToString(profiles.toMap()).encodeToByteArray())
            removed
        }
    }
}

/** Local file-backed [ImageStore] under `<vaultDir>/assets/uploads/`. */
class LocalVaultImageStore(rawVaultDir: String) : ImageStore {
    private val rootDir: String = "${rawVaultDir.trimEnd('/', '\\')}/assets/uploads"

    private fun safeKey(objectPath: String): String =
        objectPath.replace('\\', '/').trimStart('/').replace("..", "_")

    override suspend fun put(objectPath: String, contentType: String, data: ByteArray) {
        val clean = safeKey(objectPath)
        writeFileBytes("$rootDir/$clean", data)
        writeFileBytes("$rootDir/$clean.ct", contentType.encodeToByteArray())
    }

    override suspend fun get(objectPath: String): Pair<String, ByteArray>? {
        val clean = safeKey(objectPath)
        val bytes = readFileBytes("$rootDir/$clean") ?: return null
        val ct = readFileBytes("$rootDir/$clean.ct")?.decodeToString()?.trim()?.ifBlank { null }
            ?: "application/octet-stream"
        return ct to bytes
    }

    override suspend fun delete(objectPath: String) {
        val clean = safeKey(objectPath)
        deleteFile("$rootDir/$clean")
        deleteFile("$rootDir/$clean.ct")
    }

    override suspend fun copy(from: String, to: String) {
        val (type, data) = get(from) ?: error("no object $from")
        put(to, type, data)
    }

    override suspend fun list(prefix: String): List<StoredObject> =
        listFilesRecursive(rootDir).map { it.replace('\\', '/') }
            .filter { it.startsWith(prefix) && !it.endsWith(".ct") }
            .map { StoredObject(it, created = null) }
}

/**
 * Builds a complete, localhost-only (`127.0.0.1`), no-auth [CoreRuntime] backed by [vaultDir].
 * Used by the companion app's built-in local server mode.
 */
fun createLocalVaultRuntime(
    vaultDir: String,
    port: Int,
    version: String,
    webDir: String? = null,
    embeddedWebReader: ((String) -> ByteArray?)? = null,
    serverName: String = "dittoSPACE Local",
): CoreRuntime {
    val cleanVault = vaultDir.trimEnd('/', '\\')
    ensureDir(cleanVault)
    val http = createHttpClient()

    val accessControl = AccessControl()
    val roadmapService = RoadmapService(localVaultDir = cleanVault)
    val backlogStore = LocalVaultBacklogStore(cleanVault)
    val backlogService = BacklogService(
        store = backlogStore,
        accessControl = accessControl,
        roadmapSubPrefixResolver = { project, slug -> roadmapService.subPrefixFor(project, slug) },
    )
    val chatStore = LocalVaultChatStore(cleanVault, projects = backlogStore::listProjects)
    val chatService = ChatService(chatStore, accessControl = accessControl).apply {
        setProjectsProvider { backlogService.listProjects().map { it.id } }
    }
    backlogService.addProjectListener { project -> chatService.syncProjectChannel(project.id) }
    val profileStore = LocalVaultProfileStore(cleanVault)
    val wikiStore = LocalVaultWikiStore(cleanVault)
    lateinit var subscriptionService: SubscriptionService
    val owner = LocalOwner(
        cleanVault,
        isTaken = { chatService.isRobot(it) || subscriptionService.hasSource(it) },
        move = { from, to ->
            backlogStore.renameMember(from, to)
            chatStore.renameMember(from, to)
            wikiStore.renameMember(from, to)
            subscriptionService.renameMember(from, to)
            profileStore.renameMember(from, to)
        },
    )
    val membersProvider: suspend () -> List<Member> = { owner.members() }
    subscriptionService = SubscriptionService(
        store = LocalVaultSubscriptionStore(cleanVault),
        chat = chatService,
        accessControl = accessControl,
        members = membersProvider,
    )
    val verifier = LocalNoAuthSessionVerifier { owner.member() }
    val chatExtensions = ChatExtensions(chatService, chatStore, accessControl = accessControl).apply {
        addGroupResolver { g ->
            when (g.lowercase()) {
                "all-people", "everyone" -> membersProvider().map { it.id }
                else -> emptyList()
            }
        }
    }
    val imageStore = LocalVaultImageStore(cleanVault)

    val initialProjects = readFileBytes("$cleanVault/config/projects.yaml")
        ?.decodeToString()
        ?.let(GitHubBacklogStore::parseProjectsYaml)
        ?.filterNot { it.hidden || it.dto.deletedAt.isNotBlank() }
        .orEmpty()
    val defaultProj = initialProjects.firstOrNull()?.dto

    val cfg = CoreServerConfig(
        host = "127.0.0.1",
        port = port,
        version = version,
        webDir = webDir,
        clientConfig = ClientConfig(
            board = defaultProj?.id.orEmpty(),
            boardName = defaultProj?.name.orEmpty(),
            local = true,
        ),
        localhostOnly = true,
        embeddedWebReader = embeddedWebReader,
    )

    return CoreRuntime(
        config = cfg,
        http = http,
        members = emptyList(),
        verifier = verifier,
        sessionHandler = null,
        profileRoutes = ProfileRoutes(
            verifier = verifier,
            membersProvider = membersProvider,
            store = profileStore,
            images = LocalVaultImageStore(cleanVault),
            handles = owner,
            privacy = PrivacyFacts(local = true),
            accessControl = accessControl,
            chat = chatService,
            backlog = backlogService,
        ),
        chat = chatService,
        chatExtensions = chatExtensions,
        backlog = backlogService,
        roadmap = roadmapService,
        wiki = WikiService(wikiStore),
        imagesRoutes = ImagesRoutes(verifier, imageStore, accessControl = accessControl, chat = chatService, backlog = backlogService, wiki = WikiService(wikiStore)),
        bugReportRoutes = BugReportRoutes(
            verifier = verifier,
            backlog = backlogService,
            imageStore = imageStore,
            accessControl = accessControl,
            publicOrigin = "http://127.0.0.1:$port",
        ),
        githubSyncRoutes = GitHubSyncRoutes(
            verifier = verifier,
            webhookSecret = "",
            dataWebhookSecret = "",
            backlog = backlogService,
            chat = chatService,
            dataRepo = "",
            dataBranch = "",
            dataAppConfigured = false,
            eventsAppConfigured = false,
            publicOrigin = "http://127.0.0.1:$port",
            onResync = {
                wikiStore.reload()
                backlogStore.reload()
            },
            onDataPush = { backlogStore.reload() },
            accessControl = accessControl,
            http = http,
        ),
        overviewRoutes = OverviewRoutes(
            verifier,
            backlogService,
            accessControl = accessControl,
            buttons = WorkspaceButtonsService(localVaultDir = cleanVault, accessControl = accessControl),
        ),
        accessControl = accessControl,
        imageStore = imageStore,
        phaseTimeRoutes = PhaseTimeRoutes(verifier, backlogService, accessControl),
        subscriptions = subscriptionService,
        publicOrigin = "http://127.0.0.1:$port",
    )
}
