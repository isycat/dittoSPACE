package space.ditto.server.ai

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.parseIsoTimestampMillis

/**
 * When each app and coordinator last really called dittoSPACE. Being issued a token does not count.
 *
 * Times live in memory and all go into one Firestore document, written at most once per [SAVE_GAP_MS] and
 * only when a time is [STALE_MS] newer than the saved one, so a call costs no write of its own.
 * Network calls run outside the lock: a slow Firestore never blocks other requests.
 */
class LastUse(
    private val firestore: FirestoreClient? = null,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private val mutex = Mutex()
    private val times = mutableMapOf<String, Long>()
    private val saved = mutableMapOf<String, Long>()
    private var loaded = firestore == null
    private var nextLoadAt = 0L
    private var nextSaveAt = 0L

    suspend fun app(id: String) = touch("app:$id")
    suspend fun coordinator(id: String) = touch("coordinator:$id")

    /** Null means not known: no call has been recorded, which is not the same as "never used". */
    suspend fun ofApp(id: String): Long? = read("app:$id")
    suspend fun ofCoordinator(id: String): Long? = read("coordinator:$id")

    fun state(lastUse: Long): String = if (nowMillis() - lastUse < CONNECTED_MS) "connected" else "idle"

    private suspend fun touch(key: String) = mutex.withLock { times[key] = nowMillis() }

    private suspend fun read(key: String): Long? {
        load()
        return mutex.withLock { times[key] }
    }

    private suspend fun load() {
        val fs = firestore ?: return
        val now = nowMillis()
        val due = mutex.withLock {
            (!loaded && now >= nextLoadAt).also { if (it) nextLoadAt = now + RETRY_MS }
        }
        if (!due) return
        val stored = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
            runCatching { fs.getDocument(DOC)?.fields ?: JsonObject(emptyMap()) }.getOrNull()
        } ?: return
        val found = (stored["times"] as? JsonObject).orEmpty().mapNotNull { (key, el) ->
            (el as? JsonPrimitive)?.contentOrNull?.let(::parseIsoTimestampMillis)?.let { key to it }
        }
        mutex.withLock {
            for ((key, at) in found) {
                saved[key] = at
                if (at > (times[key] ?: Long.MIN_VALUE)) times[key] = at
            }
            loaded = true
        }
    }

    /** Call after the response is sent. */
    suspend fun saveIfDue() {
        val fs = firestore ?: return
        load()
        val now = nowMillis()
        val snapshot = mutex.withLock {
            // Unloaded: writing now would erase stored times.
            val due = loaded && now >= nextSaveAt && times.any { (key, at) -> saved[key].let { it == null || at - it >= STALE_MS } }
            if (!due) return
            nextSaveAt = now + SAVE_GAP_MS
            times.toMap()
        }
        val fields = buildJsonObject {
            put("times", buildJsonObject { for ((key, at) in snapshot) put(key, formatEpochMillisIso(at)) })
        }
        val ok = withTimeoutOrNull(NETWORK_TIMEOUT_MS) { runCatching { fs.patchDocument(DOC, fields) }.isSuccess } == true
        if (ok) mutex.withLock { saved.putAll(snapshot) }
    }

    companion object {
        const val DOC = "sys/last_use"
        const val CONNECTED_MS = 10 * 60_000L
        const val STALE_MS = 5 * 60_000L
        const val SAVE_GAP_MS = 60_000L
        private const val RETRY_MS = 60_000L
        private const val NETWORK_TIMEOUT_MS = 5_000L
    }
}
