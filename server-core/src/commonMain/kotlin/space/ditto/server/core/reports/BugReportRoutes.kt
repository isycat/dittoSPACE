package space.ditto.server.core.reports

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.images.ImageStore
import space.ditto.server.core.images.ImagesRoutes
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random

private const val MAX_STAGE_BODY_BYTES = 16 * 1024 * 1024
private const val MAX_SCREENSHOT_BYTES = 10 * 1024 * 1024
private const val MAX_ATTACHMENTS = 10
private const val MAX_ATTACHMENT_TEXT_CHARS = 128 * 1024
private const val MAX_STAGED_REPORTS = 200
private const val DEFAULT_TTL_MILLIS = 30L * 60L * 1000L

@Serializable
data class StagedMark(
    val kind: String = "",
    val x: Int = 0,
    val y: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val text: String? = null,
)

@Serializable
data class StagedAttachment(
    val name: String = "",
    @SerialName("content_type") val contentType: String = "text/plain",
    val text: String? = null,
    val base64: String? = null,
)

@Serializable
data class StageBugReportReq(
    val project: String = "",
    val app: String = "",
    @SerialName("app_name") val appName: String = "",
    val version: String = "",
    val system: String = "",
    val title: String = "",
    val description: String = "",
    @SerialName("screenshot_png_base64") val screenshotPngBase64: String? = null,
    @SerialName("window_size") val windowSize: String = "",
    @SerialName("crop_area") val cropArea: String = "",
    val context: Map<String, String> = emptyMap(),
    val marks: List<StagedMark> = emptyList(),
    val attachments: List<StagedAttachment> = emptyList(),
)

@Serializable
data class SubmitStagedReportReq(
    val project: String? = null,
    val title: String? = null,
    val description: String? = null,
)

private data class SubmittedItemSummary(
    val id: String,
    val project: String,
    val title: String,
    val approved: Boolean,
    val state: String,
    val createdBy: String,
    val url: String,
)

private data class StagedReport(
    val token: String,
    val createdAtMillis: Long,
    val project: String,
    val app: String,
    val appName: String,
    val version: String,
    val system: String,
    val title: String,
    val description: String,
    var screenshotBytes: ByteArray?,
    val screenshotMime: String?,
    val screenshotExt: String?,
    val windowSize: String,
    val cropArea: String,
    val context: Map<String, String>,
    val marks: List<StagedMark>,
    val attachments: List<StagedAttachment>,
    var submitted: SubmittedItemSummary? = null,
)

/**
 * Browser-mediated bug report intake for desktop apps (ditto3D, dittoCAD, etc.).
 *
 * 1. The desktop app stages the report bundle via `POST /api/reports/stage` (public, bounded TTL)
 *    and opens the returned review URL (`/report/{token}`) in the user's default browser.
 * 2. The browser loads `/report/{token}` on dittoSPACE's own origin (so `SameSite=Lax` `__session`
 *    cookies and Firebase Auth state apply naturally), fetches `GET /api/reports/stage/{token}` to
 *    preview the report and show whether it will be submitted as the signed-in user (pre-approved
 *    if they hold `ITEMS_CREATE_APPROVED` for that project) or anonymously (pending approval).
 * 3. Clicking Submit calls same-origin `POST /api/reports/stage/{token}/submit`, which checks
 *    [AccessControl] for the caller + target project, uploads the screenshot to [ImageStore], and
 *    creates the bug item in [BacklogService].
 */
