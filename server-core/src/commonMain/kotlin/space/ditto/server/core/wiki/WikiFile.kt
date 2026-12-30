package space.ditto.server.core.wiki

import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.YamlSubset
import space.ditto.server.core.git.gitBlobSha
import space.ditto.server.core.normalizeTimestamp

/**
 * How a wiki page is written to its file (docs/spec.md §2.10): YAML front matter with everything about the page,
 * then its text. The hosted server (data repo) and a local vault use the same files at the same paths.
 */
object WikiFile {
    /** The path of a space's first page. Its file is `_home.md`; older ones are called `home.md`. */
    const val HOME = "home"

    private val FRONT_KEYS = setOf("title", "kind", "status", "tags", "created", "updated", "authors", "moved_to")

    /**
     * The file of a page under the wiki's root. Public pages (`public` and `public/…`) are under `public/<space>/`,
     * so that `wiki/public` can be a git submodule of its own.
     */
    fun pathOf(space: String, path: String): String = when {
        path == "public" -> "public/$space/home.md"
        path.startsWith("public/") -> "public/$space/${path.removePrefix("public/")}.md"
        isHome(path) -> "$space/_home.md"
        else -> "$space/$path.md"
    }

    fun orderPathOf(space: String): String = "$space/${WikiOrderFile.NAME}"

    /** The space whose page order is in the file [rel] under the wiki's root, or null. */
    fun orderAt(rel: String): String? = split(rel)?.takeIf { it.second == WikiOrderFile.NAME }?.first

    /** The space and path of the page in the file [rel] under the wiki's root, or null when it is not a page. */
    fun pageAt(rel: String): Pair<String, String>? {
        if (!rel.endsWith(".md", ignoreCase = true)) return null
        val clean = rel.dropLast(".md".length)
        if (clean.startsWith("public/")) {
            val (space, sub) = split(clean.removePrefix("public/")) ?: return null
            return space to (if (sub == "home") "public" else "public/$sub")
        }
        val (space, path) = split(clean) ?: return null
        return space to (if (isHome(path)) HOME else path)
    }

    private fun split(raw: String): Pair<String, String>? {
        val slash = raw.indexOf('/')
        return if (slash <= 0 || slash >= raw.lastIndex) null else raw.substring(0, slash) to raw.substring(slash + 1)
    }

    fun isHome(path: String): Boolean = path.isBlank() || path == HOME || path == "_home"

    /** [page] with the sha its file gets. */
    fun withSha(page: WikiPage): WikiPage = page.copy(sha = gitBlobSha(render(page)))

    fun render(page: WikiPage): String = buildString {
        val written = mutableSetOf<String>()
        fun put(key: String, value: String) {
            if (value.isBlank()) return
            written += key
            append(key).append(": ").append(value).append('\n')
        }
        fun putAll(key: String, values: List<String>) {
            val clean = values.map(::oneLine).filter { it.isNotEmpty() }.distinct()
            if (clean.isEmpty()) return
            written += key
            append(key).append(":\n")
            for (v in clean) append("  - ").append(GitHubBacklogStore.yamlQuoteIfNeeded(v)).append('\n')
        }
        append("---\n")
        // Always there, so that a text that itself starts with `---` is never taken for front matter.
        put("title", scalar(page.title).ifBlank { "''" })
        put("kind", scalar(page.kind))
        put("status", scalar(page.status))
        putAll("tags", page.tags)
        put("created", date(page.createdAt))
        put("updated", date(page.updatedAt))
        putAll("authors", page.authors)
        put("moved_to", scalar(page.movedTo))
        for ((key, lines) in page.extraFront) if (key !in written) for (line in lines) append(line).append('\n')
        append("---\n")
        append(page.bodyMd)
    }

    fun parse(space: String, path: String, sha: String, raw: String): WikiPage {
        val front = frontMatter(raw)
        val body = if (front == null) raw else raw.substring(front.second)
        val blocks = front?.first.orEmpty()
        val values = blocks.filterKeys { it in FRONT_KEYS }.mapValues { (_, lines) -> readValue(lines) }
        fun scalar(key: String): String = values[key] as? String ?: ""
        fun list(key: String): List<String> = when (val v = values[key]) {
            is List<*> -> v.filterIsInstance<String>()
            is String -> listOf(v)
            else -> emptyList()
        }.filter { it.isNotBlank() }.distinct()

        val authors = list("authors")
        return WikiPage(
            space = space,
            path = path,
            title = scalar("title").ifBlank { titleFrom(path, body) },
            bodyMd = body,
            sha = sha,
            updatedBy = authors.lastOrNull().orEmpty(),
            updatedAt = normalizeTimestamp(scalar("updated")),
            kind = scalar("kind"),
            status = scalar("status"),
            tags = list("tags"),
            createdAt = normalizeTimestamp(scalar("created")),
            movedTo = scalar("moved_to"),
            authors = authors,
            // What this server does not read stays in the file as it is.
            extraFront = blocks.filterKeys { it !in FRONT_KEYS || values[it] == null },
        )
    }

    /** The title of a page that was not given one: its first `#` heading, else the last part of its path. */
    fun titleFrom(path: String, bodyMd: String): String {
        var fence: String? = null
        for (line in bodyMd.lineSequence()) {
            val t = line.trim()
            val mark = if (t.startsWith("```")) "```" else if (t.startsWith("~~~")) "~~~" else null
            if (mark != null) {
                if (fence == null) fence = mark else if (fence == mark) fence = null
            } else if (fence == null && t.startsWith("# ")) {
                return t.removePrefix("# ").trim()
            }
        }
        return titleFromPath(path)
    }

    fun titleFromPath(path: String): String =
        if (isHome(path)) "Home" else path.substringAfterLast('/').replace('-', ' ').replaceFirstChar { it.uppercase() }

    /** The front matter's lines per key, and where the text after it starts. Null when [raw] has none. */
    private fun frontMatter(raw: String): Pair<Map<String, List<String>>, Int>? {
        val lines = mutableListOf<String>()
        var pos = 0
        while (pos < raw.length) {
            val end = raw.indexOf('\n', pos).let { if (it < 0) raw.length else it }
            val line = raw.substring(pos, end).trimEnd()
            pos = minOf(end + 1, raw.length)
            if (lines.isEmpty() && line != "---") return null
            if (lines.isNotEmpty() && line == "---") {
                val front = lines.drop(1)
                // A text may start with a line of dashes too.
                if (front.any { it.isNotBlank() && it[0] !in " \t-#" && !KEY_LINE.containsMatchIn(it) }) return null
                val blocks = GitHubBacklogStore.frontMatterBlocks(front)
                return if (blocks.isEmpty()) null else blocks to pos
            }
            lines += line
        }
        return null
    }

    private val KEY_LINE = Regex("^[A-Za-z_][A-Za-z0-9_ -]*:( |$)")

    /** The value of a key, "" when it has none, or null when it is written in a way this does not read. */
    private fun readValue(lines: List<String>): Any? =
        if (lines.first().substringAfter(':').isBlank() && lines.drop(1).all { it.isBlank() }) "" else YamlSubset.parseValue(lines)

    private fun scalar(raw: String): String = oneLine(raw).let { if (it.isEmpty()) "" else GitHubBacklogStore.yamlQuoteIfNeeded(it) }

    /** Dates stay without quotes, so that other tools (Obsidian) read them as dates. */
    private fun date(raw: String): String = normalizeTimestamp(raw).let { if (DATE.matches(it)) it else scalar(it) }

    private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}[T ]?[0-9:.]*Z?$")

    private fun oneLine(raw: String): String =
        raw.map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }.joinToString("").trim()
}
