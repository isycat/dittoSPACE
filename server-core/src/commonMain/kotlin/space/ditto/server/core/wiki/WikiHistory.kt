package space.ditto.server.core.wiki

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import space.ditto.server.core.CoreJson
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.YamlSubset

/** What a save or delete does to a page. In the data repo it is the message of the commit. */
data class WikiChange(
    val action: String,
    val by: String,
    /** The path the page had before this change, when it moved. */
    val movedFrom: String = "",
    val at: String = "",
) {
    fun message(space: String, path: String): String = buildString {
        append("wiki(").append(space).append("): ").append(action).append(' ').append(path)
        val who = by.filterNot { it.isISOControl() }.trim()
        if (who.isNotEmpty() || movedFrom.isNotEmpty()) append("\n\n")
        if (who.isNotEmpty()) append(AUTHOR_LINE).append(who).append('\n')
        if (movedFrom.isNotEmpty()) append(MOVED_LINE).append(movedFrom).append('\n')
    }.trimEnd()

    companion object {
        const val CREATE = "create"
        const val UPDATE = "update"
        const val DELETE = "delete"
        const val MOVE = "move"
        const val RESTORE = "restore"
        const val REDIRECT = "redirect"
        const val ORDER = "order"

        /** Commits are made by the server, so the person or robot behind one is named in its message. */
        private const val AUTHOR_LINE = "Wiki-Author: "
        private const val MOVED_LINE = "Wiki-Moved-From: "
        private val HEAD = Regex("^wiki\\([^)]*\\): (create|update|delete|move|restore|redirect) .*$")

        /** The change that a commit with [message] made, or null when the server did not make it. */
        fun of(message: String): WikiChange? {
            val lines = message.lines()
            val action = HEAD.matchEntire(lines.first())?.groupValues?.get(1) ?: return null
            fun line(key: String) = lines.firstOrNull { it.startsWith(key) }?.removePrefix(key)?.trim().orEmpty()
            return WikiChange(action, by = line(AUTHOR_LINE), movedFrom = line(MOVED_LINE))
        }
    }
}

/** One earlier or current version of a page. */
data class WikiRevision(
    val id: String,
    /** Who made it, or "" when that was not kept. */
    val by: String,
    val at: String,
    /** One of the actions of [WikiChange], or "" for a change that somebody made in the files themselves. */
    val action: String,
    /** Where the page was then. */
    val path: String,
    val movedFrom: String = "",
    /** What somebody wrote about a change made in the files. */
    val note: String = "",
)

/** The versions of pages for stores that have no git: the last [MAX_REVISIONS] of each page, through [read] and [write]. */
class WikiRevisionLog(
    private val read: (key: Pair<String, String>) -> ByteArray?,
    private val write: (key: Pair<String, String>, content: ByteArray) -> Unit,
) {
    @Serializable
    private data class Entry(
        val id: Int,
        val by: String = "",
        val at: String = "",
        val action: String = "",
        val path: String = "",
        val movedFrom: String = "",
        /** The whole file, or null for a deleted page. */
        val file: String? = null,
    )

    private fun load(key: Pair<String, String>): List<Entry> =
        read(key)?.let { runCatching { CoreJson.decodeFromString<List<Entry>>(it.decodeToString()) }.getOrNull() }.orEmpty()

    /** Notes that the page at [key] went from [before] to [after]; null is no page. */
    fun add(key: Pair<String, String>, before: WikiPage?, after: WikiPage?, change: WikiChange) {
        // The versions from before a move belong to the page at its new path.
        val source = if (change.movedFrom.isEmpty()) key else key.first to change.movedFrom
        var log = load(source)
        val old = before?.let(WikiFile::render)
        if (before != null && log.lastOrNull()?.file != old) {
            // From before versions were kept, or changed in the file itself.
            log = log + Entry(nextId(log), before.updatedBy, before.updatedAt, WikiChange.UPDATE, before.path, file = old)
        }
        log = log + Entry(nextId(log), change.by, change.at, change.action, key.second, change.movedFrom, after?.let(WikiFile::render))
        var size = 0
        val kept = log.takeLast(MAX_REVISIONS).takeLastWhile { e ->
            size += e.file?.length ?: 0
            size <= MAX_CHARS || e.id == log.last().id
        }
        write(key, CoreJson.encodeToString(kept).encodeToByteArray())
    }

    /** Puts [to] in place of the member [from] in the content of a log. */
    fun renamed(content: ByteArray, from: String, to: String): ByteArray? = runCatching {
        val log = CoreJson.decodeFromString<List<Entry>>(content.decodeToString())
        CoreJson.encodeToString(log.map { if (it.by == from) it.copy(by = to) else it }).encodeToByteArray()
    }.getOrNull()

    private fun nextId(log: List<Entry>): Int = (log.lastOrNull()?.id ?: 0) + 1

    /** Newest first. [current] is the page as it is now. */
    fun list(key: Pair<String, String>, current: WikiPage?): List<WikiRevision> {
        val log = load(key)
        val out = log.map { WikiRevision("r${it.id}", it.by, it.at, it.action, it.path, it.movedFrom) }.reversed()
        if (current == null || log.lastOrNull()?.file == WikiFile.render(current)) return out
        return listOf(WikiRevision(CURRENT, current.updatedBy, current.updatedAt, WikiChange.UPDATE, current.path)) + out
    }

    fun page(key: Pair<String, String>, revision: WikiRevision, current: WikiPage?): WikiPage? {
        if (revision.id == CURRENT) return current
        val file = load(key).firstOrNull { "r${it.id}" == revision.id }?.file ?: return null
        return WikiFile.parse(key.first, revision.path, revision.id, file)
    }

    private companion object {
        const val MAX_REVISIONS = 50
        const val MAX_CHARS = 1_000_000

        /** A page that has not been changed since versions are kept. */
        const val CURRENT = "current"
    }
}