class BugReportRoutes(
    private val verifier: SessionVerifier,
    private val backlog: BacklogService,
    private val imageStore: ImageStore,
    private val accessControl: AccessControl = AccessControl(),
    private val publicOrigin: String = "",
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private val staged = linkedMapOf<String, StagedReport>()

    @OptIn(ExperimentalEncodingApi::class)
    fun install(routing: Routing) {
        routing.post("/api/reports/stage") {
            val raw = runCatching { call.receiveText() }.getOrNull().orEmpty()
            if (raw.length > MAX_STAGE_BODY_BYTES) {
                call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large","message":"report payload too large"}""")
                return@post
            }
            val req = runCatching { CoreJson.decodeFromString<StageBugReportReq>(raw) }.getOrNull()
            if (req == null) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json","message":"invalid report json"}""")
                return@post
            }
            val cleanDesc = req.description.trim()
            val cleanTitle = req.title.trim().ifEmpty { deriveTitle(cleanDesc) }
            if (cleanTitle.isEmpty()) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"title or description is required"}""")
                return@post
            }

            var screenshotBytes: ByteArray? = null
            var screenshotMime: String? = null
            var screenshotExt: String? = null
            if (!req.screenshotPngBase64.isNullOrBlank()) {
                val decoded = runCatching { Base64.decode(req.screenshotPngBase64.trim()) }.getOrNull()
                if (decoded == null || decoded.isEmpty()) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid base64 screenshot"}""")
                    return@post
                }
                if (decoded.size > MAX_SCREENSHOT_BYTES) {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large","message":"screenshot exceeds 10 MB"}""")
                    return@post
                }
                val sniffed = ImagesRoutes.sniffImage(decoded)
                if (sniffed == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"unsupported screenshot format"}""")
                    return@post
                }
                screenshotExt = sniffed.first
                screenshotMime = sniffed.second
                screenshotBytes = decoded
            }

            val sanitizedAttachments = req.attachments
                .take(MAX_ATTACHMENTS)
                .mapNotNull { att ->
                    val name = att.name.trim()
                    if (name.isEmpty()) return@mapNotNull null
                    val text = att.text?.take(MAX_ATTACHMENT_TEXT_CHARS)
                    val b64 = if (text == null) att.base64?.take(MAX_ATTACHMENT_TEXT_CHARS) else null
                    StagedAttachment(name = name, contentType = att.contentType.ifBlank { "text/plain" }, text = text, base64 = b64)
                }

            val now = nowMillis()
            evictExpired(now)
            while (staged.size >= MAX_STAGED_REPORTS) {
                val oldest = staged.keys.firstOrNull() ?: break
                staged.remove(oldest)
            }

            val token = newToken(now)
            val cleanProject = req.project.trim().ifEmpty { req.app.trim() }.lowercase()
            val report = StagedReport(
                token = token,
                createdAtMillis = now,
                project = cleanProject,
                app = req.app.trim().ifEmpty { cleanProject },
                appName = req.appName.trim().ifEmpty { req.app.trim().ifEmpty { cleanProject } },
                version = req.version.trim(),
                system = req.system.trim(),
                title = cleanTitle,
                description = cleanDesc,
                screenshotBytes = screenshotBytes,
                screenshotMime = screenshotMime,
                screenshotExt = screenshotExt,
                windowSize = req.windowSize.trim(),
                cropArea = req.cropArea.trim(),
                context = req.context,
                marks = req.marks,
                attachments = sanitizedAttachments,
            )
            staged[token] = report

            val reviewUrl = reviewUrlFor(call, token)
            val resp = buildJsonObject {
                put("token", token)
                put("url", reviewUrl)
                put("expires_in_seconds", (ttlMillis / 1000L).toInt())
            }
            call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(resp))
        }

        routing.get("/api/reports/stage/{token}") {
            val token = call.parameters["token"].orEmpty().trim()
            val report = findReport(token)
            if (report == null) {
                call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found","message":"staged bug report not found or expired"}""")
                return@get
            }
            val principal = optionalPrincipal(call)
            val actorId = principal?.member?.id ?: ANONYMOUS_ACTOR
            val actorRole = principal?.member?.role ?: ANONYMOUS_ROLE
            val actorName = principal?.member?.name?.ifBlank { principal.member.id } ?: "Anonymous"

            val projects = runCatching { backlog.listProjects() }.getOrDefault(emptyList())
            val resolvedProject = resolveProjectId(report.project, projects)
            val canSubmit = accessControl.can(actorId, actorRole, Permission.ITEMS_CREATE, project = resolvedProject)
            val preApproved = accessControl.can(actorId, actorRole, Permission.ITEMS_CREATE_APPROVED, project = resolvedProject)
            val canReadBacklog = accessControl.can(actorId, actorRole, Permission.BACKLOG_READ, project = resolvedProject)

            val out = buildJsonObject {
                put("token", report.token)
                put("project", resolvedProject)
                put("app", report.app)
                put("app_name", report.appName)
                put("version", report.version)
                put("system", report.system)
                put("title", report.title)
                put("description", report.description)
                put("has_screenshot", report.screenshotBytes != null)
                if (report.screenshotBytes != null) {
                    put("screenshot_url", "/api/reports/stage/${report.token}/screenshot")
                }
                put("window_size", report.windowSize)
                put("crop_area", report.cropArea)
                put("context", buildJsonObject {
                    for ((k, v) in report.context) put(k, v)
                })
                put("marks", buildJsonArray {
                    for (m in report.marks) {
                        add(buildJsonObject {
                            put("kind", m.kind)
                            put("x", m.x)
                            put("y", m.y)
                            put("width", m.width)
                            put("height", m.height)
                            if (m.text != null) put("text", m.text)
                        })
                    }
                })
                put("attachments", buildJsonArray {
                    for (att in report.attachments) {
                        add(buildJsonObject {
                            put("name", att.name)
                            put("content_type", att.contentType)
                            put("size", att.text?.length ?: att.base64?.length ?: 0)
                        })
                    }
                })
                put("signed_in", principal != null)
                put("actor", actorId)
                put("actor_name", actorName)
                put("actor_role", actorRole)
                put("can_submit", canSubmit)
                put("pre_approved", preApproved)
                put("can_read_backlog", canReadBacklog)
                put("projects", buildJsonArray {
                    for (p in projects) {
                        add(buildJsonObject {
                            put("id", p.id)
                            put("name", p.name)
                            put("key", p.key)
                        })
                    }
                })
                report.submitted?.let { sub ->
                    put("submitted_item", encodeSubmitted(sub))
                }
            }
            call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
        }

        routing.get("/api/reports/stage/{token}/screenshot") {
            val token = call.parameters["token"].orEmpty().trim()
            val report = findReport(token)
            val bytes = report?.screenshotBytes
            val mime = report?.screenshotMime
            if (bytes == null || mime == null) {
                call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                return@get
            }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondBytes(bytes, ContentType.parse(mime), HttpStatusCode.OK)
        }

        routing.post("/api/reports/stage/{token}/submit") {
            val rawCt = call.request.headers[HttpHeaders.ContentType].orEmpty()
            val mime = rawCt.substringBefore(';').trim()
            if (!mime.equals("application/json", ignoreCase = true)) {
                call.respondJson(HttpStatusCode.UnsupportedMediaType, """{"error":"json_only"}""")
                return@post
            }

            val token = call.parameters["token"].orEmpty().trim()
            val report = findReport(token)
            if (report == null) {
                call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found","message":"staged bug report not found or expired"}""")
                return@post
            }
            report.submitted?.let { already ->
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(encodeSubmitted(already)))
                return@post
            }

            val raw = runCatching { call.receiveText() }.getOrNull().orEmpty()
            val req = if (raw.isBlank()) {
                SubmitStagedReportReq()
            } else {
                runCatching { CoreJson.decodeFromString<SubmitStagedReportReq>(raw) }.getOrNull()
                    ?: run {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json"}""")
                        return@post
                    }
            }

            val principal = optionalPrincipal(call)
            val actorId = principal?.member?.id ?: ANONYMOUS_ACTOR
            val actorRole = principal?.member?.role ?: ANONYMOUS_ROLE

            val projects = runCatching { backlog.listProjects() }.getOrDefault(emptyList())
            val requestedProject = req.project?.trim()?.takeIf { it.isNotEmpty() } ?: report.project
            val targetProject = resolveProjectId(requestedProject, projects)

            val finalDesc = req.description?.trim() ?: report.description
            val finalTitle = req.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: report.title.ifBlank { deriveTitle(finalDesc) }
            if (finalTitle.isBlank()) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"title is required"}""")
                return@post
            }

            try {
                accessControl.require(actorId, actorRole, Permission.ITEMS_CREATE, project = targetProject)
                val preApproved = accessControl.can(actorId, actorRole, Permission.ITEMS_CREATE_APPROVED, project = targetProject)

                val screenshotUrl = report.screenshotBytes?.let { bytes ->
                    val ext = report.screenshotExt ?: "png"
                    val imgMime = report.screenshotMime ?: "image/png"
                    val hashHex = Rs256Verifier.sha256(bytes).take(16).joinToString("") { b ->
                        val v = b.toInt() and 0xff
                        "${"0123456789abcdef"[v ushr 4]}${"0123456789abcdef"[v and 0x0f]}"
                    }
                    val imgId = "2026-$hashHex.$ext"
                    imageStore.put("img/2026/$hashHex.$ext", imgMime, bytes)
                    "/img/$imgId"
                }

                val bodyMd = buildItemMarkdown(report, finalDesc, screenshotUrl, actorId, principal != null)
                val initialState = if (preApproved) "backlog" else "triage"
                val item = backlog.createItem(
                    project = targetProject,
                    title = finalTitle,
                    actorId = actorId,
                    kind = "bug",
                    state = initialState,
                    priority = "p2",
                    tags = listOf("bug-report"),
                    bodyMd = bodyMd,
                    actorRole = actorRole,
                )

                val summary = SubmittedItemSummary(
                    id = item.id,
                    project = item.project,
                    title = item.title,
                    approved = item.approved,
                    state = item.state,
                    createdBy = item.createdBy,
                    url = "/p/${item.project}/items/${item.id}",
                )
                report.submitted = summary
                report.screenshotBytes = null
                call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(encodeSubmitted(summary)))
            } catch (e: AccessDeniedException) {
                val err = buildJsonObject {
                    put("error", "forbidden")
                    put("permission", e.permission.name)
                    put("message", e.message)
                }
                call.respondJson(HttpStatusCode.Forbidden, CoreJson.encodeToString(err))
            } catch (e: BacklogException) {
                val status = when (e.code) {
                    "invalid", "bad_enum" -> HttpStatusCode.BadRequest
                    "not_found" -> HttpStatusCode.NotFound
                    else -> HttpStatusCode.InternalServerError
                }
                val err = buildJsonObject {
                    put("error", e.code)
                    put("message", e.message)
                }
                call.respondJson(status, CoreJson.encodeToString(err))
            }
        }
    }

    private suspend fun optionalPrincipal(call: ApplicationCall): MemberPrincipal? {
        val cookie = call.request.cookies["__session"]?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { verifier.verify(cookie) }.getOrNull()
    }

    private fun findReport(token: String): StagedReport? {
        if (token.isBlank()) return null
        evictExpired(nowMillis())
        return staged[token]
    }

    private fun evictExpired(now: Long) {
        val expired = staged.entries.filter { (_, v) -> now - v.createdAtMillis > ttlMillis }.map { it.key }
        for (k in expired) staged.remove(k)
    }

    private fun newToken(now: Long): String {
        val seed = ByteArray(40)
        Random.nextBytes(seed)
        val ts = now.toString().encodeToByteArray()
        val combined = seed + ts
        return Rs256Verifier.sha256(combined).take(16).joinToString("") { b ->
            val v = b.toInt() and 0xff
            "${"0123456789abcdef"[v ushr 4]}${"0123456789abcdef"[v and 0x0f]}"
        }
    }

    private fun reviewUrlFor(call: ApplicationCall, token: String): String {
        val configured = publicOrigin.trim().trimEnd('/')
        if (configured.isNotEmpty()) return "$configured/report/$token"
        val host = call.request.headers[HttpHeaders.Host]?.trim().orEmpty()
        if (host.isNotEmpty()) {
            val proto = call.request.headers["X-Forwarded-Proto"]?.trim()?.ifEmpty { null }
                ?: if (host.startsWith("localhost") || host.startsWith("127.0.0.1")) "http" else "https"
            return "$proto://$host/report/$token"
        }
        return "/report/$token"
    }

    private fun resolveProjectId(raw: String, projects: List<space.ditto.core.ProjectDto>): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return projects.firstOrNull()?.id ?: ""
        val matched = projects.firstOrNull {
            it.id.equals(clean, ignoreCase = true) ||
                it.name.equals(clean, ignoreCase = true) ||
                it.key.equals(clean, ignoreCase = true)
        }
        return matched?.id ?: clean.lowercase()
    }

    private fun encodeSubmitted(s: SubmittedItemSummary) = buildJsonObject {
        put("id", s.id)
        put("project", s.project)
        put("title", s.title)
        put("approved", s.approved)
        put("state", s.state)
        put("created_by", s.createdBy)
        put("url", s.url)
    }

    private fun buildItemMarkdown(
        report: StagedReport,
        description: String,
        screenshotUrl: String?,
        actorId: String,
        signedIn: Boolean,
    ): String = buildString {
        if (description.isNotBlank()) {
            appendLine(description)
            appendLine()
        }
        if (screenshotUrl != null) {
            appendLine("![Bug report screenshot]($screenshotUrl)")
            appendLine()
        }
        appendLine("## Report details")
        appendLine()
        val reporterLabel = if (signedIn) "@$actorId" else "anonymous"
        appendLine("- **Reporter:** $reporterLabel")
        if (report.appName.isNotBlank()) appendLine("- **App:** ${report.appName}")
        if (report.version.isNotBlank()) appendLine("- **Version:** `${report.version}`")
        if (report.system.isNotBlank()) appendLine("- **System:** ${report.system}")
        if (report.windowSize.isNotBlank()) appendLine("- **Window:** ${report.windowSize}")
        if (report.cropArea.isNotBlank()) appendLine("- **Crop:** ${report.cropArea}")
        for ((k, v) in report.context) {
            if (k.isNotBlank() && v.isNotBlank()) appendLine("- **$k:** $v")
        }
        if (report.marks.isNotEmpty()) {
            val summary = report.marks.joinToString("; ") { m ->
                val textPart = m.text?.takeIf { it.isNotBlank() }?.let { " \"$it\"" }.orEmpty()
                "${m.kind} ${m.width}x${m.height} at (${m.x}, ${m.y})$textPart"
            }
            appendLine("- **Annotations:** $summary")
        }
        for (att in report.attachments) {
            val text = att.text
            if (!text.isNullOrBlank()) {
                appendLine()
                appendLine("<details><summary>${att.name}</summary>")
                appendLine()
                appendLine("```")
                appendLine(text.trimEnd())
                appendLine("```")
                appendLine("</details>")
            }
        }
    }.trimEnd()

    companion object {
        const val ANONYMOUS_ACTOR = "anonymous"
        const val ANONYMOUS_ROLE = "default"

        fun deriveTitle(description: String): String {
            val firstLine = description.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            return if (firstLine.length <= 120) firstLine else firstLine.take(117).trimEnd() + "..."
        }
    }
}
