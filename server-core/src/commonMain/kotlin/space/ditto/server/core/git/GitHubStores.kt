package space.ditto.server.core.git

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import space.ditto.core.ProjectDto
import space.ditto.server.core.backlog.BacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.wiki.WikiPage
import space.ditto.server.core.wiki.WikiStore

/**
 * Serialized background pusher so GitHub data repo commits never block
 * HTTP/MCP interactions (DS-23).
 */
private class AsyncGitPusher {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (job in queue) {
                runCatching { job() }
            }
        }
    }

    fun enqueue(job: suspend () -> Unit) {
        queue.trySend(job)
    }
}

/**
 * GitHub data-repo backed [WikiStore] (`wiki/{space}/{path}.md`) with
 * write-through in-memory caching and non-blocking background GitHub pushes (DS-23).
 */
class GitHubWikiStore(
    private val gh: GitHubClient,
    private val rootPrefix: String = "wiki",
) : WikiStore {
    private val cache = linkedMapOf<Pair<String, String>, WikiPage>()
    private val pusher = AsyncGitPusher()

    private fun repoPath(space: String, path: String): String =
        "${rootPrefix.trimEnd('/')}/${space.trim('/')}/${path.trim('/')}.md"

    override suspend fun listPages(space: String?): List<WikiPage> =
        if (space.isNullOrBlank()) cache.values.toList()
        else cache.values.filter { it.space == space }

    override suspend fun getPage(space: String, path: String): WikiPage? {
        cache[space to path]?.let { return it }
        val file = gh.getFile(repoPath(space, path)) ?: return null
        val title = file.content.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("# ") }
            ?.removePrefix("# ")
            ?.trim()
            ?: path.substringAfterLast('/')
        val page = WikiPage(
            space = space,
            path = path,
            title = title,
            bodyMd = file.content,
            sha = file.sha,
        )
        cache[space to path] = page
        return page
    }

    override suspend fun savePage(page: WikiPage) {
        val existingSha = cache[page.space to page.path]?.sha
        cache[page.space to page.path] = page
        pusher.enqueue {
            val newSha = gh.putFile(
                path = repoPath(page.space, page.path),
                content = page.bodyMd,
                message = "wiki(${page.space}): update ${page.path}",
                sha = existingSha,
            )
            if (newSha.isNotBlank()) {
                cache[page.space to page.path] = page.copy(sha = newSha)
            }
        }
    }

    override suspend fun deletePage(space: String, path: String): Boolean {
        return cache.remove(space to path) != null
    }
}

/**
 * GitHub data-repo backed [BacklogStore] (`items/{project}/{id}.md`) with
 * YAML frontmatter rendering and write-through caching.
 */
class GitHubBacklogStore(
    private val gh: GitHubClient,
    private val rootPrefix: String = "items",
) : BacklogStore {
    private val projects = linkedMapOf<String, ProjectDto>()
    private val items = linkedMapOf<Pair<String, String>, ItemRecord>()
    private val counters = mutableMapOf<String, Int>()
    private val pusher = AsyncGitPusher()

    private fun itemPath(project: String, id: String): String =
        "${rootPrefix.trimEnd('/')}/$project/$id.md"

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
        val file = gh.getFile(itemPath(project, id)) ?: return null
        val parsed = parseItemMarkdown(project, id, file.sha, file.content)
        items[project to id] = parsed
        return parsed
    }

    override suspend fun saveItem(item: ItemRecord) {
        val existingSha = items[item.project to item.id]?.sha
        val rendered = renderItemMarkdown(item)
        items[item.project to item.id] = item
        pusher.enqueue {
            val newSha = gh.putFile(
                path = itemPath(item.project, item.id),
                content = rendered,
                message = "backlog(${item.project}): update ${item.id}",
                sha = existingSha,
            )
            if (newSha.isNotBlank()) {
                items[item.project to item.id] = item.copy(sha = newSha)
            }
        }
    }

    override suspend fun nextSeq(projectId: String): Int {
        val next = (counters[projectId] ?: 0) + 1
        counters[projectId] = next
        return next
    }

    companion object {
        fun renderItemMarkdown(item: ItemRecord): String = buildString {
            appendLine("---")
            appendLine("id: ${item.id}")
            appendLine("project: ${item.project}")
            appendLine("title: ${item.title}")
            appendLine("kind: ${item.kind}")
            appendLine("state: ${item.state}")
            appendLine("priority: ${item.priority}")
            if (item.assignees.isNotEmpty()) appendLine("assignees: [${item.assignees.joinToString(", ")}]")
            if (item.tags.isNotEmpty()) appendLine("tags: [${item.tags.joinToString(", ")}]")
            appendLine("---")
            appendLine()
            append(item.bodyMd)
        }

        fun parseItemMarkdown(project: String, id: String, sha: String, raw: String): ItemRecord {
            val lines = raw.lines()
            if (lines.firstOrNull()?.trim() != "---") {
                return ItemRecord(id = id, project = project, title = id, bodyMd = raw, sha = sha)
            }
            val endIdx = lines.drop(1).indexOfFirst { it.trim() == "---" }
            if (endIdx < 0) {
                return ItemRecord(id = id, project = project, title = id, bodyMd = raw, sha = sha)
            }
            val meta = mutableMapOf<String, String>()
            for (line in lines.subList(1, endIdx + 1)) {
                val c = line.indexOf(':')
                if (c > 0) {
                    meta[line.substring(0, c).trim()] = line.substring(c + 1).trim()
                }
            }
            val body = lines.drop(endIdx + 2).joinToString("\n").trimStart('\n')
            fun parseList(v: String?): List<String> =
                v?.trim()?.removePrefix("[")?.removeSuffix("]")
                    ?.split(',')
                    ?.map { it.trim().trim('"', '\'') }
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList()

            return ItemRecord(
                id = meta["id"].orEmpty().ifBlank { id },
                project = meta["project"].orEmpty().ifBlank { project },
                title = meta["title"].orEmpty().ifBlank { id },
                kind = meta["kind"].orEmpty().ifBlank { "task" },
                state = meta["state"].orEmpty().ifBlank { "backlog" },
                priority = meta["priority"].orEmpty().ifBlank { "p2" },
                assignees = parseList(meta["assignees"]),
                tags = parseList(meta["tags"]),
                bodyMd = body,
                sha = sha,
            )
        }
    }
}