/** A line of the difference between two texts: `=` in both, `-` only in the old one, `+` only in the new one. */
data class DiffLine(val op: Char, val text: String)

/** The difference between two texts by line, from their longest common subsequence. */
fun diffLines(old: String, new: String): List<DiffLine> {
    val a = if (old.isEmpty()) emptyList() else old.split('\n')
    val b = if (new.isEmpty()) emptyList() else new.split('\n')
    var start = 0
    while (start < a.size && start < b.size && a[start] == b[start]) start++
    var end = 0
    while (end < a.size - start && end < b.size - start && a[a.size - 1 - end] == b[b.size - 1 - end]) end++
    val n = a.size - start - end
    val m = b.size - start - end
    val out = mutableListOf<DiffLine>()
    for (i in 0 until start) out += DiffLine('=', a[i])
    if (n.toLong() * m > MAX_DIFF_CELLS) {
        for (i in 0 until n) out += DiffLine('-', a[start + i])
        for (j in 0 until m) out += DiffLine('+', b[start + j])
    } else {
        // common[i][j]: how many lines the rests from i and j have in common.
        val width = m + 1
        val common = IntArray((n + 1) * width)
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
            common[i * width + j] = if (a[start + i] == b[start + j]) common[(i + 1) * width + j + 1] + 1
            else maxOf(common[(i + 1) * width + j], common[i * width + j + 1])
        }
        var i = 0
        var j = 0
        while (i < n || j < m) {
            when {
                i < n && j < m && a[start + i] == b[start + j] -> {
                    out += DiffLine('=', a[start + i])
                    i++
                    j++
                }
                j >= m || (i < n && common[(i + 1) * width + j] >= common[i * width + j + 1]) -> out += DiffLine('-', a[start + i++])
                else -> out += DiffLine('+', b[start + j++])
            }
        }
    }
    for (i in a.size - end until a.size) out += DiffLine('=', a[i])
    return out
}

/** Longer rewrites are shown as all old lines, then all new ones. */
private const val MAX_DIFF_CELLS = 2_000_000L

/** The order that people gave the pages of a space: for each parent path ("" is the top) the names under it. */
typealias WikiOrder = Map<String, List<String>>

/** Reads and writes `wiki/<space>/_order.yaml`. */
object WikiOrderFile {
    const val NAME = "_order.yaml"
    private const val TOP = "/"

    fun render(order: WikiOrder): String = buildString {
        for ((parent, names) in order.entries.sortedBy { it.key }) {
            if (names.isEmpty()) continue
            append(quote(parent.ifEmpty { TOP })).append(":\n")
            for (name in names) append("  - ").append(quote(name)).append('\n')
        }
    }

    fun parse(raw: String): WikiOrder =
        GitHubBacklogStore.frontMatterBlocks(raw.lines()).entries.mapNotNull { (key, lines) ->
            val names = (YamlSubset.parseValue(lines) as? List<*>)?.filterIsInstance<String>() ?: return@mapNotNull null
            val parent = GitHubBacklogStore.unquote(key)
            (if (parent == TOP) "" else parent) to names
        }.toMap()

    private fun quote(raw: String) = GitHubBacklogStore.yamlQuoteIfNeeded(raw)
}

/** The page tree in reading order: each page, then the pages under it. Pages that nobody placed come last, by name. */
fun orderedPaths(paths: Collection<String>, order: WikiOrder): List<String> {
    val children = paths.groupBy { it.substringBeforeLast('/', "") }
    val out = mutableListOf<String>()
    fun add(parent: String) {
        val place = order[parent].orEmpty().withIndex().associate { (i, name) -> name to i }
        val here = children[parent].orEmpty().sortedWith(compareBy({ place[it.substringAfterLast('/')] ?: Int.MAX_VALUE }, { it }))
        for (path in here) {
            out += path
            add(path)
        }
    }
    add("")
    return out
}

/** [order] after the pages at and under [from] went to [to]. The page keeps its place when only its name changed. */
fun WikiOrder.moved(from: String, to: String): WikiOrder {
    val fromParent = from.substringBeforeLast('/', "")
    val toParent = to.substringBeforeLast('/', "")
    val oldName = from.substringAfterLast('/')
    val newName = to.substringAfterLast('/')
    val out = linkedMapOf<String, List<String>>()
    for ((parent, names) in this) {
        val key = if (parent == from) to else if (parent.startsWith("$from/")) to + parent.removePrefix(from) else parent
        out[key] = when {
            parent == fromParent && fromParent == toParent -> names.filter { it != newName }.map { if (it == oldName) newName else it }
            parent == fromParent -> names - oldName
            else -> names
        }
    }
    return out.filterValues { it.isNotEmpty() }
}
