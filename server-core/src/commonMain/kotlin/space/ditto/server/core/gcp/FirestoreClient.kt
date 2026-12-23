package space.ditto.server.core.gcp

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators

data class FirestoreDocument(
    val name: String,
    val fields: JsonObject,
    val createTime: String? = null,
    val updateTime: String? = null,
) {
    val id: String get() = name.substringAfterLast('/')
}

/** Documents by path (`collection/id`). Firestore on a hosted server, files in the vault on a local one. */
interface DocumentStore {
    suspend fun getDocument(path: String): FirestoreDocument?

    /** Replaces the document, or with [updateMask] only those fields. Creates it if there is none. */
    suspend fun patchDocument(
        path: String,
        fields: JsonObject,
        updateMask: List<String>? = null,
        timestampFields: Set<String> = emptySet(),
    ): FirestoreDocument

    /** False when there was no such document. */
    suspend fun deleteDocument(path: String): Boolean

    suspend fun listDocuments(collectionPath: String, pageSize: Int = 100): List<FirestoreDocument>
}

/**
 * Lightweight Kotlin/Native Firestore v1 REST client (zero JVM / gRPC dependency).
 */
class FirestoreClient(
    private val http: HttpClient,
    private val tokenProvider: TokenProvider,
    val projectId: String,
    val databaseId: String = "(default)",
    private val baseUrl: String = "https://firestore.googleapis.com",
) : DocumentStore {
    private val documentsRoot: String
        get() = "${baseUrl.trimEnd('/')}/v1/projects/$projectId/databases/$databaseId/documents"

    private fun requireSafePath(path: String): String =
        SecurityValidators.safeRelativePath(path)
            ?: throw IllegalArgumentException("unsafe firestore path")

    override suspend fun getDocument(path: String): FirestoreDocument? {
        val safePath = requireSafePath(path)
        val token = tokenProvider.accessToken()
        val resp = http.get("$documentsRoot/$safePath") {
            header(HttpHeaders.Authorization, "Bearer $token")
            parameter("prettyPrint", false) // about half the size
        }
        if (resp.status == HttpStatusCode.NotFound) return null
        if (resp.status != HttpStatusCode.OK) {
            error("Firestore getDocument($safePath) failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
        }
        return decodeDocument(CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject)
    }

    override suspend fun patchDocument(
        path: String,
        fields: JsonObject,
        updateMask: List<String>?,
        timestampFields: Set<String>,
    ): FirestoreDocument {
        val safePath = requireSafePath(path)
        val token = tokenProvider.accessToken()
        val body = buildJsonObject {
            put("fields", encodeFields(fields, timestampFields))
        }
        val resp = http.patch("$documentsRoot/$safePath") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            updateMask?.forEach { field -> parameter("updateMask.fieldPaths", field) }
            setBody(body.toString())
        }
        if (resp.status != HttpStatusCode.OK) {
            error("Firestore patchDocument($safePath) failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
        }
        return decodeDocument(CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject)
    }

    /** One document change of a [commit]. With [updateMask] only those fields change. */
    class Write(val path: String, val fields: JsonObject, val updateMask: List<String>? = null)

    /** Applies all [writes] or none. The answer holds no document, unlike the one of [patchDocument]. */
    suspend fun commit(writes: List<Write>) {
        val root = documentsRoot
        val body = buildJsonObject {
            put("writes", buildJsonArray {
                for (w in writes) {
                    add(buildJsonObject {
                        put("update", buildJsonObject {
                            put("name", "${root.substringAfter("/v1/")}/${requireSafePath(w.path)}")
                            put("fields", encodeFields(w.fields))
                        })
                        w.updateMask?.let { mask ->
                            put("updateMask", buildJsonObject { put("fieldPaths", JsonArray(mask.map(::JsonPrimitive))) })
                        }
                    })
                }
            })
        }
        val token = tokenProvider.accessToken()
        val resp = http.post("$root:commit") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        if (resp.status != HttpStatusCode.OK) {
            error("Firestore commit failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
        }
    }

    override suspend fun deleteDocument(path: String): Boolean {
        val safePath = requireSafePath(path)
        val token = tokenProvider.accessToken()
        val resp = http.delete("$documentsRoot/$safePath") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        if (resp.status == HttpStatusCode.NotFound) return false
        if (resp.status != HttpStatusCode.OK) {
            error("Firestore deleteDocument($safePath) failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
        }
        return true
    }

    override suspend fun listDocuments(collectionPath: String, pageSize: Int): List<FirestoreDocument> {
        val safeCollection = requireSafePath(collectionPath)
        val token = tokenProvider.accessToken()
        val out = mutableListOf<FirestoreDocument>()
        var pageToken: String? = null
        do {
            val resp = http.get("$documentsRoot/$safeCollection") {
                header(HttpHeaders.Authorization, "Bearer $token")
                parameter("pageSize", pageSize)
                if (!pageToken.isNullOrBlank()) parameter("pageToken", pageToken)
            }
            if (resp.status == HttpStatusCode.NotFound) break
            if (resp.status != HttpStatusCode.OK) {
                error("Firestore listDocuments($safeCollection) failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
            }
            val root = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject
            root["documents"]?.jsonArray?.forEach { el ->
                out.add(decodeDocument(el.jsonObject))
            }
            pageToken = root["nextPageToken"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        } while (pageToken != null)
        return out
    }

    suspend fun runQuery(parentPath: String, structuredQuery: JsonObject): List<FirestoreDocument> {
        val token = tokenProvider.accessToken()
        val target = if (parentPath.isBlank()) "$documentsRoot:runQuery" else "$documentsRoot/${requireSafePath(parentPath)}:runQuery"
        val body = buildJsonObject {
            put("structuredQuery", structuredQuery)
        }
        val resp = http.post(target) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        if (resp.status != HttpStatusCode.OK) {
            error("Firestore runQuery failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
        }
        val arr = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonArray
        return arr.mapNotNull { row ->
            row.jsonObject["document"]?.jsonObject?.let(::decodeDocument)
        }
    }

    companion object {
        fun encodeFields(obj: JsonObject, timestampFields: Set<String> = emptySet()): JsonObject = buildJsonObject {
            for ((k, v) in obj) {
                if (k in timestampFields && v is JsonPrimitive && v.isString && v.content.isNotBlank()) {
                    put(k, buildJsonObject { put("timestampValue", v.content) })
                } else {
                    put(k, encodeValue(v, timestampFields))
                }
            }
        }

        fun encodeValue(el: JsonElement, timestampFields: Set<String> = emptySet()): JsonObject = when (el) {
            is JsonNull -> buildJsonObject { put("nullValue", JsonNull) }
            is JsonPrimitive -> {
                if (el.isString) {
                    buildJsonObject { put("stringValue", el.content) }
                } else {
                    val b = el.booleanOrNull
                    val l = el.longOrNull
                    val d = el.doubleOrNull
                    when {
                        b != null -> buildJsonObject { put("booleanValue", b) }
                        l != null -> buildJsonObject { put("integerValue", l.toString()) }
                        d != null -> buildJsonObject { put("doubleValue", d) }
                        else -> buildJsonObject { put("stringValue", el.content) }
                    }
                }
            }
            is JsonArray -> buildJsonObject {
                put("arrayValue", buildJsonObject {
                    put("values", buildJsonArray {
                        el.forEach { add(encodeValue(it, timestampFields)) }
                    })
                })
            }
            is JsonObject -> buildJsonObject {
                put("mapValue", buildJsonObject {
                    put("fields", encodeFields(el, timestampFields))
                })
            }
        }

        fun decodeDocument(doc: JsonObject): FirestoreDocument {
            val name = doc["name"]?.jsonPrimitive?.content.orEmpty()
            val rawFields = doc["fields"]?.jsonObject ?: JsonObject(emptyMap())
            val createTime = doc["createTime"]?.jsonPrimitive?.content
            val updateTime = doc["updateTime"]?.jsonPrimitive?.content
            return FirestoreDocument(
                name = name,
                fields = decodeFields(rawFields),
                createTime = createTime,
                updateTime = updateTime,
            )
        }

        fun decodeFields(raw: JsonObject): JsonObject = buildJsonObject {
            for ((k, v) in raw) {
                put(k, decodeValue(v.jsonObject))
            }
        }

        fun decodeValue(v: JsonObject): JsonElement = when {
            "nullValue" in v -> JsonNull
            "stringValue" in v -> JsonPrimitive(v["stringValue"]!!.jsonPrimitive.content)
            "timestampValue" in v -> JsonPrimitive(v["timestampValue"]!!.jsonPrimitive.content)
            "booleanValue" in v -> JsonPrimitive(v["booleanValue"]!!.jsonPrimitive.booleanOrNull ?: false)
            "integerValue" in v -> {
                val raw = v["integerValue"]!!.jsonPrimitive.content
                JsonPrimitive(raw.toLongOrNull() ?: 0L)
            }
            "doubleValue" in v -> {
                val raw = v["doubleValue"]!!.jsonPrimitive.doubleOrNull ?: 0.0
                JsonPrimitive(raw)
            }
            "arrayValue" in v -> {
                val values = v["arrayValue"]?.jsonObject?.get("values")?.jsonArray
                buildJsonArray {
                    values?.forEach { add(decodeValue(it.jsonObject)) }
                }
            }
            "mapValue" in v -> {
                val fields = v["mapValue"]?.jsonObject?.get("fields")?.jsonObject ?: JsonObject(emptyMap())
                decodeFields(fields)
            }
            else -> JsonNull
        }
    }
}
