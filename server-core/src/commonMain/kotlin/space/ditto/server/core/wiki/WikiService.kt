package space.ditto.server.core.wiki

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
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
)

class WikiException(val code: String, override val message: String) : RuntimeException(message)

interface WikiStore {
    suspend fun listPages(space: String? = null): List<WikiPage>
    suspend fun getPage(space: String, path: String): WikiPage?
    suspend fun savePage(page: WikiPage)
    suspend fun deletePage(space: String, path: String): Boolean
}

class InMemoryWikiStore : WikiStore {
    private val pages = SharedMap<Pair<String, String>, WikiPage>()

    override suspend fun listPages(space: String?): List<WikiPage> =
        if (space.isNullOrBlank()) pages.values
        else pages.values.filter { it.space == space }

    override suspend fun getPage(space: String, path: String): WikiPage? = pages[space to path]
    override suspend fun savePage(page: WikiPage) {
        pages[page.space to page.path] = page
    }

    override suspend fun deletePage(space: String, path: String): Boolean =
        pages.remove(space to path) != null
}

class WikiService(
    private val store: WikiStore,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private fun normalizeSpace(raw: String): String =
        SecurityValidators.safePathSegment(raw.trim())
            ?: throw WikiException("invalid", "invalid wiki space")

    private fun normalizePath(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "home"
        return SecurityValidators.safeWikiPath(trimmed)
            ?: throw WikiException("invalid", "invalid wiki path")
    }

    private fun extractTitle(path: String, bodyMd: String): String {
        for (line in bodyMd.lineSequence()) {
            val t = line.trim()
            if (t.startsWith("# ")) return t.removePrefix("# ").trim()
        }
        return path.substringAfterLast('/').replace('-', ' ').replaceFirstChar { it.uppercase() }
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
        val existing = store.getPage(sp, path)
        if (existing != null) {
            if (!baseSha.isNullOrBlank() && baseSha != existing.sha) {
                throw WikiException("stale", "page changed since $baseSha (current: ${existing.sha})")
            }
        } else if (!baseSha.isNullOrBlank()) {
            throw WikiException("stale", "page does not exist")
        }
        val now = formatEpochMillisIso(nowMillis())
        val resolvedTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: extractTitle(path, bodyMd)
        val page = WikiPage(
            space = sp,
            path = path,
            title = resolvedTitle,
            bodyMd = bodyMd,
            sha = "w-$now-${bodyMd.length}",
            updatedBy = actorId,
            updatedAt = now,
            kind = kind?.trim() ?: existing?.kind.orEmpty(),
            status = status?.trim() ?: existing?.status.orEmpty(),
            tags = tags?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct() ?: existing?.tags.orEmpty(),
            createdAt = existing?.createdAt?.let(::normalizeTimestamp)?.ifBlank { now } ?: now,
            movedTo = existing?.movedTo.orEmpty(),
        )
        store.savePage(page)
        return page
    }

    suspend fun deletePage(space: String, rawPath: String, baseSha: String? = null) {
        val sp = normalizeSpace(space)
        val path = normalizePath(rawPath)
        val existing = store.getPage(sp, path) ?: throw WikiException("not_found", "page $sp/$path not found")
        if (!baseSha.isNullOrBlank() && baseSha != existing.sha) {
            throw WikiException("stale", "page changed since $baseSha")
        }
        store.deletePage(sp, path)
    }

    suspend fun movePage(space: String, fromPath: String, toPath: String, actorId: String, baseSha: String? = null): WikiPage {
        val sp = normalizeSpace(space)
        val src = normalizePath(fromPath)
        val dst = normalizePath(toPath)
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
            sha = "w-$now-mv",
            updatedBy = actorId,
            updatedAt = now,
            createdAt = normalizeTimestamp(existing.createdAt),
        )
        store.deletePage(sp, src)
        store.savePage(moved)
        return moved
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
}
