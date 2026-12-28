package space.ditto.server.core.images

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.wiki.WikiService

enum class FileAccessResult {
    ALLOWED,
    FORBIDDEN,
    NOT_FOUND,
}

/**
 * Unified access policy for pictures and attached files across HTTP routes and MCP tools (DS-85).
 *
 * Rules:
 * - Global owners (`Permission.ADMIN`) can read any stored file, including unknown/legacy files.
 * - Files belonging to a project require viewing that project (`AccessControl.canViewProject`, honoring
 *   private projects) and `Permission.BACKLOG_READ` on that project.
 * - Files belonging to a channel require channel access: private channels / DMs require membership
 *   (`actorId in channel.owners`), and public channels require `Permission.CHANNELS_READ_PUBLIC`
 *   (plus project view access if the channel belongs to a private project).
 * - Files belonging to a wiki space require project view access (unless `_shared`) plus
 *   `WIKI_READ_PRIVATE` (or `WIKI_READ_PUBLIC` for `public/...` paths).
 * - Files linked to unapproved reports are hidden (`NOT_FOUND`) from actors lacking `ITEMS_READ_UNAPPROVED`.
 * - Legacy files without explicit metadata derive/backfill their place from path prefix, backlog items,
 *   wiki pages, or accessible chat messages; if no place can be found, fail closed (`ADMIN` only).
 */
object FileAccessPolicy {

    private val YEAR_PREFIX_RE = Regex("""^(\d{4})-(.+)$""")
    private val PROJECT_ICON_RE = Regex("""^img/project-icons/([^/]+)\.(png|jpe?g|webp|gif)$""", RegexOption.IGNORE_CASE)
    private const val MAX_BACKFILL_ITEMS = 5_000
    private const val MAX_CHAT_BACKFILL_PAGES = 5
    private const val CHAT_BACKFILL_PAGE_SIZE = 200

    /** Canonical markdown URL reference tokens matching an image id (`2026-abc.png` or `2026/abc.png`). */
    fun imageReferenceTokens(cleanId: String): List<String> {
        val trimmed = cleanId.trim().trimStart('/')
        if (trimmed.isEmpty()) return emptyList()
        val variants = linkedSetOf<String>()
        variants += trimmed
        val slash = trimmed.indexOf('/')
        if (slash > 0 && trimmed.indexOf('/', slash + 1) < 0) {
            val year = trimmed.substring(0, slash)
            val rest = trimmed.substring(slash + 1)
            variants += "$year-$rest"
        } else {
            val m = YEAR_PREFIX_RE.matchEntire(trimmed)
            if (m != null) {
                variants += "${m.groupValues[1]}/${m.groupValues[2]}"
            }
        }
        val out = linkedSetOf<String>()
        for (v in variants) {
            out += "/img/$v"
            out += "/api/chat/images/$v"
        }
        return out.toList()
    }

    /** Canonical markdown URL reference token for a report attachment (`/api/files/{id}/{name}`). */
    fun fileReferenceTokens(id: String, name: String): List<String> = listOf("/api/files/$id/$name")

    /** Whether [actorId]/[actorRole] may view [projectId] (honoring private projects from both [AccessControl] and [BacklogService]). */
    suspend fun canViewProject(
        actorId: String,
        actorRole: String,
        projectId: String,
        accessControl: AccessControl,
        backlog: BacklogService? = null,
    ): Boolean {
        val norm = projectId.trim().lowercase()
        if (norm.isEmpty()) return false
        val dtoPrivate = backlog?.let { svc ->
            runCatching {
                svc.listProjects().firstOrNull { it.id.equals(norm, ignoreCase = true) }?.private == true
            }.getOrDefault(false)
        } ?: false
        val isPrivate = accessControl.isProjectPrivate(norm, dtoPrivate)
        return accessControl.canViewProject(actorId, actorRole, norm, isPrivate)
    }

    /** Whether [actorId]/[actorRole] may read files belonging to [projectId]. */
    suspend fun canReadProject(
        actorId: String,
        actorRole: String,
        projectId: String,
        accessControl: AccessControl,
        backlog: BacklogService? = null,
    ): Boolean {
        if (accessControl.can(actorId, actorRole, Permission.ADMIN, project = null)) return true
        val norm = projectId.trim().lowercase()
        if (norm.isEmpty()) return false
        if (!canViewProject(actorId, actorRole, norm, accessControl, backlog)) return false
        return accessControl.can(actorId, actorRole, Permission.BACKLOG_READ, project = norm)
    }

