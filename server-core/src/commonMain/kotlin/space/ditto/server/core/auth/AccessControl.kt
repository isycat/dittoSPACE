package space.ditto.server.core.auth

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedMap
import space.ditto.server.core.SingleFlight
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.git.FIRST_LOAD_WAIT
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.git.REFRESH_WAIT
import space.ditto.server.core.git.SAVE_WAIT
import space.ditto.server.core.receiveBoundedText

private const val MAX_ACCESS_BODY_BYTES = 256 * 1024

enum class Permission {
    PROJECTS_READ,
    BACKLOG_READ,
    CHANNELS_READ_PUBLIC,
    CHANNELS_POST_PUBLIC,
    CHANNELS_CREATE_PRIVATE,
    CHAT_DM_HUMAN,
    CHAT_DM_ROBOT,
    ROBOTS_READ,
    ROBOTS_TALK,
    DELIVERIES_READ,
    OVERVIEW_READ,
    ITEMS_CREATE,
    ITEMS_CREATE_APPROVED,
    ITEMS_APPROVE,

    /** See how many items wait for approval, and nothing else about them. */
    ITEMS_COUNT_UNAPPROVED,

    /** See unapproved items at all. Without it they do not exist: strangers can send in reports. */
    ITEMS_READ_UNAPPROVED,
    ITEMS_WRITE,
    WIKI_READ_PUBLIC,
    WIKI_READ_PRIVATE,
    WIKI_WRITE,
    ROADMAP_WRITE,
    ADMIN,
}

class AccessDeniedException(
    val permission: Permission,
    override val message: String = "missing permission: ${permission.name}",
) : RuntimeException(message)

@Serializable
data class RolePolicy(
    val name: String,
    val permissions: Set<Permission>,
)

@Serializable
data class AccessConfig(
    val roles: Map<String, Set<Permission>>,
    val actors: Map<String, List<String>> = emptyMap(),
    val projects: Map<String, Map<String, List<String>>> = emptyMap(),
    @SerialName("private_projects") val privateProjects: Set<String> = emptySet(),
) {
    companion object {
        val DEFAULT = AccessConfig(
            roles = mapOf(
                "default" to setOf(
                    Permission.PROJECTS_READ,
                    Permission.WIKI_READ_PUBLIC,
                    Permission.ITEMS_CREATE,
                ),
                "member" to setOf(
                    Permission.PROJECTS_READ,
                    Permission.BACKLOG_READ,
                    Permission.CHANNELS_READ_PUBLIC,
                    Permission.CHANNELS_POST_PUBLIC,
                    Permission.CHAT_DM_HUMAN,
                    Permission.ROBOTS_READ,
                    Permission.DELIVERIES_READ,
                    Permission.OVERVIEW_READ,
                    Permission.ITEMS_CREATE,
                    Permission.ITEMS_WRITE,
                    Permission.WIKI_READ_PUBLIC,
                    Permission.WIKI_READ_PRIVATE,
                    Permission.WIKI_WRITE,
                ),
                "robot" to setOf(
                    Permission.PROJECTS_READ,
                    Permission.BACKLOG_READ,
                    Permission.CHANNELS_READ_PUBLIC,
                    Permission.CHANNELS_POST_PUBLIC,
                    Permission.CHAT_DM_HUMAN,
                    Permission.ROBOTS_READ,
                    Permission.ROBOTS_TALK,
                    Permission.DELIVERIES_READ,
                    Permission.OVERVIEW_READ,
                    Permission.ITEMS_CREATE,
                    Permission.ITEMS_CREATE_APPROVED,
                    Permission.ITEMS_COUNT_UNAPPROVED,
                    Permission.ITEMS_WRITE,
                    Permission.WIKI_READ_PUBLIC,
                    Permission.WIKI_READ_PRIVATE,
                    Permission.WIKI_WRITE,
                    Permission.ROADMAP_WRITE,
                ),
                "owner" to Permission.entries.toSet(),
            ),
            actors = emptyMap(),
        )
    }
}

@Serializable
private data class PutAccessReq(
    val roles: Map<String, List<String>>? = null,
    val actors: Map<String, List<String>>? = null,
    val projects: Map<String, Map<String, List<String>>>? = null,
    @SerialName("private_projects") val privateProjects: List<String>? = null,
    val yaml: String? = null,
)

