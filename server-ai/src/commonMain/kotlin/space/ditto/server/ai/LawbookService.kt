package space.ditto.server.ai

import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SingleFlight
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.git.FIRST_LOAD_WAIT
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.git.REFRESH_WAIT
import space.ditto.server.core.git.SAVE_WAIT
import space.ditto.server.core.receiveBoundedText
import space.ditto.server.core.writeFileBytes
import space.ditto.server.core.readFileBytes
import kotlin.concurrent.Volatile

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
    private val git: GitWorker = GitWorker.shared,
    /** The lawbook file of a local vault. Used when there is no [github]. */
    private val localFile: String? = null,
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

    private data class Loaded(
        val doc: LawbookDocument = LawbookDocument(),
        val path: String = "",
        val fromGit: Boolean = false,
        val atMillis: Long = 0L,
    )

    private val refresh = SingleFlight(git.scope)

    @Volatile
    private var loaded = Loaded()

    suspend fun current(): LawbookDocument {
        val gh = github ?: return localFile?.let(::readLocal) ?: loaded.doc
        val cur = loaded
        if (if (cur.fromGit) refresh.coolingDown || (nowMillis() - cur.atMillis) < cacheTtlMillis else refresh.stalledRecently) return cur.doc
        refresh.run(if (cur.fromGit) REFRESH_WAIT else FIRST_LOAD_WAIT) { reload(gh) }
        return loaded.doc
    }

    private fun readLocal(path: String): LawbookDocument? {
        val raw = readFileBytes(path)?.decodeToString() ?: return null
        val (body, updatedBy, updatedAt) = parseFrontmatter(raw)
        return LawbookDocument(bodyMd = body, sha = "law-${raw.hashCode()}", updatedBy = updatedBy, updatedAt = updatedAt)
    }

    private suspend fun reload(gh: GitHubClient) {
        val before = loaded
        val now = nowMillis()
        val fetched = gh.getFile(LAWBOOK_PATH) ?: gh.getFile(LEGACY_LAWBOOK_PATH)
        val next = if (fetched != null) {
            val (cleanBody, fmUpdatedBy, fmUpdatedAt) = parseFrontmatter(fetched.content)
            Loaded(
                doc = before.doc.copy(
                    bodyMd = cleanBody,
                    sha = fetched.sha,
                    updatedBy = fmUpdatedBy.ifBlank { before.doc.updatedBy },
                    updatedAt = fmUpdatedAt.ifBlank { before.doc.updatedAt },
                ),
                path = fetched.path,
                fromGit = true,
                atMillis = now,
            )
        } else {
            Loaded(fromGit = true, atMillis = now)
        }
        // A change saved while the file was being read is newer than the file. Both run on the git thread.
        if (loaded === before) loaded = next
    }

    suspend fun update(bodyMd: String, authorId: String): LawbookDocument {
        val trimmed = bodyMd.trim()
        val now = nowMillis()
        val gh = github
        if (gh != null) {
            val saved = git.runQueued("save $LAWBOOK_PATH", SAVE_WAIT) {
                val cur = loaded
                val existingSha = when {
                    cur.path == LAWBOOK_PATH && cur.doc.sha.isNotBlank() -> cur.doc.sha
                    else -> runCatching { gh.getFile(LAWBOOK_PATH)?.sha }.getOrNull()
                }
                val newSha = gh.putFile(
                    path = LAWBOOK_PATH,
                    content = trimmed,
                    message = "lawbook: update by $authorId",
                    sha = existingSha,
                )
                val doc = LawbookDocument(
                    bodyMd = trimmed,
                    sha = newSha.ifBlank { "law-$now-${trimmed.length}" },
                    updatedBy = authorId,
                    updatedAt = now.toString(),
                )
                loaded = Loaded(doc, LAWBOOK_PATH, fromGit = true, atMillis = now)
                doc
            }
            if (saved == null) error("GitHub is slow to answer; the lawbook change is still being saved")
            return saved.getOrThrow()
        }
        val doc = LawbookDocument(
            bodyMd = trimmed,
            sha = "law-$now-${trimmed.length}",
            updatedBy = authorId,
            updatedAt = now.toString(),
        )
        if (localFile != null) {
            val file = "---\nupdated_by: ${doc.updatedBy}\nupdated_at: ${doc.updatedAt}\n---\n\n$trimmed\n"
            if (!writeFileBytes(localFile, file.encodeToByteArray())) error("the lawbook file cannot be written")
        }
        loaded = Loaded(doc)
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
                val canEdit = accessControl.can(p.member.id, p.member.role, Permission.LAWBOOK_WRITE)
                call.respondJson(HttpStatusCode.OK, formatLawbookResponse(current(), canEdit))
            }
        }
        routing.put("/api/lawbook") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.LAWBOOK_WRITE)) {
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
