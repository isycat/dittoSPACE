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

    suspend fun load(): List<Coord> {
        val cs = (api("GET", "/api/coordinators").coordinators as Array<dynamic>).map(::parseCoord)
        kinds = cs.associate { it.id to brandKind(it.runtimeKind.ifEmpty { it.runtime }) }
        return cs
    }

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
