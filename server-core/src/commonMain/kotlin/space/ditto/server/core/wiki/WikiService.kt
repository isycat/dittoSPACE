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

/** What a save or delete does to a page, for the commit in the data repo. */
data class WikiChange(val action: String, val by: String) {
    fun message(space: String, path: String): String {
        val who = by.filterNot { it.isISOControl() }.trim()
        return "wiki($space): $action $path" + if (who.isEmpty()) "" else "\n\n$AUTHOR_LINE$who"
    }

    companion object {
        /** Commits are made by the server, so the person or robot behind one is named in its message. */
        const val AUTHOR_LINE = "Wiki-Author: "
    }
}

class WikiException(val code: String, override val message: String) : RuntimeException(message)

interface WikiStore {
    suspend fun listPages(space: String? = null): List<WikiPage>
    suspend fun getPage(space: String, path: String): WikiPage?
    suspend fun savePage(page: WikiPage, change: WikiChange)
    suspend fun deletePage(space: String, path: String, change: WikiChange): Boolean
}

class InMemoryWikiStore : WikiStore {
    private val pages = SharedMap<Pair<String, String>, WikiPage>()

    override suspend fun listPages(space: String?): List<WikiPage> =
        if (space.isNullOrBlank()) pages.values
        else pages.values.filter { it.space == space }

    override suspend fun getPage(space: String, path: String): WikiPage? = pages[space to path]
    override suspend fun savePage(page: WikiPage, change: WikiChange) {
        pages[page.space to page.path] = page
    }

    override suspend fun deletePage(space: String, path: String, change: WikiChange): Boolean =
        pages.remove(space to path) != null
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

    suspend fun listSpaces(): List<WikiSpaceInfo> =
        store.listPages()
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
        return store.listPages(sp)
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
            val existing = store.getPage(sp, path)
            if (existing != null) {
                if (!baseSha.isNullOrBlank() && baseSha != existing.sha) {
                    throw WikiException("stale", "page changed since $baseSha (current: ${existing.sha})")
                }
            } else if (!baseSha.isNullOrBlank()) {
                throw WikiException("stale", "page does not exist")
            }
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
                movedTo = existing?.movedTo.orEmpty(),
                authors = existing?.authors.withAuthor(actorId),
                extraFront = existing?.extraFront.orEmpty(),
            ).let(WikiFile::withSha)
            store.savePage(page, WikiChange(if (existing == null) "create" else "update", actorId))
            page
        }
    }

    suspend fun deletePage(space: String, rawPath: String, actorId: String, baseSha: String? = null) {
        val sp = normalizeSpace(space)
        val path = normalizePath(rawPath)
        writes.withLock(sp) {
            val existing = store.getPage(sp, path) ?: throw WikiException("not_found", "page $sp/$path not found")
            if (!baseSha.isNullOrBlank() && baseSha != existing.sha) {
                throw WikiException("stale", "page changed since $baseSha")
            }
            store.deletePage(sp, path, WikiChange("delete", actorId))
        }
    }

    suspend fun movePage(space: String, fromPath: String, toPath: String, actorId: String, baseSha: String? = null): WikiPage {
        val sp = normalizeSpace(space)
        val src = normalizePath(fromPath)
        val dst = normalizePath(toPath)
        return writes.withLock(sp) {
            val existing = store.getPage(sp, src) ?: throw WikiException("not_found", "page $sp/$src not found")
            if (!baseSha.isNullOrBlank() && baseSha != existing.sha) {
                throw WikiException("stale", "page changed since $baseSha")
            }
            if (store.getPage(sp, dst) != null) {
                throw WikiException("exists", "destination $sp/$dst already exists")
            }
            val now = formatEpochMillisIso(nowMillis())
            val moved = existing.copy(
                path = dst,
                sha = "",
                updatedBy = actorId,
                updatedAt = now,
                createdAt = normalizeTimestamp(existing.createdAt),
                authors = existing.authors.withAuthor(actorId),
            ).let(WikiFile::withSha)
            store.savePage(moved, WikiChange("move $src to", actorId))
            store.deletePage(sp, src, WikiChange("move to $dst from", actorId))
            moved
        }
    }

    suspend fun search(query: String, space: String? = null): List<WikiPage> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val sp = if (space.isNullOrBlank()) null else normalizeSpace(space)
        return store.listPages(sp)
            .filter {
                it.path.lowercase().contains(q) ||
                    it.title.lowercase().contains(q) ||
                    it.bodyMd.lowercase().contains(q)
            }
            .map(::normalizePage)
            .sortedBy { it.path }
    }

    suspend fun allPages(): List<WikiPage> = store.listPages().map(::normalizePage)

    suspend fun recent(limit: Int = 12): List<WikiPage> =
        store.listPages()
            .map(::normalizePage)
            .sortedWith(compareByDescending<WikiPage> { it.updatedAt }.thenBy { it.path })
            .take(limit.coerceIn(1, 50))

    private fun List<String>?.withAuthor(id: String): List<String> = orEmpty().filter { it != id } + listOf(id).filter { it.isNotBlank() }

    private companion object {
        const val MAX_BODY_BYTES = 64 * 1024
    }
}
