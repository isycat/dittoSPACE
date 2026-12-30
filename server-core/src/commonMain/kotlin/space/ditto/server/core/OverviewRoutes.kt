package space.ditto.server.core

import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.gcp.FirestoreClient

/**
 * Optional plugin hook for contributing extra sections to `GET /api/overview`
 * without leaking AI concepts into `:server-core`.
 */
fun interface OverviewContributor {
    suspend fun contribute(): Map<String, JsonElement>
}

data class OverviewSnapshot(
    val openTotal: Int,
    val byProject: Map<String, Int>,
    val byState: Map<String, Int>,
    val byProjectState: Map<String, Map<String, Int>>,
    val projectPriorityItems: Map<String, List<ItemRecord>>,
    val highPriorityFeed: List<ItemRecord>,
    val comingUp: List<Pair<ItemRecord, Int>>,
    val completed14d: List<Pair<ItemRecord, String>>,
    val completed14dTotal: Int,
    val todayEpochDays: Long,
    /** Reports from outside that this member can approve or dismiss, oldest first. */
    val waitingApproval: List<ItemRecord> = emptyList(),
)

class OverviewRoutes(
    private val verifier: SessionVerifier,
    private val backlog: BacklogService,
    private val accessControl: AccessControl = AccessControl(),
    private val firestore: FirestoreClient? = null,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val buttons: WorkspaceButtonsService = WorkspaceButtonsService(accessControl = accessControl),
) {
    private val contributors = SharedList<OverviewContributor>()

    fun addContributor(c: OverviewContributor) {
        contributors += c
    }

    fun install(routing: Routing) {
        buttons.install(routing, verifier)
        routing.get("/api/overview") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.OVERVIEW_READ)) {
                    return@requireMember
                }
                val snap = computeOverviewSnapshot(p)
                val extra = linkedMapOf<String, JsonElement>()
                // These count robots and their messages.
                if (accessControl.can(p.member.id, p.member.role, Permission.ROBOTS_READ)) {
                    for (c in contributors) extra.putAll(c.contribute())
                }
                val workspaceButtons = buttons.forOverview(p.member.id, p.member.role)
                val byProjectObj = buildJsonObject { snap.byProject.forEach { (k, v) -> put(k, v) } }
                val byStateObj = buildJsonObject { snap.byState.forEach { (k, v) -> put(k, v) } }
                val byProjectStateObj = buildJsonObject {
                    snap.byProjectState.forEach { (projId, stateMap) ->
                        put(projId, buildJsonObject {
                            stateMap.forEach { (st, n) -> put(st, n) }
                        })
                    }
                }
                val projectPriorityObj = buildJsonObject {
                    snap.projectPriorityItems.forEach { (projId, items) ->
                        put(projId, buildJsonArray {
                            items.forEach { add(encodeOverviewItem(it, snap.todayEpochDays)) }
                        })
                    }
                }
                val highPriorityArr = buildJsonArray {
                    snap.highPriorityFeed.forEach { add(encodeOverviewItem(it, snap.todayEpochDays)) }
                }
                val comingUpArr = buildJsonArray {
                    snap.comingUp.forEach { (item, daysUntil) ->
                        add(encodeOverviewItem(item, snap.todayEpochDays, daysUntilOverride = daysUntil))
                    }
                }
                val completedArr = buildJsonArray {
                    snap.completed14d.forEach { (item, completedAt) ->
                        add(encodeOverviewItem(item, snap.todayEpochDays, completedAtOverride = completedAt))
                    }
                }
                val payload = buildJsonObject {
                    put("open_total", snap.openTotal)
                    put("by_project", byProjectObj)
                    put("by_state", byStateObj)
                    put("by_project_state", byProjectStateObj)
                    put("project_priority_items", projectPriorityObj)
                    put("high_priority_feed", highPriorityArr)
                    put("coming_up", comingUpArr)
                    put("completed_14d", completedArr)
                    put("completed_14d_total", snap.completed14dTotal)
                    put("waiting_approval", buildJsonArray {
                        snap.waitingApproval.take(WAITING_APPROVAL_LIMIT).forEach { add(encodeOverviewItem(it, snap.todayEpochDays)) }
                    })
                    put("waiting_approval_total", snap.waitingApproval.size)
                    workspaceButtons?.let { put("workspace_buttons", it) }
                    put("today", formatEpochMillisDate(nowMillis()))
                    put("items", buildJsonObject {
                        put("open", snap.openTotal)
                        put("by_project", byProjectObj)
                        put("by_state", byStateObj)
                        put("by_project_state", byProjectStateObj)
                    })
                    extra.forEach { (k, v) -> put(k, v) }
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(payload))
            }
        }
    }

    private fun encodeOverviewItem(
        item: ItemRecord,
        todayEpochDays: Long,
        daysUntilOverride: Int? = null,
        completedAtOverride: String? = null,
    ): JsonObject = buildJsonObject {
        put("id", item.id)
        put("project", item.project)
        put("title", item.title)
        put("kind", item.kind)
        if (item.linkedProject.isNotBlank()) put("linked_project", item.linkedProject)
        put("state", item.state)
        put("approved", item.approved)
        put("priority", item.priority.uppercase())
        if (item.deadline.isNotBlank()) {
            put("deadline", item.deadline)
            val daysUntil = daysUntilOverride ?: parseIsoDateDays(item.deadline)?.let { (it - todayEpochDays).toInt() }
            if (daysUntil != null) put("days_until", daysUntil)
        }
        if (item.rank.isNotBlank()) put("rank", item.rank)
        put("assignees", JsonArray(item.assignees.map(::JsonPrimitive)))
        if (item.createdBy.isNotBlank()) put("created_by", item.createdBy)
        put("updated_at", item.updatedAt)
        val completedAt = completedAtOverride ?: item.completedAt
        if (completedAt.isNotBlank()) put("completed_at", completedAt)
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

    private suspend fun computeOverviewSnapshot(p: MemberPrincipal): OverviewSnapshot {
        val nowMs = nowMillis()
        val todayDays = floorDivDays(nowMs)
        val projectsById = runCatching { backlog.listProjects() }.getOrDefault(emptyList())
            .associateBy { it.id.lowercase() }

        // Gather full item records (hydrated from Firestore boards + done query, or store in tests).
        val allVisibleItems = mutableListOf<ItemRecord>()
        val rawItems = runCatching { backlog.seenBy(p.member.id, p.member.role).listItems(limit = 2000) }.getOrDefault(emptyList())
        for (item in rawItems) {
            if (canViewProject(p, item.project, projectsById)) {
                allVisibleItems += item
            }
        }

        // If boards exist in Firestore and rawItems was empty (e.g. standalone OverviewRoutes test with firestore mock only),
        // fall back to reading board documents directly.
        val fs = firestore
        if (allVisibleItems.isEmpty() && fs != null) {
            val boardDocs = runCatching { fs.listDocuments("boards") }.getOrDefault(emptyList())
            var openTotal = 0
            val byProject = linkedMapOf<String, Int>()
            val byState = linkedMapOf<String, Int>()
            val byProjectState = linkedMapOf<String, MutableMap<String, Int>>()
            val fallbackOpen = mutableListOf<ItemRecord>()
            for (doc in boardDocs) {
                val projId = doc.id
                if (!canViewProject(p, projId, projectsById)) continue
                val projStates = byProjectState.getOrPut(projId) { linkedMapOf() }
                val seesUnapproved = accessControl.can(p.member.id, p.member.role, Permission.ITEMS_READ_UNAPPROVED, project = projId)
                val arr = runCatching { (doc.fields["rows"] ?: doc.fields["items"])?.jsonArray }.getOrNull()
                if (arr != null && arr.isNotEmpty()) {
                    for (el in arr) {
                        val obj = el.jsonObject
                        val stored = obj["state"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val state = ItemRecord.readState(stored)
                        if (isClosedState(state)) continue
                        val approved = ItemRecord.readApproved(
                            stored = obj["approved"]?.jsonPrimitive?.contentOrNull,
                            createdBy = obj["reporter"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            state = stored,
                            tags = (obj["tags"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                        )
                        if (!approved && !seesUnapproved) continue
                        openTotal++
                        byProject[projId] = (byProject[projId] ?: 0) + 1
                        if (state.isNotBlank()) {
                            byState[state] = (byState[state] ?: 0) + 1
                            projStates[state] = (projStates[state] ?: 0) + 1
                        }
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (id.isNotBlank()) {
                            val rowKind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: "task"
                            val rowTitle = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty().let { t ->
                                if (t.isBlank() && !rowKind.equals("project", ignoreCase = true)) id else t
                            }
                            fallbackOpen += ItemRecord(
                                id = id,
                                project = projId,
                                title = rowTitle,
                                kind = rowKind,
                                state = state.ifBlank { "backlog" },
                                approved = approved,
                                priority = (obj["priority"]?.jsonPrimitive?.contentOrNull
                                    ?: obj["enum_tags"]?.jsonObject?.get("priority")?.jsonPrimitive?.contentOrNull
                                    ?: "P2"),
                                deadline = obj["deadline"]?.jsonPrimitive?.contentOrNull
                                    ?: obj["due"]?.jsonPrimitive?.contentOrNull ?: "",
                                rank = obj["rank"]?.jsonPrimitive?.contentOrNull ?: "",
                                updatedAt = normalizeTimestamp(obj["updated"]?.jsonPrimitive?.contentOrNull
                                    ?: obj["updated_at"]?.jsonPrimitive?.contentOrNull ?: ""),
                                linkedProject = obj["linked_project"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            )
                        }
                    }
                    continue
                }
                val countsObj = runCatching { doc.fields["counts"]?.jsonObject }.getOrNull() ?: continue
                for ((stored, countEl) in countsObj) {
                    val state = ItemRecord.readState(stored)
                    if (isClosedState(state)) continue
                    val n = countEl.jsonPrimitive.content.toIntOrNull() ?: 0
                    if (n <= 0) continue
                    openTotal += n
                    byProject[projId] = (byProject[projId] ?: 0) + n
                    byState[state] = (byState[state] ?: 0) + n
                    projStates[state] = (projStates[state] ?: 0) + n
                }
            }
            return buildSnapshotFromItems(
                openItems = fallbackOpen,
                doneItems = emptyList(),
                openTotalOverride = openTotal,
                byProjectOverride = byProject,
                byStateOverride = byState,
                byProjectStateOverride = byProjectState,
                nowMs = nowMs,
                todayDays = todayDays,
            )
        }

        val openItems = allVisibleItems.filterNot { isClosedState(it.state) }
        val doneItems = allVisibleItems.filter { it.state.equals("done", ignoreCase = true) }
        return buildSnapshotFromItems(
            openItems = openItems,
            doneItems = doneItems,
            nowMs = nowMs,
            todayDays = todayDays,
        ).copy(
            waitingApproval = openItems
                .filter { !it.approved }
                .filter { accessControl.can(p.member.id, p.member.role, Permission.ITEMS_APPROVE, project = it.project) }
                .sortedBy { it.createdAt },
        )
    }

    companion object {
        private const val FOURTEEN_DAYS_MS = 14L * 86_400_000L
        const val PROJECT_PRIORITY_LIMIT = 5
        const val GLOBAL_PRIORITY_FEED_LIMIT = 10
        const val WAITING_APPROVAL_LIMIT = 20

        fun isClosedState(state: String): Boolean {
            val s = state.trim().lowercase()
            return s == "done" || s == "wontfix" || s == "dropped"
        }

        private fun floorDivDays(epochMillis: Long): Long {
            val secs = if (epochMillis >= 0L) epochMillis / 1000L else (epochMillis - 999L) / 1000L
            return if (secs >= 0L) secs / 86_400L else (secs - 86_399L) / 86_400L
        }

        fun priorityRank(priority: String): Int {
            val clean = priority.trim().uppercase().removePrefix("P")
            return clean.toIntOrNull()?.coerceIn(0, 4) ?: 2
        }

        /**
         * Core high-priority comparator matching the specification:
         * 1. A deadline today or tomorrow (or already overdue) comes BEFORE any priority.
         * 2. Priority (`P0` before `P1` before `P2` ...).
         * 3. Task order ([ItemRecord.orderKey]).
         */
        fun highPriorityComparator(todayDays: Long): Comparator<ItemRecord> = Comparator { a, b ->
            val da = urgentDeadlineBucket(a.deadline, todayDays)
            val db = urgentDeadlineBucket(b.deadline, todayDays)
            if (da != db) return@Comparator da.compareTo(db)
            // Within the urgent-deadline tier (overdue/today/tomorrow), sort soonest deadline first.
            if (da < 2) {
                val daysA = parseIsoDateDays(a.deadline) ?: Long.MAX_VALUE
                val daysB = parseIsoDateDays(b.deadline) ?: Long.MAX_VALUE
                if (daysA != daysB) return@Comparator daysA.compareTo(daysB)
            }
            val pa = priorityRank(a.priority)
            val pb = priorityRank(b.priority)
            if (pa != pb) return@Comparator pa.compareTo(pb)
            val byOrder = a.orderKey.compareTo(b.orderKey)
            if (byOrder != 0) return@Comparator byOrder
            a.id.compareTo(b.id, ignoreCase = true)
        }

        /** 0 = overdue or due today, 1 = due tomorrow, 2 = later or no deadline. */
        fun urgentDeadlineBucket(deadline: String, todayDays: Long): Int {
            if (deadline.isBlank()) return 2
            val d = parseIsoDateDays(deadline) ?: return 2
            val diff = d - todayDays
            return when {
                diff <= 0L -> 0
                diff == 1L -> 1
                else -> 2
            }
        }

        /**
         * Selects up to [limit] global high-priority items using:
         * "One per project, then fill up to X", with every ordering step governed by
         * [highPriorityComparator] (deadline today/tomorrow first -> priority -> task order).
         */
        fun selectOnePerProjectThenFill(
            openItems: List<ItemRecord>,
            todayDays: Long,
            limit: Int = GLOBAL_PRIORITY_FEED_LIMIT,
        ): List<ItemRecord> {
            if (openItems.isEmpty() || limit <= 0) return emptyList()
            val cmp = highPriorityComparator(todayDays)
            val byProjectSorted = openItems
                .groupBy { it.project.lowercase() }
                .mapValues { (_, list) -> list.sortedWith(cmp) }

            val firstPass = byProjectSorted.values
                .mapNotNull { it.firstOrNull() }
                .sortedWith(cmp)
                .take(limit)

            if (firstPass.size >= limit) return firstPass

            val pickedKeys = firstPass.map { it.project.lowercase() to it.id.uppercase() }.toSet()
            val remainder = openItems
                .filterNot { (it.project.lowercase() to it.id.uppercase()) in pickedKeys }
                .sortedWith(cmp)
                .take(limit - firstPass.size)

            return firstPass + remainder
        }

        fun resolveCompletedTimestamp(item: ItemRecord): String {
            if (item.completedAt.isNotBlank()) return item.completedAt
            // Check phase_history for latest transition into done.
            val fromHistory = item.phaseHistory.asReversed().firstNotNullOfOrNull { line ->
                val parts = line.split('|')
                if (parts.size >= 3 && parts[2].equals("done", ignoreCase = true)) parts[0].trim().takeIf { it.isNotEmpty() } else null
            }
            if (!fromHistory.isNullOrBlank()) return fromHistory
            // Check ## Log lines for `state ... → done`.
            val fromLog = PhaseTimeRoutes.extractTransitionsFromItem(item)
                .lastOrNull { it.toState.equals("done", ignoreCase = true) }
                ?.atIso
            if (!fromLog.isNullOrBlank()) return fromLog
            return item.updatedAt
        }

        fun buildSnapshotFromItems(
            openItems: List<ItemRecord>,
            doneItems: List<ItemRecord>,
            nowMs: Long,
            todayDays: Long,
            openTotalOverride: Int? = null,
            byProjectOverride: Map<String, Int>? = null,
            byStateOverride: Map<String, Int>? = null,
            byProjectStateOverride: Map<String, Map<String, Int>>? = null,
        ): OverviewSnapshot {
            val byProject = byProjectOverride ?: openItems.groupingBy { it.project }.eachCount()
            val byState = byStateOverride ?: openItems.groupingBy { it.state }.eachCount()
            val byProjectState: Map<String, Map<String, Int>> = byProjectStateOverride ?: run {
                val map = linkedMapOf<String, MutableMap<String, Int>>()
                for (item in openItems) {
                    val pm = map.getOrPut(item.project) { linkedMapOf() }
                    pm[item.state] = (pm[item.state] ?: 0) + 1
                }
                map
            }
            val cmp = highPriorityComparator(todayDays)
            val projectPriorityItems = openItems
                .groupBy { it.project }
                .mapValues { (_, list) -> list.sortedWith(cmp).take(PROJECT_PRIORITY_LIMIT) }
            val highPriorityFeed = selectOnePerProjectThenFill(openItems, todayDays, GLOBAL_PRIORITY_FEED_LIMIT)

            val comingUp = openItems
                .mapNotNull { item ->
                    val d = parseIsoDateDays(item.deadline) ?: return@mapNotNull null
                    item to (d - todayDays).toInt()
                }
                .sortedWith(
                    compareBy<Pair<ItemRecord, Int>> { it.second }
                        .thenComparator { a, b -> cmp.compare(a.first, b.first) },
                )
                .take(40)

            val cutoffMs = nowMs - FOURTEEN_DAYS_MS
            val recentDone = doneItems
                .mapNotNull { item ->
                    val ts = resolveCompletedTimestamp(item)
                    val ms = parseIsoTimestampMillis(ts) ?: return@mapNotNull null
                    if (ms >= cutoffMs) Triple(item, ts, ms) else null
                }
                .sortedByDescending { it.third }

            return OverviewSnapshot(
                openTotal = openTotalOverride ?: openItems.size,
                byProject = byProject,
                byState = byState,
                byProjectState = byProjectState,
                projectPriorityItems = projectPriorityItems,
                highPriorityFeed = highPriorityFeed,
                comingUp = comingUp,
                completed14d = recentDone.take(50).map { it.first to it.second },
                completed14dTotal = recentDone.size,
                todayEpochDays = todayDays,
            )
        }
    }
}
