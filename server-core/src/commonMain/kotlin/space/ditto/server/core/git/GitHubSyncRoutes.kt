package space.ditto.server.core.git

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLQueryComponent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.core.ProjectDto
import space.ditto.server.core.appBase
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedMap
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.ItemLink
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.receiveBoundedText
import kotlin.time.Duration.Companion.seconds

private const val MAX_WEBHOOK_BODY_BYTES = 5 * 1024 * 1024
private const val MAX_RESYNC_BODY_BYTES = 16 * 1024

/** GitHub gives up on a webhook after 10 s. The work goes on after the answer. */
private val WEBHOOK_WAIT = 8.seconds
private val RESYNC_WAIT = 45.seconds

/**
 * Core GitHub sync status, manual resync, and HMAC-SHA256 webhook receiver
 * (`GET /api/github/status`, `POST /api/github/resync`,
 * `POST /github/webhook`, `POST /github/events`, `POST /webhooks/github`).
 *
 * Implements the GitHub integration:
 * - Verifies HMAC-SHA256 against either the events or data webhook secret.
 * - Refreshes touched item paths and reconciles Firestore on pushes to `DS_DATA_REPO`.
 * - Auto-links commits and PRs referencing backlog item IDs (e.g. `DS-21`) onto matching items, and moves the
 *   items as the PR goes on. A PR by somebody who can't write to the repository changes nothing (see [RepoWriters]).
 * - Posts a CI failure alert in the project's chat channel ONLY when the workflow run of a `push` to the default
 *   branch, or to one of the project's tracked branches, fails, or any build of one of its release tags (ignoring
 *   PR checks, other manual runs, cancelled runs, and other branches).
 */
