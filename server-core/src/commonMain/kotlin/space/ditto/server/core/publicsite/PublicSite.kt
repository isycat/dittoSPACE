package space.ditto.server.core.publicsite

import space.ditto.core.ImageUrls
import space.ditto.core.ProjectDto
import space.ditto.server.core.SharedMap
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.wiki.WikiException
import space.ditto.server.core.wiki.WikiPage
import space.ditto.server.core.wiki.WikiService
import space.ditto.server.core.wiki.orderedPaths

internal fun shortHash(text: String): String =
    Rs256Verifier.sha256(text.encodeToByteArray()).take(12).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

/** What strangers get to know about how far something is. */
enum class PublicState(val label: String) { PLANNED("Planned"), ACTIVE("In progress"), DONE("Done") }

/** An item as anybody may read it: no comments, people, tags, links or priority. */
class PublicItem(val id: String, val title: String, val state: PublicState, val roadmap: String, val updatedAt: String)

/** A roadmap entry as anybody may read it. Its description and progress are the team's: they tell of items that aren't public. */
class PublicEntry(val title: String, val state: PublicState, val target: String, val doneAt: String, val items: List<PublicItem>, slug: String = "") {
    /** For links to it. The slug itself can still hold an older title. */
    val anchor: String = "e-" + shortHash(slug).take(8)
}
class PublicSection(val name: String, val entries: List<PublicEntry>)

/** A place in the public wiki. [path] is without the leading `public/`. Without a [page] it only holds pages. */
class PublicPlace(val path: String, val title: String, val page: WikiPage?)

/** A page or picture, ready to send. */
class PublicBody(val text: String, val etag: String, val at: Long)

/**
 * Everything the public site may know. It reads only through here, so what is not public can't get any further. It answers
 * from the server's memory, never looks at who is asking, and gives everybody the same.
 */
