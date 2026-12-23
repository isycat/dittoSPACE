package space.ditto.server.core.local

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.deleteFile
import space.ditto.server.core.ensureDir
import space.ditto.server.core.fileExists
import space.ditto.server.core.gcp.DocumentStore
import space.ditto.server.core.gcp.FirestoreDocument
import space.ditto.server.core.listFilesRecursive
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes

/**
 * [DocumentStore] of a local vault: `<rootDir>/<collection>/<id>.md`, with one front matter line per field.
 * Each value is written as JSON, which is valid YAML.
 */
class LocalDocumentStore(rootDir: String) : DocumentStore {
    private val root = rootDir.trimEnd('/', '\\')
    private val mutex = Mutex()

    private fun file(path: String): String = "$root/${safe(path)}.md"

    private fun safe(path: String): String =
        SecurityValidators.safeRelativePath(path) ?: throw IllegalArgumentException("unsafe document path")

    override suspend fun getDocument(path: String): FirestoreDocument? = mutex.withLock { read(path) }

    override suspend fun patchDocument(
        path: String,
        fields: JsonObject,
        updateMask: List<String>?,
        timestampFields: Set<String>,
    ): FirestoreDocument = mutex.withLock {
        val next = if (updateMask == null) {
            fields
        } else {
            val kept = read(path)?.fields.orEmpty().filterKeys { it !in updateMask }
            JsonObject(kept + fields.filterKeys { it in updateMask })
        }
        val target = file(path)
        ensureDir(target.substringBeforeLast('/'))
        if (!writeFileBytes(target, render(next).encodeToByteArray())) error("cannot write $target")
        FirestoreDocument(name = safe(path), fields = next)
    }

    override suspend fun deleteDocument(path: String): Boolean = mutex.withLock {
        val target = file(path)
        fileExists(target) && deleteFile(target)
    }

    override suspend fun listDocuments(collectionPath: String, pageSize: Int): List<FirestoreDocument> = mutex.withLock {
        val collection = safe(collectionPath)
        listFilesRecursive("$root/$collection")
            .filter { it.endsWith(".md") && '/' !in it }
            .sorted()
            .mapNotNull { read("$collection/${it.removeSuffix(".md")}") }
    }

    private fun read(path: String): FirestoreDocument? {
        val target = file(path)
        if (!fileExists(target)) return null
        val raw = readFileBytes(target)?.decodeToString() ?: error("cannot read $target")
        return FirestoreDocument(name = safe(path), fields = parse(raw, target))
    }

    private fun render(fields: JsonObject): String = buildString {
        append("---\n")
        for ((key, value) in fields) append(JsonPrimitive(key)).append(": ").append(value).append('\n')
        append("---\n")
    }

    private fun parse(raw: String, target: String): JsonObject {
        val lines = raw.replace("\r\n", "\n").split('\n')
        val end = lines.drop(1).indexOf("---")
        if (lines.first() != "---" || end < 0) error("$target has no front matter")
        val fields = linkedMapOf<String, JsonElement>()
        for (line in lines.subList(1, end + 1)) {
            if (line.isBlank()) continue
            val split = KEY.find(line) ?: error("$target: cannot read the line: ${line.take(80)}")
            val key = CoreJson.parseToJsonElement(split.value.trimEnd(' ', ':')).jsonPrimitive.content
            fields[key] = CoreJson.parseToJsonElement(line.substring(split.range.last + 1))
        }
        return JsonObject(fields)
    }

    private companion object {
        /** A JSON string, then the colon. */
        val KEY = Regex("^\"(?:[^\"\\\\]|\\\\.)*\": ")
    }
}
