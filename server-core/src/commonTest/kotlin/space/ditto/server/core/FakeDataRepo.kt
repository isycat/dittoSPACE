package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.gitBlobSha
import kotlin.io.encoding.Base64

/** A data repo on GitHub, as far as the server uses it: files with a history, over the same requests. */
class FakeDataRepo(files: Map<String, String> = emptyMap()) {
    class Commit(val sha: String, val message: String, val files: Map<String, String>, val touched: String)

    private val commitList = SharedList<Commit>()
    val commits: List<Commit> get() = commitList.toList()
    val files: Map<String, String> get() = commits.lastOrNull()?.files.orEmpty()
    val requests = SharedList<String>()

    /** Answers GraphQL requests with an error, as a server without it does. */
    var graphQl = true

    init {
        for ((path, content) in files) commit(path, content, "import $path")
    }

    fun commit(path: String, content: String?, message: String) {
        val n = commits.size + 1
        val next = if (content == null) files - path else files + (path to content)
        commitList += Commit(gitBlobSha("commit $n"), message, next, path)
    }

    private val http = HttpClient(
        MockEngine { req ->
            val path = req.url.encodedPath.substringAfter("/repos/org/data/")
            requests += "${req.method.value} $path"
            when {
                req.url.encodedPath.endsWith("/graphql") -> if (graphQl) json(blobs(req.body.toByteArray().decodeToString())) else respond("{}", HttpStatusCode.NotFound)
                path == "git/trees/main" -> json(tree())
                path == "commits" -> json(history(req.url.parameters["path"].orEmpty(), req.url.parameters["sha"].orEmpty(), req.url.parameters["per_page"]?.toInt() ?: 30))
                path.startsWith("contents/") -> contents(path.removePrefix("contents/"), req.method, req.url.parameters["ref"], req.body.toByteArray().decodeToString())
                else -> respond("{}", HttpStatusCode.NotFound)
            }
        },
    )

    val client = GitHubClient(http = http, owner = "org", repo = "data", tokenProvider = { "tok" })

    private fun MockRequestHandleScope.json(body: JsonElement) = respond(body.toString(), HttpStatusCode.OK)

    private fun blobs(request: String): JsonObject {
        val query = CoreJson.parseToJsonElement(request).jsonObject["query"]!!.jsonPrimitive.content
        val bySha = files.values.associateBy(::gitBlobSha)
        return buildJsonObject {
            putJsonObject("data") {
                putJsonObject("repository") {
                    for (m in Regex("(b\\d+): object\\(oid: \"([0-9a-f]+)\"\\)").findAll(query)) {
                        val text = bySha[m.groupValues[2]] ?: continue
                        putJsonObject(m.groupValues[1]) {
                            put("text", text)
                            put("isTruncated", false)
                        }
                    }
                }
            }
        }
    }

    private fun tree() = buildJsonObject {
        put("tree", buildJsonArray {
            for ((path, content) in files) {
                add(buildJsonObject {
                    put("path", path)
                    put("type", "blob")
                    put("sha", gitBlobSha(content))
                })
            }
        })
    }

    private fun history(path: String, from: String, limit: Int) = buildJsonArray {
        val upTo = commits.indexOfFirst { it.sha == from }.let { if (it < 0) commits.size else it + 1 }
        for (c in commits.take(upTo).filter { it.touched == path }.reversed().take(limit)) {
            add(buildJsonObject {
                put("sha", c.sha)
                putJsonObject("commit") {
                    put("message", c.message)
                    putJsonObject("author") {
                        put("name", "data[bot]")
                        put("date", "2026-12-${(10 + commits.indexOf(c)).toString().padStart(2, '0')}T10:00:00Z")
                    }
                }
            })
        }
    }

    private fun MockRequestHandleScope.contents(path: String, method: HttpMethod, ref: String?, body: String) = run {
        val at = if (ref == null || ref == "main") files else commits.firstOrNull { it.sha == ref }?.files.orEmpty()
        val current = at[path]
        when (method) {
            HttpMethod.Get -> if (current == null) respond("{}", HttpStatusCode.NotFound) else json(buildJsonObject {
                put("path", path)
                put("sha", gitBlobSha(current))
                put("encoding", "base64")
                put("content", Base64.encode(current.encodeToByteArray()))
            })
            else -> {
                val req = CoreJson.parseToJsonElement(body).jsonObject
                val sha = req["sha"]?.jsonPrimitive?.content
                if (sha != current?.let(::gitBlobSha)) {
                    respond("{}", HttpStatusCode.Conflict)
                } else {
                    val content = req["content"]?.jsonPrimitive?.content?.let { Base64.decode(it).decodeToString() }
                    commit(path, content.takeIf { method == HttpMethod.Put }, req["message"]!!.jsonPrimitive.content)
                    json(buildJsonObject { putJsonObject("content") { put("sha", content?.let(::gitBlobSha).orEmpty()) } })
                }
            }
        }
    }
}
