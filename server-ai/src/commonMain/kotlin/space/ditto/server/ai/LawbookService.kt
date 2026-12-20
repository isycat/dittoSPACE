package space.ditto.server.ai

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.git.GitHubClient

@Serializable
data class LawbookDocument(
    @SerialName("body_md") val bodyMd: String = "",
    val sha: String = "",
    @SerialName("updated_by") val updatedBy: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
)

@Serializable
private data class PutLawbookReq(
    @SerialName("body_md") val bodyMd: String = "",
)

class LawbookService(
    private val github: GitHubClient? = null,
    private val cacheTtlMillis: Long = 60_000L,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    companion object {
        /** AI-specific data lives under ai/ in the data repo, isolated from core data. */
        const val LAWBOOK_PATH = "ai/lawbook.md"
        const val LEGACY_LAWBOOK_PATH = "lawbook.md"
    }

    private var doc: LawbookDocument = LawbookDocument()
    private var loadedFromGit: Boolean = false
    private var loadedPath: String = ""
    private var cachedAtMillis: Long = 0L

    suspend fun current(): LawbookDocument {
        val gh = github ?: return doc
        val now = nowMillis()
        if (loadedFromGit && (now - cachedAtMillis) < cacheTtlMillis) {
            return doc
        }
        val fetched = runCatching {
            gh.getFile(LAWBOOK_PATH) ?: gh.getFile(LEGACY_LAWBOOK_PATH)
        }.getOrElse {
            return doc
        }
        loadedFromGit = true
        cachedAtMillis = now
        if (fetched != null) {
            loadedPath = fetched.path
            doc = doc.copy(
                bodyMd = fetched.content.trim(),
                sha = fetched.sha,
            )
        } else {
            loadedPath = ""
            doc = LawbookDocument()
        }
        return doc
    }

    suspend fun update(bodyMd: String, authorId: String): LawbookDocument {
        val trimmed = bodyMd.trim()
        val now = nowMillis()
        val gh = github
        if (gh != null) {
            val existingSha = when {
                loadedPath == LAWBOOK_PATH && doc.sha.isNotBlank() -> doc.sha
                else -> runCatching { gh.getFile(LAWBOOK_PATH)?.sha }.getOrNull()
            }
            val newSha = gh.putFile(
                path = LAWBOOK_PATH,
                content = trimmed,
                message = "lawbook: update by $authorId",
                sha = existingSha,
            )
            doc = LawbookDocument(
                bodyMd = trimmed,
                sha = newSha.ifBlank { "law-$now-${trimmed.length}" },
                updatedBy = authorId,
                updatedAt = now.toString(),
            )
            loadedFromGit = true
            loadedPath = LAWBOOK_PATH
            cachedAtMillis = now
            return doc
        }
        doc = LawbookDocument(
            bodyMd = trimmed,
            sha = "law-$now-${trimmed.length}",
            updatedBy = authorId,
            updatedAt = now.toString(),
        )
        return doc
    }

    fun install(routing: Routing, verifier: SessionVerifier) {
        routing.get("/api/lawbook") {
            call.requireMember(verifier) {
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(current()))
            }
        }
        routing.put("/api/lawbook") {
            call.requireMember(verifier) { p ->
                if (p.member.role != "owner") {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"owner required"}""")
                    return@requireMember
                }
                val raw = runCatching { call.receiveText() }.getOrNull().orEmpty()
                val req = runCatching { CoreJson.decodeFromString<PutLawbookReq>(raw) }.getOrNull()
                if (req == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json"}""")
                    return@requireMember
                }
                val saved = update(req.bodyMd, p.member.id)
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(saved))
            }
        }
    }
}