    /** Whether [actorId]/[actorRole] may read files belonging to [channelId]. */
    suspend fun canReadChannel(
        actorId: String,
        actorRole: String,
        channelId: String,
        accessControl: AccessControl,
        backlog: BacklogService? = null,
        chat: ChatService? = null,
    ): Boolean {
        if (accessControl.can(actorId, actorRole, Permission.ADMIN, project = null)) return true
        val clean = channelId.trim().removePrefix("#")
        if (clean.isEmpty()) return false
        val ch = chat?.getChannel(clean) ?: return false
        if (!ch.public) {
            return chat.canAccessChannel(ch, actorId, actorRole)
        }
        val projectScope = ch.project.trim().takeIf { it.isNotEmpty() }
        if (projectScope != null && !canViewProject(actorId, actorRole, projectScope, accessControl, backlog)) {
            return false
        }
        if (!chat.canAccessChannel(ch, actorId, actorRole)) return false
        return accessControl.can(actorId, actorRole, Permission.CHANNELS_READ_PUBLIC, project = projectScope)
    }

    /** Whether [actorId]/[actorRole] may read files belonging to a wiki space/path. */
    suspend fun canReadWiki(
        actorId: String,
        actorRole: String,
        space: String,
        path: String?,
        accessControl: AccessControl,
        backlog: BacklogService? = null,
    ): Boolean {
        if (accessControl.can(actorId, actorRole, Permission.ADMIN, project = null)) return true
        val normSpace = space.trim().lowercase()
        if (normSpace.isEmpty()) return false
        if (normSpace != "_shared" && !canViewProject(actorId, actorRole, normSpace, accessControl, backlog)) {
            return false
        }
        val scope = normSpace.takeUnless { it == "_shared" }
        if (accessControl.can(actorId, actorRole, Permission.WIKI_READ_PRIVATE, project = scope)) return true
        val cleanPath = path?.trim()?.trim('/').orEmpty()
        val isPublicPath = cleanPath == "public" || cleanPath.startsWith("public/")
        return isPublicPath && accessControl.can(actorId, actorRole, Permission.WIKI_READ_PUBLIC, project = scope)
    }

    /** Evaluates whether [actorId]/[actorRole] may read a file with a single [scope]. */
    suspend fun canReadScope(
        actorId: String,
        actorRole: String,
        scope: FileScope,
        accessControl: AccessControl,
        backlog: BacklogService? = null,
        chat: ChatService? = null,
    ): Boolean {
        val norm = scope.normalized()
        if (!norm.hasPlace()) return false
        // Channel takes precedence if present so private channels in public projects never widen to the project.
        norm.channel?.let { return canReadChannel(actorId, actorRole, it, accessControl, backlog, chat) }
        norm.wikiSpace?.let { return canReadWiki(actorId, actorRole, it, norm.wikiPath, accessControl, backlog) }
        norm.project?.let { return canReadProject(actorId, actorRole, it, accessControl, backlog) }
        return false
    }

