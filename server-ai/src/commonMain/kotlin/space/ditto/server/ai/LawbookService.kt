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
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    companion object {
        /** AI-specific data lives under ai/ in the data repo, isolated from core data. */
        const val LAWBOOK_PATH = "ai/lawbook.md"
        const val LEGACY_LAWBOOK_PATH = "lawbook.md"
    }

    private var doc: LawbookDocument = LawbookDocument()

    fun current(): LawbookDocument = doc

    fun update(bodyMd: String, authorId: String): LawbookDocument {
        val now = nowMillis().toString()
        doc = LawbookDocument(
            bodyMd = bodyMd.trim(),
            sha = "law-$now-${bodyMd.length}",
            updatedBy = authorId,
            updatedAt = now,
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
