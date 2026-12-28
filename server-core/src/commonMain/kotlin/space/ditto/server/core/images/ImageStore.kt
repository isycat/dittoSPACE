package space.ditto.server.core.images

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SharedMap
import space.ditto.server.core.gcp.TokenProvider

/** How much of a file is in memory at once while it comes in or goes out. Google's storage takes multiples of 256 KiB. */
internal const val STORE_CHUNK_BYTES = 4 * 1024 * 1024

/** Prefix under which file ownership sidecars live inside [ImageStore] (separate from `img/`, `files/`, `feedback/`). */
internal const val FILE_META_PREFIX = "meta/"

/** Returns the sidecar object path storing [FileMetadata] for [objectPath]. */
fun metadataObjectPath(objectPath: String): String = "$FILE_META_PREFIX${objectPath.trimStart('/')}.json"

/** A project, channel, or wiki place a stored file belongs to. */
@Serializable
data class FileScope(
    val project: String? = null,
    val channel: String? = null,
    @SerialName("wiki_space") val wikiSpace: String? = null,
    @SerialName("wiki_path") val wikiPath: String? = null,
) {
    fun normalized(): FileScope = FileScope(
        project = project?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
        channel = channel?.trim()?.removePrefix("#")?.takeIf { it.isNotEmpty() },
        wikiSpace = wikiSpace?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
        wikiPath = wikiPath?.trim()?.trim('/')?.takeIf { it.isNotEmpty() },
    )

    fun hasPlace(): Boolean =
        !project.isNullOrBlank() || !channel.isNullOrBlank() || !wikiSpace.isNullOrBlank()

    /** Stable scope salt so identical bytes uploaded to distinct places never alias to the same object ID. */
    fun hashSalt(): String = buildString {
        project?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { append("project:$it\u0000") }
        channel?.trim()?.removePrefix("#")?.takeIf { it.isNotEmpty() }?.let { append("channel:$it\u0000") }
        wikiSpace?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { append("wiki:$it\u0000") }
        wikiPath?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }?.let { append("wiki_path:$it\u0000") }
    }
}

/** Stored ownership sidecar for an object in [ImageStore]. */
@Serializable
data class FileMetadata(
    val project: String? = null,
    val channel: String? = null,
    @SerialName("wiki_space") val wikiSpace: String? = null,
    @SerialName("wiki_path") val wikiPath: String? = null,
    @SerialName("item_id") val itemId: String? = null,
    @SerialName("uploaded_by") val uploadedBy: String? = null,
    @SerialName("uploaded_at") val uploadedAt: String? = null,
    val scopes: List<FileScope> = emptyList(),
) {
    fun allScopes(): List<FileScope> {
        if (scopes.isNotEmpty()) return scopes.map { it.normalized() }.filter { it.hasPlace() }.distinct()
        val single = FileScope(project = project, channel = channel, wikiSpace = wikiSpace, wikiPath = wikiPath).normalized()
        return if (single.hasPlace()) listOf(single) else emptyList()
    }
}

/** A piece of a stored object. [total] is the size of the whole object. */
class StoredChunk(val contentType: String, val bytes: ByteArray, val total: Long)

/** [created] is an ISO time, or null where the store doesn't know it. */
class StoredObject(val path: String, val created: String?)

/** Where pictures and files live. Paths are like `img/2026-<hash>.png`. */
interface ImageStore {
    suspend fun put(objectPath: String, contentType: String, data: ByteArray)
    suspend fun get(objectPath: String): Pair<String, ByteArray>?
    suspend fun delete(objectPath: String)
    suspend fun copy(from: String, to: String)

    /** Everything whose path starts with [prefix]. */
    suspend fun list(prefix: String): List<StoredObject>

    /** At most [length] bytes from [offset], or null when there is no such object. */
    suspend fun getChunk(objectPath: String, offset: Long, length: Int = STORE_CHUNK_BYTES): StoredChunk? {
        val (type, data) = get(objectPath) ?: return null
        val from = offset.coerceIn(0L, data.size.toLong()).toInt()
        return StoredChunk(type, data.copyOfRange(from, minOf(data.size, from + length)), data.size.toLong())
    }

    /** Stores what [body] holds and returns its size, or null and keeps nothing when that is more than [maxBytes]. */
    suspend fun putStream(objectPath: String, contentType: String, maxBytes: Long, body: ByteReadChannel): Long? {
        val parts = mutableListOf<ByteArray>()
        var total = 0L
        while (true) {
            val part = body.readChunk()
            total += part.size
            if (total > maxBytes) return null
            parts += part
            if (part.size < STORE_CHUNK_BYTES) break
        }
        val all = ByteArray(total.toInt())
        var at = 0
        for (part in parts) { part.copyInto(all, at); at += part.size }
        put(objectPath, contentType, all)
        return total
    }

