package space.ditto.server.ai

import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.receiveBoundedText

@Serializable
data class LawbookDocument(
    @SerialName("body_md") val bodyMd: String = "",
    val sha: String = "",
    @SerialName("updated_by") val updatedBy: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
)

@Serializable
private data class PutLawbookReq(
    @SerialName("body_md") val bodyMd: String? = null,
    val text: String? = null,
    val version: String? = null,
)

class LawbookService(
    private val github: GitHubClient? = null,
    private val cacheTtlMillis: Long = 60_000L,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl = AccessControl(),
) {
    companion object {
        /** AI-specific data lives under ai/ in the data repo, isolated from core data. */
        const val LAWBOOK_PATH = "ai/lawbook.md"
        const val LEGACY_LAWBOOK_PATH = "lawbook.md"

        /**
         * Strips optional YAML frontmatter (`---\n...\n---\n`) from a lawbook markdown file
         * and extracts `(bodyMd, updatedBy, updatedAt)`.
         */
        fun parseFrontmatter(raw: String): Triple<String, String, String> {
            val normalized = raw.replace("\r\n", "\n").trimStart()
            if (!normalized.startsWith("---\n")) {
                return Triple(raw.trim(), "", "")
            }
            val lines = normalized.lines()
            val endIdx = lines.drop(1).indexOfFirst { it.trim() == "---" }
            if (endIdx < 0) {
                return Triple(raw.trim(), "", "")
            }
            var updatedBy = ""
            var updatedAt = ""
            for (line in lines.subList(1, endIdx + 1)) {
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim().trim('"', '\'')
                when (key) {
                    "updated_by" -> updatedBy = value
                    "updated", "updated_at" -> updatedAt = value
                }
            }
            val body = lines.drop(endIdx + 2).joinToString("\n").trim()
            return Triple(body, updatedBy, updatedAt)
        }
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
            val (cleanBody, fmUpdatedBy, fmUpdatedAt) = parseFrontmatter(fetched.content)
            doc = doc.copy(
                bodyMd = cleanBody,
                sha = fetched.sha,
                updatedBy = fmUpdatedBy.ifBlank { doc.updatedBy },
                updatedAt = fmUpdatedAt.ifBlank { doc.updatedAt },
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

    private fun formatLawbookResponse(d: LawbookDocument, canEdit: Boolean): String {
        val obj = kotlinx.serialization.json.buildJsonObject {
            put("text", kotlinx.serialization.json.JsonPrimitive(d.bodyMd))
            put("body_md", kotlinx.serialization.json.JsonPrimitive(d.bodyMd))
            put("version", kotlinx.serialization.json.JsonPrimitive(d.sha))
            put("sha", kotlinx.serialization.json.JsonPrimitive(d.sha))
            put("updated", kotlinx.serialization.json.JsonPrimitive(d.updatedAt))
            put("updated_at", kotlinx.serialization.json.JsonPrimitive(d.updatedAt))
            put("updated_by", kotlinx.serialization.json.JsonPrimitive(d.updatedBy))
            put("can_edit", kotlinx.serialization.json.JsonPrimitive(canEdit))
            put("rejected", kotlinx.serialization.json.JsonPrimitive(""))
        }
        return CoreJson.encodeToString(obj)
    }

    fun install(routing: Routing, verifier: SessionVerifier) {
        routing.get("/api/lawbook") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.ROBOTS_READ)) {
                    return@requireMember
                }
                val canEdit = accessControl.can(p.member.id, p.member.role, Permission.ADMIN)
                call.respondJson(HttpStatusCode.OK, formatLawbookResponse(current(), canEdit))
            }
        }
        routing.put("/api/lawbook") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.ADMIN)) {
                    return@requireMember
                }
                val raw = call.receiveBoundedText(256 * 1024)
                if (raw == null) {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                    return@requireMember
                }
                val req = runCatching { CoreJson.decodeFromString<PutLawbookReq>(raw) }.getOrNull()
                if (req == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json"}""")
                    return@requireMember
                }
                val body = req.text ?: req.bodyMd.orEmpty()
                val saved = update(body, p.member.id)
                call.respondJson(HttpStatusCode.OK, formatLawbookResponse(saved, canEdit = true))
            }
        }
    }
}
