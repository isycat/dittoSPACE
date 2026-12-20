package space.ditto.server.core.backlog

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.currentEpochMillis

@Serializable
data class RoadmapEntry(
    val slug: String,
    val project: String,
    val title: String,
    val section: String = "Planned",
    val state: String = "planned", // planned | active | done | dropped
    val rank: Int = 0,
    val target: String = "",
    val parent: String = "",
    @SerialName("body_md") val bodyMd: String = "",
    val sha: String = "r1",
    @SerialName("created") val created: String = "",
    @SerialName("updated") val updated: String = "",
    @SerialName("done_at") val doneAt: String = "",
    val log: List<String> = emptyList(),
)

@Serializable
private data class CreateRoadmapReq(
    val slug: String = "",
    val title: String = "",
    val section: String = "Planned",
    val target: String = "",
    val parent: String = "",
    @SerialName("body_md") val bodyMd: String = "",
)

@Serializable
private data class PatchRoadmapReq(
    @SerialName("base_sha") val baseSha: String? = null,
    val title: String? = null,
    val section: String? = null,
    val state: String? = null,
    val target: String? = null,
    val rank: Int? = null,
    @SerialName("body_md") val bodyMd: String? = null,
    val note: String? = null,
)

class RoadmapService(
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private val entries = linkedMapOf<Pair<String, String>, RoadmapEntry>()
    private val allowedStates = setOf("planned", "active", "done", "dropped")

    fun list(project: String, stateFilter: String? = null): List<RoadmapEntry> =
        entries.values
            .filter { it.project == project }
            .filter {
                when (stateFilter?.lowercase()) {
                    null, "" -> it.state != "done" && it.state != "dropped"
                    "all" -> true
                    else -> it.state.equals(stateFilter, ignoreCase = true)
                }
            }
            .sortedWith(compareBy<RoadmapEntry> { it.rank }.thenBy { it.slug })

    fun get(project: String, slug: String): RoadmapEntry =
        entries[project to slug] ?: throw BacklogException("not_found", "roadmap entry $project/$slug not found")

    fun create(
        project: String,
        slug: String,
        title: String,
        section: String,
        target: String,
        parent: String,
        bodyMd: String,
        actorId: String,
    ): RoadmapEntry {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) throw BacklogException("invalid", "title is required")
        val derivedSlug = slug.trim().ifEmpty { cleanTitle }
            .lowercase()
            .replace(Regex("[^a-z0-9_-]"), "-")
            .replace(Regex("-+"), "-")
            .trim('-')
        if (derivedSlug.isEmpty()) throw BacklogException("invalid", "invalid slug")
        if ((project to derivedSlug) in entries) throw BacklogException("invalid", "entry $derivedSlug already exists")
        val now = nowMillis().toString()
        val entry = RoadmapEntry(
            slug = derivedSlug,
            project = project,
            title = cleanTitle,
            section = section.ifBlank { "Planned" },
            state = "planned",
            rank = entries.values.count { it.project == project } + 1,
            target = target.trim(),
            parent = parent.trim(),
            bodyMd = bodyMd,
            sha = "rm-$now-1",
            created = now,
            updated = now,
            log = listOf("$now $actorId created"),
        )
        entries[project to derivedSlug] = entry
        return entry
    }

    fun update(
        project: String,
        slug: String,
        actorId: String,
        baseSha: String?,
        title: String?,
        section: String?,
        state: String?,
        target: String?,
        rank: Int?,
        bodyMd: String?,
        note: String?,
    ): RoadmapEntry {
        val cur = get(project, slug)
        if (!baseSha.isNullOrBlank() && baseSha != cur.sha) {
            throw BacklogException("stale", "roadmap entry changed since $baseSha")
        }
        if (state != null && state !in allowedStates) {
            throw BacklogException("bad_enum", "invalid roadmap state: $state")
        }
        val now = nowMillis().toString()
        val nextState = state ?: cur.state
        val nextDoneAt = if (nextState == "done" && cur.doneAt.isBlank()) now else cur.doneAt
        val logEntry = "$now $actorId updated" + (note?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
        val next = cur.copy(
            title = title?.trim()?.ifEmpty { cur.title } ?: cur.title,
            section = section?.trim()?.ifEmpty { cur.section } ?: cur.section,
            state = nextState,
            target = target?.trim() ?: cur.target,
            rank = rank ?: cur.rank,
            bodyMd = bodyMd ?: cur.bodyMd,
            doneAt = nextDoneAt,
            sha = "rm-$now-${cur.log.size + 1}",
            updated = now,
            log = (cur.log + logEntry).takeLast(50),
        )
        entries[project to slug] = next
        return next
    }
}

class RoadmapRoutes(
    private val verifier: SessionVerifier,
    private val service: RoadmapService,
) {
    fun install(routing: Routing) {
        routing.get("/api/roadmap/{project}") {
            call.requireMember(verifier) {
                runRoadmap(call) {
                    val project = call.parameters["project"].orEmpty()
                    val state = call.request.queryParameters["state"]
                    val list = service.list(project, state)
                    val sections = list.map { it.section }.distinct()
                    val json = """{"project":${CoreJson.encodeToString(project)},"sections":${CoreJson.encodeToString(sections)},"entries":${CoreJson.encodeToString(list)}}"""
                    call.respondJson(HttpStatusCode.OK, json)
                }
            }
        }

        routing.post("/api/roadmap/{project}") {
            call.requireMember(verifier) { p ->
                runRoadmap(call) {
                    val project = call.parameters["project"].orEmpty()
                    val req = decode<CreateRoadmapReq>(call)
                    val created = service.create(
                        project = project,
                        slug = req.slug,
                        title = req.title,
                        section = req.section,
                        target = req.target,
                        parent = req.parent,
                        bodyMd = req.bodyMd,
                        actorId = p.member.id,
                    )
                    call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(created))
                }
            }
        }

        routing.get("/api/roadmap/{project}/{slug}") {
            call.requireMember(verifier) {
                runRoadmap(call) {
                    val entry = service.get(call.parameters["project"].orEmpty(), call.parameters["slug"].orEmpty())
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(entry))
                }
            }
        }

        routing.patch("/api/roadmap/{project}/{slug}") {
            call.requireMember(verifier) { p ->
                runRoadmap(call) {
                    val req = decode<PatchRoadmapReq>(call)
                    val updated = service.update(
                        project = call.parameters["project"].orEmpty(),
                        slug = call.parameters["slug"].orEmpty(),
                        actorId = p.member.id,
                        baseSha = req.baseSha,
                        title = req.title,
                        section = req.section,
                        state = req.state,
                        target = req.target,
                        rank = req.rank,
                        bodyMd = req.bodyMd,
                        note = req.note,
                    )
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(updated))
                }
            }
        }
    }

    private suspend inline fun <reified T> decode(call: ApplicationCall): T {
        val raw = runCatching { call.receiveText() }.getOrNull().orEmpty()
        return runCatching { CoreJson.decodeFromString<T>(raw) }
            .getOrElse { throw BacklogException("invalid", "bad json") }
    }

    private suspend fun runRoadmap(call: ApplicationCall, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: BacklogException) {
            val status = when (e.code) {
                "invalid", "bad_enum" -> HttpStatusCode.BadRequest
                "not_found" -> HttpStatusCode.NotFound
                "stale" -> HttpStatusCode.Conflict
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
