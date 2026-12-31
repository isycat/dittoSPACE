package space.ditto.server.core.reports

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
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
import space.ditto.server.core.clientAddress
import space.ditto.server.core.CoreJson
import space.ditto.server.core.OutsideLimits
import space.ditto.server.core.OutsideRefusal
import space.ditto.server.core.respondOutsideRefusal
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
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.images.FileAccessPolicy
import space.ditto.server.core.images.FileAccessResult
import space.ditto.server.core.images.FileScope
import space.ditto.server.core.images.ImageStore
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.images.respondStored
import space.ditto.server.core.receiveBoundedText
import space.ditto.server.core.secureRandomBytes
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private const val MAX_STAGE_BODY_BYTES = 16 * 1024 * 1024
private const val MAX_SUBMIT_BODY_BYTES = 256 * 1024
private const val MAX_SCREENSHOT_BYTES = 10 * 1024 * 1024
private const val MAX_TOTAL_STAGED_BYTES = 32L * 1024L * 1024L

/** One attached file, the picture included. */
internal const val MAX_FILE_BYTES = 25L * 1024L * 1024L

/** All files of one report together, the picture included. */
internal const val MAX_REPORT_BYTES = 50L * 1024L * 1024L
internal const val MAX_REPORT_FILES = 10

/** One report per person, or per address for people who are not signed in. */
private const val REPORT_GAP_MILLIS = 30_000L

/** Files of feedback that nobody has submitted yet. They move to [FILES_PREFIX] when it is submitted. */
private const val STAGED_PREFIX = "feedback/"
private const val FILES_PREFIX = "files/"
private const val SWEEP_EVERY_MILLIS = 60L * 60L * 1000L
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
private val FILE_ID_RE = Regex("^[0-9a-f]{32}$")
private val UNSAFE_NAME_CHARS = Regex("[^A-Za-z0-9._-]+")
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

/** A text file. The item gets its text. */
private class StagedText(val id: String, val content: StagedAttachment)

/** Any other file. It is in the store from the moment it arrives; the item gets a link to it. */
private class StagedFile(val id: String, val name: String, val contentType: String, val size: Long, val path: String)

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
    var screenshotMime: String?,
    var screenshotExt: String?,
    val windowSize: String,
    val cropArea: String,
    val context: Map<String, String>,
    val marks: List<StagedMark>,
    var texts: List<StagedText>,
    var files: List<StagedFile> = emptyList(),
    /** A picture that came by itself is in the store, not in [screenshotBytes]. */
    var screenshotFile: StagedFile? = null,
    var submitted: SubmittedItemSummary? = null,
) {
    /** One file at a time, so the limits of the whole report hold. */
    val filesMutex = Mutex()

    val attachments: List<StagedAttachment> get() = texts.map { it.content }
    val storedPaths: List<String> get() = (files + listOfNotNull(screenshotFile)).map { it.path }
    val hasScreenshot: Boolean get() = screenshotBytes != null || screenshotFile != null
    val fileCount: Int get() = texts.size + files.size + (if (hasScreenshot) 1 else 0)
    val fileBytes: Long get() = texts.sumOf { it.content.byteSize() } + files.sumOf { it.size } +
        (screenshotFile?.size ?: (screenshotBytes?.size ?: 0).toLong())
}

private fun StagedAttachment.byteSize(): Long = text?.encodeToByteArray()?.size?.toLong() ?: 0L

