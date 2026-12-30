package space.ditto.server.core.wiki

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import space.ditto.server.core.KeyedMutex
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedMap
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.normalizeTimestamp

@Serializable
data class WikiSpaceInfo(
    val space: String,
    @SerialName("page_count") val pageCount: Int,
)

@Serializable
data class WikiPage(
    val space: String,
    val path: String,
    val title: String,
    @SerialName("body_md") val bodyMd: String,
    val sha: String,
    @SerialName("updated_by") val updatedBy: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
    val kind: String = "",
    val status: String = "",
    val tags: List<String> = emptyList(),
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("moved_to") val movedTo: String = "",
    /** Everyone who edited the page, the last one last. */
    val authors: List<String> = emptyList(),
    /** Front matter this server does not read, by key. It stays in the file. */
    @Transient val extraFront: Map<String, List<String>> = emptyMap(),
)

class WikiException(val code: String, override val message: String) : RuntimeException(message)

interface WikiStore {
    suspend fun listPages(space: String? = null): List<WikiPage>
    suspend fun getPage(space: String, path: String): WikiPage?
    suspend fun savePage(page: WikiPage, change: WikiChange)
    suspend fun deletePage(space: String, path: String, change: WikiChange): Boolean

    /** The versions of a page, newest first, also of a deleted one. Those from before a move are included. */
    suspend fun history(space: String, path: String): List<WikiRevision>

    /** The page as it was in [revision] of its history, or null when that was its deletion. */
    suspend fun pageAt(space: String, path: String, revision: WikiRevision): WikiPage?

    suspend fun getOrder(space: String): WikiOrder
    suspend fun saveOrder(space: String, order: WikiOrder, change: WikiChange)
}

class InMemoryWikiStore : WikiStore {
    private val pages = SharedMap<Pair<String, String>, WikiPage>()
    private val orders = SharedMap<String, WikiOrder>()
    private val logs = SharedMap<Pair<String, String>, ByteArray>()
    private val log = WikiRevisionLog(read = { logs[it] }, write = { key, content -> logs[key] = content })

    override suspend fun listPages(space: String?): List<WikiPage> =
        if (space.isNullOrBlank()) pages.values
        else pages.values.filter { it.space == space }

    override suspend fun getPage(space: String, path: String): WikiPage? = pages[space to path]
    override suspend fun savePage(page: WikiPage, change: WikiChange) {
        val key = page.space to page.path
        log.add(key, pages[page.space to change.movedFrom.ifEmpty { page.path }], page, change)
        pages[key] = page
    }

    override suspend fun deletePage(space: String, path: String, change: WikiChange): Boolean {
        val old = pages.remove(space to path) ?: return false
        log.add(space to path, old, null, change)
        return true
    }

    override suspend fun history(space: String, path: String): List<WikiRevision> = log.list(space to path, pages[space to path])

    override suspend fun pageAt(space: String, path: String, revision: WikiRevision): WikiPage? =
        log.page(space to path, revision, pages[space to path])

    override suspend fun getOrder(space: String): WikiOrder = orders[space].orEmpty()

    override suspend fun saveOrder(space: String, order: WikiOrder, change: WikiChange) {
        orders[space] = order
    }
}