    /** Reads ownership metadata sidecar for [objectPath], or null if none is stored. */
    suspend fun getMetadata(objectPath: String): FileMetadata? {
        val (_, bytes) = get(metadataObjectPath(objectPath)) ?: return null
        return runCatching { CoreJson.decodeFromString<FileMetadata>(bytes.decodeToString()) }.getOrNull()
    }

    /** Writes ownership metadata sidecar for [objectPath]. */
    suspend fun putMetadata(objectPath: String, metadata: FileMetadata) {
        val bytes = CoreJson.encodeToString(metadata).encodeToByteArray()
        put(metadataObjectPath(objectPath), "application/json", bytes)
    }

    /** Records/merges ownership metadata for [objectPath]. */
    suspend fun recordMetadata(
        objectPath: String,
        scope: FileScope? = null,
        itemId: String? = null,
        uploadedBy: String? = null,
        uploadedAt: String? = null,
    ) {
        val normScope = scope?.normalized()?.takeIf { it.hasPlace() }
        val existing = getMetadata(objectPath)
        val mergedScopes = buildList {
            if (existing != null) addAll(existing.allScopes())
            if (normScope != null && normScope !in this) add(normScope)
        }
        val primary = normScope ?: mergedScopes.firstOrNull()
        val next = FileMetadata(
            project = primary?.project ?: existing?.project,
            channel = primary?.channel ?: existing?.channel,
            wikiSpace = primary?.wikiSpace ?: existing?.wikiSpace,
            wikiPath = primary?.wikiPath ?: existing?.wikiPath,
            itemId = itemId?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.itemId,
            uploadedBy = uploadedBy?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.uploadedBy,
            uploadedAt = uploadedAt?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.uploadedAt,
            scopes = mergedScopes,
        )
        putMetadata(objectPath, next)
    }

    /** Removes the ownership metadata sidecar for [objectPath], if present. */
    suspend fun deleteMetadata(objectPath: String) {
        delete(metadataObjectPath(objectPath))
    }
}

/** The next [STORE_CHUNK_BYTES] of the channel. Fewer only at its end. */
internal suspend fun ByteReadChannel.readChunk(): ByteArray {
    val buffer = ByteArray(STORE_CHUNK_BYTES)
    var size = 0
    while (size < buffer.size) {
        val n = readAvailable(buffer, size, buffer.size - size)
        if (n < 0) break
        size += n
    }
    return if (size == buffer.size) buffer else buffer.copyOf(size)
}

/** Answers with a stored object, a chunk at a time. [first] is its start. */
internal suspend fun ApplicationCall.respondStored(store: ImageStore, path: String, first: StoredChunk, type: ContentType) {
    respondBytesWriter(type, HttpStatusCode.OK, contentLength = first.total) {
        var chunk = first
        var sent = 0L
        while (chunk.bytes.isNotEmpty()) {
            writeFully(chunk.bytes)
            sent += chunk.bytes.size
            if (sent >= first.total) break
            chunk = store.getChunk(path, sent) ?: break
        }
    }
}

class InMemoryImageStore : ImageStore {
    private val map = SharedMap<String, Pair<String, ByteArray>>()
    override suspend fun put(objectPath: String, contentType: String, data: ByteArray) {
        map[objectPath] = contentType to data
    }
    override suspend fun get(objectPath: String): Pair<String, ByteArray>? = map[objectPath]
    override suspend fun delete(objectPath: String) { map.remove(objectPath) }
    override suspend fun copy(from: String, to: String) { map[to] = map[from] ?: error("no object $from") }
    override suspend fun list(prefix: String): List<StoredObject> =
        map.keys.filter { it.startsWith(prefix) }.map { StoredObject(it, created = null) }
}

/**
 * Private Google Cloud Storage JSON API store (zero JVM deps).
 */
