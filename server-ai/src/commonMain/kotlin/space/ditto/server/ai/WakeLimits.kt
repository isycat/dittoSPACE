package space.ditto.server.ai

import space.ditto.server.core.parseIsoTimestampMillis

/** How many wakes robots may cause for one coordinator (`budget` in `config/coordinators.yaml`). */
data class WakeBudget(val perHour: Int = 12, val perDay: Int = 80)

/**
 * Stops robots from waking each other without end. Wakes caused by a person are never limited or counted.
 *
 * Everything is worked out from the stored wakes, so the limits survive a restart.
 */
object WakeLimits {
    /** Wakes for one robot this soon after its last one go out together as one. */
    const val BATCH_MS = 3_000L

    /** A person's message may lead to this many robot wakes in a row. */
    const val MAX_DEPTH = 3

    /** Wakes one robot may cause for another in an hour. A person's message to that robot starts the count again. */
    const val PAIR_PER_HOUR = 3

    /** A robot's message belongs to the wake it got at most this long ago. */
    private const val CAUSE_MS = 15 * 60_000L
    private const val HOUR_MS = 3_600_000L
    private const val DAY_MS = 24 * HOUR_MS

    /** The depth of a wake that [author], a robot, causes now. */
    fun depthOfNext(wakes: List<WakeDelivery>, author: String, now: Long): Int {
        val cause = wakes.lastOrNull {
            it.coordinator == author && (it.state == "acked" || it.state == "sent") && it.sentWith.isEmpty() && now - it.at() < CAUSE_MS
        } ?: return 1
        return 1 + wakes.filter { it.id == cause.id || it.sentWith == cause.id }.maxOf { it.depth }
    }

    fun depthRefusal(depth: Int): String? =
        if (depth > MAX_DEPTH) "stopped by the loop limit: $MAX_DEPTH robot wakes in a row without a person" else null

    /** Why a wake for [target] caused by the robot [author] must not be sent, or null. */
    fun refusal(wakes: List<WakeDelivery>, author: String, target: String, depth: Int, budget: WakeBudget, now: Long): String? {
        depthRefusal(depth)?.let { return it }
        val day = wakes.filter { it.coordinator == target && now - it.created() < DAY_MS }
        val lastPerson = day.indexOfLast { !it.byRobot }
        val sent = day.withIndex().filter { (_, d) -> d.byRobot && !d.stopped && d.sentWith.isEmpty() }
        val hour = sent.filter { now - it.value.created() < HOUR_MS }
        return when {
            hour.count { it.index > lastPerson && it.value.author == author } >= PAIR_PER_HOUR ->
                "stopped by the loop limit: $author already woke $target $PAIR_PER_HOUR times in the last hour"
            hour.size >= budget.perHour -> "stopped by the loop limit: robots already woke $target ${budget.perHour} times in the last hour"
            sent.size >= budget.perDay -> "stopped by the loop limit: robots already woke $target ${budget.perDay} times in the last 24 hours"
            else -> null
        }
    }

    private fun WakeDelivery.created(): Long = parseIsoTimestampMillis(createdAt) ?: 0L

    /** When the robot got this wake. */
    private fun WakeDelivery.at(): Long = parseIsoTimestampMillis(ackedAt.ifBlank { sentAt }) ?: created()

    /** Reads `budget` of every coordinator, written on one line or as a block. */
    fun parseBudgets(yaml: String): Map<String, WakeBudget> {
        val out = linkedMapOf<String, WakeBudget>()
        var id = ""
        for (line in yaml.lineSequence()) {
            ID_RE.find(line)?.let { id = it.groupValues[1] }
            if (id.isEmpty() || line.trimStart().startsWith("#")) continue
            val cur = out[id] ?: WakeBudget()
            out[id] = WakeBudget(
                perHour = HOUR_RE.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: cur.perHour,
                perDay = DAY_RE.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: cur.perDay,
            )
        }
        return out
    }

    private val ID_RE = Regex("""^\s*- id:\s*["']?([A-Za-z0-9._-]+)""")
    private val HOUR_RE = Regex("""wakes_per_hour:\s*(\d+)""")
    private val DAY_RE = Regex("""wakes_per_day:\s*(\d+)""")
}
