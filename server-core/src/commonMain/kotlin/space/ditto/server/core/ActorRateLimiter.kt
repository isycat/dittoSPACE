package space.ditto.server.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Sliding-window per-actor count and byte quota for untrusted actions (DS-108).
 * Evicts expired entries and bounds tracked actors so memory never grows without bound.
 */
class ActorRateLimiter(
    private val windowMillis: Long,
    private val maxCount: Int,
    private val maxBytes: Long = Long.MAX_VALUE,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val maxActors: Int = 2_000,
) {
    private data class Entry(val atMillis: Long, val bytes: Long)

    private val mutex = Mutex()
    private val history = linkedMapOf<String, MutableList<Entry>>()

    /**
     * Attempts to record one event of [bytes] for [actorKey].
     * Returns `0L` when allowed, or remaining milliseconds until the oldest blocking entry expires.
     * [max] replaces the common count for an actor that has its own.
     */
    suspend fun tryAcquire(actorKey: String, bytes: Long = 0L, max: Int = maxCount): Long = mutex.withLock {
        val key = actorKey.trim().lowercase().ifEmpty { return 0L }
        if (maxBytes < Long.MAX_VALUE && bytes > maxBytes) {
            return windowMillis.coerceAtLeast(1_000L)
        }
        val now = nowMillis()
        val cutoff = now - windowMillis
        val list = history[key]
        if (list != null) {
            list.removeAll { it.atMillis <= cutoff }
            if (list.isEmpty()) history.remove(key)
        }
        val active = history[key]
        val curCount = active?.size ?: 0
        val curBytes = active?.sumOf { it.bytes } ?: 0L
        if (curCount >= max || (maxBytes < Long.MAX_VALUE && curBytes + bytes > maxBytes)) {
            val oldest = active?.firstOrNull()?.atMillis ?: now
            return ((oldest + windowMillis) - now).coerceAtLeast(1_000L)
        }
        if (key !in history && history.size >= maxActors) {
            val staleKeys = history.entries.filter { (_, v) -> v.all { it.atMillis <= cutoff } }.map { it.key }
            staleKeys.forEach { history.remove(it) }
            if (history.size >= maxActors) {
                history.keys.firstOrNull()?.let { history.remove(it) }
            }
        }
        history.getOrPut(key) { mutableListOf() }.add(Entry(now, bytes))
        0L
    }

    /** How many events of [actorKey] the window holds now. */
    suspend fun count(actorKey: String): Int = mutex.withLock {
        val cutoff = nowMillis() - windowMillis
        history[actorKey.trim().lowercase()]?.count { it.atMillis > cutoff } ?: 0
    }
}
