package space.ditto.server.core.git

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Serializable
data class GitHubFile(
    val path: String,
    val sha: String,
    val content: String,
)

@Serializable
data class GitHubTreeEntry(
    val path: String,
    val type: String,
    val sha: String,
)

data class GitHubCommit(val sha: String, val message: String, val author: String, val date: String)

@Serializable
private data class GitHubContentResponse(
    val path: String = "",
    val sha: String = "",
    val content: String = "",
    val encoding: String = "",
)

/** The file changed since the given sha, or exists although none was given. */
class GitHubConflictException(message: String) : IllegalStateException(message)

/**
 * Lightweight Kotlin/Native GitHub REST client for reading and committing
 * files in the dittoSPACE data repository (config/, items/, wiki/).
 */
@OptIn(ExperimentalEncodingApi::class)
class GitHubClient(
    private val http: HttpClient,
    private val owner: String,
    private val repo: String,
    val branch: String = "main",
    private val tokenProvider: suspend () -> String,
    private val apiBase: String = "https://api.github.com",
) {
    private fun requireSafeRepoPath(path: String): String =
        SecurityValidators.safeRelativePath(path)
            ?: throw IllegalArgumentException("unsafe github repo path")

    /** The file at [path], in the newest commit or in [ref]. */
    suspend fun getFile(path: String, ref: String = branch): GitHubFile? {
        val clean = requireSafeRepoPath(path)
        val tok = tokenProvider()
        val resp = http.get("${apiBase.trimEnd('/')}/repos/$owner/$repo/contents/$clean") {
            header(HttpHeaders.Authorization, "Bearer $tok")
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
            parameter("ref", ref)
        }
        if (resp.status == HttpStatusCode.NotFound) return null
        if (resp.status != HttpStatusCode.OK) {
            error("GitHub getFile($clean) failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
        }
        val parsed = CoreJson.decodeFromString<GitHubContentResponse>(resp.bodyAsText())
        val raw = if (parsed.encoding.equals("base64", ignoreCase = true)) {
            val compact = parsed.content.replace("\n", "").replace("\r", "")
            Base64.decode(compact).decodeToString()
        } else {
            parsed.content
        }
        return GitHubFile(path = parsed.path.ifBlank { clean }, sha = parsed.sha, content = raw)
    }

    /**
     * Fetches raw binary bytes for a file in the data repo (e.g. `config/icons/<project>.png`).
     */
    suspend fun getFileBytes(path: String): ByteArray? {
        val clean = requireSafeRepoPath(path)
        val tok = tokenProvider()
        val resp = http.get("${apiBase.trimEnd('/')}/repos/$owner/$repo/contents/$clean") {
            header(HttpHeaders.Authorization, "Bearer $tok")
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
            parameter("ref", branch)
        }
        if (resp.status == HttpStatusCode.NotFound) return null
        if (resp.status != HttpStatusCode.OK) {
            error("GitHub getFileBytes($clean) failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
        }
        val parsed = CoreJson.decodeFromString<GitHubContentResponse>(resp.bodyAsText())
        return if (parsed.encoding.equals("base64", ignoreCase = true)) {
            val compact = parsed.content.replace("\n", "").replace("\r", "")
            Base64.decode(compact)
        } else {
            parsed.content.encodeToByteArray()
        }
    }

    suspend fun putFile(
        path: String,
        content: String,
        message: String,
        sha: String? = null,
    ): String {
        val clean = requireSafeRepoPath(path)
        val tok = tokenProvider()
        val encoded = Base64.encode(content.encodeToByteArray())
        val body = buildJsonObject {
            put("message", message)
            put("content", encoded)
            put("branch", branch)
            if (!sha.isNullOrBlank()) put("sha", sha)
        }
        val resp = http.put("${apiBase.trimEnd('/')}/repos/$owner/$repo/contents/$clean") {
            header(HttpHeaders.Authorization, "Bearer $tok")
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        if (resp.status == HttpStatusCode.Conflict || resp.status == HttpStatusCode.UnprocessableEntity) {
            throw GitHubConflictException("GitHub putFile($clean) conflict: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
        }
        if (resp.status != HttpStatusCode.OK && resp.status != HttpStatusCode.Created) {
            error("GitHub putFile($clean) failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
        }
        val root = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject
        return root["content"]?.jsonObject?.get("sha")?.jsonPrimitive?.content.orEmpty()
    }

    suspend fun deleteFile(
        path: String,
        message: String,
        sha: String,
    ): Boolean {
        val clean = SecurityValidators.safeRelativePath(path)
            ?: error("GitHub deleteFile: unsafe path")
        if (sha.isBlank()) return false
        val tok = tokenProvider()
        val body = buildJsonObject {
            put("message", message)
            put("sha", sha)
            put("branch", branch)
        }
        val resp = http.delete("${apiBase.trimEnd('/')}/repos/$owner/$repo/contents/$clean") {
            header(HttpHeaders.Authorization, "Bearer $tok")
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        return resp.status == HttpStatusCode.OK || resp.status == HttpStatusCode.NotFound
    }

    /**
     * Lists repository paths via GitHub's recursive Git Trees API in a single HTTP request,
     * optionally filtered to entries whose path starts with [prefix].
     */
    suspend fun listTree(prefix: String = ""): List<GitHubTreeEntry> {
        val cleanPrefix = prefix.trimStart('/')
        val tok = tokenProvider()
        val resp = http.get("${apiBase.trimEnd('/')}/repos/$owner/$repo/git/trees/$branch") {
            header(HttpHeaders.Authorization, "Bearer $tok")
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
            parameter("recursive", "1")
        }
        // GitHub answers "conflict" for a repository without a single commit.
        if (resp.status == HttpStatusCode.NotFound || resp.status == HttpStatusCode.Conflict) return emptyList()
        if (resp.status != HttpStatusCode.OK) {
            error("GitHub listTree($cleanPrefix) failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
        }
        val root = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject
        val arr = root["tree"]?.jsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el.jsonObject
            val path = obj["path"]?.jsonPrimitive?.content.orEmpty()
            val type = obj["type"]?.jsonPrimitive?.content.orEmpty()
            val sha = obj["sha"]?.jsonPrimitive?.content.orEmpty()
            if (path.isBlank()) null
            else if (cleanPrefix.isEmpty() || path.startsWith(cleanPrefix)) GitHubTreeEntry(path, type, sha)
            else null
        }
    }

    /** The newest [limit] (at most 100) commits that changed the file at [path], from the commit [from] back. */
    suspend fun listCommits(path: String, from: String = branch, limit: Int = 100): List<GitHubCommit> {
        val clean = requireSafeRepoPath(path)
        val tok = tokenProvider()
        val resp = http.get("${apiBase.trimEnd('/')}/repos/$owner/$repo/commits") {
            header(HttpHeaders.Authorization, "Bearer $tok")
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
            parameter("sha", from)
            parameter("path", clean)
            parameter("per_page", limit.coerceIn(1, 100))
        }
        if (resp.status == HttpStatusCode.NotFound || resp.status == HttpStatusCode.Conflict) return emptyList()
        if (resp.status != HttpStatusCode.OK) {
            error("GitHub listCommits($clean) failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
        }
        return CoreJson.parseToJsonElement(resp.bodyAsText()).jsonArray.map { el ->
            val commit = el.jsonObject["commit"]?.jsonObject
            val author = commit?.get("author") as? JsonObject
            GitHubCommit(
                sha = el.jsonObject["sha"]?.jsonPrimitive?.content.orEmpty(),
                message = commit?.get("message")?.jsonPrimitive?.contentOrNull.orEmpty(),
                author = author?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty(),
                date = author?.get("date")?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }
    }

    /**
     * The texts of files by their sha, many per request (GitHub's GraphQL API). What GitHub does not give as whole
     * text is left out.
     */
    suspend fun getBlobTexts(shas: List<String>): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for (batch in shas.filter(BLOB_SHA::matches).chunked(BLOBS_PER_REQUEST)) {
            val blobs = batch.withIndex().joinToString(" ") { (i, sha) -> "b$i: object(oid: \"$sha\") { ...t }" }
            val query = "query(\$owner: String!, \$name: String!) { repository(owner: \$owner, name: \$name) { $blobs } } " +
                "fragment t on Blob { text isTruncated }"
            val body = buildJsonObject {
                put("query", query)
                putJsonObject("variables") {
                    put("owner", owner)
                    put("name", repo)
                }
            }
            val tok = tokenProvider()
            // GitHub Enterprise Server has it at /api/graphql, next to /api/v3.
            val resp = http.post("${apiBase.trimEnd('/').removeSuffix("/v3")}/graphql") {
                header(HttpHeaders.Authorization, "Bearer $tok")
                header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
            if (resp.status != HttpStatusCode.OK) error("GitHub getBlobTexts failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(300)}")
            val found = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject["data"] as? JsonObject
            val texts = found?.get("repository") as? JsonObject ?: continue
            for ((i, sha) in batch.withIndex()) {
                val blob = texts["b$i"] as? JsonObject ?: continue
                if (blob["isTruncated"]?.jsonPrimitive?.booleanOrNull != false) continue
                out[sha] = blob["text"]?.jsonPrimitive?.contentOrNull ?: continue
            }
        }
        return out
    }

    private companion object {
        const val BLOBS_PER_REQUEST = 100
        val BLOB_SHA = Regex("[0-9a-f]{40,64}")
    }
}
