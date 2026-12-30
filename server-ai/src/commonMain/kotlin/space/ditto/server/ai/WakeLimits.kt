package space.ditto.server.ai

import space.ditto.server.core.parseIsoTimestampMillis

/**
 * The limits of one coordinator in any rolling hour (`budget` in `config/coordinators.yaml`): how many wakes
 * robots may cause for it, and how many changes and chat posts it may make itself.
 */
data class RobotBudget(val wakes: Int = 60, val changes: Int = 300, val posts: Int = 60)

/**
 * Stops robots that wake each other without end. Wakes caused by a person are never limited or counted.
 *
 * Everything is worked out from the stored wakes, so the limit survives a restart.
 */
object WakeLimits {
    /** A wake goes out once no message for that robot came for this long. Every new one starts the wait again. */
    const val QUIET_MS = 5_000L

    /** A wake never waits longer than this after its first message, however many follow. */
    const val MAX_WAIT_MS = 30_000L

    /** A message joins a wake that Claude was sent this recently and has not read yet, instead of starting another run. */
    const val JOIN_MS = 2 * 60 * 1000L

    private const val HOUR_MS = 3_600_000L

    /** Why a wake for [target] caused by a robot must not be sent, or null. Wakes that never arrived don't count. */
    fun refusal(wakes: List<WakeDelivery>, target: String, budget: RobotBudget, now: Long): String? {
        val hour = wakes.count {
            it.coordinator == target && it.byRobot && it.sentWith.isEmpty() &&
                (it.sentAt.isNotBlank() || it.state == "queued") &&
                now - (parseIsoTimestampMillis(it.createdAt) ?: 0L) < HOUR_MS
        }
        if (hour < budget.wakes) return null
        return "stopped by the loop limit: robots already woke $target ${budget.wakes} times in the last hour"
    }

    /** Reads `budget` of every coordinator, written on one line or as a block. One above the list is for all of them. */
    fun parseBudgets(yaml: String): Map<String, RobotBudget> {
        val out = linkedMapOf<String, RobotBudget>()
        var id = FOR_ALL
        for (line in yaml.lineSequence()) {
            if (line.trimStart().startsWith("#")) continue
            ID_RE.find(line)?.let { id = it.groupValues[1] }
            val known = out[id] ?: out[FOR_ALL] ?: RobotBudget()
            out[id] = known.copy(
                wakes = WAKES_RE.numberIn(line) ?: known.wakes,
                changes = CHANGES_RE.numberIn(line) ?: known.changes,
                posts = POSTS_RE.numberIn(line) ?: known.posts,
            )
        }
        return out
    }

    /** The key of the budget for every coordinator without one of its own. */
    const val FOR_ALL = ""

    private fun Regex.numberIn(line: String): Int? = find(line)?.groupValues?.get(1)?.toIntOrNull()

    private val ID_RE = Regex("""^\s*- id:\s*["']?([A-Za-z0-9._-]+)""")
    private val WAKES_RE = Regex("""\bwakes_per_hour:\s*(\d+)""")
    private val CHANGES_RE = Regex("""\bchanges_per_hour:\s*(\d+)""")
    private val POSTS_RE = Regex("""\bposts_per_hour:\s*(\d+)""")
}
