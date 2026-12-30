package space.ditto.server.core

import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.git.FIRST_LOAD_WAIT
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitHubConflictException
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.git.REFRESH_WAIT
import space.ditto.server.core.git.SAVE_WAIT
import kotlin.concurrent.Volatile

/** A link to a page the team uses, as a button at the top of Overview. [icon] is the name of a symbol, or empty. */
@Serializable
data class WorkspaceButton(val name: String, val url: String, val icon: String = "")

/** The buttons, and the version of the file they come from. */
data class WorkspaceButtons(val buttons: List<WorkspaceButton> = emptyList(), val sha: String = "")

@Serializable
private data class PutButtonsReq(
    @SerialName("base_sha") val baseSha: String,
    val buttons: List<WorkspaceButton>,
)

class ButtonsException(val status: HttpStatusCode, val code: String, message: String) : IllegalStateException(message)

/**
 * The workspace's own buttons, the same for everyone, in `config/buttons.yaml` of the data repo or of a local vault.
 * There are none until an admin adds some.
 */
class WorkspaceButtonsService(
    private val github: GitHubClient? = null,
    private val localVaultDir: String? = null,
    private val accessControl: AccessControl = AccessControl(),
    private val cacheTtlMillis: Long = 60_000L,
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val git: GitWorker = GitWorker.shared,
) {
    private class Loaded(val file: WorkspaceButtons, val fromGit: Boolean = false, val atMillis: Long = 0L)

    private val refresh = SingleFlight(git.scope)
    private val saveMutex = Mutex()

    @Volatile
    private var loaded = Loaded(WorkspaceButtons())

    private fun localFile(): String? = localVaultDir?.trimEnd('/', '\\')?.takeIf { it.isNotBlank() }?.let { "$it/$PATH" }

    /** The buttons as they are now, or null while the saved ones could not be read yet. */
    suspend fun current(): WorkspaceButtons? {
        localFile()?.let { path ->
            val raw = readFileBytes(path)?.decodeToString() ?: return if (fileExists(path)) null else WorkspaceButtons()
            return WorkspaceButtons(parse(raw), localSha(raw))
        }
        val gh = github ?: return loaded.file
        val cur = loaded
        val fresh = if (cur.fromGit) refresh.coolingDown || nowMillis() - cur.atMillis < cacheTtlMillis else refresh.stalledRecently
        if (!fresh) refresh.run(if (cur.fromGit) REFRESH_WAIT else FIRST_LOAD_WAIT) { reload(gh) }
        return loaded.takeIf { it.fromGit }?.file
    }

    private suspend fun reload(gh: GitHubClient) {
        val before = loaded
        val now = nowMillis()
        val file = gh.getFile(PATH)
        // Buttons saved while the file was being read are newer than the file.
        if (loaded === before) loaded = Loaded(WorkspaceButtons(parse(file?.content.orEmpty()), file?.sha.orEmpty()), fromGit = true, atMillis = now)
    }

    /** Replaces the buttons. Fails when they are no longer at [baseSha], so that nobody undoes another's change unseen. */
    suspend fun save(buttons: List<WorkspaceButton>, baseSha: String, authorId: String): WorkspaceButtons = saveMutex.withLock {
        val clean = buttons.map(::checked)
        if (clean.size > MAX_BUTTONS) throw ButtonsException(HttpStatusCode.BadRequest, "invalid", "There can be at most $MAX_BUTTONS buttons.")
        val cur = current()
            ?: throw ButtonsException(HttpStatusCode.ServiceUnavailable, "unread", "The saved buttons could not be read yet, so nothing was changed. Try again in a moment.")
        if (cur.sha != baseSha) throw stale()
        val content = render(clean)
        val path = localFile()
        val gh = github
        when {
            path != null -> {
                ensureDir(path.substringBeforeLast('/'))
                if (!writeFileBytes(path, content.encodeToByteArray())) error("cannot write $PATH")
                WorkspaceButtons(clean, localSha(content))
            }
            gh != null -> {
                val saved = git.runQueued("save $PATH", SAVE_WAIT) {
                    val sha = gh.putFile(path = PATH, content = content, message = "overview: update buttons by $authorId", sha = cur.sha.ifEmpty { null })
                    WorkspaceButtons(clean, sha).also { loaded = Loaded(it, fromGit = true, atMillis = nowMillis()) }
                } ?: throw ButtonsException(HttpStatusCode.GatewayTimeout, "slow", "GitHub is slow to answer. The buttons are still being saved.")
                saved.getOrElse {
                    if (it !is GitHubConflictException) throw it
                    loaded = Loaded(loaded.file)
                    throw stale()
                }
            }
            else -> WorkspaceButtons(clean, localSha(content)).also { loaded = Loaded(it) }
        }
    }

    private fun stale() = ButtonsException(HttpStatusCode.Conflict, "stale", "Somebody else changed the buttons. Close this and open it again to see them.")

    private fun checked(b: WorkspaceButton): WorkspaceButton {
        val name = b.name.trim()
        if (name.isEmpty() || name.length > MAX_NAME || name.any { it.isISOControl() }) {
            throw ButtonsException(HttpStatusCode.BadRequest, "invalid", "A button needs a name of at most $MAX_NAME characters.")
        }
        val url = SecurityValidators.safeUrl(b.url)?.takeIf { it.length <= MAX_URL }
            ?: throw ButtonsException(HttpStatusCode.BadRequest, "invalid", "“$name” needs an address that starts with https://, http://, mailto: or /.")
        val icon = b.icon.trim()
        if (icon.isNotEmpty() && !ICON.matches(icon)) throw ButtonsException(HttpStatusCode.BadRequest, "invalid", "“$name” has an icon that isn't one of ours.")
        return WorkspaceButton(name, url, icon)
    }

    /** What `GET /api/overview` says about the buttons. Null while they are not known, and for people from outside. */
    suspend fun forOverview(actorId: String, role: String): JsonObject? {
        if (!accessControl.isTrusted(actorId, role)) return null
        return runCatching { current() }.getOrNull()?.let(::toJson)
    }

    private fun toJson(b: WorkspaceButtons): JsonObject = buildJsonObject {
        put("sha", b.sha)
        put("buttons", buildJsonArray {
            b.buttons.forEach { add(buildJsonObject { put("name", it.name); put("url", it.url); put("icon", it.icon) }) }
        })
    }

    fun install(routing: Routing, verifier: SessionVerifier) {
        routing.get("/api/overview/buttons") {
            call.requireMember(verifier) { p ->
                // They are the team's own addresses, so people from outside do not see them.
                if (!accessControl.isTrusted(p.member.id, p.member.role)) {
                    return@requireMember call.respondJson(HttpStatusCode.Forbidden, """{"error":"forbidden"}""")
                }
                val b = runCatching { current() }.getOrNull()
                    ?: return@requireMember call.respondJson(HttpStatusCode.ServiceUnavailable, """{"error":"unread","message":"The buttons could not be read yet."}""")
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(toJson(b)))
            }
        }
        routing.put("/api/overview/buttons") {
            call.requireMember(verifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.ADMIN)) return@requireMember
                val raw = call.receiveBoundedText(MAX_BODY)
                val req = raw?.let { runCatching { CoreJson.decodeFromString<PutButtonsReq>(it) }.getOrNull() }
                val (status, body) = try {
                    if (req == null) throw ButtonsException(HttpStatusCode.BadRequest, "invalid", "The request could not be read.")
                    HttpStatusCode.OK to toJson(save(req.buttons, req.baseSha, p.member.id))
                } catch (e: ButtonsException) {
                    e.status to buildJsonObject { put("error", e.code); put("message", e.message) }
                }
                call.respondJson(status, CoreJson.encodeToString(body))
            }
        }
    }

    companion object {
        const val PATH = "config/buttons.yaml"
        private const val MAX_BUTTONS = 24
        private const val MAX_NAME = 40
        private const val MAX_URL = 2000
        private const val MAX_BODY = 128 * 1024
        private val ICON = Regex("[a-z0-9_]{1,40}")

        private fun localSha(raw: String) = "local-${raw.hashCode()}"

        fun render(buttons: List<WorkspaceButton>): String = buildString {
            appendLine("# The buttons at the top of Overview, in their order.")
            if (buttons.isEmpty()) appendLine("buttons: []") else appendLine("buttons:")
            for (b in buttons) {
                appendLine("  - name: ${GitHubBacklogStore.yamlQuoteIfNeeded(b.name)}")
                appendLine("    url: ${GitHubBacklogStore.yamlQuoteIfNeeded(b.url)}")
                if (b.icon.isNotEmpty()) appendLine("    icon: ${b.icon}")
            }
        }

        /** Reads [render]'s format, also when it was written by hand. Leaves out buttons without a name or with an unsafe address. */
        fun parse(raw: String): List<WorkspaceButton> {
            val found = mutableListOf<MutableMap<String, String>>()
            for (line in raw.lines()) {
                var text = line.trim()
                if (text.startsWith("#")) continue
                if (text == "-" || text.startsWith("- ")) {
                    found += mutableMapOf()
                    text = text.removePrefix("-").trim()
                }
                val colon = text.indexOf(':')
                if (colon > 0) found.lastOrNull()?.put(text.substring(0, colon).trim(), GitHubBacklogStore.unquote(text.substring(colon + 1).trim()))
            }
            return found.mapNotNull { b ->
                val name = b["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val url = b["url"]?.let { SecurityValidators.safeUrl(it) } ?: return@mapNotNull null
                WorkspaceButton(name, url, b["icon"].orEmpty().trim().takeIf(ICON::matches).orEmpty())
            }.take(MAX_BUTTONS)
        }
    }
}