class GitHubSyncRoutes(
    private val verifier: SessionVerifier,
    private val webhookSecret: String = "",
    private val dataWebhookSecret: String = "",
    private val backlog: BacklogService? = null,
    private val chat: ChatService? = null,
    private val dataRepo: String = "",
    private val dataBranch: String = "main",
    private val dataAppConfigured: Boolean = false,
    private val eventsAppConfigured: Boolean = false,
    /** Where GitHub sends its events. */
    private val publicOrigin: String = "",
    /** The address people use, where they come back to from GitHub. */
    private val webOrigin: String = publicOrigin,
    private val onResync: suspend (project: String?) -> ResyncReport = { ResyncReport() },
    private val onDataPush: suspend (paths: List<String>) -> ResyncReport = { ResyncReport() },
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl = AccessControl(),
    private val http: HttpClient? = null,
    private val eventsAppStore: GitHubEventsAppStore? = null,
    private val dataAppStore: GitHubEventsAppStore? = null,
    private val githubApiBase: String = "https://api.github.com",
    private val git: GitWorker = GitWorker.shared,
    private val writers: RepoWriters = RepoWriters { _, _ -> false },
) {
    private val manifest = GitHubAppManifest(http, githubApiBase, nowMillis)
    /** The failed runs posted last, and how often each was reported. */
    private val postedRuns = SharedMap<String, Int>()
    private var lastDataPushAt: String = ""
    private var lastEventAt: String = ""
    private var lastEventSummary: String = ""
    private var lastResyncAt: String = ""
    private var lastDeliveryId: String = ""
    private var lastEventRepo: String = ""
    private var resyncCount: Int = 0

    private fun nowIso(): String = formatEpochMillisIso(nowMillis())

    private suspend fun effectiveEventsSecrets(): List<String> {
        val dyn = eventsAppStore?.current()?.webhookSecret.orEmpty()
        return listOf(webhookSecret, dyn).filter { it.isNotBlank() }.distinct()
    }

    private suspend fun effectiveDataSecret(): String = dataWebhookSecret.ifBlank { dataAppStore?.current()?.webhookSecret.orEmpty() }

    private suspend fun isDataAppReady(): Boolean = dataAppConfigured || dataAppStore?.current() != null

    private suspend fun configuredSecrets(): List<String> =
        (effectiveEventsSecrets() + effectiveDataSecret()).filter { it.isNotBlank() }.distinct()

    private suspend fun isEventsAppReady(): Boolean =
        eventsAppConfigured || (eventsAppStore?.current()?.isValid == true)

    fun install(routing: Routing) {
        routing.get("/api/github/status") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.OVERVIEW_READ)) {
                    return@requireMember
                }
                if (!accessControl.isTrusted(p.member.id, p.member.role)) {
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden"}""")
                    return@requireMember
                }
                val allProjects = runCatching { backlog?.listProjects().orEmpty() }.getOrDefault(emptyList())
                val projects = allProjects
                    .filter { proj ->
                        val isPriv = accessControl.isProjectPrivate(proj.id, proj.private)
                        accessControl.canViewProject(p.member.id, p.member.role, proj.id, isPriv)
                    }
                val canSeeLastEvent = accessControl.can(p.member.id, p.member.role, Permission.ADMIN) ||
                    lastEventRepo.isBlank() ||
                    lastEventRepo.equals(dataRepo, ignoreCase = true) ||
                    projects.any { proj -> proj.repos.any { it.equals(lastEventRepo, ignoreCase = true) } }
                val origin = publicOrigin.trimEnd('/')
                val webhookUrl = if (origin.isNotBlank()) "$origin/github/webhook" else "/github/webhook"
                val eventsAppReady = isEventsAppReady()
                val eventsHooks = effectiveEventsSecrets()
                val dataAppReady = isDataAppReady()
                val dataHook = effectiveDataSecret().isNotBlank()
                val out = buildJsonObject {
                    put("data_repo", dataRepo)
                    put("data_branch", dataBranch.ifBlank { "main" })
                    put("data_app_configured", dataAppReady)
                    put("data_webhook_configured", dataHook)
                    put("events_app_configured", eventsAppReady)
                    put("events_webhook_configured", eventsHooks.isNotEmpty())
                    put("events_app_setup_supported", http != null && eventsAppStore != null && origin.isNotBlank())
                    put("webhook_url", webhookUrl)
                    put(
                        "repos",
                        buildJsonArray {
                            for (proj in projects) {
                                add(
                                    buildJsonObject {
                                        put("project", proj.id)
                                        put("name", proj.name.ifBlank { proj.id })
                                        put("repos", buildJsonArray { proj.repos.forEach { add(JsonPrimitive(it)) } })
                                    },
                                )
                            }
                        },
                    )
                    put("last_data_push_at", lastDataPushAt)
                    put("last_event_at", lastEventAt)
                    put("last_event_summary", if (canSeeLastEvent) lastEventSummary else "")
                    put("last_resync_at", lastResyncAt)
                    // Backwards-compatible summary fields
                    put("configured", configuredSecrets().isNotEmpty() || dataAppReady || eventsAppConfigured)
                    put("last_delivery_id", lastDeliveryId)
                    put("resync_count", resyncCount)
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }

        routing.post("/api/github/resync") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.GITHUB_ADMIN)) {
                    return@requireMember
                }
                val queryProject = call.request.queryParameters["project"]?.trim()?.takeIf { it.isNotEmpty() }
                val bodyProject = if (queryProject == null) {
                    val raw = call.receiveBoundedText(MAX_RESYNC_BODY_BYTES)
                    if (raw == null) {
                        call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                        return@requireMember
                    }
                    runCatching {
                        CoreJson.parseToJsonElement(raw).jsonObject["project"]?.jsonPrimitive?.contentOrNull
                            ?.trim()?.takeIf { it.isNotEmpty() }
                    }.getOrNull()
                } else {
                    null
                }
                val projectFilter = queryProject ?: bodyProject
                if (projectFilter != null && SecurityValidators.safePathSegment(projectFilter) == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"invalid project"}""")
                    return@requireMember
                }
                val done = git.pull("resync", RESYNC_WAIT) { onResync(projectFilter) }
                val report = if (done == null) {
                    ResyncReport(errors = listOf("still running; it finishes in the background"))
                } else {
                    done.getOrThrow()
                }
                resyncCount++
                lastResyncAt = nowIso()
                val out = buildJsonObject {
                    put("ok", true)
                    put("resync_count", resyncCount)
                    put("projects_synced", report.projectsSynced)
                    put("items_synced", report.itemsSynced)
                    put("events_app_configured", isEventsAppReady())
                    put("repos_checked", report.reposChecked)
                    put("commits_linked", report.commitsLinked)
                    put("prs_linked", report.prsLinked)
                    put("issues_linked", report.issuesLinked)
                    put("errors", buildJsonArray { report.errors.forEach { add(JsonPrimitive(it)) } })
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }

        routing.post("/github/webhook") { handleWebhook(call) }
        routing.post("/github/events") { handleWebhook(call) }
        routing.post("/webhooks/github") { handleWebhook(call) }
        routing.get("/github/app-manifest/start") { handleManifestStart(call) }
        routing.get("/github/app-manifest/callback") { handleManifestCallback(call) }
    }

    private suspend fun handleManifestStart(call: ApplicationCall) {
        val cookie = call.request.cookies["__session"]
        val principal = if (!cookie.isNullOrBlank()) verifier.verify(cookie) else null
        if (principal == null) {
            val back = "${call.appBase}/?next=" + "/github/app-manifest/start".encodeURLQueryComponent()
            call.respondGitHubPage(
                HttpStatusCode.Unauthorized,
                "Sign in required",
                """<p class="mut">Sign in as a dittoSPACE owner to connect the GitHub Events App.</p><div class="actions"><a class="btn pri" href="${escapeHtml(back)}">Sign in to dittoSPACE</a></div>""",
            )
            return
        }
        if (!accessControl.can(principal.member.id, principal.member.role, Permission.GITHUB_ADMIN)) {
            call.respondGitHubPage(
                HttpStatusCode.Forbidden,
                "Owner only",
                """<p class="err">Only a workspace owner can connect the GitHub Events App.</p>""",
            )
            return
        }
        val origin = publicOrigin.trimEnd('/')
        if (http == null || eventsAppStore == null || origin.isBlank()) {
            call.respondGitHubPage(
                HttpStatusCode.ServiceUnavailable,
                "Not configured",
                """<p class="err">Self-service GitHub App setup requires DS_EVENTS_APP_SECRET and DS_PUBLIC_URL on the backend.</p>""",
            )
            return
        }
        val state = manifest.newState()
        val manifestJson = CoreJson.encodeToString(
            buildJsonObject {
                put("name", GitHubAppManifest.appName("dittospace-events", dataRepo))
                put("url", webOrigin)
                put("hook_attributes", buildJsonObject {
                    put("url", "$origin/github/webhook")
                    put("active", true)
                })
                put("redirect_url", "${webOrigin.trimEnd('/')}/github/app-manifest/callback")
                put("public", false)
                put("default_permissions", buildJsonObject {
                    put("actions", "read")
                    put("contents", "read")
                    put("issues", "read")
                    put("pull_requests", "read")
                    put("metadata", "read")
                })
                put("default_events", buildJsonArray {
                    for (ev in listOf("create", "issues", "issue_comment", "pull_request", "pull_request_review", "push", "workflow_run")) {
                        add(JsonPrimitive(ev))
                    }
                })
            },
        )
        val body = """
            <p class="mut">Creates a private <b>dittospace-events</b> GitHub App on your account with read-only permissions and automatic webhooks for commits, branches, PRs, and failed builds.</p>
            <form method="POST" action="${escapeHtml(GitHubAppManifest.formAction("https://github.com/settings/apps/new", state))}">
              <input type="hidden" name="manifest" value="${escapeHtml(manifestJson)}">
              <div class="actions">
                <button class="btn pri" type="submit">Continue to GitHub</button>
                <a class="btn txt" href="${call.appBase}/settings">Cancel</a>
              </div>
            </form>
        """.trimIndent()
        call.respondGitHubPage(HttpStatusCode.OK, "Connect GitHub Events App", body)
    }

    private suspend fun handleManifestCallback(call: ApplicationCall) {
        val cookie = call.request.cookies["__session"]
        val principal = if (!cookie.isNullOrBlank()) verifier.verify(cookie) else null
        if (principal == null || !accessControl.can(principal.member.id, principal.member.role, Permission.GITHUB_ADMIN)) {
            call.respondGitHubPage(HttpStatusCode.Forbidden, "Owner only", """<p class="err">Workspace owner sign-in required.</p>""")
            return
        }
        val code = call.request.queryParameters["code"].orEmpty().trim()
        val state = call.request.queryParameters["state"].orEmpty().trim()
        val stateOk = manifest.takeState(state)
        val evStore = eventsAppStore
        if (code.isBlank() || !stateOk || http == null || evStore == null) {
            call.respondGitHubPage(HttpStatusCode.BadRequest, "Invalid or expired setup link", """<p class="err">Start again from Settings › GitHub.</p><div class="actions"><a class="btn pri" href="${call.appBase}/settings">Back to Settings</a></div>""")
            return
        }
        val app = manifest.exchange(code)
        if (app == null) {
            call.respondGitHubPage(HttpStatusCode.BadGateway, "GitHub setup failed", """<p class="err">Could not exchange the GitHub App manifest code. Try again from Settings › GitHub.</p><div class="actions"><a class="btn pri" href="${call.appBase}/settings">Back to Settings</a></div>""")
            return
        }
        if (!app.isValid || app.webhookSecret.isBlank()) {
            call.respondGitHubPage(HttpStatusCode.BadGateway, "Incomplete GitHub response", """<p class="err">GitHub returned incomplete App credentials.</p>""")
            return
        }
        val saved = runCatching { evStore.save(app) }
        if (saved.isFailure) {
            call.respondGitHubPage(HttpStatusCode.InternalServerError, "Save failed", """<p class="err">Could not save credentials to Secret Manager.</p>""")
            return
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondRedirect(GitHubAppManifest.installUrl(app.slug) ?: "${call.appBase}/settings")
    }

    private suspend fun handleWebhook(call: ApplicationCall) {
        val secrets = configuredSecrets()
        if (secrets.isEmpty()) {
            // Fail closed: never accept unauthenticated webhook payloads when no secret is configured.
            call.respondJson(HttpStatusCode.ServiceUnavailable, """{"error":"webhook_not_configured"}""")
            return
        }
        val body = call.receiveBoundedText(MAX_WEBHOOK_BODY_BYTES)
        if (body == null) {
            call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
            return
        }
        val sig = call.request.headers["X-Hub-Signature-256"].orEmpty()
        val payloadBytes = body.encodeToByteArray()
        val eventsSecrets = effectiveEventsSecrets()
        val sigMatchesEvents = eventsSecrets.any { verifyHmacSha256(it, payloadBytes, sig) }
        val dataSecret = effectiveDataSecret()
        val sigMatchesData = dataSecret.isNotBlank() && verifyHmacSha256(dataSecret, payloadBytes, sig)
        if (!sigMatchesEvents && !sigMatchesData) {
            call.respondJson(HttpStatusCode.Unauthorized, """{"error":"bad_signature"}""")
            return
        }
        val ts = nowIso()
        val eventType = call.request.headers["X-GitHub-Event"].orEmpty()
        val payload = runCatching { CoreJson.parseToJsonElement(body).jsonObject }.getOrNull()
        val repoFullName = payload?.get("repository")?.jsonObject?.get("full_name")?.jsonPrimitive?.contentOrNull.orEmpty()
        val isDataRepoEvent = dataRepo.isNotBlank() && repoFullName.equals(dataRepo, ignoreCase = true)
        val isDataPush = eventType == "push" && isDataRepoEvent
        if (isDataRepoEvent && dataSecret.isNotBlank() && !sigMatchesData) {
            call.respondJson(HttpStatusCode.Unauthorized, """{"error":"bad_signature"}""")
            return
        }
        if (!isDataRepoEvent && eventsSecrets.isNotEmpty() && !sigMatchesEvents) {
            call.respondJson(HttpStatusCode.Unauthorized, """{"error":"bad_signature"}""")
            return
        }
        lastEventAt = ts
        lastDeliveryId = call.request.headers["X-GitHub-Delivery"].orEmpty()
        lastEventRepo = repoFullName
        if (payload != null) {
            if (isDataPush) {
                lastDataPushAt = ts
                val touchedPaths = extractTouchedPaths(payload)
                lastEventSummary = "data push $repoFullName (${touchedPaths.size} file(s))"
                git.pull("pull changed files", WEBHOOK_WAIT) { onDataPush(touchedPaths) }
            } else {
                lastEventSummary = summarizeEvent(eventType, repoFullName, payload)
                git.pull("webhook event", WEBHOOK_WAIT) {
                    when (eventType) {
                        "push" -> handlePush(payload)
                        "create" -> handleCreate(payload)
                        "pull_request" -> handlePullRequest(payload)
                        "workflow_run" -> handleWorkflowRun(payload)
                    }
                }
            }
        } else if (eventType.isNotBlank()) {
            lastEventSummary = eventType
        }
        call.respondJson(HttpStatusCode.OK, """{"ok":true}""")
    }

    private fun extractTouchedPaths(payload: JsonObject): List<String> {
        val commitsList = (payload["commits"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.takeIf { it.isNotEmpty() }
            ?: listOfNotNull(payload["head_commit"] as? JsonObject)
        val out = linkedSetOf<String>()
        for (commit in commitsList) {
            for (field in listOf("added", "modified", "removed")) {
                (commit[field] as? JsonArray)?.forEach { el ->
                    val p = (el as? JsonPrimitive)?.contentOrNull?.trim()
                    if (!p.isNullOrEmpty()) out += p
                }
            }
        }
        return out.toList()
    }

    private fun summarizeEvent(eventType: String, repoFullName: String, payload: JsonObject): String = when (eventType) {
        "push" -> {
            val ref = payload["ref"]?.jsonPrimitive?.contentOrNull.orEmpty().removePrefix("refs/heads/")
            buildString {
                append("push")
                if (repoFullName.isNotBlank()) append(" $repoFullName")
                if (ref.isNotBlank()) append(" ($ref)")
            }
        }
        "pull_request" -> {
            val action = payload["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val num = payload["pull_request"]?.jsonObject?.get("number")?.jsonPrimitive?.contentOrNull.orEmpty()
            buildString {
                append("pull_request")
                if (action.isNotBlank()) append(" $action")
                if (num.isNotBlank()) append(" #$num")
                if (repoFullName.isNotBlank()) append(" in $repoFullName")
            }
        }
        "workflow_run" -> {
            val action = payload["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val run = payload["workflow_run"]?.jsonObject
            val conclusion = run?.get("conclusion")?.jsonPrimitive?.contentOrNull.orEmpty()
            val name = run?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
            val branch = run?.get("head_branch")?.jsonPrimitive?.contentOrNull.orEmpty()
            buildString {
                append("workflow_run")
                if (action.isNotBlank()) append(" $action")
                if (conclusion.isNotBlank()) append(" ($conclusion)")
                if (name.isNotBlank()) append(" $name")
                if (repoFullName.isNotBlank()) append(" on $repoFullName")
                if (branch.isNotBlank()) append(" ($branch)")
            }
        }
        "create" -> {
            val refType = payload["ref_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val ref = payload["ref"]?.jsonPrimitive?.contentOrNull.orEmpty()
            buildString {
                append("create")
                if (refType.isNotBlank()) append(" $refType")
                if (ref.isNotBlank()) append(" $ref")
                if (repoFullName.isNotBlank()) append(" on $repoFullName")
            }
        }
        else -> if (repoFullName.isNotBlank()) "$eventType $repoFullName".trim() else eventType
    }

    private suspend fun linkBranch(svc: BacklogService, payload: JsonObject, branchName: String, itemIds: List<String>) {
        if (branchName.isBlank() || itemIds.isEmpty()) return
        val repoHtmlUrl = payload["repository"]?.jsonObject?.get("html_url")?.jsonPrimitive?.contentOrNull
            ?.trimEnd('/').orEmpty()
        val repoFullName = payload["repository"]?.jsonObject?.get("full_name")?.jsonPrimitive?.contentOrNull.orEmpty()
        val baseUrl = repoHtmlUrl.ifBlank { if (repoFullName.isNotBlank()) "https://github.com/$repoFullName" else "" }
        if (baseUrl.isBlank()) return
        val branchUrl = SecurityValidators.safeUrl("$baseUrl/tree/$branchName", allowRelative = false) ?: return
        for (itemId in itemIds) {
            val item = svc.findItemById(itemId) ?: continue
            svc.addLink(
                project = item.project,
                id = item.id,
                link = ItemLink(
                    type = "branch",
                    url = branchUrl,
                    id = branchName,
                    label = branchName,
                    status = "open",
                ),
            )
        }
    }

    private suspend fun handleCreate(payload: JsonObject) {
        val svc = backlog ?: return
        val refType = payload["ref_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (!refType.equals("branch", ignoreCase = true)) return
        val branch = payload["ref"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val branchRefs = extractItemIdsFromBranch(branch)
        linkBranch(svc, payload, branch, branchRefs)
    }

    private suspend fun handlePush(payload: JsonObject) {
        val svc = backlog ?: return
        val ref = payload["ref"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val deleted = payload["deleted"]?.jsonPrimitive?.booleanOrNull == true
        val branchName = if (ref.startsWith("refs/heads/")) ref.removePrefix("refs/heads/") else ""
        val branchRefs = extractItemIdsFromBranch(ref)
        if (!deleted && branchName.isNotBlank() && branchRefs.isNotEmpty()) {
            linkBranch(svc, payload, branchName, branchRefs)
        }
        val commitsList = (payload["commits"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.takeIf { it.isNotEmpty() }
            ?: listOfNotNull(payload["head_commit"] as? JsonObject)

        for (commit in commitsList) {
            val rawUrl = commit["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val url = SecurityValidators.safeUrl(rawUrl, allowRelative = false) ?: continue
            val sha = commit["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val shortSha = sha.take(7)
            val message = commit["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val firstLine = message.lineSequence().firstOrNull()?.trim().orEmpty()
            val refs = (extractItemIds(message) + branchRefs).distinct()
            for (itemId in refs) {
                val item = svc.findItemById(itemId) ?: continue
                svc.addLink(
                    project = item.project,
                    id = item.id,
                    link = ItemLink(
                        type = "commit",
                        url = url,
                        id = shortSha,
                        label = sanitizeExternalText(firstLine, maxLen = 120).ifBlank { shortSha },
                    ),
                )
            }
        }
    }

    private suspend fun handlePullRequest(payload: JsonObject) {
        val svc = backlog ?: return
        val pr = payload["pull_request"]?.jsonObject ?: return
        val prUrl = SecurityValidators.safeUrl(
            pr["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            allowRelative = false,
        ) ?: return
        val prTitle = pr["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val prBody = pr["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val prNumber = pr["number"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val headRef = pr["head"]?.jsonObject?.get("ref")?.jsonPrimitive?.contentOrNull.orEmpty()

        val prStatus = resolvePrStatus(payload, pr)
        val items = (extractItemIds("$prTitle\n$prBody") + extractItemIdsFromBranch(headRef))
            .mapNotNull { svc.findItemById(it) }.distinctBy { it.project to it.id }
        if (items.isEmpty()) return
        val repo = payload["repository"]?.jsonObject?.get("full_name")?.jsonPrimitive?.contentOrNull.orEmpty()
        val author = (pr["user"] as? JsonObject)?.get("login")?.jsonPrimitive?.contentOrNull.orEmpty()
        if (!writers.canWrite(repo, author)) {
            // Robots read items, so nothing this author wrote may get there. A link that a member added keeps its status.
            for (item in items) {
                if (item.links.any { it.url == prUrl }) svc.addLink(item.project, item.id, ItemLink(type = "pr", url = prUrl, status = prStatus))
            }
            return
        }
        val action = payload["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val baseRef = pr["base"]?.jsonObject?.get("ref")?.jsonPrimitive?.contentOrNull.orEmpty()
        val defaultBranch = payload["repository"]?.jsonObject?.get("default_branch")?.jsonPrimitive?.contentOrNull.orEmpty()
        val closes = extractClosedItemIds(prTitle, prBody, headRef)
        val projects = svc.listProjects().filter { it.hasRepo(repo) }.associateBy { it.id }
        for (item in items) {
            val wasLinked = item.links.any { it.url == prUrl }
            val linked = svc.addLink(
                project = item.project,
                id = item.id,
                link = ItemLink(
                    type = "pr",
                    url = prUrl,
                    id = if (prNumber.isNotBlank()) "#$prNumber" else "",
                    label = sanitizeExternalText(prTitle, maxLen = 120).ifBlank { "PR #$prNumber" },
                    status = prStatus,
                ),
            )
            val project = projects[item.project] ?: continue
            val asksForReview = prStatus == "open" &&
                (action in setOf("opened", "reopened", "ready_for_review") || action == "edited" && !wasLinked)
            val finishes = action == "closed" && prStatus == "merged" && project.prMergeCloses &&
                isTrackedBranch(baseRef, defaultBranch, project.trackedBranches) &&
                closes.any { it.equals(item.id, ignoreCase = true) } &&
                linked.links.none { it.type == "pr" && it.url != prUrl && it.status in setOf("open", "draft") }
            when {
                asksForReview -> svc.advanceItem(item.project, item.id, BEFORE_REVIEW, "review", ACTOR)
                finishes -> svc.advanceItem(item.project, item.id, BEFORE_DONE, "done", ACTOR)
            }
        }
    }

    private suspend fun handleWorkflowRun(payload: JsonObject) {
        val chatSvc = chat ?: return
        val action = payload["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (action != "completed") return
        val run = payload["workflow_run"]?.jsonObject ?: return
        val conclusion = run["conclusion"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val triggerEvent = run["event"]?.jsonPrimitive?.contentOrNull.orEmpty()
        // Never for PRs, cancelled runs or other branches. Only a release can also be started by hand or by GitHub's release page.
        if (conclusion != "failure" || triggerEvent !in TAG_BUILDS) return

        val repoObj = payload["repository"]?.jsonObject
        val repoName = repoObj?.get("full_name")?.jsonPrimitive?.contentOrNull.orEmpty()
        val defaultBranch = repoObj?.get("default_branch")?.jsonPrimitive?.contentOrNull.orEmpty()
        val branch = run["head_branch"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val projects = backlog?.listProjects().orEmpty().filter { it.hasRepo(repoName) }
        val pushed = triggerEvent == "push"
        val channels = when {
            projects.isNotEmpty() -> projects.filter {
                pushed && isTrackedBranch(branch, defaultBranch, it.trackedBranches) || isTrackedTag(branch, it.trackedTags)
            }.map { it.id }
            pushed && isTrackedBranch(branch, defaultBranch) -> listOf(repoName.substringAfterLast('/').lowercase())
            else -> emptyList()
        }
        if (channels.isEmpty()) return
        // Two Apps or webhooks on one repository both report the run.
        val runId = run["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (runId.isNotEmpty()) {
            val attempt = "$repoName/$runId/${run["run_attempt"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            if ((postedRuns.update(attempt) { (it ?: 0) + 1 } ?: 1) > 1) return
            postedRuns.keys.take((postedRuns.size - 200).coerceAtLeast(0)).forEach { postedRuns.remove(it) }
        }

        val workflowName = run["name"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "CI" }
        val runUrl = run["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val commitMsg = run["head_commit"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
            ?.lineSequence()?.firstOrNull()?.trim().orEmpty()

        val safeRepo = SecurityValidators.safeHeaderValue(repoName).replace('`', '\'')
        val safeBranch = SecurityValidators.safeHeaderValue(branch).replace('`', '\'')
        val safeWorkflow = sanitizeExternalText(workflowName, maxLen = 80).replace('*', ' ').ifBlank { "CI" }
        val safeCommit = sanitizeExternalText(commitMsg, maxLen = 120)
        val safeRunUrl = SecurityValidators.safeUrl(runUrl, allowRelative = false)
        val msg = buildString {
            append("CI build failed on `$safeRepo` (`$safeBranch`) — **$safeWorkflow**")
            if (safeCommit.isNotBlank()) append(": $safeCommit")
            if (safeRunUrl != null) append("\n[View workflow run]($safeRunUrl)")
        }
        // External webhook post: stored as kind="app" with no parsed mentions and without notifying listeners,
        // so text from GitHub (which can come from outside contributors) never wakes robots or impersonates members.
        for (channel in channels) runCatching { chatSvc.postAppMessage(channel, ACTOR, msg) }
    }

    companion object {
        /** Who moved an item, in its history, and who wrote the post about a failed build. */
        private const val ACTOR = "github"
        /** What starts the build of a tag. */
        private val TAG_BUILDS = setOf("push", "release", "workflow_dispatch")
        private val BEFORE_REVIEW = setOf("ready", "in_progress")
        private val BEFORE_DONE = setOf("inbox", "backlog", "ready", "in_progress", "review")

        // Matches `#KEY-123` / `#KEY-SUB-123` (case-insensitive) or bare uppercase `KEY-123` / `KEY-SUB-123`.
        private val ITEM_ID_REGEX =
            Regex("""(?<![A-Za-z0-9])(?:#([A-Za-z][A-Za-z0-9]{1,11}(?:-[A-Za-z][A-Za-z0-9]{1,7})?-\d+)|([A-Z][A-Z0-9]{1,11}(?:-[A-Z][A-Z0-9]{1,7})?-\d+))(?![A-Za-z0-9])""")
        // Branch names are often lowercase (e.g. `feat/ds-31-auto-link` or `refs/heads/fix/code-perf-12`).
        private val BRANCH_ITEM_ID_REGEX =
            Regex("""(?<![A-Za-z0-9])#?([A-Za-z][A-Za-z0-9]{1,11}(?:-[A-Za-z][A-Za-z0-9]{1,7})?-\d+)(?![A-Za-z0-9])""")
        // `Closes DS-1`, `fixes: #ds-1, #ds-2 and #ds-3`.
        private val CLOSES_REGEX =
            Regex("""(?<![A-Za-z0-9])(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?):?[ \t]+(#?[A-Za-z0-9-]+-\d+(?:[ \t]*(?:,|&|and)[ \t]*#?[A-Za-z0-9-]+-\d+)*)""", RegexOption.IGNORE_CASE)
        private val EXTERNAL_MENTION_REGEX = Regex("""(?<![A-Za-z0-9._%+-])@+([A-Za-z0-9._-]+)""")
        private val OWNER_TAG_REGEX = Regex("""\(\s*owner\s*\)""", RegexOption.IGNORE_CASE)

        /** Sanitizes untrusted single-line text from GitHub webhooks before displaying in chat or item links. */
        internal fun sanitizeExternalText(raw: String, maxLen: Int = 120): String {
            val single = SecurityValidators.safeHeaderValue(raw).trim()
            if (single.isEmpty()) return ""
            val defused = OWNER_TAG_REGEX.replace(
                EXTERNAL_MENTION_REGEX.replace(single, "$1"),
                "(owner?)",
            )
            return if (defused.length > maxLen) defused.take(maxLen - 1).trimEnd() + "…" else defused
        }

        /** The repository's default branch, or one of the [tracked] ones from the project's settings. */
        fun isTrackedBranch(branch: String, defaultBranch: String = "", tracked: List<String> = emptyList()): Boolean {
            val b = branch.trim()
            if (b.isEmpty()) return false
            return b.equals(defaultBranch.trim().ifEmpty { "main" }, ignoreCase = true) || b in tracked
        }

        /** Whether [name] fits one of [patterns], in which `*` stands for any text. GitHub calls a tag's name the run's branch. */
        fun isTrackedTag(name: String, patterns: List<String>): Boolean = patterns.any { fits(name, it) }

        private fun fits(name: String, pattern: String): Boolean {
            val parts = pattern.split('*')
            if (parts.size == 1) return name == pattern
            if (name.length < parts.first().length + parts.last().length) return false
            if (!name.startsWith(parts.first()) || !name.endsWith(parts.last())) return false
            var at = parts.first().length
            val end = name.length - parts.last().length
            for (part in parts.subList(1, parts.size - 1)) {
                val found = name.indexOf(part, at)
                if (found < 0 || found + part.length > end) return false
                at = found + part.length
            }
            return true
        }

        private fun ProjectDto.hasRepo(repo: String): Boolean = repo.isNotBlank() && repos.any { it.equals(repo, ignoreCase = true) }

        /** The items that merging a pull request finishes. A description also names items that are only related. */
        fun extractClosedItemIds(title: String, body: String, branch: String): List<String> =
            (extractItemIds(title) + extractItemIdsFromBranch(branch) + CLOSES_REGEX.findAll(body).flatMap { extractItemIds(it.groupValues[1]) }).distinct()

        fun extractItemIds(text: String): List<String> =
            ITEM_ID_REGEX.findAll(text)
                .map { m -> (m.groupValues[1].ifEmpty { m.groupValues[2] }).uppercase() }
                .distinct()
                .toList()

        fun extractItemIdsFromBranch(ref: String): List<String> {
            val branch = ref.removePrefix("refs/heads/")
            if (branch.isBlank()) return emptyList()
            return BRANCH_ITEM_ID_REGEX.findAll(branch)
                .map { it.groupValues[1].uppercase() }
                .distinct()
                .toList()
        }

        fun resolvePrStatus(payload: JsonObject, pr: JsonObject): String {
            val merged = pr["merged"]?.jsonPrimitive?.booleanOrNull == true ||
                !pr["merged_at"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
            val draft = pr["draft"]?.jsonPrimitive?.booleanOrNull == true
            val state = pr["state"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            val action = payload["action"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            return when {
                merged -> "merged"
                state == "closed" || action == "closed" -> "closed"
                draft || action == "converted_to_draft" -> "draft"
                else -> "open"
            }
        }

        fun hmacSha256Hex(secret: ByteArray, message: ByteArray): String {
            val blockSize = 64
            val key = if (secret.size > blockSize) Rs256Verifier.sha256(secret) else secret
            val oKeyPad = ByteArray(blockSize) { i -> ((if (i < key.size) key[i].toInt() else 0) xor 0x5c).toByte() }
            val iKeyPad = ByteArray(blockSize) { i -> ((if (i < key.size) key[i].toInt() else 0) xor 0x36).toByte() }
            val inner = Rs256Verifier.sha256(iKeyPad + message)
            val outer = Rs256Verifier.sha256(oKeyPad + inner)
            return outer.joinToString("") { b ->
                val v = b.toInt() and 0xff
                "${"0123456789abcdef"[v ushr 4]}${"0123456789abcdef"[v and 0x0f]}"
            }
        }

        fun verifyHmacSha256(secret: String, payload: ByteArray, headerSig: String): Boolean {
            if (!headerSig.startsWith("sha256=")) return false
            val expected = hmacSha256Hex(secret.encodeToByteArray(), payload)
            val actual = headerSig.removePrefix("sha256=").lowercase()
            return SecurityValidators.constantTimeEquals(expected, actual)
        }
    }
}
