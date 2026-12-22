package space.ditto.server.ai

import space.ditto.server.core.parseIsoTimestampMillis

/** How many wakes robots may cause for one coordinator (`budget` in `config/coordinators.yaml`). */
data class WakeBudget(val perHour: Int = 60)

/**
 * Stops robots that wake each other without end. Wakes caused by a person are never limited or counted.
 *
 * Everything is worked out from the stored wakes, so the limit survives a restart.
 */
object WakeLimits {
    /** Wakes for one robot this soon after its last one go out together as one. */
    const val BATCH_MS = 3_000L

    private const val HOUR_MS = 3_600_000L

    /** Why a wake for [target] caused by a robot must not be sent, or null. Wakes that never arrived don't count. */
    fun refusal(wakes: List<WakeDelivery>, target: String, budget: WakeBudget, now: Long): String? {
        val hour = wakes.count {
            it.coordinator == target && it.byRobot && it.sentWith.isEmpty() &&
                (it.sentAt.isNotBlank() || it.state == "queued") &&
                now - (parseIsoTimestampMillis(it.createdAt) ?: 0L) < HOUR_MS
        }
        if (hour < budget.perHour) return null
        return "stopped by the loop limit: robots already woke $target ${budget.perHour} times in the last hour"
    }

    /** Reads `budget` of every coordinator, written on one line or as a block. */
    fun parseBudgets(yaml: String): Map<String, WakeBudget> {
        val out = linkedMapOf<String, WakeBudget>()
        var id = ""
        for (line in yaml.lineSequence()) {
            ID_RE.find(line)?.let { id = it.groupValues[1] }
            if (id.isEmpty() || line.trimStart().startsWith("#")) continue
            val perHour = HOUR_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()
            out[id] = perHour?.let(::WakeBudget) ?: out[id] ?: WakeBudget()
        }
        return out
    }

    private val ID_RE = Regex("""^\s*- id:\s*["']?([A-Za-z0-9._-]+)""")
    private val HOUR_RE = Regex("""wakes_per_hour:\s*(\d+)""")
}