/**
 * Unified permission-driven access control for humans and robots (DS-30 / DS-29 / DS-20).
 * Zero special-casing by actor kind: every check evaluates `can(actorId, role, permission)`
 * against `config/access.yaml` (60s TTL cache, falling back to [AccessConfig.DEFAULT]).
 */
class AccessControl(
    private val github: GitHubClient? = null,
    initialConfig: AccessConfig = AccessConfig.DEFAULT,
    private val cacheTtlMillis: Long = 60_000L,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val git: GitWorker = GitWorker.shared,
) {
    private data class Loaded(
        val config: AccessConfig,
        val sha: String? = null,
        val fromGit: Boolean = false,
        val atMillis: Long = 0L,
    )

    private val lock = SynchronizedObject()
    private var loaded = Loaded(initialConfig)
    private val refresh = SingleFlight(git.scope)

    /** One change to the config at a time. Reading it never waits for this. */
    private val saveMutex = Mutex()
    private val privateOverrides = SharedMap<String, Boolean>()

    private fun current(): Loaded = synchronized(lock) { loaded }

    private fun store(next: Loaded) {
        synchronized(lock) { loaded = next }
    }

    suspend fun config(): AccessConfig {
        val gh = github ?: return current().config
        val cur = current()
        if (if (cur.fromGit) refresh.coolingDown || (nowMillis() - cur.atMillis) < cacheTtlMillis else refresh.stalledRecently) return cur.config
        refresh.run(if (cur.fromGit) REFRESH_WAIT else FIRST_LOAD_WAIT) { reload(gh) }
        return current().config
    }

    private suspend fun reload(gh: GitHubClient) {
        val before = current()
        val now = nowMillis()
        val file = gh.getFile(ACCESS_YAML_PATH)
        val parsed = file?.let { parseAccessYaml(it.content) }?.takeIf { it.roles.isNotEmpty() }
        val replaced = synchronized(lock) {
            // A change saved while the file was being read is newer than the file.
            if (loaded !== before) {
                false
            } else {
                loaded = Loaded(parsed ?: before.config, file?.sha ?: before.sha, fromGit = true, atMillis = now)
                parsed != null
            }
        }
        if (replaced) privateOverrides.clear()
    }

    suspend fun saveConfig(newConfig: AccessConfig, authorId: String): AccessConfig =
        saveMutex.withLock { saveConfigLocked(newConfig, authorId) }

    private suspend fun saveConfigLocked(newConfig: AccessConfig, authorId: String): AccessConfig {
        val mergedRoles = if (newConfig.roles.isEmpty()) AccessConfig.DEFAULT.roles else newConfig.roles
        val normalized = AccessConfig(
            roles = mergedRoles,
            actors = newConfig.actors
                .mapKeys { (actor, _) -> actor.trim() }
                .filterKeys { it.isNotEmpty() }
                .mapValues { (_, list) -> list.map { it.trim() }.filter { it.isNotEmpty() }.distinct() }
                .filterValues { it.isNotEmpty() },
            projects = newConfig.projects
                .mapKeys { (proj, _) -> proj.trim().lowercase() }
                .filterKeys { it.isNotEmpty() }
                .mapValues { (_, actorMap) ->
                    actorMap
                        .mapKeys { (actor, _) -> actor.trim() }
                        .filterKeys { it.isNotEmpty() }
                        .mapValues { (_, list) -> list.map { it.trim() }.filter { it.isNotEmpty() }.distinct() }
                        .filterValues { it.isNotEmpty() }
                }
                .filterValues { it.isNotEmpty() },
            privateProjects = newConfig.privateProjects
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet(),
        )
        val gh = github
        if (gh != null) {
            val saved = git.runQueued("save $ACCESS_YAML_PATH", SAVE_WAIT) {
                val sha = current().sha ?: runCatching { gh.getFile(ACCESS_YAML_PATH)?.sha }.getOrNull()
                val newSha = gh.putFile(
                    path = ACCESS_YAML_PATH,
                    content = renderAccessYaml(normalized),
                    message = "access: update config/access.yaml by $authorId",
                    sha = sha,
                )
                store(Loaded(normalized, newSha.ifBlank { sha }, fromGit = true, atMillis = nowMillis()))
            }
            if (saved == null) error("GitHub is slow to answer; the access change is still being saved")
            saved.getOrThrow()
        } else {
            store(current().copy(config = normalized, fromGit = true, atMillis = nowMillis()))
        }
        return normalized
    }

    suspend fun hasRole(actorId: String, roleName: String, project: String? = null): Boolean {
        val cfg = config()
        if (cfg.actors[actorId]?.any { it.equals(roleName, ignoreCase = true) } == true) return true
        val projRoles = projectRolesFor(cfg, actorId, project)
        return projRoles.any { it.equals(roleName, ignoreCase = true) }
    }

    private fun projectRolesFor(cfg: AccessConfig, actorId: String, project: String?): List<String> {
        val cleanProject = project?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val projectEntry = cfg.projects[cleanProject]
            ?: cfg.projects.entries.firstOrNull { it.key.equals(cleanProject, ignoreCase = true) }?.value
            ?: return emptyList()
        return projectEntry[actorId]
            ?: projectEntry.entries.firstOrNull { it.key.equals(actorId, ignoreCase = true) }?.value
            ?: emptyList()
    }

    suspend fun isProjectPrivate(projectId: String, dtoPrivate: Boolean = false): Boolean {
        val norm = projectId.trim().lowercase()
        if (norm.isEmpty()) return false
        privateOverrides[norm]?.let { return it }
        if (dtoPrivate) return true
        return norm in config().privateProjects
    }

    suspend fun setProjectPrivate(projectId: String, isPrivate: Boolean, authorId: String): AccessConfig {
        val norm = projectId.trim().lowercase()
        privateOverrides[norm] = isPrivate
        return saveMutex.withLock {
            val cur = config()
            val nextPrivate = if (isPrivate) cur.privateProjects + norm else cur.privateProjects - norm
            saveConfigLocked(cur.copy(privateProjects = nextPrivate), authorId)
        }
    }

    /** Returns actor IDs granted `PROJECTS_READ` or `ADMIN` on [projectId] via `config/access.yaml`. */
    suspend fun allowedMembersForProject(projectId: String): List<String> {
        val cfg = config()
        val cleanProject = projectId.trim()
        if (cleanProject.isEmpty()) return emptyList()
        val projectEntry = cfg.projects[cleanProject]
            ?: cfg.projects.entries.firstOrNull { it.key.equals(cleanProject, ignoreCase = true) }?.value
            ?: return emptyList()
        val out = linkedSetOf<String>()
        for ((actorId, roles) in projectEntry) {
            val ok = roles.any { r ->
                val perms = cfg.roles[r]
                    ?: cfg.roles[r.lowercase()]
                    ?: AccessConfig.DEFAULT.roles[r.lowercase()].orEmpty()
                Permission.PROJECTS_READ in perms || Permission.ADMIN in perms
            }
            if (ok) out += actorId
        }
        return out.toList()
    }

    suspend fun canViewProject(actorId: String, role: String, projectId: String, isPrivate: Boolean): Boolean {
        if (!isPrivate) {
            return can(actorId, role, Permission.PROJECTS_READ, project = projectId)
        }
        if (can(actorId, role, Permission.ADMIN)) {
            return true
        }
        val cfg = config()
        val projRoles = projectRolesFor(cfg, actorId, projectId)
        if (projRoles.isEmpty()) return false
        for (r in projRoles) {
            val perms = cfg.roles[r]
                ?: cfg.roles[r.lowercase()]
                ?: AccessConfig.DEFAULT.roles[r.lowercase()].orEmpty()
            if (Permission.PROJECTS_READ in perms || Permission.ADMIN in perms) {
                return true
            }
        }
        return false
    }

    suspend fun requireProjectView(actorId: String, role: String, projectId: String, isPrivate: Boolean) {
        if (!canViewProject(actorId, role, projectId, isPrivate)) {
            throw AccessDeniedException(Permission.PROJECTS_READ, "actor '$actorId' cannot access private project '$projectId'")
        }
    }

    suspend fun effectivePermissions(actorId: String, role: String = "default", project: String? = null): Set<Permission> {
        val cfg = config()
        val assigned = cfg.actors[actorId].orEmpty()
        val globalRoles = if (assigned.isNotEmpty()) {
            assigned
        } else {
            listOf(role.trim().ifEmpty { "default" })
        }
        val roleNames = globalRoles + projectRolesFor(cfg, actorId, project)
        val out = linkedSetOf<Permission>()
        for (r in roleNames) {
            val perms = cfg.roles[r] ?: cfg.roles[r.lowercase()] ?: cfg.roles["default"] ?: AccessConfig.DEFAULT.roles["default"].orEmpty()
            out += perms
        }
        return out
    }

    suspend fun can(actorId: String, role: String = "default", permission: Permission, project: String? = null): Boolean {
        val perms = effectivePermissions(actorId, role, project)
        return permission in perms || Permission.ADMIN in perms
    }

    suspend fun require(actorId: String, role: String = "default", permission: Permission, project: String? = null) {
        if (!can(actorId, role, permission, project)) {
            val scope = project?.takeIf { it.isNotBlank() }?.let { " on project '$it'" }.orEmpty()
            throw AccessDeniedException(permission, "actor '$actorId' lacks permission ${permission.name}$scope")
        }
    }

    suspend fun requireOrRespond(
        call: ApplicationCall,
        actorId: String,
        role: String = "default",
        permission: Permission,
        project: String? = null,
    ): Boolean {
        if (can(actorId, role, permission, project)) return true
        val scope = project?.takeIf { it.isNotBlank() }?.let { " on project '$it'" }.orEmpty()
        val err = buildJsonObject {
            put("error", "forbidden")
            put("permission", permission.name)
            put("message", "actor '$actorId' lacks permission ${permission.name}$scope")
        }
        call.respondJson(HttpStatusCode.Forbidden, CoreJson.encodeToString(err))
        return false
    }

    fun install(routing: Routing, verifier: SessionVerifier) {
        routing.get("/api/access") {
            call.requireMember(verifier) { p ->
                val project = call.request.queryParameters["project"]?.takeIf { it.isNotBlank() }
                val perms = effectivePermissions(p.member.id, p.member.role, project)
                val isGlobalAdmin = can(p.member.id, p.member.role, Permission.ADMIN, project = null)
                val fullCfg = config()
                val out = buildJsonObject {
                    put("actor", p.member.id)
                    put("role", p.member.role)
                    if (project != null) put("project", project)
                    put("permissions", buildJsonArray { perms.map { it.name }.sorted().forEach { add(JsonPrimitive(it)) } })
                    put("all_permissions", buildJsonArray { Permission.entries.map { it.name }.sorted().forEach { add(JsonPrimitive(it)) } })
                    put("roles", buildJsonObject {
                        for ((roleName, rolePerms) in fullCfg.roles) {
                            put(roleName, buildJsonArray { rolePerms.map { it.name }.sorted().forEach { add(JsonPrimitive(it)) } })
                        }
                    })
                    if (isGlobalAdmin) {
                        val cfgJson = encodeConfigJson(fullCfg)
                        put("actors", cfgJson["actors"]!!)
                        put("projects", cfgJson["projects"]!!)
                        put("private_projects", cfgJson["private_projects"]!!)
                        put("config", cfgJson)
                    }
                }
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(out))
            }
        }

        routing.put("/api/access") {
            call.requireMember(verifier) { p ->
                if (!can(p.member.id, p.member.role, Permission.ADMIN)) {
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        """{"error":"forbidden","permission":"ADMIN","message":"ADMIN permission required"}""",
                    )
                    return@requireMember
                }
                val raw = call.receiveBoundedText(MAX_ACCESS_BODY_BYTES)
                if (raw == null) {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                    return@requireMember
                }
                val req = runCatching { CoreJson.decodeFromString<PutAccessReq>(raw) }.getOrNull()
                if (req == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json"}""")
                    return@requireMember
                }
                val cur = config()
                val nextConfig = when {
                    !req.yaml.isNullOrBlank() -> parseAccessYaml(req.yaml)
                    req.roles != null || req.actors != null || req.projects != null || req.privateProjects != null -> {
                        val nextRoles = if (req.roles != null) {
                            val parsedRoles = linkedMapOf<String, Set<Permission>>()
                            for ((roleName, permNames) in req.roles) {
                                val set = linkedSetOf<Permission>()
                                for (pn in permNames) {
                                    val perm = parsePermission(pn)
                                    if (perm == null) {
                                        val err = buildJsonObject {
                                            put("error", "invalid_permission")
                                            put("message", "unknown permission: $pn")
                                        }
                                        call.respondJson(HttpStatusCode.BadRequest, CoreJson.encodeToString(err))
                                        return@requireMember
                                    }
                                    set += perm
                                }
                                parsedRoles[roleName.trim()] = set
                            }
                            parsedRoles
                        } else {
                            cur.roles
                        }
                        AccessConfig(
                            roles = nextRoles,
                            actors = req.actors ?: cur.actors,
                            projects = req.projects ?: cur.projects,
                            privateProjects = req.privateProjects?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet()
                                ?: cur.privateProjects,
                        )
                    }
                    else -> {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"roles, actors, projects, or yaml required"}""")
                        return@requireMember
                    }
                }
                val saved = saveConfig(nextConfig, p.member.id)
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(encodeConfigJson(saved)))
            }
        }
    }

    companion object {
        const val ACCESS_YAML_PATH = "config/access.yaml"

        fun parsePermission(name: String): Permission? {
            val clean = name.trim().uppercase()
            return Permission.entries.firstOrNull { it.name == clean }
        }

        fun encodeConfigJson(cfg: AccessConfig) = buildJsonObject {
            put("roles", buildJsonObject {
                for ((roleName, perms) in cfg.roles) {
                    put(roleName, buildJsonArray { perms.map { it.name }.sorted().forEach { add(JsonPrimitive(it)) } })
                }
            })
            put("actors", buildJsonObject {
                for ((actorId, roles) in cfg.actors) {
                    put(actorId, buildJsonArray { roles.forEach { add(JsonPrimitive(it)) } })
                }
            })
            put("projects", buildJsonObject {
                for ((projId, actorMap) in cfg.projects) {
                    put(projId, buildJsonObject {
                        for ((actorId, roles) in actorMap) {
                            put(actorId, buildJsonArray { roles.forEach { add(JsonPrimitive(it)) } })
                        }
                    })
                }
            })
            put("private_projects", buildJsonArray {
                cfg.privateProjects.sorted().forEach { add(JsonPrimitive(it)) }
            })
        }

        private fun safeYamlToken(raw: String): String =
            SecurityValidators.safeHeaderValue(raw)
                .replace(":", "")
                .replace("[", "")
                .replace("]", "")
                .replace(",", "")
                .replace("#", "")
                .trim()

        fun renderAccessYaml(cfg: AccessConfig): String = buildString {
            appendLine("roles:")
            for ((roleName, perms) in cfg.roles) {
                val safeRole = safeYamlToken(roleName)
                if (safeRole.isEmpty()) continue
                val sorted = perms.map { it.name }.sorted()
                appendLine("  $safeRole: [${sorted.joinToString(", ")}]")
            }
            if (cfg.actors.isNotEmpty()) {
                appendLine("actors:")
                for ((actorId, roles) in cfg.actors) {
                    val safeActor = safeYamlToken(actorId)
                    val safeRoles = roles.map(::safeYamlToken).filter { it.isNotEmpty() }
                    if (safeActor.isEmpty() || safeRoles.isEmpty()) continue
                    appendLine("  $safeActor: [${safeRoles.joinToString(", ")}]")
                }
            }
            if (cfg.projects.isNotEmpty()) {
                appendLine("projects:")
                for ((projId, actorMap) in cfg.projects) {
                    val safeProj = safeYamlToken(projId)
                    if (safeProj.isEmpty()) continue
                    appendLine("  $safeProj:")
                    for ((actorId, roles) in actorMap) {
                        val safeActor = safeYamlToken(actorId)
                        val safeRoles = roles.map(::safeYamlToken).filter { it.isNotEmpty() }
                        if (safeActor.isEmpty() || safeRoles.isEmpty()) continue
                        appendLine("    $safeActor: [${safeRoles.joinToString(", ")}]")
                    }
                }
            }
            if (cfg.privateProjects.isNotEmpty()) {
                val safePrivs = cfg.privateProjects.map(::safeYamlToken).filter { it.isNotEmpty() }.sorted()
                if (safePrivs.isNotEmpty()) {
                    appendLine("private_projects: [${safePrivs.joinToString(", ")}]")
                }
            }
        }

        /**
         * Parses `config/access.yaml` into an [AccessConfig] without a JVM YAML library.
         * Supports both inline `[A, B]` and block `- A` sequences under `roles:`, `actors:`, `projects:`, and `private_projects:`.
         */
        fun parseAccessYaml(yaml: String): AccessConfig {
            val roles = linkedMapOf<String, MutableSet<Permission>>()
            val actors = linkedMapOf<String, MutableList<String>>()
            val projects = linkedMapOf<String, MutableMap<String, MutableList<String>>>()
            val privateProjects = linkedSetOf<String>()
            var section = "" // "roles" | "actors" | "projects" | "private_projects"
            var currentKey = ""
            var currentProject = ""
            var projectIndent = -1

            for (rawLine in yaml.lineSequence()) {
                val noComment = stripYamlComment(rawLine)
                val trimmed = noComment.trim()
                if (trimmed.isEmpty()) continue

                val indent = rawLine.takeWhile { it == ' ' }.length
                if (indent == 0) {
                    when {
                        trimmed == "roles:" -> { section = "roles"; currentKey = ""; currentProject = ""; projectIndent = -1; continue }
                        trimmed == "actors:" -> { section = "actors"; currentKey = ""; currentProject = ""; projectIndent = -1; continue }
                        trimmed == "projects:" -> { section = "projects"; currentKey = ""; currentProject = ""; projectIndent = -1; continue }
                        trimmed.startsWith("private_projects:") -> {
                            section = "private_projects"; currentKey = ""; currentProject = ""; projectIndent = -1
                            val rest = trimmed.removePrefix("private_projects:").trim()
                            for (tok in parseInlineList(rest)) {
                                val norm = tok.trim().lowercase()
                                if (norm.isNotEmpty()) privateProjects += norm
                            }
                            continue
                        }
                        else -> { section = ""; currentKey = ""; currentProject = ""; projectIndent = -1; continue }
                    }
                }

                if (trimmed.startsWith("- ")) {
                    val item = unquote(trimmed.removePrefix("- ").trim())
                    if (item.isEmpty()) continue
                    if (section == "private_projects") {
                        privateProjects += item.lowercase()
                        continue
                    }
                    if (currentKey.isEmpty()) continue
                    when (section) {
                        "roles" -> parsePermission(item)?.let { roles.getOrPut(currentKey) { linkedSetOf() }.add(it) }
                        "actors" -> actors.getOrPut(currentKey) { mutableListOf() }.add(item)
                        "projects" -> if (currentProject.isNotEmpty()) {
                            projects.getOrPut(currentProject) { linkedMapOf() }
                                .getOrPut(currentKey) { mutableListOf() }
                                .add(item)
                        }
                    }
                    continue
                }

                val colon = trimmed.indexOf(':')
                if (colon > 0) {
                    val k = unquote(trimmed.substring(0, colon).trim())
                    val v = trimmed.substring(colon + 1).trim()
                    when (section) {
                        "roles" -> {
                            currentKey = k
                            val set = roles.getOrPut(k) { linkedSetOf() }
                            for (tok in parseInlineList(v)) {
                                parsePermission(tok)?.let { set += it }
                            }
                        }
                        "actors" -> {
                            currentKey = k
                            val list = actors.getOrPut(k) { mutableListOf() }
                            list += parseInlineList(v)
                        }
                        "projects" -> {
                            if (v.isEmpty() && (projectIndent < 0 || indent <= projectIndent)) {
                                projectIndent = indent
                                currentProject = k.lowercase()
                                currentKey = ""
                                projects.getOrPut(currentProject) { linkedMapOf() }
                            } else if (currentProject.isNotEmpty()) {
                                currentKey = k
                                val list = projects.getOrPut(currentProject) { linkedMapOf() }
                                    .getOrPut(k) { mutableListOf() }
                                list += parseInlineList(v)
                            }
                        }
                    }
                }
            }
            return AccessConfig(
                roles = roles.mapValues { it.value.toSet() },
                actors = actors.mapValues { it.value.distinct() },
                projects = projects.mapValues { (_, m) -> m.mapValues { (_, l) -> l.distinct() } },
                privateProjects = privateProjects.toSet(),
            )
        }

        private fun stripYamlComment(line: String): String {
            var inSingle = false
            var inDouble = false
            for (i in line.indices) {
                val c = line[i]
                when {
                    c == '\'' && !inDouble -> inSingle = !inSingle
                    c == '"' && !inSingle -> inDouble = !inDouble
                    c == '#' && !inSingle && !inDouble && (i == 0 || line[i - 1].isWhitespace()) ->
                        return line.substring(0, i)
                }
            }
            return line
        }

        private fun unquote(raw: String): String = when {
            raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"') -> raw.substring(1, raw.length - 1)
            raw.length >= 2 && raw.startsWith('\'') && raw.endsWith('\'') -> raw.substring(1, raw.length - 1)
            else -> raw
        }

        private fun parseInlineList(raw: String): List<String> {
            val t = raw.trim()
            if (!t.startsWith('[') || !t.endsWith(']')) return emptyList()
            return t.substring(1, t.length - 1)
                .split(',')
                .map { unquote(it.trim()) }
                .filter { it.isNotEmpty() }
        }
    }
}