class WikiService(
    private val store: WikiStore,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    /** One change at a time per space, so that two people who save at once can't both pass the sha check. */
    private val writes = KeyedMutex<String>()

    private fun normalizeSpace(raw: String): String =
        SecurityValidators.safePathSegment(raw.trim())
            ?: throw WikiException("invalid", "invalid wiki space")

    private fun normalizePath(raw: String): String {
        val trimmed = raw.trim()
        if (WikiFile.isHome(trimmed)) return WikiFile.HOME
        return SecurityValidators.safeWikiPath(trimmed)
            ?: throw WikiException("invalid", "invalid wiki path")
    }

    private fun normalizePage(p: WikiPage): WikiPage {
        val normUpdated = normalizeTimestamp(p.updatedAt)
        val normCreated = normalizeTimestamp(p.createdAt)
        return if (normUpdated != p.updatedAt || normCreated != p.createdAt) {
            p.copy(updatedAt = normUpdated, createdAt = normCreated)
        } else {
            p
        }
    }

    /** Addresses that pages moved away from are pages too, but only for those who come with an old link. */
    private suspend fun livePages(space: String? = null): List<WikiPage> = store.listPages(space).filter { it.movedTo.isEmpty() }

    suspend fun listSpaces(): List<WikiSpaceInfo> =
        livePages()
            .groupBy { it.space }
            .entries
            .sortedBy { it.key }
            .map { (sp, list) -> WikiSpaceInfo(space = sp, pageCount = list.size) }

    suspend fun tree(space: String, prefix: String = ""): List<WikiPage> {
        val sp = normalizeSpace(space)
        val cleanPrefix = if (prefix.trim().isEmpty()) {
            ""
        } else {
            SecurityValidators.safeWikiPath(prefix.trim())
                ?: throw WikiException("invalid", "invalid wiki prefix")
        }
        return livePages(sp)
            .filter { cleanPrefix.isEmpty() || it.path == cleanPrefix || it.path.startsWith("$cleanPrefix/") }
            .map(::normalizePage)
            .sortedBy { it.path }
    }

    suspend fun getPage(space: String, rawPath: String): WikiPage {
        val sp = normalizeSpace(space)
        val path = normalizePath(rawPath)
        return store.getPage(sp, path)?.let(::normalizePage)
            ?: throw WikiException("not_found", "page $sp/$path not found")
    }

    /** The page at [rawPath], or the one that moved away from there. */
    suspend fun findPage(space: String, rawPath: String): WikiPage {
        var page = getPage(space, rawPath)
        val seen = mutableSetOf<String>()
        while (page.movedTo.isNotEmpty() && seen.add(page.path)) page = getPage(space, page.movedTo)
        return page
    }

    /** Where the pages of [space] went that moved: old path to new path. */
    suspend fun redirects(space: String): Map<String, String> {
        val moved = store.listPages(normalizeSpace(space)).filter { it.movedTo.isNotEmpty() }.associate { it.path to it.movedTo }
        return moved.mapValues { (from, to) ->
            var end = to
            val seen = mutableSetOf(from)
            while (seen.add(end)) end = moved[end] ?: break
            end
        }
    }

    suspend fun order(space: String): WikiOrder = store.getOrder(normalizeSpace(space))

    /** Puts the pages under [rawParent] ("" is the top of the space) in the order of [names], their last path parts. */
    suspend fun setOrder(space: String, rawParent: String, names: List<String>, actorId: String) {
        val sp = normalizeSpace(space)
        val parent = if (rawParent.isBlank()) "" else normalizePath(rawParent)
        writes.withLock(sp) { saveOrder(sp, store.getOrder(sp), parent, names, actorId) }
    }

    private suspend fun saveOrder(space: String, order: WikiOrder, parent: String, names: List<String>, actorId: String) {
        val prefix = if (parent.isEmpty()) "" else "$parent/"
        val there = livePages(space).filter { !WikiFile.isHome(it.path) && it.path.startsWith(prefix) }
            .mapTo(mutableSetOf()) { it.path.removePrefix(prefix).substringBefore('/') }
        val next = order + (parent to names.distinct().filter { it in there })
        if (next != store.getOrder(space)) store.saveOrder(space, next, WikiChange(WikiChange.ORDER, actorId))
    }

    /**
     * The versions of a page, newest first; empty when there never was one. With [onlyPublic], what a page was before
     * it was made public is left out.
     */
    suspend fun history(space: String, rawPath: String, onlyPublic: Boolean = false): List<WikiRevision> {
        val sp = normalizeSpace(space)
        return store.history(sp, normalizePath(rawPath))
            .takeWhile { !onlyPublic || isPublic(it.path) }
            .map { it.copy(at = normalizeTimestamp(it.at)) }
    }

    suspend fun pageAt(space: String, rawPath: String, revision: WikiRevision): WikiPage? =
        store.pageAt(normalizeSpace(space), normalizePath(rawPath), revision)

    /** Makes [revision] the newest version of its page. The versions after it stay in the history. */
    suspend fun restorePage(space: String, rawPath: String, revision: WikiRevision, actorId: String, baseSha: String? = null): WikiPage {
        val sp = normalizeSpace(space)
        val path = normalizePath(rawPath)
        return writes.withLock(sp) {
            val existing = store.getPage(sp, path)?.takeIf { it.movedTo.isEmpty() }
            checkBase(sp, path, existing, baseSha)
            val old = store.pageAt(sp, path, revision)?.takeIf { it.movedTo.isEmpty() }
                ?: throw WikiException("invalid", "the page has no text in this version")
            // A version from before details were kept says nothing about them.
            val details = if (old.authors.isEmpty() && old.updatedAt.isEmpty()) existing ?: old else old
            val now = formatEpochMillisIso(nowMillis())
            val page = (existing ?: old).copy(
                space = sp,
                path = path,
                bodyMd = old.bodyMd,
                title = details.title,
                kind = details.kind,
                status = details.status,
                tags = details.tags,
                updatedBy = actorId,
                updatedAt = now,
                authors = (existing ?: old).authors.withAuthor(actorId),
            ).let(WikiFile::withSha)
            store.savePage(page, WikiChange(WikiChange.RESTORE, actorId, at = now))
            page
        }
    }

    private fun checkBase(space: String, path: String, existing: WikiPage?, baseSha: String?) {
        if (baseSha.isNullOrBlank() || baseSha == existing?.sha) return
        throw WikiException("stale", if (existing == null) "page $space/$path does not exist" else "page changed since $baseSha (current: ${existing.sha})")
    }

    suspend fun putPage(
        space: String,
        rawPath: String,
        bodyMd: String,
        actorId: String,
        baseSha: String? = null,
        title: String? = null,
        kind: String? = null,
        status: String? = null,
        tags: List<String>? = null,
    ): WikiPage {
        val sp = normalizeSpace(space)
        val path = normalizePath(rawPath)
        return writes.withLock(sp) {
            // A new page can take an address that another one moved away from.
            val existing = store.getPage(sp, path)?.takeIf { it.movedTo.isEmpty() }
            checkBase(sp, path, existing, baseSha)
            if (bodyMd.encodeToByteArray().size > MAX_BODY_BYTES) {
                throw WikiException("too_large", "a page holds at most ${MAX_BODY_BYTES / 1024} KB of text; split it into child pages")
            }
            val now = formatEpochMillisIso(nowMillis())
            // A title that somebody gave the page stays; one that came from its text follows the text.
            val givenTitle = existing?.title?.takeIf { it != WikiFile.titleFrom(path, existing.bodyMd) }
            val resolvedTitle = title?.trim()?.ifEmpty { null } ?: givenTitle ?: WikiFile.titleFrom(path, bodyMd)
            val page = WikiPage(
                space = sp,
                path = path,
                title = resolvedTitle,
                bodyMd = bodyMd,
                sha = "",
                updatedBy = actorId,
                updatedAt = now,
                kind = kind?.trim() ?: existing?.kind.orEmpty(),
                status = status?.trim() ?: existing?.status.orEmpty(),
                tags = tags?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct() ?: existing?.tags.orEmpty(),
                // Unknown for pages from before their dates were kept.
                createdAt = if (existing == null) now else normalizeTimestamp(existing.createdAt),
                authors = existing?.authors.withAuthor(actorId),
                extraFront = existing?.extraFront.orEmpty(),
            ).let(WikiFile::withSha)
            store.savePage(page, WikiChange(if (existing == null) WikiChange.CREATE else WikiChange.UPDATE, actorId, at = now))
            page
        }
    }

    suspend fun deletePage(space: String, rawPath: String, actorId: String, baseSha: String? = null) {
        val sp = normalizeSpace(space)
        val path = normalizePath(rawPath)
        writes.withLock(sp) {
            val existing = store.getPage(sp, path) ?: throw WikiException("not_found", "page $sp/$path not found")
            checkBase(sp, path, existing, baseSha)
            store.deletePage(sp, path, WikiChange(WikiChange.DELETE, actorId, at = formatEpochMillisIso(nowMillis())))
        }
    }

    /**
     * Moves a page and the pages under it. The old addresses lead to the new ones. [order] is the wanted order of the
     * names in the page's new place, or null to leave it as it is.
     */
    suspend fun movePage(
        space: String,
        fromPath: String,
        toPath: String,
        actorId: String,
        baseSha: String? = null,
        order: List<String>? = null,
    ): WikiPage {
        val sp = normalizeSpace(space)
        val src = normalizePath(fromPath)
        val dst = normalizePath(toPath)
        if (WikiFile.isHome(src) || WikiFile.isHome(dst)) throw WikiException("invalid", "the first page of a space can't move, and no page can take its place")
        if (dst == src || dst.startsWith("$src/")) throw WikiException("invalid", "a page can't move to itself or under itself")
        return writes.withLock(sp) {
            val existing = store.getPage(sp, src)?.takeIf { it.movedTo.isEmpty() }
            val under = livePages(sp).map { it.path }.filter { it.startsWith("$src/") }.sorted()
            if (existing == null && under.isEmpty()) throw WikiException("not_found", "page $sp/$src not found")
            checkBase(sp, src, existing, baseSha)
            val moves = (listOfNotNull(existing?.path) + under).associateWith { dst + it.removePrefix(src) }
            for (to in moves.values) {
                if (store.getPage(sp, to)?.movedTo?.isEmpty() == true && to !in moves) {
                    throw WikiException("exists", "destination $sp/$to already exists")
                }
            }
            val now = formatEpochMillisIso(nowMillis())
            // Read them all first: a page that can't be read must not leave the others half moved.
            val pages = moves.keys.map { store.getPage(sp, it) ?: throw WikiException("not_found", "page $sp/$it not found") }
            val moved = pages.map { page ->
                val to = moves.getValue(page.path)
                val change = WikiChange(WikiChange.MOVE, actorId, movedFrom = page.path, at = now)
                val new = page.copy(
                    path = to,
                    // Moving is not editing: who changed it last, and when, stay.
                    title = if (page.title == WikiFile.titleFromPath(page.path) && page.title == WikiFile.titleFrom(page.path, page.bodyMd)) WikiFile.titleFrom(to, page.bodyMd) else page.title,
                ).let(WikiFile::withSha)
                store.savePage(new, change)
                if (isPublic(page.path) && !isPublic(to)) {
                    // The new address of a page that is no longer public is not for everyone to see.
                    store.deletePage(sp, page.path, change.copy(action = WikiChange.DELETE, movedFrom = ""))
                } else {
                    val redirect = WikiPage(
                        space = sp, path = page.path, title = page.title, bodyMd = "", sha = "",
                        updatedBy = actorId, updatedAt = now, createdAt = now, movedTo = to, authors = listOf(actorId),
                    ).let(WikiFile::withSha)
                    store.savePage(redirect, change.copy(action = WikiChange.REDIRECT, movedFrom = ""))
                }
                new
            }
            val oldOrder = store.getOrder(sp)
            val newOrder = oldOrder.moved(src, dst)
            val parent = dst.substringBeforeLast('/', "")
            if (order != null) saveOrder(sp, newOrder, parent, order, actorId)
            else if (newOrder != oldOrder) store.saveOrder(sp, newOrder, WikiChange(WikiChange.ORDER, actorId, at = now))
            // What moved can be a path that only has pages under it.
            moved.firstOrNull { it.path == dst } ?: WikiPage(space = sp, path = dst, title = WikiFile.titleFromPath(dst), bodyMd = "", sha = "")
        }
    }

    private fun isPublic(path: String): Boolean = path == "public" || path.startsWith("public/")

    suspend fun search(query: String, space: String? = null): List<WikiPage> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val sp = if (space.isNullOrBlank()) null else normalizeSpace(space)
        return livePages(sp)
            .filter {
                it.path.lowercase().contains(q) ||
                    it.title.lowercase().contains(q) ||
                    it.bodyMd.lowercase().contains(q)
            }
            .map(::normalizePage)
            .sortedBy { it.path }
    }

    suspend fun allPages(): List<WikiPage> = livePages().map(::normalizePage)

    suspend fun recent(limit: Int = 12): List<WikiPage> =
        livePages()
            .map(::normalizePage)
            .sortedWith(compareByDescending<WikiPage> { it.updatedAt }.thenBy { it.path })
            .take(limit.coerceIn(1, 50))

    private fun List<String>?.withAuthor(id: String): List<String> = orEmpty().filter { it != id } + listOf(id).filter { it.isNotBlank() }

    private companion object {
        const val MAX_BODY_BYTES = 64 * 1024
    }
}
