package space.ditto.server.core

import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.core.ProjectDto
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.gcp.FirestoreClient

/**
 * Optional plugin hook for contributing extra sections to `GET /api/overview`
 * without leaking AI concepts into `:server-core`.
 */
fun interface OverviewContributor {
    suspend fun contribute(): Map<String, JsonElement>
}

class OverviewRoutes(
    private val verifier: SessionVerifier,
    private val backlog: BacklogService,
    private val contributors: MutableList<OverviewContributor> = mutableListOf(),
    private val accessControl: AccessControl = AccessControl(),
    private val firestore: FirestoreClient? = null,
    private val budgetEnv: () -> String? = { getEnv("DS_BUDGET") },
) {
    fun addContributor(c: OverviewContributor) {
        contributors += c
    }

    fun install(routing: Routing) {
        routing.get("/api/overview") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.OVERVIEW_READ)) {
                    return@requireMember
                }
                val (openTotal, byProject, byState) = computeItemCounts(p)
                val extra = linkedMapOf<String, JsonElement>()
                for (c in contributors) {
                    extra.putAll(c.contribute())
                }
                val guardObj = if ("guard" !in extra) buildGuardJson() else null
                val byProjectObj = buildJsonObject { byProject.forEach { (k, v) -> put(k, v) } }
                val byStateObj = buildJsonObject { byState.forEach { (k, v) -> put(k, v) } }
                val payload = buildJsonObject {
                    put("open_total", openTotal)
                    put("by_project", byProjectObj)
                    put("by_state", byStateObj)
                    put("items", buildJsonObject {
                        put("open", openTotal)
                        put("by_project", byProjectObj)
                        put("by_state", byStateObj)
                    })
                    put("recent", buildJsonArray {})
                    if (guardObj != null) put("guard", guardObj)
                    extra.forEach { (k, v) -> put(k, v) }
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(payload))
            }
        }
    }

    private suspend fun canViewProject(
        p: MemberPrincipal,
        projectId: String,
        projectsById: Map<String, ProjectDto>,
    ): Boolean {
        val norm = projectId.trim().lowercase()
        val proj = projectsById[norm]
        val resolvedId = proj?.id ?: norm
        val isPriv = accessControl.isProjectPrivate(resolvedId, proj?.private ?: false)
        return accessControl.canViewProject(p.member.id, p.member.role, resolvedId, isPriv)
    }

    private suspend fun buildGuardJson(): JsonObject? {
        val envSpec = parseBudgetSpec(budgetEnv())
        var budget = envSpec?.first
        var currency = envSpec?.second.orEmpty()
        var softStop: Double? = null
        var spent: Double? = null
        var spentAt: String? = null

        val fs = firestore
        if (fs != null) {
            for (path in GUARD_DOC_PATHS) {
                val doc = runCatching { fs.getDocument(path) }.getOrNull() ?: continue
                if (doc.fields.isEmpty()) continue
                val docBudget = doc.fields["budget"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                val docCurrency = doc.fields["currency"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                val docSoftStop = doc.fields["soft_stop"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                val docSpent = doc.fields["spent"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                val docSpentAt = doc.fields["spent_at"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                if (docBudget != null || docSpent != null || docSpentAt != null || docSoftStop != null) {
                    if (budget == null && docBudget != null && docBudget > 0.0) budget = docBudget
                    if (currency.isBlank() && docCurrency != null) currency = docCurrency
                    if (docSoftStop != null && docSoftStop > 0.0) softStop = docSoftStop
                    if (docSpent != null) spent = docSpent
                    if (docSpentAt != null) spentAt = normalizeTimestamp(docSpentAt)
                    break
                }
            }
        }

        val finalBudget = budget?.takeIf { it > 0.0 } ?: return null
        val finalSoftStop = softStop ?: (finalBudget * 0.8)
        return buildJsonObject {
            put("currency", currency)
            put("budget", finalBudget)
            put("soft_stop", finalSoftStop)
            if (spent != null) put("spent", spent)
            if (!spentAt.isNullOrBlank()) put("spent_at", spentAt)
        }
    }

    private suspend fun computeItemCounts(p: MemberPrincipal): Triple<Int, Map<String, Int>, Map<String, Int>> {
        val projectsById = runCatching { backlog.listProjects() }.getOrDefault(emptyList())
            .associateBy { it.id.lowercase() }
        val fs = firestore
        if (fs != null) {
            val boardDocs = runCatching { fs.listDocuments("boards") }.getOrDefault(emptyList())
            if (boardDocs.isNotEmpty()) {
                var openTotal = 0
                val byProject = linkedMapOf<String, Int>()
                val byState = linkedMapOf<String, Int>()
                for (doc in boardDocs) {
                    val projId = doc.id
                    if (!canViewProject(p, projId, projectsById)) continue
                    val countsObj = runCatching { doc.fields["counts"]?.jsonObject }.getOrNull()
                    if (countsObj != null && countsObj.isNotEmpty()) {
                        for ((state, countEl) in countsObj) {
                            if (state == "done" || state == "wontfix") continue
                            val n = countEl.jsonPrimitive.content.toIntOrNull() ?: 0
                            if (n <= 0) continue
                            openTotal += n
                            byProject[projId] = (byProject[projId] ?: 0) + n
                            byState[state] = (byState[state] ?: 0) + n
                        }
                        continue
                    }
                    val arr = runCatching { (doc.fields["rows"] ?: doc.fields["items"])?.jsonArray }.getOrNull() ?: continue
                    for (el in arr) {
                        val state = el.jsonObject["state"]?.jsonPrimitive?.content.orEmpty()
                        if (state == "done" || state == "wontfix") continue
                        openTotal++
                        byProject[projId] = (byProject[projId] ?: 0) + 1
                        if (state.isNotBlank()) {
                            byState[state] = (byState[state] ?: 0) + 1
                        }
                    }
                }
                return Triple(openTotal, byProject, byState)
            }
        }
        val items = backlog.listItems(limit = 200)
        val open = items.filter {
            it.state != "done" && it.state != "wontfix" && canViewProject(p, it.project, projectsById)
        }
        return Triple(
            open.size,
            open.groupingBy { it.project }.eachCount(),
            open.groupingBy { it.state }.eachCount(),
        )
    }

    companion object {
        private val GUARD_DOC_PATHS = listOf("meta/guard", "billing/guard", "guard/current")
        private val BUDGET_RE = Regex("^([A-Za-z$€£¥]+)?\\s*(\\d+(?:\\.\\d+)?)\\s*([A-Za-z$€£¥]+)?$")

        fun parseBudgetSpec(raw: String?): Pair<Double, String>? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val m = BUDGET_RE.matchEntire(trimmed) ?: return null
            val amount = m.groupValues[2].toDoubleOrNull()?.takeIf { it > 0.0 } ?: return null
            val rawCur = m.groupValues[3].ifBlank { m.groupValues[1] }.trim()
            val currency = if (rawCur.all { it.isLetter() }) rawCur.uppercase() else rawCur
            return amount to currency
        }
    }
}