/**
 * Browser-mediated feedback intake (bugs, feature requests, questions, anything else) for desktop and web apps (any project's app).
 *
 * 1. The app stages the report bundle via `POST /api/reports/stage` (public, bounded TTL)
 *    and opens the returned review URL (`/report/{token}`) in the user's default browser.
 * 2. The browser loads `/report/{token}` on dittoSPACE's own origin (so `SameSite=Lax` `__session`
 *    cookies and Firebase Auth state apply naturally), fetches `GET /api/reports/stage/{token}` to
 *    preview the report and show whether it will be submitted as the signed-in user (pre-approved
 *    if they hold `ITEMS_CREATE_APPROVED` for that project) or anonymously (pending approval).
 * 3. Files too big for the bundle go one by one, as plain bytes, to `POST /api/reports/stage/{token}/files?name=...`, and
 *    a picture to `POST /api/reports/stage/{token}/screenshot`. The app and the review page both use these.
 * 4. Clicking Submit calls same-origin `POST /api/reports/stage/{token}/submit`, which checks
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
    reportGapMillis: Long = REPORT_GAP_MILLIS,
    private val chat: ChatService? = null,
    private val limits: OutsideLimits = OutsideLimits(nowMillis = nowMillis),
    private val sites: FeedbackSites = FeedbackSites(),
) {
    private val staged = linkedMapOf<String, StagedReport>()

    // Handing feedback in and submitting it are two steps of one report, so each has its own count.
    private val stageGate = ReportGate(reportGapMillis, nowMillis)
    private val submitGate = ReportGate(reportGapMillis, nowMillis)

    /** A few uploads at a time: each holds a chunk or two in memory. */
    private val uploads = Semaphore(4)
    private var lastSweepMillis = 0L
    private val stagedMutex = Mutex()

    @OptIn(ExperimentalEncodingApi::class)
    fun install(routing: Routing) {
        routing.post("/api/reports/stage") {
            call.letFeedbackSitesRead()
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

            if (req.attachments.size + (if (screenshotBytes != null) 1 else 0) > MAX_REPORT_FILES) {
                call.respondRefusal(Refusal.TOO_MANY)
                return@post
            }
            val binaries = mutableListOf<Triple<String, String, ByteArray>>()
            val sanitizedAttachments = req.attachments
                .mapNotNull { att ->
                    val name = sanitizeSingleLine(att.name, MAX_ATTACHMENT_NAME_CHARS)
                    if (name.isEmpty()) return@mapNotNull null
                    val text = att.text?.let { sanitizeMultiLine(it, MAX_ATTACHMENT_TEXT_CHARS) }
                    val ct = sanitizeSingleLine(att.contentType, 80).ifBlank { "text/plain" }
                    if (text == null) {
                        val bytes = att.base64?.let { b64 -> runCatching { Base64.decode(b64.trim()) }.getOrNull() }
                        if (bytes != null) binaries += Triple(name, ct, bytes)
                        return@mapNotNull null
                    }
                    StagedText(newId(), StagedAttachment(name = name, contentType = ct, text = text))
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
            val address = clientAddress(call)
            stageGate.enter(address)?.let { left ->
                call.respondTooSoon(left)
                return@post
            }
            sweepStaged(now)
            if (binaries.isNotEmpty()) try {
                limits.staged(binaries.sumOf { it.third.size.toLong() })
            } catch (e: OutsideRefusal) {
                stageGate.leave(address)
                call.respondOutsideRefusal(e)
                return@post
            }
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
                texts = sanitizedAttachments,
            )
            try {
                report.files = binaries.map { (name, type, bytes) -> storeStaged(token, name, type, ByteReadChannel(bytes), MAX_FILE_BYTES)!! }
            } catch (e: Throwable) {
                stageGate.leave(address)
                throw e
            }
            val incomingBytes = reportMemoryBytes(report)
            val dropped = stagedMutex.withLock {
                val dropped = evictExpiredLocked(now).toMutableList()
                while (staged.size >= MAX_STAGED_REPORTS ||
                    (staged.isNotEmpty() && totalStagedBytesLocked() + incomingBytes > MAX_TOTAL_STAGED_BYTES)
                ) {
                    val oldest = staged.keys.firstOrNull() ?: break
                    staged.remove(oldest)?.let { dropped += it }
                }
                staged[token] = report
                dropped
            }
            dropFiles(dropped)

            val reviewUrl = reviewUrlFor(call, token)
            val resp = buildJsonObject {
                put("token", token)
                put("url", reviewUrl)
                put("expires_in_seconds", (ttlMillis / 1000L).toInt())
                // Where an app sends its files, one request each, as plain bytes.
                put("files_url", "/api/reports/stage/$token/files")
                put("screenshot_url", "/api/reports/stage/$token/screenshot")
                put("limits", limitsJson())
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
                put("has_screenshot", report.hasScreenshot)
                if (report.hasScreenshot) {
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
                    for ((i, entry) in report.texts.withIndex()) {
                        val att = entry.content
                        add(buildJsonObject {
                            put("id", entry.id)
                            put("name", att.name)
                            put("content_type", att.contentType)
                            put("size", att.byteSize())
                            // The text the item will get, so people can read what they send. Shown as plain text only.
                            texts[i]?.let { text ->
                                put("text", text)
                                put("cut", text != att.text)
                            }
                        })
                    }
                    for (file in report.files) add(fileJson(file))
                })
                put("limits", limitsJson())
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
            val stored = report?.screenshotFile
            val first = stored?.let { imageStore.getChunk(it.path, 0L) }
            val mime = report?.screenshotMime
            if ((bytes == null && first == null) || mime == null || !SecurityValidators.isAllowedImageMime(mime)) {
                call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                return@get
            }
            if (!call.mayDownload(optionalPrincipal(call), first?.total ?: bytes!!.size.toLong())) return@get
            val ext = report.screenshotExt ?: "png"
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Content-Security-Policy", "sandbox; default-src 'none'")
            call.response.header("X-Frame-Options", "DENY")
            call.response.header(HttpHeaders.ContentDisposition, "inline; filename=\"screenshot.$ext\"")
            if (stored != null && first != null) call.respondStored(imageStore, stored.path, first, ContentType.parse(mime))
            else call.respondBytes(bytes!!, ContentType.parse(mime), HttpStatusCode.OK)
        }

        routing.post("/api/reports/stage/{token}/screenshot") {
            call.letFeedbackSitesRead()
            val report = call.openReport() ?: return@post
            report.filesMutex.withLock {
                if (report.hasScreenshot) {
                    call.respondJson(HttpStatusCode.Conflict, """{"error":"conflict","message":"This report has a picture already."}""")
                    return@post
                }
                val file = call.receiveFile(report, "screenshot") ?: return@post
                val sniffed = imageStore.getChunk(file.path, 0L, 64)?.let { ImagesRoutes.sniffImage(it.bytes) }
                if (sniffed == null) {
                    drop(file.path)
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"unsupported screenshot format"}""")
                    return@post
                }
                report.screenshotExt = sniffed.first
                report.screenshotMime = sniffed.second
                report.screenshotFile = file
                call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(fileJson(file)))
            }
        }

        routing.post("/api/reports/stage/{token}/files") {
            call.letFeedbackSitesRead()
            val report = call.openReport() ?: return@post
            val name = sanitizeSingleLine(call.request.queryParameters["name"].orEmpty(), MAX_ATTACHMENT_NAME_CHARS)
            if (name.isEmpty()) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"name is required"}""")
                return@post
            }
            report.filesMutex.withLock {
                val file = call.receiveFile(report, name) ?: return@post
                report.files += file
                call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(fileJson(file)))
            }
        }

        routing.delete("/api/reports/stage/{token}/files/{id}") {
            val report = call.openReport() ?: return@delete
            val id = call.parameters["id"].orEmpty()
            report.filesMutex.withLock {
                val file = report.files.firstOrNull { it.id == id }
                if (file == null && report.texts.none { it.id == id }) {
                    call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                    return@delete
                }
                report.files = report.files.filter { it.id != id }
                report.texts = report.texts.filter { it.id != id }
                file?.let { drop(it.path) }
            }
            call.respondJson(HttpStatusCode.OK, """{"ok":true}""")
        }

        // A file that came with feedback, following its project's access rules (DS-85). Always a download: it comes from outside.
        routing.get("/api/files/{id}/{name}") {
            val principal = call.resolveMember(verifier)
            if (principal == null) {
                call.respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
                return@get
            }
            val id = call.parameters["id"].orEmpty()
            val name = SecurityValidators.safePathSegment(call.parameters["name"].orEmpty())
            val path = "$FILES_PREFIX$id/$name"
            val first = if (name != null && FILE_ID_RE.matches(id)) imageStore.getChunk(path, 0L) else null
            if (first == null || name == null) {
                call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                return@get
            }
            val decision = FileAccessPolicy.authorizeRead(
                actorId = principal.member.id,
                actorRole = principal.member.role,
                objectPath = path,
                referenceTokens = FileAccessPolicy.fileReferenceTokens(id, name),
                store = imageStore,
                accessControl = accessControl,
                backlog = backlog,
                chat = chat,
            )
            when (decision) {
                FileAccessResult.NOT_FOUND -> {
                    call.respondJson(HttpStatusCode.NotFound, """{"error":"not_found"}""")
                    return@get
                }
                FileAccessResult.FORBIDDEN -> {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden","message":"access denied"}""")
                    return@get
                }
                FileAccessResult.ALLOWED -> {}
            }
            if (!call.mayDownload(principal, first.total)) return@get
            call.response.header(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Content-Security-Policy", "sandbox; default-src 'none'")
            call.response.header("X-Frame-Options", "DENY")
            call.response.header("Referrer-Policy", "no-referrer")
            call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"$name\"")
            call.respondStored(imageStore, path, first, ContentType.Application.OctetStream)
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

            val sender = principal?.let { "person:$actorId" } ?: "address:${clientAddress(call)}"
            val kept = mutableListOf<String>()
            var filed = false
            var counted = false
            // No file comes or goes while the report is being filed.
            report.filesMutex.lock()
            try {
                report.submitted?.let { already ->
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(encodeSubmitted(already)))
                    return@post
                }
                accessControl.require(actorId, actorRole, Permission.ITEMS_CREATE, project = targetProject)
                submitGate.enter(sender)?.let { left ->
                    call.respondTooSoon(left)
                    return@post
                }
                counted = true
                val preApproved = accessControl.can(actorId, actorRole, Permission.ITEMS_CREATE_APPROVED, project = targetProject)

                if (!preApproved) {
                    val who = principal?.member?.id ?: sender
                    limits.item(who, author = principal?.member?.id, backlog = backlog)
                    limits.reportFiles(who, report.fileBytes)
                }

                val submittedAtIso = formatEpochMillisIso(nowMillis())
                val projectScope = FileScope(project = targetProject)
                val screenshotUrl = report.screenshotBytes?.let { bytes ->
                    val ext = report.screenshotExt ?: "png"
                    val imgMime = report.screenshotMime ?: "image/png"
                    // An id of its own: sending in a copy of a known picture must not tie that picture to the report.
                    val hashHex = Rs256Verifier.sha256(report.token.encodeToByteArray() + bytes).take(16).joinToString("") { b ->
                        val v = b.toInt() and 0xff
                        "${"0123456789abcdef"[v ushr 4]}${"0123456789abcdef"[v and 0x0f]}"
                    }
                    val imgId = "2026-$hashHex.$ext"
                    val imgPath = "img/$imgId"
                    imageStore.put(imgPath, imgMime, bytes)
                    kept += imgPath
                    imageStore.recordMetadata(imgPath, scope = projectScope, uploadedBy = actorId, uploadedAt = submittedAtIso)
                    "/img/$imgId"
                } ?: report.screenshotFile?.let { file ->
                    val imgId = "2026-${file.id}.${report.screenshotExt ?: "png"}"
                    val imgPath = "img/$imgId"
                    imageStore.copy(file.path, imgPath)
                    kept += imgPath
                    imageStore.recordMetadata(imgPath, scope = projectScope, uploadedBy = actorId, uploadedAt = submittedAtIso)
                    "/img/$imgId"
                }
                val links = report.files.map { file ->
                    val safeName = safeFileName(file.name)
                    val path = "$FILES_PREFIX${file.id}/$safeName"
                    imageStore.copy(file.path, path)
                    kept += path
                    imageStore.recordMetadata(path, scope = projectScope, uploadedBy = actorId, uploadedAt = submittedAtIso)
                    "- [${linkText(file.name)}](/api/files/${file.id}/$safeName) (${sizeText(file.size)})"
                }

                val bodyMd = buildItemMarkdown(report, type, vibe, finalDesc, screenshotUrl, links, actorId, principal != null)
                val initialState = if (preApproved) "backlog" else "inbox"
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
                for (storedPath in kept) {
                    imageStore.recordMetadata(
                        objectPath = storedPath,
                        scope = FileScope(project = item.project),
                        itemId = item.id,
                        uploadedBy = actorId,
                        uploadedAt = submittedAtIso,
                    )
                }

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
                filed = true
                report.screenshotBytes = null
                dropFiles(listOf(report))
                report.files = emptyList()
                report.screenshotFile = null
                call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(encodeSubmitted(summary)))
            } catch (e: OutsideRefusal) {
                call.respondOutsideRefusal(e)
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
            } finally {
                report.filesMutex.unlock()
                if (!filed) withContext(NonCancellable) {
                    if (counted) submitGate.leave(sender)
                    kept.forEach { drop(it) }
                }
            }
        }
    }

    /**
     * Lets a web app on one of [sites] read the answer, refusals included. Only for handing feedback in, which needs no
     * sign-in: reading, changing and submitting a report stay with our own page. Call it before anything can answer.
     */
    private fun ApplicationCall.letFeedbackSitesRead() {
        response.header(HttpHeaders.Vary, HttpHeaders.Origin)
        request.headers[HttpHeaders.Origin]?.takeIf(sites::allow)?.let { response.header(HttpHeaders.AccessControlAllowOrigin, it) }
    }

    /** What a report was refused for. [limit] tells an app which one, [message] is for people. */
    private enum class Refusal(val limit: String, val message: String) {
        FILE("file", "This file is too big. One file can be up to 25 MB."),
        REPORT("report", "These files are too big together. One report can have up to 50 MB of files."),
        TOO_MANY("files", "One report can have up to 10 files, the picture included."),
    }

    private suspend fun ApplicationCall.respondRefusal(why: Refusal) {
        val out = buildJsonObject { put("error", "too_large"); put("limit", why.limit); put("message", why.message) }
        respondJson(HttpStatusCode.PayloadTooLarge, CoreJson.encodeToString(out))
    }

    private suspend fun ApplicationCall.respondTooSoon(leftMillis: Long) {
        val seconds = (leftMillis + 999L) / 1000L
        response.header(HttpHeaders.RetryAfter, seconds.toString())
        val out = buildJsonObject {
            put("error", "too_soon")
            put("retry_after_seconds", seconds)
            put("message", "One report every 30 seconds. Try again in $seconds s.")
        }
        respondJson(HttpStatusCode.TooManyRequests, CoreJson.encodeToString(out))
    }

    private fun limitsJson() = buildJsonObject {
        put("file_bytes", MAX_FILE_BYTES)
        put("report_bytes", MAX_REPORT_BYTES)
        put("files", MAX_REPORT_FILES)
    }

    private fun fileJson(file: StagedFile) = buildJsonObject {
        put("id", file.id)
        put("name", file.name)
        put("content_type", file.contentType)
        put("size", file.size)
    }

    /** The staged report this call names, while it can still change. Answers the call itself otherwise. */
    private suspend fun ApplicationCall.openReport(): StagedReport? {
        val report = findReport(parameters["token"].orEmpty().trim())
        if (report == null) respondJson(HttpStatusCode.NotFound, """{"error":"not_found","message":"staged feedback not found or expired"}""")
        else if (report.submitted != null) respondJson(HttpStatusCode.Conflict, """{"error":"conflict","message":"This feedback was submitted already."}""")
        else return report
        return null
    }

    /** Streams the call's body into the store, within the limits. Answers the call itself when it is refused. */
    private suspend fun ApplicationCall.receiveFile(report: StagedReport, name: String): StagedFile? {
        val room = MAX_REPORT_BYTES - report.fileBytes
        val declared = request.headers[HttpHeaders.ContentLength]?.trim()?.toLongOrNull() ?: 0L
        val why = when {
            report.submitted != null -> null
            report.fileCount >= MAX_REPORT_FILES -> Refusal.TOO_MANY
            declared > MAX_FILE_BYTES -> Refusal.FILE
            declared > room -> Refusal.REPORT
            else -> {
                val type = request.headers[HttpHeaders.ContentType]?.let { sanitizeSingleLine(it, 80) }.orEmpty()
                val file = uploads.withPermit { storeStaged(report.token, name, type, receiveChannel(), minOf(MAX_FILE_BYTES, room)) }
                if (file != null) {
                    try {
                        limits.staged(file.size)
                    } catch (e: OutsideRefusal) {
                        drop(file.path)
                        respondOutsideRefusal(e)
                        return null
                    }
                    return file
                }
                if (room < MAX_FILE_BYTES) Refusal.REPORT else Refusal.FILE
            }
        }
        if (why == null) respondJson(HttpStatusCode.Conflict, """{"error":"conflict","message":"This feedback was submitted already."}""")
        else respondRefusal(why)
        return null
    }

    private suspend fun storeStaged(token: String, name: String, type: String, body: ByteReadChannel, max: Long): StagedFile? {
        val id = newId()
        val path = "$STAGED_PREFIX$token/$id"
        // No type at all parses as "*/*", which is not a type a file can have.
        val safeType = runCatching { ContentType.parse(type) }.getOrNull()?.takeIf { '*' !in it.toString() }?.toString() ?: "application/octet-stream"
        val size = imageStore.putStream(path, safeType, max, body) ?: return null
        return StagedFile(id, name, safeType, size, path)
    }

    private suspend fun drop(path: String) {
        try { imageStore.delete(path) } catch (_: Throwable) {}
        try { imageStore.deleteMetadata(path) } catch (_: Throwable) {}
    }

    private suspend fun dropFiles(reports: List<StagedReport>) = reports.forEach { r -> r.storedPaths.forEach { drop(it) } }

    /** Staged reports live in memory, so files of ones from before a restart belong to nobody. They go after an hour. */
    private suspend fun sweepStaged(now: Long) {
        if (now - lastSweepMillis < SWEEP_EVERY_MILLIS) return
        lastSweepMillis = now
        val before = formatEpochMillisIso(now - maxOf(ttlMillis, SWEEP_EVERY_MILLIS)).take(19)
        val known = stagedMutex.withLock { staged.values.flatMapTo(HashSet()) { it.storedPaths } }
        runCatching {
            imageStore.list(STAGED_PREFIX)
                .filter { it.path !in known && (it.created == null || it.created.take(19) < before) }
                .forEach { drop(it.path) }
        }
    }

    private suspend fun optionalPrincipal(call: ApplicationCall): MemberPrincipal? =
        runCatching { call.resolveMember(verifier) }.onFailure { if (it is OutsideRefusal) throw it }.getOrNull()

    /** Counts a download by somebody from outside. Answers the call itself when they had too many. */
    private suspend fun ApplicationCall.mayDownload(by: MemberPrincipal?, bytes: Long): Boolean {
        if (by != null && accessControl.isTrusted(by.member.id, by.member.role)) return true
        return try {
            limits.download(by?.member?.id ?: "address:${clientAddress(this)}", bytes)
            true
        } catch (e: OutsideRefusal) {
            respondOutsideRefusal(e)
            false
        }
    }

    private suspend fun findReport(token: String): StagedReport? {
        val safeToken = SecurityValidators.safePathSegment(token) ?: return null
        if (!TOKEN_RE.matches(safeToken)) return null
        val (dropped, report) = stagedMutex.withLock { evictExpiredLocked(nowMillis()) to staged[safeToken] }
        dropFiles(dropped)
        return report
    }

    private fun evictExpiredLocked(now: Long): List<StagedReport> =
        // The keys first: an entry can't be asked for its key once another one is gone.
        staged.entries.filter { (_, v) -> now - v.createdAtMillis > ttlMillis }.map { it.key }.mapNotNull { staged.remove(it) }

    private fun reportMemoryBytes(r: StagedReport): Long {
        var total = (r.screenshotBytes?.size ?: 0).toLong()
        total += r.title.length.toLong() + r.description.length.toLong()
        for (a in r.attachments) {
            total += a.name.length.toLong() + (a.text?.length ?: 0).toLong()
        }
        return total
    }

    private fun totalStagedBytesLocked(): Long =
        staged.values.sumOf(::reportMemoryBytes)

    private fun newId(): String = secureRandomBytes(16).joinToString("") { b -> (b.toInt() and 0xff).toString(16).padStart(2, '0') }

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
        fileLinks: List<String>,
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
        if (fileLinks.isNotEmpty()) {
            appendLine()
            appendLine("### Files")
            appendLine()
            fileLinks.forEach { appendLine(it) }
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

        /** The name a file is stored and downloaded under. */
        internal fun safeFileName(name: String): String =
            name.replace(UNSAFE_NAME_CHARS, "_").replace("..", "_").trim('.', '_').takeLast(100).ifEmpty { "file" }

        /** [name] as the text of a Markdown link, without anything Markdown would act on. */
        internal fun linkText(name: String): String = name.filter { it !in "[]()<>`*_~|\\!#&" }.trim().ifEmpty { "File" }

        internal fun sizeText(bytes: Long): String = when {
            bytes < 1000 -> "$bytes B"
            bytes < 1_000_000 -> "${(bytes + 500) / 1000} kB"
            else -> "${(bytes + 50_000) / 1_000_000}.${(bytes + 50_000) / 100_000 % 10} MB"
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
