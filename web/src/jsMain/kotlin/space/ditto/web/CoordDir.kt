package space.ditto.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Which ids are coordinators and which runtime they run on, from /api/coordinators. Read once per page load and
 * merged into the people directory, so self-registered coordinators (not in sys/people yet) still show as 🤖 with
 * their runtime's brand mark (owner 15:55).
 */
object CoordDir {
    /** coordinator id -> runtime kind: claude | codex | antigravity | other. */
    var kinds: Map<String, String> by mutableStateOf(emptyMap())
        private set
    /** Former coordinator id -> current id (renamed coordinators, owner 16:28). */
    var renamed: Map<String, String> by mutableStateOf(emptyMap())
        private set

    /** The current id for [id] (itself unless it is a former coordinator id). */
    fun canon(id: String) = renamed[id] ?: id

    /** [text] with @former-id mentions rewritten to the current ids. */
    fun canonText(text: String): String = if (renamed.isEmpty() || '@' !in text) text else
        Regex("@([A-Za-z0-9_.-]+)").replace(text) { m -> renamed[m.groupValues[1]]?.let { "@$it" } ?: m.value }

    suspend fun load(): List<Coord> {
        val cs = (api("GET", "/api/coordinators").coordinators as Array<dynamic>).map(::parseCoord)
        renamed = cs.flatMap { c -> c.aliases.map { it to c.id } }.toMap()
        kinds = cs.associate { it.id to kindOf(it) } + renamed.mapValues { (_, id) -> cs.first { it.id == id }.let(::kindOf) }
        return cs
    }

    /** Runtime kind, then runtime id, then the id's suffix (card-studio-claude), so a brand logo always shows. */
    private fun kindOf(c: Coord): String = listOf(c.runtimeKind, c.runtime, c.id.substringAfterLast('-')).map(::brandKind)
        .firstOrNull { it in space.ditto.web.ui.BRAND_SVG } ?: brandKind(c.runtimeKind.ifEmpty { c.runtime })

    fun brandKind(k: String): String {
        val s = k.lowercase()
        return when {
            s.startsWith("claude") -> "claude"
            s.startsWith("codex") -> "codex"
            s.startsWith("antigravity") || s.startsWith("agy") -> "antigravity"
            else -> s
        }
    }

    /** Best guess when the directory doesn't know the id yet. */
    fun looksLikeCoordinator(id: String) = id.endsWith("-coord") || id.endsWith("-codex") || id.endsWith("-claude") || id.endsWith("-antigravity")
}