    /**
     * Authorizes reading [objectPath] for [actorId]/[actorRole].
     * Uses explicit stored [FileMetadata] when present, otherwise derives and backfills ownership
     * from path prefixes, backlog items, wiki pages, or accessible chat channels.
     * Any file whose place cannot be determined fails closed (`ADMIN` only).
     */
    suspend fun authorizeRead(
        actorId: String,
        actorRole: String,
        objectPath: String,
        referenceTokens: List<String>,
        store: ImageStore,
        accessControl: AccessControl,
        backlog: BacklogService? = null,
        chat: ChatService? = null,
        wiki: WikiService? = null,
        imageIdForUnapprovedCheck: String? = null,
    ): FileAccessResult {
        // Global owners (Permission.ADMIN) may read any stored file, including unknown/legacy files.
        if (accessControl.can(actorId, actorRole, Permission.ADMIN, project = null)) {
            return FileAccessResult.ALLOWED
        }

        val storedMeta = runCatching { store.getMetadata(objectPath) }.getOrNull()

        // Hide files belonging to unapproved reports from callers lacking ITEMS_READ_UNAPPROVED.
        if (backlog != null) {
            val view = backlog.seenBy(actorId, actorRole)
            val metaProject = storedMeta?.project?.trim()?.takeIf { it.isNotEmpty() }
            val metaItemId = storedMeta?.itemId?.trim()?.takeIf { it.isNotEmpty() }
            if (metaProject != null && metaItemId != null && view.hides(metaProject, metaItemId)) {
                return FileAccessResult.NOT_FOUND
            }
            if (imageIdForUnapprovedCheck != null && view.hidesImage(imageIdForUnapprovedCheck)) {
                return FileAccessResult.NOT_FOUND
            }
            if (metaItemId == null && imageIdForUnapprovedCheck == null &&
                hidesFileByUnapprovedItem(backlog, accessControl, actorId, actorRole, referenceTokens)
            ) {
                return FileAccessResult.NOT_FOUND
            }
        }

        // Somebody untrusted uploaded it: it has no place until an approved item shows it, but they see it themselves.
        if (actorRole != ChatService.ROBOT_ROLE && actorId.isNotBlank() && storedMeta?.uploadedBy == actorId) return FileAccessResult.ALLOWED

        val explicitScopes = storedMeta?.allScopes().orEmpty()
        if (explicitScopes.isNotEmpty()) {
            val ok = explicitScopes.any { scope ->
                canReadScope(actorId, actorRole, scope, accessControl, backlog, chat)
            }
            return if (ok) FileAccessResult.ALLOWED else FileAccessResult.FORBIDDEN
        }

        // Legacy/untagged file: try to derive and backfill ownership.
        deriveFromPath(objectPath)?.let { derived ->
            recordMetadataSafely(store, objectPath, scope = derived)
            val ok = canReadScope(actorId, actorRole, derived, accessControl, backlog, chat)
            return if (ok) FileAccessResult.ALLOWED else FileAccessResult.FORBIDDEN
        }

        if (referenceTokens.isNotEmpty()) {
            // 1. Backlog items & comments (covers all projects, including private ones).
            if (backlog != null) {
                val matchedItems = findReferencingItems(backlog, referenceTokens)
                if (matchedItems.isNotEmpty()) {
                    val visibleItems = matchedItems.filter { item ->
                        item.approved || accessControl.can(actorId, actorRole, Permission.ITEMS_READ_UNAPPROVED, project = item.project)
                    }
                    if (visibleItems.isEmpty()) {
                        return FileAccessResult.NOT_FOUND
                    }
                    // Backfill with the earliest referencing item's project so future reads are O(1).
                    val primary = matchedItems.minByOrNull { it.createdAt } ?: matchedItems.first()
                    recordMetadataSafely(
                        store,
                        objectPath,
                        scope = FileScope(project = primary.project),
                        itemId = if (matchedItems.size == 1) primary.id else null,
                    )
                    val ok = visibleItems.any { item ->
                        canReadProject(actorId, actorRole, item.project, accessControl, backlog)
                    }
                    return if (ok) FileAccessResult.ALLOWED else FileAccessResult.FORBIDDEN
                }
            }

            // 2. Wiki pages.
            if (wiki != null) {
                val matchedPages = findReferencingWikiPages(wiki, referenceTokens)
                if (matchedPages.isNotEmpty()) {
                    val primary = matchedPages.first()
                    recordMetadataSafely(
                        store,
                        objectPath,
                        scope = FileScope(wikiSpace = primary.space, wikiPath = primary.path),
                    )
                    val ok = matchedPages.any { page ->
                        canReadWiki(actorId, actorRole, page.space, page.path, accessControl, backlog)
                    }
                    return if (ok) FileAccessResult.ALLOWED else FileAccessResult.FORBIDDEN
                }
            }

            // 3. Chat channels accessible to the caller (never mutates read cursors).
            if (chat != null) {
                val matchedChannel = findReferencingAccessibleChannel(chat, actorId, actorRole, referenceTokens)
                if (matchedChannel != null) {
                    recordMetadataSafely(store, objectPath, scope = FileScope(channel = matchedChannel))
                    val ok = canReadChannel(actorId, actorRole, matchedChannel, accessControl, backlog, chat)
                    return if (ok) FileAccessResult.ALLOWED else FileAccessResult.FORBIDDEN
                }
            }
        }

        // Fail closed: unknown / orphan files with no recorded or derivable place are ADMIN-only.
        return FileAccessResult.FORBIDDEN
    }

