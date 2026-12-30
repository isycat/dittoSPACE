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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.SharedList
import space.ditto.server.core.SharedMap
import space.ditto.server.core.SingleFlight
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.git.FIRST_LOAD_WAIT
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.git.REFRESH_WAIT
import space.ditto.server.core.git.SAVE_WAIT
import space.ditto.server.core.receiveBoundedText
import kotlin.concurrent.Volatile

private const val MAX_ACCESS_BODY_BYTES = 256 * 1024

enum class Permission {
    PROJECTS_READ,
    PROJECTS_WRITE,
    PROJECTS_VISIBILITY,

    /** Delete projects, and see and restore deleted ones. */
    PROJECTS_DELETE,
    PROJECT_ICON_WRITE,
    BACKLOG_READ,
    CHANNELS_READ_PUBLIC,
    CHANNELS_POST_PUBLIC,

    /** Write in the private channels and direct messages one is in. */
    CHANNELS_POST_PRIVATE,
    CHANNELS_CREATE_PUBLIC,
    CHANNELS_CREATE_PRIVATE,
    CHANNELS_TOPIC_WRITE,
    CHANNELS_PIN,
    CHANNELS_DELETE,
    CHANNELS_OWNERS_WRITE,
    MESSAGES_DELETE_OTHERS,

    /** React with emoji to messages, items and comments. */
    REACTIONS_WRITE,
    ANNOUNCEMENTS_SEND,
    SUBSCRIPTIONS_MANAGE,
    SOURCES_WRITE,
    CHAT_DM_HUMAN,
    CHAT_DM_ROBOT,
    ROBOTS_READ,
    ROBOTS_TALK,

    /** Pause, resume, resend to, and remove robots, choose which robots own a channel (and control paired PCs). Normal robots can only pause/unpause themselves. */
    ROBOTS_MANAGE,

    /** Configure robots' wake tasks and tokens. */
    ROBOTS_WAKE_WRITE,

    /** Approve OAuth/MCP apps that connect to dittoSPACE. */
    APPS_APPROVE,

    /** Update the workspace lawbook. */
    LAWBOOK_WRITE,

    /** GitHub App setup and resync. */
    GITHUB_ADMIN,

    /** Change roles and access configuration (subject to non-escalation rules). */
    ACCESS_WRITE,

    /** Add people, and change their name and how they sign in (subject to the same rules, see [AccessControl.mayManage]). */
    MEMBERS_WRITE,

    /** Remove people, and see, restore and delete for good the removed ones. */
    MEMBERS_REMOVE,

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
    ITEMS_DELETE,
    ITEMS_PREFIX_WRITE,

    /** Mark an item public, so that anybody can read its title, state and description on the public site. */
    ITEMS_PUBLISH,
    WIKI_READ_PUBLIC,
    WIKI_READ_PRIVATE,
    WIKI_WRITE,
    WIKI_MOVE,
    WIKI_DELETE,
    ROADMAP_WRITE,
    ADMIN,
}

class AccessDeniedException(
    val permission: Permission,
    override val message: String = "missing permission: ${permission.name}",
) : RuntimeException(message)

/** Names of the built-in roles that people get. */
object Roles {
    const val CONTRIBUTOR = "contributor"
    const val VISITOR = "visitor"

    /** What [CONTRIBUTOR] was called before DS-105. Saved files, sign-in tokens and open pages can still hold it. */
    const val OLD_CONTRIBUTOR = "member"