class PublicSite(
    private val backlog: BacklogService,
    private val roadmap: RoadmapService,
    private val wiki: WikiService,
    private val accessControl: AccessControl,
    /** `https://…` of this installation, without a slash at the end. */
    val origin: String = "",
    /** Its other address, if it has one. Links and pictures in older texts can start with it. */
    otherOrigin: String? = null,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private val origins = listOfNotNull(origin, otherOrigin).filter { it.isNotEmpty() }.sortedByDescending { it.length }

    /** [url] without the address of this installation, or as it is when it leads elsewhere. */
    private fun ownPath(url: String): String {
        val own = origins.firstOrNull { url == it || url.startsWith("$it/") } ?: return url
        return url.removePrefix(own).ifEmpty { "/" }
    }

    private val bodies = SharedMap<String, PublicBody>()

    /** The projects somebody put on the public site. */
    suspend fun projects(): List<ProjectDto> = backlog.listProjects().filter { it.publicSite && !isPrivate(it) }.sortedBy { it.name.lowercase() }

    /** Null for every project that strangers may not know of, whatever the reason. With [preview] also one that isn't on the site yet. */
    suspend fun project(id: String, preview: Boolean = false): ProjectDto? =
        backlog.listProjects().firstOrNull { it.id == id && (preview || it.publicSite) }?.takeUnless { isPrivate(it) }

    private suspend fun isPrivate(project: ProjectDto) = accessControl.isProjectPrivate(project.id, project.private)

    suspend fun items(project: ProjectDto): List<PublicItem> =
        backlog.publicItems(project.id).mapNotNull(::publicItem).sortedWith(compareBy<PublicItem> { ORDER.indexOf(it.state) }.thenByDescending { it.updatedAt })

    private fun publicItem(item: ItemRecord): PublicItem? {
        val state = when (item.state) {
            "in_progress", "review", "blocked" -> PublicState.ACTIVE
            "done" -> PublicState.DONE
            "dropped", "wontfix" -> return null
            else -> PublicState.PLANNED
        }
        return PublicItem(item.id, item.title.ifBlank { item.id }, state, item.roadmap, item.updatedAt)
    }

    /** The item and its text, or null when it isn't public. */
    suspend fun item(project: ProjectDto, id: String): Pair<PublicItem, String>? {
        // Looked up in the list first, so that asking for made-up ids never makes the server ask GitHub.
        if (backlog.publicItems(project.id).none { it.id == id }) return null
        val item = try {
            backlog.getItem(project.id, id)
        } catch (e: BacklogException) {
            if (e.code == "not_found") return null else throw e
        }
        if (!item.isPublic || !item.approved) return null
        return publicItem(item)?.let { it to withoutLog(item.bodyMd) }
    }

    /** The sections of the roadmap in the team's order, or null when the project has none. */
    suspend fun sections(project: ProjectDto): List<PublicSection>? {
        if (!project.roadmapEnabled) return null
        val items = items(project).filter { it.roadmap.isNotBlank() }.groupBy { it.roadmap }
        val entries = roadmap.list(project.id, "all").mapNotNull { e ->
            val state = when (e.state) {
                "planned" -> PublicState.PLANNED
                "active" -> PublicState.ACTIVE
                "done" -> PublicState.DONE
                else -> return@mapNotNull null
            }
            e.section to PublicEntry(e.title, state, e.target, e.doneAt.take(10), items[e.slug].orEmpty(), e.slug)
        }
        if (entries.isEmpty()) return null
        return entries.groupBy({ it.first }, { it.second }).map { (name, list) -> PublicSection(name, list.sortedBy { it.state == PublicState.DONE }) }
    }

    /** The pages under `public/` in the order of the wiki, each with the places above it. */
    suspend fun places(project: ProjectDto): List<PublicPlace> {
        val pages = try {
            wiki.tree(project.id, "public")
        } catch (e: WikiException) {
            if (e.code == "invalid") return emptyList() else throw e
        }.filter { it.path == "public" || it.path.startsWith("public/") }.associateBy { it.path }
        val paths = pages.keys.flatMapTo(linkedSetOf()) { path -> path.indices.filter { path[it] == '/' }.map { path.substring(0, it) } + path }
        return orderedPaths(paths, wiki.order(project.id)).filter { it != "public" || it in pages }.map { path ->
            val short = path.removePrefix("public").trimStart('/')
            val name = path.substringAfterLast('/').replace('-', ' ').replaceFirstChar { it.uppercase() }
            PublicPlace(short, pages[path]?.title?.ifBlank { null } ?: name, pages[path])
        }
    }

    /** Whether a public page or item of [project] shows the picture [name], as `2026-….png`. */
    suspend fun showsPicture(project: ProjectDto, name: String): Boolean {
        fun shows(text: String) = PICTURE.findAll(origins.fold(text) { t, o -> t.replace("$o/img/", " /img/") }).any { it.groupValues[1] == name }
        return places(project).any { shows(it.page?.bodyMd.orEmpty()) } ||
            items(project).any { shows(item(project, it.id)?.second.orEmpty()) }
    }

    suspend fun links(project: ProjectDto, base: String, pagePath: String? = null): PublicLinks {
        val pages = places(project).filter { it.page != null }.mapTo(HashSet()) { it.path }
        val moved = wiki.redirects(project.id).filterKeys { it.startsWith("public/") }
        val items = items(project).mapTo(HashSet()) { it.id }
        val home = "$base/${project.id}"
        return object : PublicLinks {
            private fun wikiPage(path: String): String? {
                val full = if (path.isEmpty()) "public" else "public/$path"
                val now = (moved[full] ?: full).removePrefix("public").trimStart('/')
                return if (now in pages) "$home/wiki/$now".trimEnd('/') else null
            }

            override fun item(id: String): String? = if (id in items) "$home/items/$id" else null

            override fun page(name: String): String? {
                val path = name.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/")
                return if (path == "public" || path.startsWith("public/")) wikiPage(path.removePrefix("public").trimStart('/')) else null
            }

            override fun link(href: String): String? {
                val here = ownPath(href)
                if (here.startsWith("https://") || here.startsWith("http://") || here.startsWith("mailto:")) return here
                if (':' in here || here.startsWith("//") || here.isBlank()) return null
                val fragment = here.substringAfter('#', "").let { if (it.isEmpty()) "" else "#$it" }
                val path = here.substringBefore('#').substringBefore('?')
                if (path.startsWith("/")) {
                    val parts = path.trim('/').split('/')
                    if (parts.first() == "public") return base.substringBefore("/public") + here
                    if (parts.getOrNull(0) != "p" || parts.getOrNull(1) != project.id) return null
                    return when (parts.getOrNull(2)) {
                        "wiki" -> page(parts.drop(3).joinToString("/"))?.plus(fragment)
                        "items" -> parts.getOrNull(3)?.let { item(it.uppercase()) }
                        "roadmap" -> if (project.roadmapEnabled) "$home/roadmap" else null
                        else -> null
                    }
                }
                if (pagePath == null) return null
                // `other-page`, `./other-page.md` and `../other-page` count from the page's own directory.
                val parts = (if (pagePath.isEmpty()) "public" else "public/$pagePath").split('/').dropLast(1).toMutableList()
                for (part in path.removeSuffix(".md").split('/')) when (part) {
                    "", "." -> {}
                    ".." -> parts.removeLastOrNull()
                    else -> parts += part
                }
                return page(parts.joinToString("/"))?.plus(fragment)
            }

            override fun picture(src: String): String? {
                return OWN_PICTURE.matchEntire(ownPath(src))?.let { "$home/img/${it.groupValues[1]}" }
            }
        }
    }

    /**
     * What [make] made for [key], made again after [KEEP_MILLIS]. Only pages that exist are kept, so made-up addresses
     * can't fill the memory. Ask [project] and [item] first: they say at once when something is no longer public.
     */
    suspend fun cached(key: String, make: suspend () -> String): PublicBody {
        val now = nowMillis()
        bodies[key]?.takeIf { now - it.at < KEEP_MILLIS }?.let { return it }
        val text = make()
        bodies.removeIf { _, old -> now - old.at >= KEEP_MILLIS }
        return PublicBody(text, "\"${shortHash(text)}\"", now).also { bodies[key] = it }
    }

    companion object {
        /** How many entries the project's page and the readme picture show. */
        private const val FIRST_ENTRIES = 8

        /** What comes next on the roadmap, and how many more there are. When all is done, what was done last. */
        fun next(sections: List<PublicSection>): Pair<List<PublicEntry>, Int> {
            val all = sections.flatMap { it.entries }
            val open = all.filter { it.state != PublicState.DONE }.sortedBy { it.state != PublicState.ACTIVE }
            val list = open.ifEmpty { all.sortedByDescending { it.doneAt } }
            return list.take(FIRST_ENTRIES) to (list.size - FIRST_ENTRIES).coerceAtLeast(0)
        }

        private const val KEEP_MILLIS = 30_000L
        private val ORDER = listOf(PublicState.ACTIVE, PublicState.PLANNED, PublicState.DONE)
        private val PICTURE = Regex("(?<![\\w/.:-])/img/(\\d{4}-[0-9a-f]{32}\\.(?:png|jpg|jpeg|webp|gif))\\b")
        private val OWN_PICTURE = Regex("(?=${ImageUrls.GENERAL}$)/img/(.+)")

        /** Older items and entries hold who did what at the end of their text. */
        internal fun withoutLog(text: String): String {
            val lines = text.lines()
            val log = lines.indexOfFirst { it.trimEnd() == "## Log" }
            return if (log < 0) text else lines.take(log).joinToString("\n").trimEnd()
        }
    }
}