    private suspend fun recordMetadataSafely(
        store: ImageStore,
        objectPath: String,
        scope: FileScope,
        itemId: String? = null,
    ) {
        try {
            store.recordMetadata(objectPath, scope = scope, itemId = itemId)
        } catch (_: Throwable) {
            // Best-effort backfill; never fail an authorized read if sidecar write fails.
        }
    }

    internal fun deriveFromPath(objectPath: String): FileScope? {
        val clean = objectPath.trimStart('/')
        PROJECT_ICON_RE.matchEntire(clean)?.let { m ->
            val proj = m.groupValues[1].trim().lowercase()
            if (proj.isNotEmpty()) return FileScope(project = proj)
        }
        return null
    }

    internal fun containsReference(text: String, tokens: List<String>): Boolean {
        if (text.isEmpty() || tokens.isEmpty()) return false
        for (tok in tokens) {
            var idx = text.indexOf(tok, startIndex = 0, ignoreCase = true)
            while (idx >= 0) {
                val end = idx + tok.length
                val boundaryOk = end >= text.length || !isTokenContinuationChar(text[end])
                if (boundaryOk) return true
                idx = text.indexOf(tok, startIndex = idx + 1, ignoreCase = true)
            }
        }
        return false
    }

    private fun isTokenContinuationChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '.' || c == '-' || c == '_' || c == '/'

    private suspend fun hidesFileByUnapprovedItem(
        backlog: BacklogService,
        accessControl: AccessControl,
        actorId: String,
        actorRole: String,
        tokens: List<String>,
    ): Boolean {
        if (tokens.isEmpty()) return false
        val unapproved = runCatching { backlog.unapprovedItems() }.getOrDefault(emptyList())
        val hidden = unapproved.filterNot { item ->
            accessControl.can(actorId, actorRole, Permission.ITEMS_READ_UNAPPROVED, project = item.project)
        }
        if (hidden.isEmpty()) return false
        return hidden.chunked(8).any { batch ->
            val full = coroutineScope {
                batch.map { item ->
                    async {
                        if (item.bodyMd.isNotEmpty() || item.comments.isNotEmpty()) item
                        else runCatching { backlog.findItemById(item.id) }.getOrNull() ?: item
                    }
                }.awaitAll()
            }
            full.any { item ->
                containsReference(item.bodyMd, tokens) || item.comments.any { containsReference(it.textMd, tokens) }
            }
        }
    }

    private suspend fun findReferencingItems(
        backlog: BacklogService,
        tokens: List<String>,
    ) = runCatching {
        backlog.listItems(project = null, limit = MAX_BACKFILL_ITEMS).filter { item ->
            containsReference(item.bodyMd, tokens) || item.comments.any { containsReference(it.textMd, tokens) }
        }
    }.getOrDefault(emptyList())

    private suspend fun findReferencingWikiPages(
        wiki: WikiService,
        tokens: List<String>,
    ) = runCatching {
        val spaces = wiki.listSpaces()
        buildList {
            for (sp in spaces) {
                for (page in wiki.tree(sp.space)) {
                    if (containsReference(page.bodyMd, tokens)) add(page)
                }
            }
        }
    }.getOrDefault(emptyList())

    private suspend fun findReferencingAccessibleChannel(
        chat: ChatService,
        actorId: String,
        actorRole: String,
        tokens: List<String>,
    ): String? {
        val channels = runCatching { chat.listChannels(actorId, actorRole) }.getOrDefault(emptyList())
        for (ch in channels) {
            var before: Long? = null
            for (page in 0 until MAX_CHAT_BACKFILL_PAGES) {
                val resp = runCatching {
                    chat.readMessages(
                        channelId = ch.id,
                        actorId = actorId,
                        before = before,
                        limit = CHAT_BACKFILL_PAGE_SIZE,
                        markRead = false,
                        actorRole = actorRole,
                    )
                }.getOrNull() ?: break
                if (resp.messages.any { containsReference(it.text, tokens) }) {
                    return ch.id
                }
                if (!resp.hasMore || resp.messages.isEmpty()) break
                before = resp.messages.minOf { it.seq }
            }
        }
        return null
    }
}