    fun canonical(role: String): String =
        if (role.trim().equals(OLD_CONTRIBUTOR, ignoreCase = true)) CONTRIBUTOR else role
}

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
    @SerialName("revoked_project_robots") val revokedProjectRobots: Map<String, Set<String>> = emptyMap(),
    /** Whether somebody who was never added gets an account as a visitor when they sign in, see [SelfSignUp]. */
    @SerialName("open_sign_in") val openSignIn: Boolean = false,
) {
    /** The permissions of [role], also by its old name, or null when there is no such role. */
    fun permissionsOf(role: String): Set<Permission>? =
        roles[role] ?: roles[role.lowercase()] ?: roles[Roles.canonical(role)]

    /**
     * This config with the "member" role under its new name, in the role list and wherever it is assigned.
     * A config that defines both names is left alone: there "member" is a role somebody made.
     */
    fun withCurrentRoleNames(): AccessConfig {
        val old = roles.keys.firstOrNull { it.trim().equals(Roles.OLD_CONTRIBUTOR, ignoreCase = true) }
        if (old != null && roles.keys.any { it.equals(Roles.CONTRIBUTOR, ignoreCase = true) }) return this
        return renameRole(old ?: Roles.OLD_CONTRIBUTOR, Roles.CONTRIBUTOR)
    }

    internal fun renameRole(from: String, to: String): AccessConfig {
        fun renamed(name: String) = if (name.trim().equals(from.trim(), ignoreCase = true)) to else name
        fun assigned(people: Map<String, List<String>>) = people.mapValues { (_, names) -> names.map(::renamed).distinct() }
        return copy(
            roles = roles.mapKeys { (name, _) -> renamed(name) },
            actors = assigned(actors),
            projects = projects.mapValues { (_, people) -> assigned(people) },
        )
    }

    companion object {
        /**
         * All that somebody can have whose items need approval, that is, without [Permission.ITEMS_CREATE_APPROVED].
         * Robots must never meet what such a person does, and such a person must never meet a robot, so nothing that
         * writes where robots read, or that shows robots or chat, may be added here. An approved item is the one way through.
         */
        private val WITHOUT_TRUST = setOf(
            Permission.PROJECTS_READ,
            Permission.BACKLOG_READ,
            Permission.OVERVIEW_READ,
            Permission.ITEMS_CREATE,
            Permission.ITEMS_COUNT_UNAPPROVED,
            Permission.ITEMS_READ_UNAPPROVED,
            // The step that lets an item through, so having it is the owner's word already.
            Permission.ITEMS_APPROVE,
            Permission.WIKI_READ_PUBLIC,
            Permission.WIKI_READ_PRIVATE,
        )

        fun isTrusted(perms: Set<Permission>): Boolean =
            Permission.ITEMS_CREATE_APPROVED in perms || Permission.ADMIN in perms

        /** What a person whose roles add up to [perms] can really do. */
        fun effectiveForPerson(perms: Set<Permission>): Set<Permission> =
            if (isTrusted(perms)) perms else perms intersect WITHOUT_TRUST

        val DEFAULT = AccessConfig(
            roles = mapOf(
                "default" to setOf(
                    Permission.PROJECTS_READ,
                    Permission.WIKI_READ_PUBLIC,
                    Permission.ITEMS_CREATE,
                ),
                // Somebody from outside: sees what is public, and sends in items that wait for approval.
                Roles.VISITOR to setOf(
                    Permission.PROJECTS_READ,
                    Permission.BACKLOG_READ,
                    Permission.OVERVIEW_READ,
                    Permission.ITEMS_CREATE,
                    Permission.WIKI_READ_PUBLIC,
                ),
                Roles.CONTRIBUTOR to setOf(
                    Permission.PROJECTS_READ,
                    Permission.BACKLOG_READ,
                    Permission.CHANNELS_READ_PUBLIC,
                    Permission.CHANNELS_POST_PUBLIC,
                    Permission.CHANNELS_POST_PRIVATE,
                    Permission.REACTIONS_WRITE,
                    Permission.CHANNELS_CREATE_PUBLIC,
                    Permission.CHANNELS_TOPIC_WRITE,
                    Permission.CHANNELS_PIN,
                    Permission.SUBSCRIPTIONS_MANAGE,
                    Permission.CHAT_DM_HUMAN,
                    Permission.ROBOTS_READ,
                    Permission.DELIVERIES_READ,
                    Permission.OVERVIEW_READ,
                    Permission.ITEMS_CREATE,
                    // Approval is for what strangers send in.
                    Permission.ITEMS_CREATE_APPROVED,
                    Permission.ITEMS_WRITE,
                    Permission.WIKI_READ_PUBLIC,
                    Permission.WIKI_READ_PRIVATE,
                    Permission.WIKI_WRITE,
                    Permission.WIKI_MOVE,
                ),
                "robot" to setOf(
                    Permission.PROJECTS_READ,
                    Permission.BACKLOG_READ,
                    Permission.CHANNELS_READ_PUBLIC,
                    Permission.CHANNELS_POST_PUBLIC,
                    Permission.CHANNELS_POST_PRIVATE,
                    Permission.REACTIONS_WRITE,
                    Permission.CHANNELS_CREATE_PUBLIC,
                    Permission.CHANNELS_TOPIC_WRITE,
                    Permission.CHANNELS_PIN,
                    Permission.SUBSCRIPTIONS_MANAGE,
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
                    Permission.WIKI_MOVE,
                    Permission.ROADMAP_WRITE,
                ),
                "dittospace assistant" to setOf(
                    Permission.PROJECTS_READ,
                    Permission.BACKLOG_READ,
                    Permission.CHANNELS_READ_PUBLIC,
                    Permission.CHANNELS_POST_PUBLIC,
                    Permission.CHANNELS_POST_PRIVATE,
                    Permission.REACTIONS_WRITE,
                    Permission.CHANNELS_CREATE_PUBLIC,
                    Permission.CHANNELS_TOPIC_WRITE,
                    Permission.CHANNELS_PIN,
                    Permission.SUBSCRIPTIONS_MANAGE,
                    Permission.CHAT_DM_HUMAN,
                    Permission.ROBOTS_READ,
                    Permission.ROBOTS_TALK,
                    Permission.ROBOTS_MANAGE,
                    Permission.LAWBOOK_WRITE,
                    Permission.DELIVERIES_READ,
                    Permission.OVERVIEW_READ,
                    Permission.ITEMS_CREATE,
                    Permission.ITEMS_CREATE_APPROVED,
                    Permission.ITEMS_COUNT_UNAPPROVED,
                    Permission.ITEMS_WRITE,
                    Permission.WIKI_READ_PUBLIC,
                    Permission.WIKI_READ_PRIVATE,
                    Permission.WIKI_WRITE,
                    Permission.WIKI_MOVE,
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
    /** The roles of these people only; an empty list takes theirs away. [actors] replaces everyone's. */
    @SerialName("set_actors") val setActors: Map<String, List<String>>? = null,
    /** The people of these projects only; an empty map removes them all. [projects] replaces every project's. */
    @SerialName("set_projects") val setProjects: Map<String, Map<String, List<String>>>? = null,
    @SerialName("private_projects") val privateProjects: List<String>? = null,
    val yaml: String? = null,
)

@Serializable
private data class OpenSignInReq(val open: Boolean? = null)

/** This map with the entries of [changes] in place of its own, whatever the case of their names. Empty ones are left out. */
private fun <V> Map<String, V>.withChanges(changes: Map<String, V>, isEmpty: (V) -> Boolean): Map<String, V> =
    filterKeys { mine -> changes.keys.none { it.trim().equals(mine.trim(), ignoreCase = true) } } +
        changes.filterValues { !isEmpty(it) }

/**
 * Unified permission-driven access control for humans and robots.
 * Zero special-casing by actor kind: every check evaluates `can(actorId, role, permission)`
 * against `config/access.yaml` (60s TTL cache, falling back to [AccessConfig.DEFAULT]).
 */
class AccessControl(
    private val github: GitHubClient? = null,
    initialConfig: AccessConfig = AccessConfig.DEFAULT,
    private val cacheTtlMillis: Long = 60_000L,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val git: GitWorker = GitWorker.shared,
    private val membersProvider: (suspend () -> List<Member>)? = null,
) {
    private var projectRobotsProvider: (suspend (projectId: String) -> List<String>)? = null
    private var allRobotsProvider: (suspend () -> List<String>)? = null
    @Volatile
    private var deletedProjects: () -> Set<String> = { emptySet() }
    private val projectAccessListeners = SharedList<suspend (affectedProjects: Set<String>) -> Unit>()
    private val configChangedListeners = SharedList<suspend (AccessConfig) -> Unit>()

    fun setProjectRobotsProvider(provider: suspend (projectId: String) -> List<String>) {
        projectRobotsProvider = provider
    }

    fun setAllRobotsProvider(provider: suspend () -> List<String>) {
        allRobotsProvider = provider
    }

    /** [provider] gives the ids of the deleted projects. It is asked at every check, so it must not wait for anything. */
    fun setDeletedProjectsProvider(provider: () -> Set<String>) {
        deletedProjects = provider
    }

    private fun isProjectDeleted(projectId: String): Boolean = projectId.trim().lowercase() in deletedProjects()

    /** Takes the live reads of a project away after it was deleted, and gives them back after it was restored. */
    suspend fun projectDeletionChanged(projectId: String) {
        for (listener in projectAccessListeners) listener(setOf(projectId.trim().lowercase()))
    }

    /** True when [id] belongs to a registered robot (or alias) or a configured robot actor in access.yaml. */
    suspend fun isKnownRobotId(id: String): Boolean {
        val clean = id.trim().lowercase()
        if (clean.isEmpty()) return false
        val registered = allRobotsProvider?.invoke().orEmpty()
        if (registered.any { it.trim().equals(clean, ignoreCase = true) }) return true
        val cfg = config()
        val actorRoles = cfg.actors.entries.firstOrNull { it.key.equals(clean, ignoreCase = true) }?.value.orEmpty()
        return actorRoles.any { it.equals("robot", ignoreCase = true) || it.equals("dittospace_assistant", ignoreCase = true) }
    }

    /**
     * Registers a listener invoked synchronously before [saveConfig], [setProjectPrivate], or
     * [ensureProjectRobotsAccess] returns whenever a project's visibility, project-scoped people,
     * or role permissions change.
     */
    fun addOnProjectAccessChangedListener(listener: suspend (affectedProjects: Set<String>) -> Unit) {
        projectAccessListeners += listener
    }

    /**
     * Registers a listener invoked whenever [AccessConfig] is saved or reloaded from GitHub,
     * used to mirror effective permissions to Firestore `sys/access` for live rules parity (DS-84).
     */
    fun addOnConfigChangedListener(listener: suspend (AccessConfig) -> Unit) {
        configChangedListeners += listener
    }
    private data class Loaded(
        val config: AccessConfig,
        val sha: String? = null,
        val fromGit: Boolean = false,
        val atMillis: Long = 0L,
    )

    private val lock = SynchronizedObject()
    private var loaded = Loaded(initialConfig.withCurrentRoleNames())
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

    /** False while the saved config could not be read, so that [config] still answers with the built-in one. */
    suspend fun isSavedConfigRead(): Boolean {
        config()
        return github == null || current().fromGit
    }

    /** The config to base a change on. Fails while the saved one is unread: a save would replace it with the built-in one. */
    private suspend fun configToChange(): AccessConfig {
        check(isSavedConfigRead()) { SAVED_CONFIG_UNREAD }
        return current().config
    }

    /** Loads current config and notifies registered listeners (e.g. to mirror `sys/access` to Firestore on startup). */
    suspend fun syncConfigListeners() {
        val cfg = config()
        for (listener in configChangedListeners) {
            runCatching { listener(cfg) }
        }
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
        if (replaced) {
            privateOverrides.clear()
            val cfgNow = current().config
            for (listener in configChangedListeners) {
                runCatching { listener(cfgNow) }
            }
        }
    }

    suspend fun saveConfig(newConfig: AccessConfig, authorId: String): AccessConfig =
        saveMutex.withLock { saveConfigLocked(newConfig, authorId) }

    /**
     * People removed since the start. A browser that is still open keeps its sign-in token for up to an hour, and the
     * live rules would give it the permissions of the role in that token.
     */
    private val removedPeople = SharedMap<String, Boolean>()

    /** The fields of `sys/access` for [cfg]: people who were removed get nothing. */
    fun liveAccessFields(cfg: AccessConfig): JsonObject = firestoreAccessFields(cfg, removedPeople.keys)

    /** Ends the live reads of a removed person right away. */
    suspend fun endLiveAccess(actorId: String) {
        removedPeople[actorId] = true
        syncConfigListeners()
    }

    /** Lets somebody back in who was removed and added again. */
    suspend fun allowLiveAccess(actorId: String) {
        val before = removedPeople.keys.filter { it.equals(actorId, ignoreCase = true) }
        before.forEach { removedPeople.remove(it) }
        if (before.isNotEmpty()) syncConfigListeners()
    }

    /** Removes [actorId] from global and per-project actor overrides (e.g. on GDPR account erasure). */
    suspend fun removeActor(actorId: String, authorId: String): Boolean = saveMutex.withLock {
        val clean = actorId.trim()
        if (clean.isEmpty()) return@withLock false
        val before = configToChange()
        val nextActors = before.actors.filterKeys { !it.equals(clean, ignoreCase = true) }
        val nextProjects = before.projects.mapValues { (_, map) ->
            map.filterKeys { !it.equals(clean, ignoreCase = true) }
        }.filterValues { it.isNotEmpty() }
        if (nextActors == before.actors && nextProjects == before.projects) return@withLock false
        saveConfigLocked(
            before.copy(actors = nextActors, projects = nextProjects),
            authorId = authorId,
        )
        true
    }

    private suspend fun saveConfigLocked(
        newConfig: AccessConfig,
        authorId: String,
        forcedProjects: Set<String> = emptySet(),
    ): AccessConfig {
        val before = configToChange()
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
            revokedProjectRobots = newConfig.revokedProjectRobots
                .mapKeys { (proj, _) -> proj.trim().lowercase() }
                .filterKeys { it.isNotEmpty() }
                .mapValues { (_, ids) -> ids.map { it.trim() }.filter { it.isNotEmpty() }.toSet() }
                .filterValues { it.isNotEmpty() },
            openSignIn = newConfig.openSignIn,
        ).withCurrentRoleNames()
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
        val beforePriv = before.privateProjects.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        for (removed in beforePriv - normalized.privateProjects) {
            privateOverrides[removed] = false
        }
        for (added in normalized.privateProjects - beforePriv) {
            privateOverrides[added] = true
        }
        val affected = affectedProjectsBetween(before, normalized, forcedProjects)
        for (listener in configChangedListeners) {
            listener(normalized)
        }
        if (affected.isNotEmpty()) {
            for (listener in projectAccessListeners) {
                listener(affected)
            }
        }
        return normalized
    }

    private fun affectedProjectsBetween(
        before: AccessConfig,
        after: AccessConfig,
        forced: Set<String> = emptySet(),
    ): Set<String> {
        val out = linkedSetOf<String>()
        forced.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.forEach { out += it }
        val beforePriv = before.privateProjects.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        val afterPriv = after.privateProjects.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        out += (beforePriv - afterPriv)
        out += (afterPriv - beforePriv)

        val beforeProj = before.projects.entries
            .mapNotNull { (k, v) -> k.trim().lowercase().takeIf { it.isNotEmpty() }?.let { it to v } }
            .toMap()
        val afterProj = after.projects.entries
            .mapNotNull { (k, v) -> k.trim().lowercase().takeIf { it.isNotEmpty() }?.let { it to v } }
            .toMap()
        val allProjKeys = beforeProj.keys + afterProj.keys
        for (proj in allProjKeys) {
            if (beforeProj[proj] != afterProj[proj]) {
                out += proj
            }
        }
        if (before.roles != after.roles) {
            out += beforePriv
            out += afterPriv
            out += allProjKeys
        }
        return out
    }

    suspend fun hasRole(actorId: String, roleName: String, project: String? = null): Boolean {
        val cfg = config()
        val wanted = Roles.canonical(roleName)
        if (cfg.actors[actorId]?.any { it.equals(wanted, ignoreCase = true) } == true) return true
        val projRoles = projectRolesFor(cfg, actorId, project)
        return projRoles.any { it.equals(wanted, ignoreCase = true) }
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

    /** A deleted project counts as private, and nobody is let into it. */
    suspend fun isProjectPrivate(projectId: String, dtoPrivate: Boolean = false): Boolean =
        isProjectDeleted(projectId) || isPrivateWhenThere(projectId, dtoPrivate)

    private suspend fun isPrivateWhenThere(projectId: String, dtoPrivate: Boolean): Boolean {
        val norm = projectId.trim().lowercase()
        if (norm.isEmpty()) return false
        privateOverrides[norm]?.let { return it }
        if (dtoPrivate) return true
        val cfg = config()
        // Fail closed if GitHub is configured but config/access.yaml could not be read yet.
        if (github != null && !current().fromGit) return true
        return norm in cfg.privateProjects
    }

    suspend fun setOpenSignIn(open: Boolean, authorId: String): AccessConfig = saveMutex.withLock {
        val cur = configToChange()
        if (cur.openSignIn == open) cur else saveConfigLocked(cur.copy(openSignIn = open), authorId)
    }

    /** Whether anyone can sign in, by the config read last. Never waits. False until the saved config was read. */
    fun isSignInOpen(): Boolean = current().let { (it.fromGit || github == null) && maySignUp(it.config) }

    /** Whether anyone can sign in, by the saved config. */
    suspend fun strangersMayJoin(): Boolean = isSavedConfigRead() && maySignUp(config())

    suspend fun setProjectPrivate(projectId: String, isPrivate: Boolean, authorId: String): AccessConfig {
        val norm = projectId.trim().lowercase()
        configToChange()
        privateOverrides[norm] = isPrivate
        val robots = if (isPrivate) runCatching { projectRobotsProvider?.invoke(norm).orEmpty() }.getOrDefault(emptyList()) else emptyList()
        return saveMutex.withLock {
            val cur = configToChange()
            val nextPrivate = if (isPrivate) cur.privateProjects + norm else cur.privateProjects - norm
            val nextProjects = if (isPrivate && robots.isNotEmpty()) {
                grantProjectRobotsMap(cur, norm, robots)
            } else {
                cur.projects
            }
            saveConfigLocked(
                newConfig = cur.copy(privateProjects = nextPrivate, projects = nextProjects),
                authorId = authorId,
                forcedProjects = if (norm.isNotEmpty()) setOf(norm) else emptySet(),
            )
        }
    }

    /**
     * Ensures [robotIds] registered for private project [projectId] have the `robot` role on that project,
     * unless an owner explicitly removed them (tracked in `revokedProjectRobots`).
     */
    suspend fun ensureProjectRobotsAccess(
        projectId: String,
        robotIds: Collection<String>,
        authorId: String = "system",
    ): AccessConfig {
        val norm = projectId.trim().lowercase()
        val cleanRobots = robotIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (norm.isEmpty() || cleanRobots.isEmpty() || isProjectDeleted(norm)) return config()
        return saveMutex.withLock {
            val cur = configToChange()
            val nextProjects = grantProjectRobotsMap(cur, norm, cleanRobots)
            if (nextProjects == cur.projects) cur else saveConfigLocked(cur.copy(projects = nextProjects), authorId)
        }
    }

    private fun grantProjectRobotsMap(
        cfg: AccessConfig,
        normProject: String,
        robotIds: Collection<String>,
    ): Map<String, Map<String, List<String>>> {
        val revoked = cfg.revokedProjectRobots[normProject].orEmpty()
        val existingKey = cfg.projects.keys.firstOrNull { it.equals(normProject, ignoreCase = true) }
        val existingEntry = existingKey?.let { cfg.projects[it] }.orEmpty()
        val updatedEntry = existingEntry.toMutableMap()
        var changed = false
        for (robotId in robotIds) {
            if (revoked.any { it.equals(robotId, ignoreCase = true) }) continue
            if (updatedEntry.keys.any { it.equals(robotId, ignoreCase = true) }) continue
            updatedEntry[robotId] = listOf("robot")
            changed = true
        }
        if (!changed) return cfg.projects
        val nextProjects = cfg.projects.toMutableMap()
        if (existingKey != null && existingKey != normProject) nextProjects.remove(existingKey)
        nextProjects[normProject] = updatedEntry
        return nextProjects
    }

    private fun updateRevokedProjectRobots(
        before: AccessConfig,
        afterProjects: Map<String, Map<String, List<String>>>,
        baseRevoked: Map<String, Set<String>>,
    ): Map<String, Set<String>> {
        val nextRevoked = baseRevoked.mapValues { it.value.toMutableSet() }.toMutableMap()
        val allProjects = (before.projects.keys + afterProjects.keys).map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        for (proj in allProjects) {
            val prevActors = before.projects.entries.firstOrNull { it.key.equals(proj, ignoreCase = true) }?.value.orEmpty().keys
            val nextActors = afterProjects.entries.firstOrNull { it.key.equals(proj, ignoreCase = true) }?.value.orEmpty().keys
            val set = nextRevoked.getOrPut(proj) { linkedSetOf() }
            // Explicitly re-added -> clear revocation.
            for (added in nextActors) {
                set.removeAll { it.equals(added, ignoreCase = true) }
            }
            // Explicitly removed -> remember so re-registering doesn't silently re-grant access.
            for (removed in prevActors) {
                if (nextActors.none { it.equals(removed, ignoreCase = true) }) {
                    set += removed
                }
            }
            if (set.isEmpty()) nextRevoked.remove(proj)
        }
        return nextRevoked
    }

    private fun hasRemainingAdmin(candidate: AccessConfig, members: List<Member>, caller: Member): Boolean {
        val roleMap = candidate.roles
        if (roleMap.isEmpty()) return false
        fun rolesGrantAdmin(roleNames: List<String>): Boolean = roleNames.any { r ->
            val perms = candidate.permissionsOf(r) ?: roleMap["default"] ?: emptySet()
            Permission.ADMIN in perms
        }
        val memberById = linkedMapOf<String, Member>()
        members.forEach { memberById[it.id] = it }
        if (caller.id !in memberById) memberById[caller.id] = caller
        for ((id, member) in memberById) {
            val effRoles = candidate.actors[id]?.takeIf { it.isNotEmpty() }
                ?: listOf(member.role.trim().ifEmpty { "default" })
            if (rolesGrantAdmin(effRoles)) return true
        }
        for ((actorId, actorRoles) in candidate.actors) {
            if (actorId in memberById) continue
            if (rolesGrantAdmin(actorRoles)) return true
        }
        return false
    }

    /** Returns actor IDs granted `PROJECTS_READ` or `ADMIN` on [projectId] via `config/access.yaml`. */
    suspend fun allowedMembersForProject(projectId: String): List<String> {
        val cfg = config()
        val cleanProject = projectId.trim()
        if (cleanProject.isEmpty() || isProjectDeleted(cleanProject)) return emptyList()
        val projectEntry = cfg.projects[cleanProject]
            ?: cfg.projects.entries.firstOrNull { it.key.equals(cleanProject, ignoreCase = true) }?.value
            ?: return emptyList()
        val out = linkedSetOf<String>()
        for ((actorId, roles) in projectEntry) {
            val ok = roles.any { r ->
                val perms = cfg.permissionsOf(r)
                    ?: AccessConfig.DEFAULT.permissionsOf(r).orEmpty()
                Permission.PROJECTS_READ in perms || Permission.ADMIN in perms
            }
            if (ok) out += actorId
        }
        return out.toList()
    }

    suspend fun canViewProject(actorId: String, role: String, projectId: String, isPrivate: Boolean): Boolean =
        !isProjectDeleted(projectId) && canViewWhenThere(actorId, role, projectId, isPrivate)

    /** Whether the actor could view the deleted project if it were restored. */
    suspend fun couldViewProject(actorId: String, role: String, projectId: String, dtoPrivate: Boolean): Boolean =
        canViewWhenThere(actorId, role, projectId, isPrivateWhenThere(projectId, dtoPrivate))

    private suspend fun canViewWhenThere(actorId: String, role: String, projectId: String, isPrivate: Boolean): Boolean {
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
            val perms = cfg.permissionsOf(r)
                ?: AccessConfig.DEFAULT.permissionsOf(r).orEmpty()
            if (Permission.PROJECTS_READ in perms || Permission.ADMIN in perms) {
                return true
            }
        }
        return false
    }

    suspend fun requireProjectView(actorId: String, role: String, projectId: String, isPrivate: Boolean) {
        if (!canViewProject(actorId, role, projectId, isPrivate)) {
            if (isProjectDeleted(projectId)) throw AccessDeniedException(Permission.PROJECTS_READ, "project '$projectId' was deleted")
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
            val perms = cfg.permissionsOf(r) ?: cfg.roles["default"] ?: AccessConfig.DEFAULT.roles["default"].orEmpty()
            out += perms
        }
        return if (role.trim().equals("robot", ignoreCase = true)) out else AccessConfig.effectiveForPerson(out)
    }

    /**
     * Whether what this actor writes needs no approval. Without that they are kept apart from robots and chat,
     * see [AccessConfig.effectiveForPerson].
     */
    suspend fun isTrusted(actorId: String, role: String, project: String? = null): Boolean =
        role.trim().equals("robot", ignoreCase = true) || AccessConfig.isTrusted(effectivePermissions(actorId, role, project))

    /** The projects in which somebody is trusted by a role they have there. */
    suspend fun projectsTrusting(actorId: String, role: String): List<String> =
        config().projects.keys.filter { projectRolesFor(config(), actorId, it).isNotEmpty() && isTrusted(actorId, role, it) }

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

    private suspend fun allPermissions(actorId: String, role: String): Set<Permission> {
        val everywhere = effectivePermissions(actorId, role)
        return config().projects.keys.fold(everywhere) { all, project -> all + effectivePermissions(actorId, role, project) }
    }

    /**
     * Whether [caller] may change the account of somebody whose own role is [role]. Who changes how a person signs in
     * can sign in as them, so nobody may do that to a person with a permission that they do not have themselves.
     */
    suspend fun mayManage(caller: Member, actorId: String, role: String): Boolean {
        val mine = effectivePermissions(caller.id, caller.role)
        return Permission.ADMIN in mine || mine.containsAll(allPermissions(actorId, role))
    }

    /** The roles set for [actorId]: by project, and the ones for everything under "". */
    suspend fun rolesOf(actorId: String): Map<String, List<String>> {
        val cfg = config()
        fun of(people: Map<String, List<String>>) = people.entries.firstOrNull { it.key.equals(actorId, ignoreCase = true) }?.value.orEmpty()
        return (cfg.projects.mapValues { (_, people) -> of(people) } + ("" to of(cfg.actors))).filterValues { it.isNotEmpty() }
    }

    /** Gives [actorId] the roles that [rolesOf] returned earlier, leaving out any that no longer exist. */
    suspend fun restoreRoles(actorId: String, roles: Map<String, List<String>>, authorId: String) = saveMutex.withLock {
        val before = configToChange()
        val known = roles.mapValues { (_, names) -> names.filter { before.permissionsOf(it) != null } }.filterValues { it.isNotEmpty() }
        if (known.isEmpty()) return@withLock
        val byProject = known.filterKeys { it.isNotEmpty() }
        val next = before.copy(
            actors = before.actors + known[""]?.let { mapOf(actorId to it) }.orEmpty(),
            projects = before.projects + byProject.mapValues { (project, names) -> before.projects[project].orEmpty() + (actorId to names) },
        )
        if (next != before) saveConfigLocked(next, authorId)
    }

    fun install(routing: Routing, verifier: SessionVerifier) {
        routing.get("/api/access") {
            call.requireMember(verifier) { p ->
                val project = call.request.queryParameters["project"]?.takeIf { it.isNotBlank() }
                val perms = effectivePermissions(p.member.id, p.member.role, project)
                val isAccessReader = can(p.member.id, p.member.role, Permission.ADMIN, project = null) ||
                    can(p.member.id, p.member.role, Permission.ACCESS_WRITE, project = null) ||
                    can(p.member.id, p.member.role, Permission.PROJECTS_VISIBILITY, project = null)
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
                    if (project == null && can(p.member.id, p.member.role, Permission.MEMBERS_WRITE)) {
                        // The roles they may give to somebody they add, by the same rule that adding checks.
                        val grantable = fullCfg.roles.keys.filter { mayManage(p.member, "", it) }
                        put("grantable_roles", buildJsonArray { grantable.forEach { add(JsonPrimitive(it)) } })
                    }
                    if (project == null && Permission.ADMIN in perms) {
                        put("open_sign_in", fullCfg.openSignIn)
                        visitorRoleProblem(fullCfg)?.let { put("open_sign_in_problem", it) }
                    }
                    if (isAccessReader) {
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

        routing.put("/api/access/sign-in") {
            call.requireMember(verifier) { p ->
                if (!requireOrRespond(call, p.member.id, p.member.role, Permission.ADMIN)) return@requireMember
                val open = call.receiveBoundedText(1024)
                    ?.let { raw -> runCatching { CoreJson.decodeFromString<OpenSignInReq>(raw) }.getOrNull() }?.open
                if (open == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json"}""")
                    return@requireMember
                }
                fun refusal(error: String, message: String) = buildJsonObject { put("error", error); put("message", message) }.toString()
                if (!isSavedConfigRead()) {
                    call.respondJson(HttpStatusCode.ServiceUnavailable, refusal("unavailable", SAVED_CONFIG_UNREAD))
                    return@requireMember
                }
                if (open && visitorRoleProblem(config()) != null) {
                    call.respondJson(HttpStatusCode.Conflict, refusal("visitor_role", VISITOR_ROLE_UNFIT))
                    return@requireMember
                }
                val saved = setOpenSignIn(open, p.member.id)
                call.respondJson(HttpStatusCode.OK, buildJsonObject { put("open", saved.openSignIn) }.toString())
            }
        }

        routing.put("/api/access") {
            call.requireMember(verifier) { p ->
                val canWriteAccess = can(p.member.id, p.member.role, Permission.ACCESS_WRITE)
                val canChangeVisibility = can(p.member.id, p.member.role, Permission.PROJECTS_VISIBILITY)
                if (!canWriteAccess && !canChangeVisibility) {
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        """{"error":"forbidden","permission":"ACCESS_WRITE","message":"ACCESS_WRITE permission required"}""",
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
                // From reading to saving in one go, so that two changes at once both count.
                saveMutex.withLock {
                    if (!isSavedConfigRead()) {
                        val err = buildJsonObject {
                            put("error", "unavailable")
                            put("message", SAVED_CONFIG_UNREAD)
                        }
                        call.respondJson(HttpStatusCode.ServiceUnavailable, CoreJson.encodeToString(err))
                        return@requireMember
                    }
                    val cur = config()
                    if (!canWriteAccess) {
                        // Caller only holds PROJECTS_VISIBILITY: allow modifying private_projects only.
                        if (
                            !req.yaml.isNullOrBlank() || req.roles != null || req.actors != null || req.projects != null ||
                            req.setActors != null || req.setProjects != null || req.privateProjects == null
                        ) {
                            call.respondJson(
                                HttpStatusCode.Forbidden,
                                """{"error":"forbidden","permission":"ACCESS_WRITE","message":"ACCESS_WRITE permission required"}""",
                            )
                            return@requireMember
                        }
                    }
                    val asked = when {
                        !req.yaml.isNullOrBlank() -> {
                            val parsed = parseAccessYaml(req.yaml)
                            val mergedRevoked = if (parsed.revokedProjectRobots.isNotEmpty()) {
                                parsed.revokedProjectRobots
                            } else {
                                updateRevokedProjectRobots(cur, parsed.projects, cur.revokedProjectRobots)
                            }
                            parsed.copy(revokedProjectRobots = mergedRevoked)
                        }
                        req.roles != null || req.actors != null || req.projects != null || req.setActors != null || req.setProjects != null || req.privateProjects != null -> {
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
                            val nextProjects = (req.projects ?: cur.projects).withChanges(req.setProjects.orEmpty()) { it.isEmpty() }
                            val nextRevoked = if (req.projects != null || req.setProjects != null) {
                                updateRevokedProjectRobots(cur, nextProjects, cur.revokedProjectRobots)
                            } else {
                                cur.revokedProjectRobots
                            }
                            AccessConfig(
                                roles = nextRoles,
                                actors = (req.actors ?: cur.actors).withChanges(req.setActors.orEmpty()) { it.isEmpty() },
                                projects = nextProjects,
                                privateProjects = req.privateProjects?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet()
                                    ?: cur.privateProjects,
                                revokedProjectRobots = nextRevoked,
                            )
                        }
                        else -> {
                            call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid","message":"roles, actors, projects, or yaml required"}""")
                            return@requireMember
                        }
                    }
                    // A page opened before the rename sends the old name, and knows neither "visitor" nor its permissions.
                    val fromOldPage = req.roles != null &&
                        req.roles.keys.any { it.trim().equals(Roles.OLD_CONTRIBUTOR, ignoreCase = true) } &&
                        req.roles.keys.none { it.trim().equals(Roles.CONTRIBUTOR, ignoreCase = true) }
                    val nextConfig = if (fromOldPage) upgradedToContributor(asked) else asked.withCurrentRoleNames()
                    val knownMembers = runCatching { membersProvider?.invoke().orEmpty() }.getOrDefault(emptyList())
                    if (!hasRemainingAdmin(nextConfig, knownMembers, p.member)) {
                        val err = buildJsonObject {
                            put("error", "no_admin_remaining")
                            put("message", "Cannot save: this change would leave nobody with admin access. Keep at least one admin so nobody is locked out.")
                        }
                        call.respondJson(HttpStatusCode.BadRequest, CoreJson.encodeToString(err))
                        return@requireMember
                    }
                    val unknownRoles = findUnknownRoles(nextConfig)
                    if (unknownRoles.isNotEmpty()) {
                        val err = buildJsonObject {
                            put("error", "invalid_role")
                            put("unknown_roles", buildJsonArray { unknownRoles.forEach { add(JsonPrimitive(it)) } })
                            put("message", "unknown role(s): ${unknownRoles.joinToString(", ")}")
                        }
                        call.respondJson(HttpStatusCode.BadRequest, CoreJson.encodeToString(err))
                        return@requireMember
                    }
                    val escalationError = checkNoPrivilegeEscalation(
                        caller = p.member,
                        before = cur,
                        after = nextConfig,
                        knownMembers = knownMembers,
                    )
                    if (escalationError != null) {
                        val (code, msg) = escalationError
                        val err = buildJsonObject {
                            put("error", code)
                            put("message", msg)
                        }
                        call.respondJson(HttpStatusCode.Forbidden, CoreJson.encodeToString(err))
                        return@requireMember
                    }
                    if (cur.privateProjects != nextConfig.privateProjects && !can(p.member.id, p.member.role, Permission.PROJECTS_VISIBILITY)) {
                        call.respondJson(
                            HttpStatusCode.Forbidden,
                            """{"error":"forbidden","permission":"PROJECTS_VISIBILITY","message":"PROJECTS_VISIBILITY permission required to change project visibility"}""",
                        )
                        return@requireMember
                    }
                    // Not changed here, as only an admin may: see PUT /api/access/sign-in.
                    val saved = saveConfigLocked(nextConfig.copy(openSignIn = cur.openSignIn), p.member.id)
                    call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(encodeConfigJson(saved)))
                }
            }
        }
    }

    /**
     * Enforces DS-91 non-escalation: nobody can grant or revoke a permission they do not hold themselves
     * (via role definitions, global actor role assignments, or project-scoped role assignments), and
     * non-admins cannot change their own role.
     */
    private suspend fun checkNoPrivilegeEscalation(
        caller: Member,
        before: AccessConfig,
        after: AccessConfig,
        knownMembers: List<Member>,
    ): Pair<String, String>? {
        val callerGlobal = effectivePermissions(caller.id, caller.role, project = null)
        if (Permission.ADMIN in callerGlobal) return null

        fun expand(perms: Set<Permission>): Set<Permission> =
            if (Permission.ADMIN in perms) Permission.entries.toSet() else perms

        fun permsOfRoles(cfg: AccessConfig, roleNames: List<String>): Set<Permission> {
            val out = linkedSetOf<Permission>()
            for (r in roleNames) {
                val p = cfg.permissionsOf(r) ?: cfg.roles["default"] ?: AccessConfig.DEFAULT.roles["default"].orEmpty()
                out += expand(p)
            }
            return out
        }

        // 1. Non-admins cannot change their own global or project-scoped roles.
        val prevSelfGlobal = before.actors.entries.firstOrNull { it.key.equals(caller.id, ignoreCase = true) }?.value.orEmpty()
        val nextSelfGlobal = after.actors.entries.firstOrNull { it.key.equals(caller.id, ignoreCase = true) }?.value.orEmpty()
        if (prevSelfGlobal != nextSelfGlobal) {
            return "cannot_change_own_role" to "You cannot change your own role."
        }
        val allProjKeys = (before.projects.keys + after.projects.keys).map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        for (proj in allProjKeys) {
            val prevMap = before.projects.entries.firstOrNull { it.key.equals(proj, ignoreCase = true) }?.value.orEmpty()
            val nextMap = after.projects.entries.firstOrNull { it.key.equals(proj, ignoreCase = true) }?.value.orEmpty()
            val prevSelfProj = prevMap.entries.firstOrNull { it.key.equals(caller.id, ignoreCase = true) }?.value.orEmpty()
            val nextSelfProj = nextMap.entries.firstOrNull { it.key.equals(caller.id, ignoreCase = true) }?.value.orEmpty()
            if (prevSelfProj != nextSelfProj) {
                return "cannot_change_own_role" to "You cannot change your own role on project '$proj'."
            }
        }

        // 2. Role definition edits: cannot grant or revoke any permission the caller does not hold.
        for (roleName in (before.roles.keys + after.roles.keys)) {
            val b = expand(before.roles[roleName].orEmpty())
            val a = expand(after.roles[roleName].orEmpty())
            if (b == a) continue
            val changed = (b - a) + (a - b)
            val disallowed = changed.firstOrNull { it !in callerGlobal }
            if (disallowed != null) {
                return "privilege_escalation" to "Cannot grant or revoke permission ${disallowed.name} because you do not hold it."
            }
        }

        // 3. Global actor role assignments: cannot give or remove a role that changes permissions the caller does not hold.
        val memberRoles = knownMembers.associate { it.id.lowercase() to it.role.trim().ifEmpty { "default" } }
        val allActors = (before.actors.keys + after.actors.keys).toSet()
        for (actorId in allActors) {
            val prevList = before.actors[actorId].orEmpty()
            val nextList = after.actors[actorId].orEmpty()
            if (prevList == nextList) continue
            val fallback = listOf(memberRoles[actorId.lowercase()] ?: "default")
            val b = permsOfRoles(before, prevList.ifEmpty { fallback })
            val a = permsOfRoles(after, nextList.ifEmpty { fallback })
            val changed = (b - a) + (a - b)
            val disallowed = changed.firstOrNull { it !in callerGlobal }
            if (disallowed != null) {
                return "privilege_escalation" to "Cannot change @$actorId's role: permission ${disallowed.name} cannot be granted or revoked by you."
            }
        }

        // 4. Project-scoped actor role assignments.
        for (proj in allProjKeys) {
            val prevMap = before.projects.entries.firstOrNull { it.key.equals(proj, ignoreCase = true) }?.value.orEmpty()
            val nextMap = after.projects.entries.firstOrNull { it.key.equals(proj, ignoreCase = true) }?.value.orEmpty()
            if (prevMap == nextMap) continue
            val callerProjPerms = effectivePermissions(caller.id, caller.role, project = proj)
            val allowedSet = if (Permission.ADMIN in callerProjPerms) Permission.entries.toSet() else callerProjPerms
            for (actorId in (prevMap.keys + nextMap.keys)) {
                val prevList = prevMap[actorId].orEmpty()
                val nextList = nextMap[actorId].orEmpty()
                if (prevList == nextList) continue
                val b = permsOfRoles(before, prevList)
                val a = permsOfRoles(after, nextList)
                val changed = (b - a) + (a - b)
                val disallowed = changed.firstOrNull { it !in allowedSet }
                if (disallowed != null) {
                    return "privilege_escalation" to "Cannot change @$actorId's role on project '$proj': permission ${disallowed.name} cannot be granted or revoked by you."
                }
            }
        }
        return null
    }

    companion object {
        const val ACCESS_YAML_PATH = "config/access.yaml"
        private const val SAVED_CONFIG_UNREAD = "The saved roles could not be read from GitHub yet, so nothing was changed. Try again in a moment."

        private const val VISITOR_ROLE_UNFIT = "People who sign in by themselves become visitors. The Visitor role is missing, or what its people send in needs no approval. Change that under Roles first."

        /** Why nobody can become a visitor by signing in: the role is "gone", or it is "trusted" and no longer keeps them apart. */
        private fun visitorRoleProblem(cfg: AccessConfig): String? {
            val perms = cfg.permissionsOf(Roles.VISITOR) ?: return "gone"
            return if (AccessConfig.isTrusted(perms)) "trusted" else null
        }

        private fun maySignUp(cfg: AccessConfig): Boolean = cfg.openSignIn && visitorRoleProblem(cfg) == null

        fun parsePermission(name: String): Permission? {
            val clean = name.trim().uppercase()
            return Permission.entries.firstOrNull { it.name == clean }
        }

        /**
         * Projects [cfg] into the exact `roles` and `actors` boolean permission maps evaluated by
         * `deploy/firestore.rules` (`sys/access`) so live Firestore reads match [AccessControl]
         * for every role, custom role, and actor override (DS-84).
         */
        fun firestoreAccessSummary(cfg: AccessConfig): Pair<Map<String, Map<String, Boolean>>, Map<String, Map<String, Boolean>>> {
            fun flagsOf(granted: Set<Permission>): Map<String, Boolean> {
                val perms = AccessConfig.effectiveForPerson(granted)
                val admin = Permission.ADMIN in perms
                return mapOf(
                    "admin" to admin,
                    "trusted" to AccessConfig.isTrusted(perms),
                    "projects_read" to (admin || Permission.PROJECTS_READ in perms),
                    "backlog_read" to (admin || Permission.BACKLOG_READ in perms),
                    "channels_read_public" to (admin || Permission.CHANNELS_READ_PUBLIC in perms),
                )
            }
            val roleFlags = linkedMapOf<String, Map<String, Boolean>>()
            for ((roleName, perms) in cfg.roles) {
                roleFlags[roleName] = flagsOf(perms)
            }
            // A sign-in token keeps the old name until it is renewed, and the rules look the role up by it.
            roleFlags[Roles.CONTRIBUTOR]?.let { flags -> roleFlags.getOrPut(Roles.OLD_CONTRIBUTOR) { flags } }
            val actorFlags = linkedMapOf<String, Map<String, Boolean>>()
            for ((actorId, roleNames) in cfg.actors) {
                val union = linkedSetOf<Permission>()
                for (r in roleNames) {
                    val perms = cfg.permissionsOf(r) ?: cfg.roles["default"] ?: AccessConfig.DEFAULT.roles["default"].orEmpty()
                    union += perms
                }
                actorFlags[actorId] = flagsOf(union)
            }
            return roleFlags to actorFlags
        }

        /** [firestoreAccessSummary] as the plain fields of `sys/access`; the Firestore client encodes them. */
        fun firestoreAccessFields(cfg: AccessConfig, removed: Collection<String> = emptyList()): JsonObject {
            val (roles, known) = firestoreAccessSummary(cfg)
            val nothing = firestoreAccessSummary(AccessConfig(roles = mapOf("none" to emptySet()))).first.getValue("none")
            val actors = known + removed.associateWith { nothing }
            fun plain(flags: Map<String, Map<String, Boolean>>) =
                JsonObject(flags.mapValues { (_, own) -> JsonObject(own.mapValues { (_, on) -> JsonPrimitive(on) }) })
            return JsonObject(mapOf("roles" to plain(roles), "actors" to plain(actors)))
        }

        /**
         * Returns every role name referenced in [cfg.actors] or [cfg.projects] that is not defined
         * in [cfg.roles] (case-insensitive), deduplicated while preserving first-seen order.
         */
        fun findUnknownRoles(cfg: AccessConfig): List<String> {
            val defined = cfg.roles.keys
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()
            val unknown = linkedMapOf<String, String>()
            for ((_, roleList) in cfg.actors) {
                for (raw in roleList) {
                    val clean = raw.trim()
                    if (clean.isEmpty()) continue
                    val key = clean.lowercase()
                    if (key !in defined && key !in unknown) unknown[key] = clean
                }
            }
            for ((_, actorMap) in cfg.projects) {
                for ((_, roleList) in actorMap) {
                    for (raw in roleList) {
                        val clean = raw.trim()
                        if (clean.isEmpty()) continue
                        val key = clean.lowercase()
                        if (key !in defined && key !in unknown) unknown[key] = clean
                    }
                }
            }
            return unknown.values.toList()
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
            appendLine("version: 3")
            if (cfg.openSignIn) appendLine("open_sign_in: true")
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
            if (cfg.revokedProjectRobots.isNotEmpty()) {
                appendLine("revoked_project_robots:")
                for ((projId, ids) in cfg.revokedProjectRobots) {
                    val safeProj = safeYamlToken(projId)
                    val safeIds = ids.map(::safeYamlToken).filter { it.isNotEmpty() }.sorted()
                    if (safeProj.isEmpty() || safeIds.isEmpty()) continue
                    appendLine("  $safeProj: [${safeIds.joinToString(", ")}]")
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
            val revokedProjectRobots = linkedMapOf<String, MutableSet<String>>()
            var openSignIn = false
            var version = 1
            var section = "" // "roles" | "actors" | "projects" | "private_projects" | "revoked_project_robots"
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
                        trimmed.startsWith("version:") -> {
                            version = trimmed.removePrefix("version:").trim().toIntOrNull() ?: 1
                            section = ""; currentKey = ""; currentProject = ""; projectIndent = -1
                            continue
                        }
                        trimmed.startsWith("open_sign_in:") -> {
                            openSignIn = trimmed.removePrefix("open_sign_in:").trim() == "true"
                            section = ""; currentKey = ""; currentProject = ""; projectIndent = -1
                            continue
                        }
                        trimmed == "roles:" -> { section = "roles"; currentKey = ""; currentProject = ""; projectIndent = -1; continue }
                        trimmed == "actors:" -> { section = "actors"; currentKey = ""; currentProject = ""; projectIndent = -1; continue }
                        trimmed == "projects:" -> { section = "projects"; currentKey = ""; currentProject = ""; projectIndent = -1; continue }
                        trimmed == "revoked_project_robots:" -> { section = "revoked_project_robots"; currentKey = ""; currentProject = ""; projectIndent = -1; continue }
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
                        "revoked_project_robots" -> revokedProjectRobots.getOrPut(currentKey.lowercase()) { linkedSetOf() }.add(item)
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
                        "revoked_project_robots" -> {
                            currentKey = k.lowercase()
                            val set = revokedProjectRobots.getOrPut(currentKey) { linkedSetOf() }
                            set += parseInlineList(v)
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
            if (version < 2) {
                // Backward compatibility (DS-91): roles saved before granular split keep permissions that used to bundle with WIKI_WRITE / CHANNELS_POST_PUBLIC.
                for ((_, perms) in roles) {
                    if (Permission.WIKI_WRITE in perms) {
                        perms += Permission.WIKI_MOVE
                    }
                    if (Permission.CHANNELS_POST_PUBLIC in perms) {
                        perms += Permission.CHANNELS_CREATE_PUBLIC
                        perms += Permission.CHANNELS_TOPIC_WRITE
                        perms += Permission.CHANNELS_PIN
                        perms += Permission.SUBSCRIPTIONS_MANAGE
                    }
                }
            }
            val parsed = AccessConfig(
                roles = roles.mapValues { it.value.toSet() },
                actors = actors.mapValues { it.value.distinct() },
                projects = projects.mapValues { (_, m) -> m.mapValues { (_, l) -> l.distinct() } },
                privateProjects = privateProjects.toSet(),
                revokedProjectRobots = revokedProjectRobots.mapValues { it.value.toSet() },
                openSignIn = openSignIn,
            )
            return if (version < 3) upgradedToContributor(parsed) else parsed.withCurrentRoleNames()
        }

        /**
         * Brings a config saved before DS-105 up to date: "member" becomes "contributor" with the same permissions
         * and people, and "visitor" is added. From version 3 on the file is as somebody left it, so a deleted
         * visitor role stays deleted.
         */
        internal fun upgradedToContributor(cfg: AccessConfig): AccessConfig {
            if (cfg.roles.isEmpty()) return cfg
            fun named(name: String) = cfg.roles.keys.firstOrNull { it.trim().equals(name, ignoreCase = true) }
            // A role somebody had already called "contributor" must not take over the members, nor they it.
            val taken = named(Roles.CONTRIBUTOR)?.takeIf { named(Roles.OLD_CONTRIBUTOR) != null }
            val renamed = (if (taken != null) cfg.renameRole(taken, "custom $taken") else cfg).withCurrentRoleNames()
            // These two needed no permission before, so every saved role could do them.
            // Contributors were trusted all along, and without approved items they could no longer chat.
            val roles = renamed.roles.mapValues { (name, perms) ->
                val before = perms + Permission.CHANNELS_POST_PRIVATE + Permission.REACTIONS_WRITE
                if (name == Roles.CONTRIBUTOR && named(Roles.OLD_CONTRIBUTOR) != null) before + Permission.ITEMS_CREATE_APPROVED else before
            }
            if (named(Roles.VISITOR) != null) return renamed.copy(roles = roles)
            return renamed.copy(roles = roles + (Roles.VISITOR to AccessConfig.DEFAULT.roles.getValue(Roles.VISITOR)))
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
