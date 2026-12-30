package space.ditto.server.core.git

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SharedMap

/** Tells who may write to a repository. Anybody can open a pull request on a public one. */
fun interface RepoWriters {
    /** False also when it can't be found out. */
    suspend fun canWrite(repo: String, login: String): Boolean
}

/**
 * The owner of a personal repository may write to it. For everybody else this asks GitHub, as the events App, which only needs its `metadata: read` permission for it.
 * `author_association` in the event is not enough: `MEMBER` and `COLLABORATOR` can be people who may only read.
 */
class GitHubRepoWriters(
    private val http: HttpClient,
    private val apiBase: String = "https://api.github.com",
    private val app: suspend () -> EventsAppCredentials?,
) : RepoWriters {
    private val tokens = SharedMap<String, GitHubAppTokenProvider>()

    override suspend fun canWrite(repo: String, login: String): Boolean {
        if (!REPO.matches(repo) || !LOGIN.matches(login)) return false
        if (login.equals(repo.substringBefore('/'), ignoreCase = true)) return true // the owner's own repository
        return try {
            permission(repo, login) in WRITING
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            println("github: could not check a pull request's author, ${e::class.simpleName}")
            false
        }
    }

    private suspend fun permission(repo: String, login: String): String? {
        val creds = app()?.takeIf { it.isValid } ?: run {
            println("github: no events App is connected, so a pull request was ignored: only its repository's owner is known to have write access")
            return null
        }
        val key = "${creds.appId}/${repo.lowercase()}"
        val token = tokens[key] ?: tokens.putIfAbsent(
            key,
            GitHubAppTokenProvider(http, creds.appId, creds.privateKeyPem, repo.substringBefore('/'), repo.substringAfter('/'), apiBase),
        )
        val resp = http.get("${apiBase.trimEnd('/')}/repos/$repo/collaborators/${login.replace("[", "%5B").replace("]", "%5D")}/permission") {
            header(HttpHeaders.Authorization, "Bearer ${token.accessToken()}")
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
        }
        if (resp.status == HttpStatusCode.NotFound) return null
        if (resp.status != HttpStatusCode.OK) error("HTTP ${resp.status.value}")
        return CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content
    }

    private companion object {
        /** GitHub reports the role maintain as `write` and triage as `read`. */
        val WRITING = setOf("admin", "write")
        val REPO = Regex("[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9._-]+")
        val LOGIN = Regex("[A-Za-z0-9][A-Za-z0-9_-]*(\\[bot\\])?")
    }
}