class GcsImageStore(
    private val http: HttpClient,
    private val bucket: String,
    private val tokenProvider: TokenProvider,
) : ImageStore {
    private val uploads = "https://storage.googleapis.com/upload/storage/v1/b/$bucket/o"
    private val objects = "https://storage.googleapis.com/storage/v1/b/$bucket/o"

    private suspend fun bearer(): String = "Bearer ${tokenProvider.accessToken()}"

    override suspend fun put(objectPath: String, contentType: String, data: ByteArray) {
        val auth = bearer()
        val resp = http.post(uploads) {
            header(HttpHeaders.Authorization, auth)
            parameter("uploadType", "media")
            parameter("name", objectPath)
            contentType(ContentType.parse(contentType))
            setBody(data)
        }
        if (resp.status != HttpStatusCode.OK && resp.status != HttpStatusCode.Created) {
            error("GCS put($objectPath) failed: HTTP ${resp.status.value}")
        }
    }

    override suspend fun get(objectPath: String): Pair<String, ByteArray>? {
        val auth = bearer()
        val resp = http.get("$objects/${objectPath.encodeURLPathPart()}?alt=media") {
            header(HttpHeaders.Authorization, auth)
        }
        if (resp.status == HttpStatusCode.NotFound) return null
        if (resp.status != HttpStatusCode.OK) error("GCS get($objectPath) failed: HTTP ${resp.status.value}")
        val ct = resp.headers[HttpHeaders.ContentType] ?: "application/octet-stream"
        return ct to resp.readRawBytes()
    }

    override suspend fun getChunk(objectPath: String, offset: Long, length: Int): StoredChunk? {
        val auth = bearer()
        val resp = http.get("$objects/${objectPath.encodeURLPathPart()}?alt=media") {
            header(HttpHeaders.Authorization, auth)
            header(HttpHeaders.Range, "bytes=$offset-${offset + length - 1}")
        }
        val type = resp.headers[HttpHeaders.ContentType] ?: "application/octet-stream"
        return when (resp.status) {
            HttpStatusCode.NotFound -> null
            // Nothing at that offset: an empty object, or its end.
            HttpStatusCode.RequestedRangeNotSatisfiable -> StoredChunk(type, ByteArray(0), offset)
            HttpStatusCode.OK, HttpStatusCode.PartialContent -> {
                val bytes = resp.readRawBytes()
                val total = resp.headers[HttpHeaders.ContentRange]?.substringAfterLast('/')?.toLongOrNull()
                StoredChunk(type, bytes, total ?: (offset + bytes.size))
            }
            else -> error("GCS get($objectPath) failed: HTTP ${resp.status.value}")
        }
    }

    /** A resumable upload: only one chunk is in memory, and an upload that is not finished leaves no object. */
    override suspend fun putStream(objectPath: String, contentType: String, maxBytes: Long, body: ByteReadChannel): Long? {
        var chunk = body.readChunk()
        if (chunk.size > maxBytes) return null
        if (chunk.size < STORE_CHUNK_BYTES) {
            put(objectPath, contentType, chunk)
            return chunk.size.toLong()
        }
        val auth = bearer()
        val opened = http.post(uploads) {
            header(HttpHeaders.Authorization, auth)
            parameter("uploadType", "resumable")
            parameter("name", objectPath)
            header("X-Upload-Content-Type", contentType)
        }
        val session = opened.headers[HttpHeaders.Location]
        if (opened.status != HttpStatusCode.OK || session == null) error("GCS upload($objectPath) failed: HTTP ${opened.status.value}")
        var finished = false
        try {
            var sent = 0L
            while (true) {
                val next = if (chunk.size < STORE_CHUNK_BYTES) ByteArray(0) else body.readChunk()
                val total = sent + chunk.size
                if (total + next.size > maxBytes) return null
                val last = next.isEmpty()
                val resp = http.put(session) {
                    header(HttpHeaders.ContentRange, "bytes $sent-${total - 1}/${if (last) "$total" else "*"}")
                    setBody(chunk)
                }
                val expected = if (last) setOf(200, 201) else setOf(308)
                if (resp.status.value !in expected) error("GCS upload($objectPath) failed: HTTP ${resp.status.value}")
                if (last) { finished = true; return total }
                sent = total
                chunk = next
            }
        } finally {
            if (!finished) withContext(NonCancellable) { runCatching { http.delete(session) } }
        }
    }

    override suspend fun delete(objectPath: String) {
        val auth = bearer()
        val resp = http.delete("$objects/${objectPath.encodeURLPathPart()}") { header(HttpHeaders.Authorization, auth) }
        if (resp.status.value !in 200..299 && resp.status != HttpStatusCode.NotFound) {
            error("GCS delete($objectPath) failed: HTTP ${resp.status.value}")
        }
    }

    override suspend fun copy(from: String, to: String) {
        val auth = bearer()
        val resp = http.post("$objects/${from.encodeURLPathPart()}/copyTo/b/$bucket/o/${to.encodeURLPathPart()}") {
            header(HttpHeaders.Authorization, auth)
        }
        if (resp.status != HttpStatusCode.OK) error("GCS copy($from) failed: HTTP ${resp.status.value}")
    }

    override suspend fun list(prefix: String): List<StoredObject> {
        val found = mutableListOf<StoredObject>()
        var page: String? = null
        do {
            val auth = bearer()
            val resp = http.get(objects) {
                header(HttpHeaders.Authorization, auth)
                parameter("prefix", prefix)
                parameter("fields", "items(name,timeCreated),nextPageToken")
                page?.let { parameter("pageToken", it) }
            }
            if (resp.status != HttpStatusCode.OK) error("GCS list($prefix) failed: HTTP ${resp.status.value}")
            val json = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject
            json["items"]?.jsonArray?.forEach { item ->
                val name = item.jsonObject["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                found += StoredObject(name, item.jsonObject["timeCreated"]?.jsonPrimitive?.contentOrNull)
            }
            page = json["nextPageToken"]?.jsonPrimitive?.contentOrNull
        } while (page != null)
        return found
    }
}
