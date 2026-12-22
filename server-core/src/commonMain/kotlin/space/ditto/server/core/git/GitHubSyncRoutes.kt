package space.ditto.server.core.git

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.http.encodeURLQueryComponent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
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
import space.ditto.server.core.secureRandomBytes
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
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
 * Implements DS-12 / DS-21 / DS-31 GitHub integration:
 * - Verifies HMAC-SHA256 against either the events or data webhook secret.
 * - Refreshes touched item paths and reconciles Firestore on pushes to `DS_DATA_REPO`.
 * - Auto-links commits and PRs referencing backlog item IDs (e.g. `DS-21`) onto matching items.
 * - Posts a formatted CI failure alert in the project's chat channel ONLY when a
 *   standard tracked-branch `push` workflow run fails (ignoring PR checks, manual runs,
 *   cancelled runs, and random feature branches).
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
    private val publicOrigin: String = "",
    private val onResync: suspend (project: String?) -> ResyncReport = { ResyncReport() },
    private val onDataPush: suspend (paths: List<String>) -> ResyncReport = { ResyncReport() },
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val accessControl: AccessControl = AccessControl(),
    private val http: HttpClient? = null,
    private val eventsAppStore: GitHubEventsAppStore? = null,
    private val githubApiBase: String = "https://api.github.com",
    private val git: GitWorker = GitWorker.shared,
) {
    private val manifestMutex = Mutex()
    private val manifestStates = linkedMapOf<String, Long>()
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

    private suspend fun configuredSecrets(): List<String> =
        (effectiveEventsSecrets() + dataWebhookSecret).filter { it.isNotBlank() }.distinct()

    private suspend fun isEventsAppReady(): Boolean =
        eventsAppConfigured || (eventsAppStore?.current()?.isValid == true)

    fun install(routing: Routing) {
        routing.get("/api/github/status") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.OVERVIEW_READ)) {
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
                val out = buildJsonObject {
                    put("data_repo", dataRepo)
                    put("data_branch", dataBranch.ifBlank { "main" })
                    put("data_app_configured", dataAppConfigured)
                    put("data_webhook_configured", dataWebhookSecret.isNotBlank())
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
                    put("configured", configuredSecrets().isNotEmpty() || dataAppConfigured || eventsAppConfigured)
                    put("last_delivery_id", lastDeliveryId)
                    put("resync_count", resyncCount)
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }

        routing.post("/api/github/resync") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.ADMIN)) {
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

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun handleManifestStart(call: ApplicationCall) {
        val cookie = call.request.cookies["__session"]
        val principal = if (!cookie.isNullOrBlank()) verifier.verify(cookie) else null
        if (principal == null) {
            val back = "/?next=" + "/github/app-manifest/start".encodeURLQueryComponent()
            call.respondManifestHtml(
                HttpStatusCode.Unauthorized,
                "Sign in required",
                """<p class="mut">Sign in as a dittoSPACE owner to connect the GitHub Events App.</p><div class="actions"><a class="btn pri" href="${escapeHtml(back)}">Sign in to dittoSPACE</a></div>""",
            )
            return
        }
        if (!accessControl.can(principal.member.id, principal.member.role, Permission.ADMIN)) {
            call.respondManifestHtml(
                HttpStatusCode.Forbidden,
                "Owner only",
                """<p class="err">Only a workspace owner can connect the GitHub Events App.</p>""",
            )
            return
        }
        val origin = publicOrigin.trimEnd('/')
        if (http == null || eventsAppStore == null || origin.isBlank()) {
            call.respondManifestHtml(
                HttpStatusCode.ServiceUnavailable,
                "Not configured",
                """<p class="err">Self-service GitHub App setup requires DS_EVENTS_APP_SECRET and DS_PUBLIC_URL on the backend.</p>""",
            )
            return
        }
        val now = nowMillis()
        val state = Base64.UrlSafe.encode(secureRandomBytes(24)).trimEnd('=')
        manifestMutex.withLock {
            manifestStates.entries.removeAll { it.value <= now }
            while (manifestStates.size >= 32) {
                val oldest = manifestStates.keys.firstOrNull() ?: break
                manifestStates.remove(oldest)
            }
            manifestStates[state] = now + 10 * 60_000L
        }
        val manifestJson = CoreJson.encodeToString(
            buildJsonObject {
                put("name", "dittospace-events")
                put("url", origin)
                put("hook_attributes", buildJsonObject {
                    put("url", "$origin/github/webhook")
                    put("active", true)
                })
                put("redirect_url", "$origin/github/app-manifest/callback?state=${state.encodeURLQueryComponent()}")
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
            <p class="mut">Creates a private <b>dittospace-events</b> GitHub App on your account with read-only permissions and automatic webhooks for commits, branches, PRs, and default-branch CI alerts.</p>
            <form method="POST" action="https://github.com/settings/apps/new">
              <input type="hidden" name="manifest" value="${escapeHtml(manifestJson)}">
              <div class="actions">
                <button class="btn pri" type="submit">Continue to GitHub</button>
                <a class="btn txt" href="/settings">Cancel</a>
              </div>
            </form>
        """.trimIndent()
        call.respondManifestHtml(HttpStatusCode.OK, "Connect GitHub Events App", body)
    }

    private suspend fun handleManifestCallback(call: ApplicationCall) {
        val cookie = call.request.cookies["__session"]
        val principal = if (!cookie.isNullOrBlank()) verifier.verify(cookie) else null
        if (principal == null || !accessControl.can(principal.member.id, principal.member.role, Permission.ADMIN)) {
            call.respondManifestHtml(HttpStatusCode.Forbidden, "Owner only", """<p class="err">Workspace owner sign-in required.</p>""")
            return
        }
        val code = call.request.queryParameters["code"].orEmpty().trim()
        val state = call.request.queryParameters["state"].orEmpty().trim()
        val now = nowMillis()
        val stateOk = manifestMutex.withLock {
            val exp = manifestStates.remove(state)
            exp != null && now <= exp
        }
        val hc = http
        val evStore = eventsAppStore
        if (code.isBlank() || !stateOk || hc == null || evStore == null) {
            call.respondManifestHtml(HttpStatusCode.BadRequest, "Invalid or expired setup link", """<p class="err">Start again from Settings › GitHub.</p><div class="actions"><a class="btn pri" href="/settings">Back to Settings</a></div>""")
            return
        }
        val convResp = runCatching {
            hc.post("${githubApiBase.trimEnd('/')}/app-manifests/${code.encodeURLPathPart()}/conversions") {
                header(HttpHeaders.Accept, "application/vnd.github+json")
                header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
            }
        }.getOrNull()
        if (convResp == null || convResp.status.value !in 200..299) {
            call.respondManifestHtml(HttpStatusCode.BadGateway, "GitHub setup failed", """<p class="err">Could not exchange the GitHub App manifest code. Try again from Settings › GitHub.</p><div class="actions"><a class="btn pri" href="/settings">Back to Settings</a></div>""")
            return
        }
        val obj = runCatching { CoreJson.parseToJsonElement(convResp.bodyAsText()).jsonObject }.getOrNull()
        val appId = obj?.get("id")?.jsonPrimitive?.longOrNull ?: 0L
        val slug = obj?.get("slug")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val pem = obj?.get("pem")?.jsonPrimitive?.contentOrNull.orEmpty()
        val secret = obj?.get("webhook_secret")?.jsonPrimitive?.contentOrNull.orEmpty()
        if (appId <= 0L || pem.isBlank() || secret.isBlank()) {
            call.respondManifestHtml(HttpStatusCode.BadGateway, "Incomplete GitHub response", """<p class="err">GitHub returned incomplete App credentials.</p>""")
            return
        }
        val saved = runCatching {
            evStore.save(
                EventsAppCredentials(
                    appId = appId,
                    slug = slug,
                    webhookSecret = secret,
                    privateKeyPem = pem,
                ),
            )
        }
        if (saved.isFailure) {
            call.respondManifestHtml(HttpStatusCode.InternalServerError, "Save failed", """<p class="err">Could not save credentials to Secret Manager.</p>""")
            return
        }
        val installUrl = if (slug.isNotBlank() && SecurityValidators.safePathSegment(slug) != null) {
            "https://github.com/apps/${slug.encodeURLPathPart()}/installations/new"
        } else {
            "/settings"
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondRedirect(installUrl)
    }

    private suspend fun ApplicationCall.respondManifestHtml(status: HttpStatusCode, title: String, innerHtml: String) {
        response.header(HttpHeaders.CacheControl, "no-store")
        response.header(
            "Content-Security-Policy",
            "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'self' https://github.com",
        )
        val html = """
            <!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>dittoSPACE · ${escapeHtml(title)}</title>
            <style>
              body{margin:0;min-height:100vh;display:grid;place-items:center;background:#121318;color:#e4e2ea;font:15px/1.5 system-ui,-apple-system,sans-serif;padding:20px}
              .card{max-width:460px;width:100%;background:#1e1f26;border-radius:28px;padding:28px;box-sizing:border-box}
              .brand{font-size:16px;font-weight:500;margin-bottom:14px;color:#c7c5d0}.brand b{color:#c9bcff;font-weight:700}
              h1{margin:0 0 10px;font-size:21px;font-weight:600}.mut{color:#c7c5d0;margin:0 0 18px}.err{color:#ffb4ab;margin:0 0 18px}
              .actions{display:flex;gap:10px;align-items:center;flex-wrap:wrap}
              .btn{display:inline-flex;align-items:center;justify-content:center;height:40px;padding:0 20px;border-radius:20px;border:0;font:500 14px/1 system-ui,-apple-system,sans-serif;text-decoration:none;cursor:pointer}
              .btn.pri{background:#c9bcff;color:#2f2162}.btn.txt{background:transparent;color:#c9bcff}
            </style></head><body><main class="card"><div class="brand">ditto<b>SPACE</b></div><h1>${escapeHtml(title)}</h1>$innerHtml</main></body></html>
        """.trimIndent()
        respondText(html, ContentType.Text.Html, status)
    }

    private fun escapeHtml(raw: String): String = buildString(raw.length) {
        for (c in raw) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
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
        val sigMatchesData = dataWebhookSecret.isNotBlank() && verifyHmacSha256(dataWebhookSecret, payloadBytes, sig)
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
        if (isDataRepoEvent && dataWebhookSecret.isNotBlank() && !sigMatchesData) {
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
                        label = firstLine.ifBlank { shortSha },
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
        val refs = (extractItemIds("$prTitle\n$prBody") + extractItemIdsFromBranch(headRef)).distinct()
        for (itemId in refs) {
            val item = svc.findItemById(itemId) ?: continue
            svc.addLink(
                project = item.project,
                id = item.id,
                link = ItemLink(
                    type = "pr",
                    url = prUrl,
                    id = if (prNumber.isNotBlank()) "#$prNumber" else "",
                    label = prTitle.ifBlank { "PR #$prNumber" },
                    status = prStatus,
                ),
            )
        }
    }

    private suspend fun handleWorkflowRun(payload: JsonObject) {
        val chatSvc = chat ?: return
        val action = payload["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (action != "completed") return
        val run = payload["workflow_run"]?.jsonObject ?: return
        val conclusion = run["conclusion"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val triggerEvent = run["event"]?.jsonPrimitive?.contentOrNull.orEmpty()
        // ONLY yell on standard tracked-branch push CI failures — never PRs, manual runs, cancelled runs, or random feature branches.
        if (conclusion != "failure" || triggerEvent != "push") return

        val repoObj = payload["repository"]?.jsonObject
        val repoName = repoObj?.get("full_name")?.jsonPrimitive?.contentOrNull.orEmpty()
        val defaultBranch = repoObj?.get("default_branch")?.jsonPrimitive?.contentOrNull.orEmpty()
        val branch = run["head_branch"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (!isTrackedCiBranch(branch, defaultBranch)) return

        val workflowName = run["name"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "CI" }
        val runUrl = run["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val commitMsg = run["head_commit"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
            ?.lineSequence()?.firstOrNull()?.trim().orEmpty()

        val project = backlog?.listProjects()?.firstOrNull { p ->
            p.repos.any { it.equals(repoName, ignoreCase = true) }
        }
        val channelId = project?.id ?: repoName.substringAfterLast('/').lowercase()
        val safeRepo = SecurityValidators.safeHeaderValue(repoName).replace('`', '\'')
        val safeBranch = SecurityValidators.safeHeaderValue(branch).replace('`', '\'')
        val safeWorkflow = SecurityValidators.safeHeaderValue(workflowName).replace('*', ' ')
        val safeCommit = SecurityValidators.safeHeaderValue(commitMsg)
        val safeRunUrl = SecurityValidators.safeUrl(runUrl, allowRelative = false)
        val msg = buildString {
            append("CI build failed on `$safeRepo` (`$safeBranch`) — **$safeWorkflow**")
            if (safeCommit.isNotBlank()) append(": $safeCommit")
            if (safeRunUrl != null) append("\n[View workflow run]($safeRunUrl)")
        }
        runCatching { chatSvc.postMessage(channelId, "github", msg, listenerRole = "robot") }.getOrNull()
    }

    companion object {
        // Matches `#KEY-123` / `#KEY-SUB-123` (case-insensitive) or bare uppercase `KEY-123` / `KEY-SUB-123`.
        private val ITEM_ID_REGEX =
            Regex("""(?<![A-Za-z0-9])(?:#([A-Za-z][A-Za-z0-9]{1,11}(?:-[A-Za-z][A-Za-z0-9]{1,7})?-\d+)|([A-Z][A-Z0-9]{1,11}(?:-[A-Z][A-Z0-9]{1,7})?-\d+))(?![A-Za-z0-9])""")
        // Branch names are often lowercase (e.g. `feat/ds-31-auto-link` or `refs/heads/fix/code-perf-12`).
        private val BRANCH_ITEM_ID_REGEX =
            Regex("""(?<![A-Za-z0-9])#?([A-Za-z][A-Za-z0-9]{1,11}(?:-[A-Za-z][A-Za-z0-9]{1,7})?-\d+)(?![A-Za-z0-9])""")

        fun isTrackedCiBranch(branch: String, defaultBranch: String = ""): Boolean {
            val b = branch.trim()
            if (b.isEmpty()) return false
            val target = defaultBranch.trim().ifEmpty { "main" }
            return b.equals(target, ignoreCase = true)
        }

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
