package space.ditto.server.core.git

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
    private val branch: String = "main",
    private val tokenProvider: suspend () -> String,
    private val apiBase: String = "https://api.github.com",
) {
    private fun requireSafeRepoPath(path: String): String =
        SecurityValidators.safeRelativePath(path)
            ?: throw IllegalArgumentException("unsafe github repo path")

    suspend fun getFile(path: String): GitHubFile? {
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
        if (resp.status == HttpStatusCode.NotFound) return emptyList()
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
}
