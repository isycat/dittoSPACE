package space.ditto.server.core.profile

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import space.ditto.server.core.SharedMap
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.FirestoreDocument
import kotlin.random.Random

/** What somebody did with a person's data. [code] is what is stored and sent. */
enum class DataAction(val code: String) {
    OPENED("opened"),
    ADDED("added"),

    /** They signed in without having been added. */
    JOINED("joined"),
    CHANGED("changed"),
    REMOVED("removed"),
    RESTORED("restored"),
    ERASED("erased"),

    /** Deleted by the server, some time after they were removed. Nobody did it, so [DataLogEntry.by] is empty. */
    EXPIRED("expired"),
    DOWNLOADED("downloaded"),
}

/** [by] did [action] with the data of [person]. It names what changed in [fields], never what it was or is. */
data class DataLogEntry(
    val at: String,
    val by: String,
    val action: String,
    val person: String,
    val fields: List<String> = emptyList(),
) {
    val month: String get() = at.take(7)
}

/** The entries of one [month] (`2026-12`), newest first. */
class DataLogMonth(val month: String, val entries: List<DataLogEntry>)

interface PersonalDataLogStore {
    suspend fun append(atMillis: Long, entry: DataLogEntry)

    /** The newest month that has entries, of those before [before] when it is given. */
    suspend fun newest(before: String?): DataLogMonth?

    /** Deletes every month before [month]. */
    suspend fun deleteBefore(month: String)
}

class InMemoryPersonalDataLogStore : PersonalDataLogStore {
    private val months = SharedMap<String, List<DataLogEntry>>()

    override suspend fun append(atMillis: Long, entry: DataLogEntry) {
        months.update(entry.month) { it.orEmpty() + entry }
    }

    override suspend fun newest(before: String?): DataLogMonth? =
        months.keys.filter { before == null || it < before }.maxOrNull()?.let { DataLogMonth(it, months[it].orEmpty().asReversed()) }

    override suspend fun deleteBefore(month: String) = months.removeIf { m, _ -> m < month }
}

/**
 * One document for each month, so that an entry costs one write and no read, and a month costs one read. An entry is one
 * text in it: Firestore indexes every field, and holds 1 MB in a document, which is about 10,000 entries.
 */
class FirestorePersonalDataLogStore(private val fs: FirestoreClient) : PersonalDataLogStore {
    override suspend fun append(atMillis: Long, entry: DataLogEntry) {
        val month = entry.month
        val key = "e" + atMillis + "_" + Random.nextInt(0, Int.MAX_VALUE).toString(36)
        val text = listOf(entry.at, entry.by, entry.action, entry.person, entry.fields.joinToString(","))
            .joinToString("|") { it.replace("|", "") }
        fs.commit(
            listOf(
                FirestoreClient.Write(
                    path = "$COLLECTION/$month",
                    fields = buildJsonObject {
                        put("month", month)
                        put("entries", buildJsonObject { put(key, text) })
                    },
                    updateMask = listOf("month", "entries.$key"),
                ),
            ),
        )
    }

    override suspend fun newest(before: String?): DataLogMonth? {
        val doc = months(before, "DESCENDING", limit = 1).firstOrNull() ?: return null
        val entries = (doc.fields["entries"] as? JsonObject).orEmpty().entries
            .sortedByDescending { it.key }
            .mapNotNull { (it.value as? JsonPrimitive)?.contentOrNull?.let(::entryOf) }
        return DataLogMonth(doc.id, entries)
    }

    /** One read when there is nothing to delete. */
    override suspend fun deleteBefore(month: String) {
        for (doc in months(month, "ASCENDING", limit = 12)) fs.deleteDocument("$COLLECTION/${doc.id}")
    }

    private suspend fun months(before: String?, direction: String, limit: Int): List<FirestoreDocument> {
        val field = buildJsonObject { put("fieldPath", "month") }
        val query = buildJsonObject {
            put("from", buildJsonArray { add(buildJsonObject { put("collectionId", COLLECTION) }) })
            if (before != null) {
                put("where", buildJsonObject {
                    put("fieldFilter", buildJsonObject {
                        put("field", field)
                        put("op", "LESS_THAN")
                        put("value", buildJsonObject { put("stringValue", before) })
                    })
                })
            }
            put("orderBy", buildJsonArray {
                add(buildJsonObject {
                    put("field", field)
                    put("direction", direction)
                })
            })
            put("limit", limit)
        }
        return fs.runQuery("", query)
    }

    private fun entryOf(text: String): DataLogEntry? {
        val parts = text.split('|')
        if (parts.size != 5) return null
        return DataLogEntry(parts[0], parts[1], parts[2], parts[3], parts[4].split(',').filter { it.isNotEmpty() })
    }

    companion object {
        const val COLLECTION = "personal_data_log"
    }
}

/**
 * Who opened or changed other people's sign-in details, and who downloaded or deleted their own data. For owners. It holds
 * handles, and none of the data itself.
 */
class PersonalDataLog(
    private val store: PersonalDataLogStore = InMemoryPersonalDataLogStore(),
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private val lastLooks = SharedMap<String, Long>()

    /** Fails when it can't be written. Looking at the same again within [REPEAT_MILLIS] adds nothing. */
    suspend fun add(by: String, action: DataAction, person: String, fields: List<String> = emptyList()) {
        val now = nowMillis()
        val look = if (action == DataAction.OPENED || action == DataAction.DOWNLOADED) "$by|${action.code}|$person" else null
        if (look != null && now - (lastLooks[look] ?: Long.MIN_VALUE / 2) < REPEAT_MILLIS) return
        store.append(now, DataLogEntry(formatEpochMillisIso(now), by, action.code, person, fields))
        if (look != null) {
            lastLooks.removeIf { _, at -> now - at >= REPEAT_MILLIS }
            lastLooks[look] = now
        }
    }

    /** For what has happened already, so it can't be refused any more. */
    suspend fun addDone(by: String, action: DataAction, person: String, fields: List<String> = emptyList()) {
        try {
            add(by, action, person, fields)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            println("personal data log: ${action.code} not written, ${e::class.simpleName}")
        }
    }

    suspend fun newest(before: String? = null): DataLogMonth? = store.newest(before)

    /** Deletes the months that ended more than [KEPT_MONTHS] months ago. */
    suspend fun deleteOld() {
        val today = formatEpochMillisIso(nowMillis())
        val months = today.take(4).toInt() * 12 + today.substring(5, 7).toInt() - 1 - KEPT_MONTHS
        store.deleteBefore("${months / 12}-${(months % 12 + 1).toString().padStart(2, '0')}")
    }

    private companion object {
        /** The privacy notice names this number too. */
        const val KEPT_MONTHS = 12
        const val REPEAT_MILLIS = 10 * 60_000L
    }
}
