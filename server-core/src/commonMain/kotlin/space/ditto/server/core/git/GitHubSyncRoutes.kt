package space.ditto.server.core.git

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.ItemLink
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.currentEpochMillis

/**
 * Core GitHub sync status, manual resync, and HMAC-SHA256 webhook receiver
 * (`GET /api/github/status`, `POST /api/github/resync`, `POST /webhooks/github`).
 *
 * Implements DS-21 Slack-style GitHub integration using the existing Events GitHub App:
 * - Auto-links PRs referencing backlog item IDs (e.g. `DS-21`) onto matching items.
 * - Posts a formatted CI failure alert in the project's chat channel ONLY when a
 *   standard branch `push` workflow run fails (ignoring PR checks, manual runs, etc.).
 */
class GitHubSyncRoutes(
    private val verifier: SessionVerifier,
    private val webhookSecret: String = "",
    private val backlog: BacklogService? = null,
    private val chat: ChatService? = null,
    private val onResync: suspend () -> Unit = {},
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private var lastEventAt: String = ""
    private var lastDeliveryId: String = ""
    private var resyncCount: Int = 0

    fun install(routing: Routing) {
        routing.get("/api/github/status") {
            call.requireMember(verifier) {
                val out = buildJsonObject {
                    put("configured", webhookSecret.isNotBlank())
                    put("last_event_at", lastEventAt)
                    put("last_delivery_id", lastDeliveryId)
                    put("resync_count", resyncCount)
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }

        routing.post("/api/github/resync") {
            call.requireMember(verifier) {
                onResync()
                resyncCount++
                val out = buildJsonObject {
                    put("ok", true)
                    put("resync_count", resyncCount)
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }

        routing.post("/webhooks/github") {
            val body = runCatching { call.receiveText() }.getOrNull().orEmpty()
            if (webhookSecret.isNotBlank()) {
                val sig = call.request.headers["X-Hub-Signature-256"].orEmpty()
                if (!verifyHmacSha256(webhookSecret, body.encodeToByteArray(), sig)) {
                    call.respondJson(HttpStatusCode.Unauthorized, """{"error":"bad_signature"}""")
                    return@post
                }
            }
            lastEventAt = nowMillis().toString()
            lastDeliveryId = call.request.headers["X-GitHub-Delivery"].orEmpty()
            val eventType = call.request.headers["X-GitHub-Event"].orEmpty()
            val payload = runCatching { CoreJson.parseToJsonElement(body).jsonObject }.getOrNull()
            if (payload != null) {
                when (eventType) {
                    "push" -> handlePush(payload)
                    "pull_request" -> handlePullRequest(payload)
                    "workflow_run" -> handleWorkflowRun(payload)
                }
            }
            call.respondJson(HttpStatusCode.OK, """{"ok":true}""")
        }
    }

    private suspend fun handlePush(payload: JsonObject) {
        val svc = backlog ?: return
        val ref = payload["ref"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val branchRefs = extractItemIdsFromBranch(ref)
        val commitsList = (payload["commits"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.takeIf { it.isNotEmpty() }
            ?: listOfNotNull(payload["head_commit"] as? JsonObject)

        for (commit in commitsList) {
            val url = commit["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (url.isBlank()) continue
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
        val prUrl = pr["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val prTitle = pr["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val prBody = pr["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val prNumber = pr["number"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val headRef = pr["head"]?.jsonObject?.get("ref")?.jsonPrimitive?.contentOrNull.orEmpty()
        if (prUrl.isBlank()) return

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
        val action = payload["action"]?.jsonPrimitive?.content.orEmpty()
        if (action != "completed") return
        val run = payload["workflow_run"]?.jsonObject ?: return
        val conclusion = run["conclusion"]?.jsonPrimitive?.content.orEmpty()
        val triggerEvent = run["event"]?.jsonPrimitive?.content.orEmpty()
        // ONLY yell on standard branch push CI failures — never PRs, manual runs, or cancelled runs.
        if (conclusion != "failure" || triggerEvent != "push") return

        val repoName = payload["repository"]?.jsonObject?.get("full_name")?.jsonPrimitive?.content.orEmpty()
        val workflowName = run["name"]?.jsonPrimitive?.content.orEmpty().ifBlank { "CI" }
        val branch = run["head_branch"]?.jsonPrimitive?.content.orEmpty()
        val runUrl = run["html_url"]?.jsonPrimitive?.content.orEmpty()
        val commitMsg = run["head_commit"]?.jsonObject?.get("message")?.jsonPrimitive?.content
            ?.lineSequence()?.firstOrNull().orEmpty()

        val project = backlog?.listProjects()?.firstOrNull { p ->
            p.repos.any { it.equals(repoName, ignoreCase = true) }
        }
        val channelId = project?.id ?: repoName.substringAfterLast('/').lowercase()
        val msg = buildString {
            append("CI build failed on `$repoName` (`$branch`) — **$workflowName**")
            if (commitMsg.isNotBlank()) append(": $commitMsg")
            if (runUrl.isNotBlank()) append("\n$runUrl")
        }
        runCatching { chatSvc.postMessage(channelId, "github", msg) }
    }

    companion object {
        // Matches `#KEY-123` (case-insensitive) or bare uppercase `KEY-123`.
        private val ITEM_ID_REGEX =
            Regex("""(?<![A-Za-z0-9])(?:#([A-Za-z][A-Za-z0-9]{1,5}-\d+)|([A-Z][A-Z0-9]{1,5}-\d+))(?![A-Za-z0-9])""")
        // Branch names are often lowercase (e.g. `feat/ds-31-auto-link` or `refs/heads/fix/bla-123`).
        private val BRANCH_ITEM_ID_REGEX =
            Regex("""(?<![A-Za-z0-9])#?([A-Za-z][A-Za-z0-9]{1,5}-\d+)(?![A-Za-z0-9])""")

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
            if (expected.length != actual.length) return false
            var diff = 0
            for (i in expected.indices) diff = diff or (expected[i].code xor actual[i].code)
            return diff == 0
        }
    }
}
