package space.ditto.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlin.js.Date

/**
 * Reactive effective permissions for the signed-in user, loaded from `GET /api/access` (global) and
 * `GET /api/access?project=<id>` (project-scoped).
 *
 * UI elements use [can] to decide whether to show an action; the server always enforces every check itself.
 * Never compare `Session.state.role == "owner"` in the UI — always ask [Permissions.can].
 */
object Permissions {
    private val scope = MainScope()
    private val cache = mutableStateMapOf<String, Set<String>>()
    private val loaded = mutableSetOf<String>()
    private val inFlight = mutableSetOf<String>()
    private val fetchedAt = mutableMapOf<String, Double>()
    private var lastSession: String = ""
    private var generation: Int by mutableStateOf(0)

    private const val STALE_MS = 15_000.0

    private fun normalizeProject(project: String?): String {
        val clean = project?.trim()?.lowercase().orEmpty()
        return if (clean.isEmpty() || clean == "_shared" || clean == "shared") "" else clean
    }

    private fun currentSessionKey(): String = when (val s = Session.state) {
        is SessionState.Member -> "${s.user.uid}|${s.mid.orEmpty()}|${s.role}"
        else -> ""
    }

    private fun cacheKey(session: String, projectKey: String): String = "$session|$projectKey"

    /**
     * Whether the signed-in user currently holds [perm] globally or on [project].
     * Always returns `true` when `"ADMIN"` is in effective permissions.
     * In offline demo mode (`Config.demo && !Config.demoApi`), grants all permissions to the demo member.
     */
    fun can(perm: String, project: String? = null): Boolean {
        @Suppress("UNUSED_VARIABLE") val gen = generation
        val session = currentSessionKey()
        if (session.isEmpty()) return false
        if (Config.demo && !Config.demoApi) return true

        val proj = normalizeProject(project)
        ensureLoadedKey(session, "")
        if (proj.isNotEmpty()) ensureLoadedKey(session, proj)

        // Effective project permissions on the server are always a superset of global permissions.
        val granted = cache[cacheKey(session, proj)]
            ?: if (proj.isNotEmpty()) cache[cacheKey(session, "")] else null
        if (granted == null) return false
        return "ADMIN" in granted || perm in granted
    }

    /** Whether it is known that the signed-in user does not hold [perm]. False while permissions load, so nothing flickers. */
    fun lacks(perm: String): Boolean {
        if (can(perm)) return false
        return cache[cacheKey(currentSessionKey(), "")] != null
    }

    /** Whether the signed-in user holds at least one of [perms] globally or on [project]. */
    fun canAny(vararg perms: String, project: String? = null): Boolean =
        perms.any { can(it, project) }

    /** Ensures permissions for global scope and optional [project] have been requested. */
    fun ensureLoaded(project: String? = null) {
        val session = currentSessionKey()
        if (session.isEmpty() || (Config.demo && !Config.demoApi)) return
        ensureLoadedKey(session, "")
        val proj = normalizeProject(project)
        if (proj.isNotEmpty()) ensureLoadedKey(session, proj)
    }

    /** Re-fetches global and optional [project] permissions without clearing the current cache (no UI flicker). */
    fun refresh(project: String? = null) {
        val session = currentSessionKey()
        if (session.isEmpty() || (Config.demo && !Config.demoApi)) return
        fetchKey(session, "", force = true)
        val proj = normalizeProject(project)
        if (proj.isNotEmpty()) fetchKey(session, proj, force = true)
    }

    /** Re-fetches permissions only when the last fetch is older than [STALE_MS]. */
    fun refreshIfStale(project: String? = null) {
        val session = currentSessionKey()
        if (session.isEmpty() || (Config.demo && !Config.demoApi)) return
        val now = Date.now()
        val globalCk = cacheKey(session, "")
        if (now - (fetchedAt[globalCk] ?: 0.0) >= STALE_MS) fetchKey(session, "", force = true)
        val proj = normalizeProject(project)
        if (proj.isNotEmpty()) {
            val projCk = cacheKey(session, proj)
            if (now - (fetchedAt[projCk] ?: 0.0) >= STALE_MS) fetchKey(session, proj, force = true)
        }
    }

    /** Drops cached freshness markers and triggers a fresh fetch (e.g. after access policy edits). */
    fun invalidate(project: String? = Config.project) {
        loaded.clear()
        fetchedAt.clear()
        generation++
        refresh(project)
    }

    private fun ensureLoadedKey(session: String, proj: String) {
        val ck = cacheKey(session, proj)
        if (ck in loaded || ck in inFlight) return
        fetchKey(session, proj, force = false)
    }

    private fun fetchKey(session: String, proj: String, force: Boolean) {
        val ck = cacheKey(session, proj)
        if (!force && (ck in loaded || ck in inFlight)) return
        if (ck in inFlight) return
        inFlight += ck
        scope.launch {
            try {
                if (lastSession != session) {
                    val prefix = "$session|"
                    cache.keys.filter { !it.startsWith(prefix) }.forEach { cache.remove(it) }
                    loaded.removeAll { !it.startsWith(prefix) }
                    fetchedAt.keys.filter { !it.startsWith(prefix) }.forEach { fetchedAt.remove(it) }
                    lastSession = session
                }
                val path = if (proj.isEmpty()) "/api/access" else "/api/access?project=" + (js("encodeURIComponent")(proj) as String)
                val policy = parseAccessPolicy(api("GET", path))
                if (currentSessionKey() == session) {
                    cache[ck] = policy.permissions.toSet()
                    loaded += ck
                    fetchedAt[ck] = Date.now()
                    generation++
                }
            } catch (_: Throwable) {
                // Keep any previous cached entry; allow a future retry.
            } finally {
                inFlight -= ck
            }
        }
    }
}
