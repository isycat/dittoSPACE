package space.ditto.server.ai

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import space.ditto.server.core.ActorRateLimiter

/**
 * Stops a robot that keeps changing things or posting without end. People are never counted or limited.
 *
 * Counted in memory only, so a call costs no database read or write. A restart starts the count again,
 * which does not help a loop: it runs into the limit once more.
 */
class WriteLimits(private val nowMillis: () -> Long) {
    /** The last time a robot was stopped, for the website. */
    data class Stop(val reason: String, val atMs: Long)

    private val changes = ActorRateLimiter(HOUR_MS, RobotBudget().changes, nowMillis = nowMillis)
    private val posts = ActorRateLimiter(HOUR_MS, RobotBudget().posts, nowMillis = nowMillis)
    private val mutex = Mutex()
    private val stops = mutableMapOf<String, Stop>()

    /** Counts this call of [tool] by [robot]. Returns why it must not run, or null. A stopped call is not counted. */
    suspend fun refusal(robot: String, tool: String, budget: RobotBudget): String? {
        val (limiter, max, what) = when (tool) {
            in POSTS -> Triple(posts, budget.posts, "chat posts")
            in CHANGES -> Triple(changes, budget.changes, "changes")
            else -> return null
        }
        val waitMs = limiter.tryAcquire(robot, max = max)
        if (waitMs == 0L) return null
        val reason = "stopped by the loop limit: $robot already made $max $what in the last hour"
        val first = mutex.withLock {
            val now = nowMillis()
            stops.values.removeAll { now - it.atMs >= HOUR_MS }
            stops.put(robot, Stop(reason, now)) == null
        }
        if (first) println("robot limit: $reason")
        val minutes = (waitMs + MINUTE_MS - 1) / MINUTE_MS
        return "$reason. Nothing was done. The next one is possible in $minutes min. If you are repeating yourself, stop. " +
            "If this is real work, wait, and put several changes into one call where you can."
    }

    suspend fun changesLastHour(robot: String): Int = changes.count(robot)

    suspend fun postsLastHour(robot: String): Int = posts.count(robot)

    /** The newest stop of the last hour. */
    suspend fun lastStop(robot: String): Stop? = mutex.withLock { stops[robot]?.takeIf { nowMillis() - it.atMs < HOUR_MS } }

    companion object {
        private const val MINUTE_MS = 60_000L
        private const val HOUR_MS = 60 * MINUTE_MS

        val POSTS = setOf("chat_post")

        /**
         * Tools that change something others see. Not here, so that a stopped robot can still read its messages,
         * report a problem, pause and hand over: identity, wakes, status and claims.
         */
        val CHANGES = setOf(
            "lawbook_set", "project_set_icon",
            "chat_join", "chat_leave", "robot_remove", "channel_set_robots", "reaction_add", "reaction_remove", "announcement_ack",
            "task_create", "task_assign", "task_comment", "task_set_state", "task_set_fields", "task_set_body",
            "link_add", "link_remove", "roadmap_set", "roadmap_set_state",
            "wiki_set", "wiki_move", "wiki_delete", "image_upload", "image_upload_url",
        )
    }
}
