package space.ditto.server.core.reports

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import space.ditto.core.FeedbackType
import space.ditto.core.FeedbackVibe
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.resolveMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.images.ImageStore
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.receiveBoundedText
import space.ditto.server.core.secureRandomBytes
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private const val MAX_STAGE_BODY_BYTES = 16 * 1024 * 1024
private const val MAX_SUBMIT_BODY_BYTES = 256 * 1024
private const val MAX_SCREENSHOT_BYTES = 10 * 1024 * 1024
private const val MAX_TOTAL_STAGED_BYTES = 32L * 1024L * 1024L
private const val MAX_ATTACHMENTS = 10
private const val MAX_ATTACHMENT_TEXT_CHARS = 128 * 1024

/** All attachments of a report together. An item has to fit in a Firestore document, which holds 1 MiB. */
private const val MAX_ATTACHMENTS_BYTES = 600_000
private const val MAX_STAGED_REPORTS = 200
private const val DEFAULT_TTL_MILLIS = 30L * 60L * 1000L
private const val MAX_TITLE_CHARS = 200
private const val MAX_DESCRIPTION_CHARS = 32 * 1024
private const val MAX_META_CHARS = 200
private const val MAX_CONTEXT_ENTRIES = 20
private const val MAX_CONTEXT_KEY_CHARS = 100
private const val MAX_CONTEXT_VAL_CHARS = 500
private const val MAX_MARKS = 100
private const val MAX_MARK_TEXT_CHARS = 500
private const val MAX_ATTACHMENT_NAME_CHARS = 120
private val TOKEN_RE = Regex("^[0-9a-f]{32}$")
private val SAFE_MARK_KIND_RE = Regex("^[a-z0-9_-]{1,32}$")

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
    /** A [FeedbackType] id. Any JSON is accepted: an application must never lose feedback over a value unknown here. */
    val type: JsonElement? = null,
    /** A [FeedbackVibe] id, as lenient as [type]. */
    val vibe: JsonElement? = null,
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
    /** Required: what the page showed as selected, also when the application had passed it. */
    val type: String? = null,
    val vibe: String? = null,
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
    val type: FeedbackType?,
    val vibe: FeedbackVibe?,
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
 * Browser-mediated feedback intake (bugs, feature requests, questions, anything else) for desktop apps (any project's app).
 *
 * 1. The desktop app stages the report bundle via `POST /api/reports/stage` (public, bounded TTL)
 *    and opens the returned review URL (`/report/{token}`) in the user's default browser.
 * 2. The browser loads `/report/{token}` on dittoSPACE's own origin (so `SameSite=Lax` `__session`
 *    cookies and Firebase Auth state apply naturally), fetches `GET /api/reports/stage/{token}` to
 *    preview the report and show whether it will be submitted as the signed-in user (pre-approved
 *    if they hold `ITEMS_CREATE_APPROVED` for that project) or anonymously (pending approval).
 * 3. Clicking Submit calls same-origin `POST /api/reports/stage/{token}/submit`, which checks
 *    [AccessControl] for the caller + target project, uploads the screenshot to [ImageStore], and
 *    creates the item in [BacklogService].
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
    private val stagedMutex = Mutex()

    @OptIn(ExperimentalEncodingApi::class)
    fun install(routing: Routing) {
        routing.post("/api/reports/stage") {
            val raw = call.receiveBoundedText(MAX_STAGE_BODY_BYTES)
            if (raw == null) {
                call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large","message":"report payload too large"}""")
                return@post
            }
            val req = runCatching { CoreJson.decodeFromString<StageBugReportReq>(raw) }.getOrNull()
            if (req == null) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json","message":"invalid report json"}""")
                return@post
            }
            val cleanDesc = sanitizeMultiLine(req.description, MAX_DESCRIPTION_CHARS)
            val cleanTitle = sanitizeSingleLine(req.title, MAX_TITLE_CHARS).ifEmpty { deriveTitle(cleanDesc) }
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
                    val name = sanitizeSingleLine(att.name, MAX_ATTACHMENT_NAME_CHARS)
                    if (name.isEmpty()) return@mapNotNull null
                    val text = att.text?.let { sanitizeMultiLine(it, MAX_ATTACHMENT_TEXT_CHARS) }
                    val b64 = if (text == null) att.base64?.take(MAX_ATTACHMENT_TEXT_CHARS) else null
                    val ct = sanitizeSingleLine(att.contentType, 80).ifBlank { "text/plain" }
                    StagedAttachment(name = name, contentType = ct, text = text, base64 = b64)
                }

            val sanitizedContext = linkedMapOf<String, String>()
            for ((k, v) in req.context.entries.take(MAX_CONTEXT_ENTRIES)) {
                val cleanKey = sanitizeSingleLine(k, MAX_CONTEXT_KEY_CHARS)
                val cleanVal = sanitizeSingleLine(v, MAX_CONTEXT_VAL_CHARS)
                if (cleanKey.isNotEmpty() && cleanVal.isNotEmpty()) {
                    sanitizedContext[cleanKey] = cleanVal
                }
            }

            val sanitizedMarks = req.marks.take(MAX_MARKS).mapNotNull { m ->
                val cleanKind = sanitizeSingleLine(m.kind, 32).lowercase()
                if (!SAFE_MARK_KIND_RE.matches(cleanKind)) return@mapNotNull null
                StagedMark(
                    kind = cleanKind,
                    x = m.x.coerceIn(0, 100_000),
                    y = m.y.coerceIn(0, 100_000),
                    width = m.width.coerceIn(0, 100_000),
                    height = m.height.coerceIn(0, 100_000),
                    text = m.text?.let { sanitizeSingleLine(it, MAX_MARK_TEXT_CHARS).ifEmpty { null } },
                )
            }

            val now = nowMillis()
            val token = newToken(now)
            val cleanProject = sanitizeSingleLine(req.project, 64).ifEmpty { sanitizeSingleLine(req.app, 64) }.lowercase()
            val cleanApp = sanitizeSingleLine(req.app, 64).ifEmpty { cleanProject }
            val report = StagedReport(
                token = token,
                createdAtMillis = now,
                type = FeedbackType.of(idOf(req.type)),
                vibe = FeedbackVibe.of(idOf(req.vibe)),
                project = cleanProject,
                app = cleanApp,
                appName = sanitizeSingleLine(req.appName, MAX_META_CHARS).ifEmpty { cleanApp },
                version = sanitizeSingleLine(req.version, MAX_META_CHARS),
                system = sanitizeSingleLine(req.system, MAX_META_CHARS),
                title = cleanTitle,
                description = cleanDesc,
                screenshotBytes = screenshotBytes,
                screenshotMime = screenshotMime,
                screenshotExt = screenshotExt,
                windowSize = sanitizeSingleLine(req.windowSize, 64),
                cropArea = sanitizeSingleLine(req.cropArea, 120),
                context = sanitizedContext,
                marks = sanitizedMarks,
                attachments = sanitizedAttachments,
            )
            val incomingBytes = reportMemoryBytes(report)
            stagedMutex.withLock {
                evictExpiredLocked(now)
                while (staged.size >= MAX_STAGED_REPORTS ||
                    (staged.isNotEmpty() && totalStagedBytesLocked() + incomingBytes > MAX_TOTAL_STAGED_BYTES)
                ) {
                    val oldest = staged.keys.firstOrNull() ?: break
                    staged.remove(oldest)
                }
                staged[token] = report
            }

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
                call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found","message":"staged feedback not found or expired"}""")
                return@get
            }
            val principal = optionalPrincipal(call)
            val actorId = principal?.member?.id ?: ANONYMOUS_ACTOR
            val actorRole = principal?.member?.role ?: ANONYMOUS_ROLE
            val actorName = principal?.member?.name?.ifBlank { principal.member.id } ?: "Anonymous"

            val allProjects = runCatching { backlog.listProjects() }.getOrDefault(emptyList())
            val visibleProjects = allProjects.filter { p ->
                val isPriv = accessControl.isProjectPrivate(p.id, p.private)
                accessControl.canViewProject(actorId, actorRole, p.id, isPriv)
            }
            val resolvedProject = resolveProjectId(report.project, visibleProjects)
            val resolvedProjObj = visibleProjects.firstOrNull { it.id == resolvedProject }
            val canViewResolved = resolvedProjObj != null || (allProjects.isEmpty() && resolvedProject.isNotEmpty())
            val canSubmit = canViewResolved && accessControl.can(actorId, actorRole, Permission.ITEMS_CREATE, project = resolvedProject)
            val preApproved = canViewResolved && accessControl.can(actorId, actorRole, Permission.ITEMS_CREATE_APPROVED, project = resolvedProject)
            val canReadBacklog = canViewResolved && accessControl.can(actorId, actorRole, Permission.BACKLOG_READ, project = resolvedProject)

            val out = buildJsonObject {
                put("token", report.token)
                put("type", report.type?.id)
                put("vibe", report.vibe?.id)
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
                    val texts = filedTexts(report.attachments)
                    for ((i, att) in report.attachments.withIndex()) {
                        add(buildJsonObject {
                            put("name", att.name)
                            put("content_type", att.contentType)
                            put("size", att.text?.length ?: att.base64?.length ?: 0)
                            // The text the item will get, so people can read what they send. Shown as plain text only.
                            texts[i]?.let { text ->
                                put("text", text)
                                put("cut", text != att.text)
                            }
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
                    for (p in visibleProjects) {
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
            if (bytes == null || mime == null || !SecurityValidators.isAllowedImageMime(mime)) {
                call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                return@get
            }
            val ext = report.screenshotExt ?: "png"
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Content-Security-Policy", "sandbox; default-src 'none'")
            call.response.header("X-Frame-Options", "DENY")
            call.response.header(HttpHeaders.ContentDisposition, "inline; filename=\"screenshot.$ext\"")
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
                call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found","message":"staged feedback not found or expired"}""")
                return@post
            }
            report.submitted?.let { already ->
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(encodeSubmitted(already)))
                return@post
            }

            val raw = call.receiveBoundedText(MAX_SUBMIT_BODY_BYTES)
            if (raw == null) {
                call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large","message":"submit payload too large"}""")
                return@post
            }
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

            val allProjects = runCatching { backlog.listProjects() }.getOrDefault(emptyList())
            val requestedProject = req.project?.let { sanitizeSingleLine(it, 64) }?.takeIf { it.isNotEmpty() } ?: report.project
            val targetProject = resolveProjectId(requestedProject, allProjects)
            val matchedProj = allProjects.firstOrNull { it.id == targetProject }
            if (SecurityValidators.safePathSegment(targetProject) == null ||
                (allProjects.isNotEmpty() && matchedProj == null)
            ) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"unknown project"}""")
                return@post
            }
            val isTargetPrivate = accessControl.isProjectPrivate(targetProject, matchedProj?.private == true)
            if (!accessControl.canViewProject(actorId, actorRole, targetProject, isTargetPrivate)) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"unknown project"}""")
                return@post
            }

            val finalDesc = req.description?.let { sanitizeMultiLine(it, MAX_DESCRIPTION_CHARS) } ?: report.description
            val finalTitle = req.title?.let { sanitizeSingleLine(it, MAX_TITLE_CHARS) }?.takeIf { it.isNotEmpty() }
                ?: report.title.ifBlank { deriveTitle(finalDesc) }
            if (finalTitle.isBlank()) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"title is required"}""")
                return@post
            }
            val type = FeedbackType.of(req.type)
            if (type == null) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"choose a feedback type"}""")
                return@post
            }
            val vibe = FeedbackVibe.of(req.vibe)
            if (vibe == null && req.vibe != null) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"unknown vibe"}""")
                return@post
            }

            try {
                accessControl.require(actorId, actorRole, Permission.ITEMS_CREATE, project = targetProject)
                val preApproved = accessControl.can(actorId, actorRole, Permission.ITEMS_CREATE_APPROVED, project = targetProject)

                val screenshotUrl = report.screenshotBytes?.let { bytes ->
                    val ext = report.screenshotExt ?: "png"
                    val imgMime = report.screenshotMime ?: "image/png"
                    // An id of its own: sending in a copy of a known picture must not tie that picture to the report.
                    val hashHex = Rs256Verifier.sha256(report.token.encodeToByteArray() + bytes).take(16).joinToString("") { b ->
                        val v = b.toInt() and 0xff
                        "${"0123456789abcdef"[v ushr 4]}${"0123456789abcdef"[v and 0x0f]}"
                    }
                    val imgId = "2026-$hashHex.$ext"
                    imageStore.put("img/$imgId", imgMime, bytes)
                    "/img/$imgId"
                }

                val bodyMd = buildItemMarkdown(report, type, vibe, finalDesc, screenshotUrl, actorId, principal != null)
                val initialState = if (preApproved) "backlog" else "triage"
                val item = backlog.createItem(
                    project = targetProject,
                    title = finalTitle,
                    actorId = actorId,
                    kind = type.itemKind,
                    state = initialState,
                    priority = "p2",
                    tags = listOfNotNull("feedback", type.tag),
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

    private suspend fun optionalPrincipal(call: ApplicationCall): MemberPrincipal? =
        runCatching { call.resolveMember(verifier) }.getOrNull()

    private suspend fun findReport(token: String): StagedReport? {
        val safeToken = SecurityValidators.safePathSegment(token) ?: return null
        if (!TOKEN_RE.matches(safeToken)) return null
        return stagedMutex.withLock {
            evictExpiredLocked(nowMillis())
            staged[safeToken]
        }
    }

    private fun evictExpiredLocked(now: Long) {
        val expired = staged.entries.filter { (_, v) -> now - v.createdAtMillis > ttlMillis }.map { it.key }
        for (k in expired) staged.remove(k)
    }

    private fun reportMemoryBytes(r: StagedReport): Long {
        var total = (r.screenshotBytes?.size ?: 0).toLong()
        total += r.title.length.toLong() + r.description.length.toLong()
        for (a in r.attachments) {
            total += a.name.length.toLong() + (a.text?.length ?: 0).toLong() + (a.base64?.length ?: 0).toLong()
        }
        return total
    }

    private fun totalStagedBytesLocked(): Long =
        staged.values.sumOf(::reportMemoryBytes)

    private fun newToken(now: Long): String {
        val seed = secureRandomBytes(32)
        val ts = now.toString().encodeToByteArray()
        val combined = seed + ts
        return Rs256Verifier.sha256(combined).take(16).joinToString("") { b ->
            val v = b.toInt() and 0xff
            "${"0123456789abcdef"[v ushr 4]}${"0123456789abcdef"[v and 0x0f]}"
        }
    }

    private fun reviewUrlFor(call: ApplicationCall, token: String): String {
        val configured = SecurityValidators.safeUrl(publicOrigin.trim().trimEnd('/'), allowRelative = false)
        if (configured != null) return "$configured/report/$token"
        // Never trust arbitrary Host headers for review links; fall back to a safe relative URL.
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

    private fun safeInlineMeta(raw: String): String =
        SecurityValidators.safeHeaderValue(raw).trim()

    private fun buildItemMarkdown(
        report: StagedReport,
        type: FeedbackType,
        vibe: FeedbackVibe?,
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
            val safeShot = SecurityValidators.safeImageUrl(screenshotUrl)
            if (safeShot != null) {
                appendLine("![Feedback screenshot]($safeShot)")
                appendLine()
            }
        }
        appendLine("## Feedback details")
        appendLine()
        appendLine("- **Type:** ${type.label}")
        if (vibe != null) appendLine("- **Vibe:** ${vibe.emoji} ${vibe.label}".trimEnd())
        val reporterLabel = if (signedIn) "@${sanitizeSingleLine(actorId, 80)}" else "anonymous"
        appendLine("- **Reporter:** ${inlineCode(reporterLabel)}")
        if (report.appName.isNotBlank()) appendLine("- **App:** ${inlineCode(report.appName)}")
        if (report.version.isNotBlank()) appendLine("- **Version:** ${inlineCode(report.version)}")
        if (report.system.isNotBlank()) appendLine("- **System:** ${inlineCode(report.system)}")
        if (report.windowSize.isNotBlank()) appendLine("- **Window:** ${inlineCode(report.windowSize)}")
        if (report.cropArea.isNotBlank()) appendLine("- **Crop:** ${inlineCode(report.cropArea)}")
        for ((k, v) in report.context) {
            val safeKey = sanitizeMetadataKey(k)
            if (safeKey.isNotBlank() && v.isNotBlank()) appendLine("- **$safeKey:** ${inlineCode(v)}")
        }
        if (report.marks.isNotEmpty()) {
            val summary = report.marks.joinToString("; ") { m ->
                val textPart = m.text?.let(::safeInlineMeta)?.takeIf { it.isNotBlank() }?.let { " \"$it\"" }.orEmpty()
                "${safeInlineMeta(m.kind)} ${m.width}x${m.height} at (${m.x}, ${m.y})$textPart"
            }
            appendLine("- **Annotations:** ${inlineCode(summary)}")
        }
        val texts = filedTexts(report.attachments)
        for ((i, att) in report.attachments.withIndex()) {
            val text = texts[i]
            if (text != att.text) {
                appendLine()
                appendLine("The attachment ${inlineCode(att.name)} was too long and is cut off.")
            }
            if (!text.isNullOrBlank()) {
                val fence = codeFenceFor(text)
                appendLine()
                appendLine("### Attachment: ${inlineCode(att.name)}")
                appendLine()
                appendLine(fence)
                appendLine(text.trimEnd())
                appendLine(fence)
            }
        }
    }.trimEnd()

    companion object {
        const val ANONYMOUS_ACTOR = "anonymous"
        const val ANONYMOUS_ROLE = "default"

        private fun idOf(value: JsonElement?): String? = (value as? JsonPrimitive)?.contentOrNull

        /** What the item gets of each attachment's text, within [MAX_ATTACHMENTS_BYTES] together. Null for one without text. */
        internal fun filedTexts(attachments: List<StagedAttachment>): List<String?> {
            var bytesLeft = MAX_ATTACHMENTS_BYTES
            return attachments.map { att ->
                val text = att.text?.let { takeBytes(it, bytesLeft) }
                bytesLeft -= text?.encodeToByteArray()?.size ?: 0
                text
            }
        }

        /** The longest start of [text] that takes at most [max] bytes. */
        internal fun takeBytes(text: String, max: Int): String {
            val bytes = text.encodeToByteArray()
            if (bytes.size <= max) return text
            var end = max.coerceAtLeast(0)
            while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end-- // not inside a character
            return bytes.decodeToString(0, end)
        }

        private fun isBidiOrUnsafeControl(ch: Char): Boolean {
            val c = ch.code
            return c < 0x20 || c == 0x7F || (c in 0x80..0x9F) ||
                c == 0x2028 || c == 0x2029 ||
                (c in 0x202A..0x202E) || (c in 0x2066..0x2069)
        }

        internal fun sanitizeSingleLine(raw: String, maxLen: Int): String {
            val sb = StringBuilder(minOf(raw.length, maxLen))
            var prevSpace = true
            for (ch in raw) {
                val mapped = if (ch == '\r' || ch == '\n' || ch == '\t' || isBidiOrUnsafeControl(ch)) ' ' else ch
                if (mapped == ' ') {
                    if (!prevSpace && sb.length < maxLen) {
                        sb.append(' ')
                        prevSpace = true
                    }
                } else {
                    if (sb.length >= maxLen) break
                    sb.append(mapped)
                    prevSpace = false
                }
            }
            return sb.toString().trim()
        }

        internal fun sanitizeMultiLine(raw: String, maxLen: Int): String {
            val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
            val sb = StringBuilder(minOf(normalized.length, maxLen))
            for (ch in normalized) {
                if (sb.length >= maxLen) break
                if (ch == '\n' || ch == '\t' || !isBidiOrUnsafeControl(ch)) {
                    sb.append(ch)
                }
            }
            return sb.toString().trim()
        }

        internal fun sanitizeMetadataKey(raw: String): String =
            raw.filter { ch -> ch !in "*`~[]()<>#\\|" }.trim()

        internal fun inlineCode(raw: String): String {
            // Replace backticks inside single-line inline code tokens so they can never break out of `...`.
            val safe = raw.replace('`', '\'')
            return "`$safe`"
        }

        internal fun codeFenceFor(text: String): String {
            var maxRun = 0
            var run = 0
            for (ch in text) {
                if (ch == '`') {
                    run++
                    if (run > maxRun) maxRun = run
                } else {
                    run = 0
                }
            }
            return "`".repeat(maxOf(3, maxRun + 1))
        }

        fun deriveTitle(description: String): String {
            val firstLine = description.lineSequence().map { sanitizeSingleLine(it, MAX_TITLE_CHARS) }.firstOrNull { it.isNotEmpty() }.orEmpty()
            return if (firstLine.length <= 120) firstLine else firstLine.take(117).trimEnd() + "..."
        }
    }
}
