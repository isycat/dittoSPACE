package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.gcp.DocumentStore
import space.ditto.server.core.gcp.TokenProvider
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Stores and fires Claude routine wake triggers (`DS_WAKE_SECRET` + Firestore `sys/wake_tasks`).
 *
 * Security invariants:
 * - Fire tokens (`sk-ant-oat01-...`) live ONLY in GCP Secret Manager (`DS_WAKE_SECRET`),
 *   never in Firestore or files.
 * - Fire URLs are strictly validated to `https://api.anthropic.com/v1/claude_code/routines/trig_.../fire`
 *   so untrusted input can never redirect requests to another host.
 * - On cold start, migrates legacy `wake_tasks:` and `runtime_wake_tasks:` fire URLs from
 *   `DS_STATE_GCS` (`state.yaml`) so previously configured Claude coordinators stay wakeable.
 */
@OptIn(ExperimentalEncodingApi::class)
class ClaudeWakeStore(
    private val http: HttpClient? = null,
    private val secretResource: String = "",
    private val tokenProvider: TokenProvider? = null,
    private val firestore: DocumentStore? = null,
    private val legacyStateLoader: (suspend () -> String?)? = null,
    /** Where the link in a wake points. */
    private val publicOrigin: String = "https://dittospace.example.com",
    private val secretManagerBase: String = "https://secretmanager.googleapis.com",
    private val fireOverride: (suspend (fireUrl: String, token: String, text: String) -> Result<String>)? = null,
) {
    private val mutex = Mutex()
    private val saveMutex = Mutex()
    private var loaded = false

    /** Coordinator ID -> Anthropic routine fire URL. */
    private val coordinatorFireUrls = linkedMapOf<String, String>()
    /** Runtime ID -> fallback Anthropic routine fire URL. */
    private val runtimeFireUrls = linkedMapOf<String, String>()
    /** Secret Manager key (`coordinator:<id>` or `runtime:<id>`) -> routine fire token. */
    private val secretTokens = linkedMapOf<String, String>()

    private val cleanSecretResource: String = secretResource.trim().trimEnd('/')

    private suspend fun ensureLoaded() {
        mutex.withLock {
            if (loaded) return
        }
        load().onFailure { println("wake tasks: could not read them: ${it.message}") }
    }

    /** Reads everything again. A failed read leaves what is in memory and is tried again at the next call. */
    private suspend fun load(): Result<Unit> = runCatching {
        val fetchedTokens = fetchSecretTokens()
        val (fsCoords, fsRuntimes) = fetchFirestoreFireUrls()
        val (legacyCoords, legacyRuntimes) = fetchLegacyStateFireUrls()

        mutex.withLock {
            secretTokens.putAll(fetchedTokens)
            for ((k, v) in legacyCoords) if (k !in coordinatorFireUrls) coordinatorFireUrls[k] = v
            coordinatorFireUrls.putAll(fsCoords)
            for ((k, v) in legacyRuntimes) if (k !in runtimeFireUrls) runtimeFireUrls[k] = v
            runtimeFireUrls.putAll(fsRuntimes)
            loaded = true
        }
    }

    /** False while the stored tokens cannot be read: then nothing is known about any wake task. */
    suspend fun isReadable(): Boolean {
        ensureLoaded()
        return mutex.withLock { loaded }
    }

    suspend fun hasCoordinatorWakeTask(coordinatorId: String): Boolean {
        ensureLoaded()
        val id = coordinatorId.trim()
        if (id.isEmpty()) return false
        return mutex.withLock {
            val url = coordinatorFireUrls[id].orEmpty()
            val tok = secretTokens["coordinator:$id"].orEmpty()
            isValidFireUrl(url) && tok.isNotBlank()
        }
    }

    suspend fun coordinatorTrigger(coordinatorId: String): String? {
        ensureLoaded()
        val id = coordinatorId.trim()
        if (id.isEmpty()) return null
        return mutex.withLock {
            coordinatorFireUrls[id]?.let(::extractTriggerId)
        }
    }

    suspend fun saveCoordinatorWakeTask(coordinatorId: String, fireUrl: String, token: String): String = saveMutex.withLock {
        val safeId = SecurityValidators.safePathSegment(coordinatorId.trim())
            ?: throw IllegalArgumentException("invalid coordinator id")
        val cleanUrl = fireUrl.trim()
        val cleanToken = token.trim()
        require(isValidFireUrl(cleanUrl)) { "fire_url must be https://api.anthropic.com/v1/claude_code/routines/trig_.../fire" }
        requireToken(cleanToken)
        reloadBeforeSaving()

        val nextTokens = mutex.withLock {
            LinkedHashMap(secretTokens).apply { put("coordinator:$safeId", cleanToken) }
        }
        persistSecretTokens(nextTokens)

        val nextCoordUrls = mutex.withLock {
            secretTokens["coordinator:$safeId"] = cleanToken
            coordinatorFireUrls[safeId] = cleanUrl
            LinkedHashMap(coordinatorFireUrls) to LinkedHashMap(runtimeFireUrls)
        }
        persistFirestoreFireUrls(nextCoordUrls.first, nextCoordUrls.second)
        extractTriggerId(cleanUrl).orEmpty()
    }

    suspend fun saveRuntimeWakeTask(runtimeId: String, fireUrl: String, token: String): String = saveMutex.withLock {
        val safeId = SecurityValidators.safePathSegment(runtimeId.trim())
            ?: throw IllegalArgumentException("invalid runtime id")
        val cleanUrl = fireUrl.trim()
        val cleanToken = token.trim()
        require(isValidFireUrl(cleanUrl)) { "fire_url must be https://api.anthropic.com/v1/claude_code/routines/trig_.../fire" }
        requireToken(cleanToken)
        reloadBeforeSaving()

        val nextTokens = mutex.withLock {
            LinkedHashMap(secretTokens).apply { put("runtime:$safeId", cleanToken) }
        }
        persistSecretTokens(nextTokens)

        val nextUrls = mutex.withLock {
            secretTokens["runtime:$safeId"] = cleanToken
            runtimeFireUrls[safeId] = cleanUrl
            LinkedHashMap(coordinatorFireUrls) to LinkedHashMap(runtimeFireUrls)
        }
        persistFirestoreFireUrls(nextUrls.first, nextUrls.second)
        extractTriggerId(cleanUrl).orEmpty()
    }

    private fun requireToken(token: String) {
        require(token.isNotBlank()) { "token is required" }
        // Never repeat what was pasted: this message is shown and logged.
        require(TOKEN_RE.matches(token)) { "that is not a token: copy the token itself from Claude, without spaces or a URL" }
    }

    /** All tokens are stored together, so a save that starts from an incomplete set would delete the others. */
    private suspend fun reloadBeforeSaving() {
        load().onFailure { throw IllegalStateException("the stored wake tokens could not be read, so nothing was saved. Try again in a minute") }
    }

    /**
     * Sends wake [wakeId], with the messages in [batch], through [coordinatorId]'s own wake task. There is no
     * fallback to the runtime's relay task: that run cannot reach a project coordinator. Returns the id of the session
     * that Claude started for it, or "" when its answer names none.
     */
    suspend fun fireCoordinator(coordinatorId: String, wakeId: String, batch: List<WakeDelivery>, lineStart: String): Result<String> {
        ensureLoaded()
        val cid = coordinatorId.trim()
        val (url, token) = mutex.withLock {
            coordinatorFireUrls[cid].orEmpty() to secretTokens["coordinator:$cid"].orEmpty()
        }
        if (!isValidFireUrl(url) || token.isBlank()) {
            return Result.failure(IllegalStateException("no wake task: the coordinator has not set one up"))
        }
        return fireRoutine(url, token, WakeText.claudeLine(wakeId, batch, publicOrigin, lineStart))
    }

    private suspend fun fireRoutine(fireUrl: String, token: String, text: String): Result<String> {
        if (!isValidFireUrl(fireUrl)) {
            return Result.failure(IllegalArgumentException("invalid Anthropic routine fire URL"))
        }
        fireOverride?.let { return it(fireUrl, token, text) }
        val client = http ?: return Result.failure(IllegalStateException("no HTTP client available"))
        return runCatching {
            val payload = buildJsonObject { put("text", text) }
            val resp = client.post(fireUrl) {
                header(HttpHeaders.Authorization, "Bearer $token")
                header("anthropic-version", ANTHROPIC_VERSION)
                contentType(ContentType.Application.Json)
                setBody(CoreJson.encodeToString(payload))
            }
            val body = resp.bodyAsText().take(4096)
            if (resp.status.value !in 200..299) {
                error("$FIRE_FAILED${resp.status.value}: ${body.take(400)}")
            }
            runIdIn(body).ifEmpty {
                println("wake: Claude's answer names no run that dittoSPACE knows: ${shapeOf(body)}")
                ""
            }
        }.recoverCatching { e ->
            // The reason is stored and shown on the website.
            throw IllegalStateException(e.message.orEmpty().replace(token, "[token]"))
        }
    }

    private suspend fun fetchSecretTokens(): Map<String, String> {
        val client = http ?: return emptyMap()
        val tp = tokenProvider ?: return emptyMap()
        if (cleanSecretResource.isBlank()) return emptyMap()
        val tok = tp.accessToken()
        val resp = client.get("${secretManagerBase.trimEnd('/')}/v1/$cleanSecretResource/versions/latest:access") {
            header(HttpHeaders.Authorization, "Bearer $tok")
        }
        // Nothing was saved yet.
        if (resp.status == HttpStatusCode.NotFound) return emptyMap()
        if (resp.status != HttpStatusCode.OK) error("Secret Manager access failed: HTTP ${resp.status.value}")
        // A parser's own message could quote the tokens.
        return runCatching {
            val root = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject
            val b64 = root["payload"]?.jsonObject?.get("data")?.jsonPrimitive?.content.orEmpty()
            val mapObj = CoreJson.parseToJsonElement(Base64.decode(b64).decodeToString()).jsonObject
            buildMap {
                for ((k, v) in mapObj) {
                    val s = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (k.isNotBlank() && s.isNotBlank()) put(k, s)
                }
            }
        }.getOrElse { error("Secret Manager answered with something unreadable") }
    }

    private suspend fun persistSecretTokens(tokens: Map<String, String>) {
        if (cleanSecretResource.isBlank()) return
        val client = http ?: error("Secret Manager HTTP client unavailable")
        val tp = tokenProvider ?: error("Secret Manager token provider unavailable")
        val tok = tp.accessToken()
        val jsonObj = buildJsonObject {
            for ((k, v) in tokens) put(k, v)
        }
        val encoded = Base64.encode(CoreJson.encodeToString(jsonObj).encodeToByteArray())
        val body = buildJsonObject {
            put("payload", buildJsonObject { put("data", encoded) })
        }
        val resp = client.post("${secretManagerBase.trimEnd('/')}/v1/$cleanSecretResource:addVersion") {
            header(HttpHeaders.Authorization, "Bearer $tok")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        if (resp.status.value !in 200..299) {
            error("Secret Manager addVersion failed: HTTP ${resp.status.value}")
        }
    }

    private suspend fun fetchFirestoreFireUrls(): Pair<Map<String, String>, Map<String, String>> {
        val fs = firestore ?: return emptyMap<String, String>() to emptyMap()
        val doc = fs.getDocument(DOC_WAKE_TASKS) ?: return emptyMap<String, String>() to emptyMap()
        fun readMap(field: String): Map<String, String> {
            val obj = doc.fields[field] as? JsonObject ?: return emptyMap()
            return buildMap {
                for ((k, v) in obj) {
                    val url = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (k.isNotBlank() && isValidFireUrl(url)) put(k, url)
                }
            }
        }
        return readMap("coordinators") to readMap("runtimes")
    }

    private suspend fun persistFirestoreFireUrls(
        coordUrls: Map<String, String>,
        runtimeUrls: Map<String, String>,
    ) {
        val fs = firestore ?: return
        val fields = buildJsonObject {
            put("coordinators", buildJsonObject {
                for ((k, v) in coordUrls) put(k, v)
            })
            put("runtimes", buildJsonObject {
                for ((k, v) in runtimeUrls) put(k, v)
            })
        }
        fs.patchDocument(DOC_WAKE_TASKS, fields)
    }

    private suspend fun fetchLegacyStateFireUrls(): Pair<Map<String, String>, Map<String, String>> {
        val loader = legacyStateLoader ?: return emptyMap<String, String>() to emptyMap()
        val raw = runCatching { loader() }.getOrNull().orEmpty()
        if (raw.isBlank()) return emptyMap<String, String>() to emptyMap()
        return parseLegacyWakeTasksYaml(raw)
    }

    companion object {
        private val RUN_ID = Regex("^(?:session|cse)_([A-Za-z0-9]+)$")

        /**
         * The run that [body], Claude's answer to a wake, names, as `session_...`: the form that its page on claude.ai has.
         * Claude also writes the same run as `cse_...`. Empty when it names none.
         */
        internal fun runIdIn(body: String): String {
            val answer = parsed(body) as? JsonObject ?: return ""
            return listOf("claude_code_session_id", "claude_code_session_url").firstNotNullOfOrNull { field ->
                val value = (answer[field] as? JsonPrimitive)?.contentOrNull.orEmpty()
                RUN_ID.find(value.substringBefore('?').substringAfterLast('/'))?.let { "session_${it.groupValues[1]}" }
            }.orEmpty()
        }

        /** What [body] looks like, for the log: its field names and how its ids start, never a whole value. */
        internal fun shapeOf(body: String): String = when (val answer = parsed(body)) {
            is JsonObject -> shapeOf(answer, 0).take(300)
            null -> "not JSON, ${body.length} characters"
            else -> "JSON, but not an object"
        }

        private fun shapeOf(obj: JsonObject, depth: Int): String = obj.entries.joinToString(", ", "{", "}") { (name, value) ->
            name.take(40) + when {
                value is JsonObject -> if (depth < 2) ": " + shapeOf(value, depth + 1) else ": {...}"
                value is JsonPrimitive && name.endsWith("id") -> ID_START.find(value.content)?.let { ": ${it.value}..." }.orEmpty()
                else -> ""
            }
        }

        private fun parsed(body: String) = runCatching { CoreJson.parseToJsonElement(body) }.getOrNull()

        private val ID_START = Regex("^[a-z]{1,12}_")
        private const val DOC_WAKE_TASKS = "sys/wake_tasks"
        const val ANTHROPIC_VERSION = "2023-06-01"
        private val FIRE_URL_RE = Regex("""^https://api\.anthropic\.com/v1/claude_code/routines/(trig_[A-Za-z0-9_-]+)/fire$""")

        private val TOKEN_RE = Regex("""^[A-Za-z0-9._~+/=-]+$""")

        private const val FIRE_FAILED = "Anthropic routine fire failed: HTTP "

        /** Whether a fire failed with [problem] because the task or its token is no good, so that trying again is no use. */
        fun isRefusal(problem: String): Boolean =
            isClosedThread(problem) || listOf("401", "403", "404").any { problem.startsWith(FIRE_FAILED + it) }

        /** The task belongs to a thread that is closed. Its token still works once the thread is open again. */
        fun isClosedThread(problem: String): Boolean = problem.startsWith(FIRE_FAILED) && "thread is resolved" in problem

        private val MESSAGE_RE = Regex(""""message"\s*:\s*"((?:[^"\\]|\\.)*)""")

        /** Claude did not accept the token; the task itself may be fine. */
        fun isBadToken(problem: String): Boolean = problem.startsWith(FIRE_FAILED + "401")

        /** A failed wake in plain words. [problem] itself has Claude's raw answer, which can advise what does not help here. */
        fun reason(problem: String): String {
            if (!problem.startsWith(FIRE_FAILED)) return problem
            val status = problem.removePrefix(FIRE_FAILED).takeWhile { it.isDigit() }.toIntOrNull() ?: 0
            return when {
                isClosedThread(problem) -> "This wake task belongs to a closed thread, so Claude refuses it"
                isBadToken(problem) -> "Claude does not accept the token of this wake task"
                status == 404 -> "Claude does not find this wake task: it was probably deleted"
                status == 429 -> "Claude takes no more wakes for this task right now"
                status >= 500 -> "Claude had a fault and did not take this wake"
                else -> MESSAGE_RE.find(problem)?.groupValues?.get(1)?.replace("\\\"", "\"")?.let { "Claude refused this wake: $it" }
                    ?: "Claude refused this wake (HTTP $status)"
            }
        }

        fun isValidFireUrl(url: String): Boolean = FIRE_URL_RE.matches(url.trim())

        fun extractTriggerId(fireUrl: String): String? =
            FIRE_URL_RE.matchEntire(fireUrl.trim())?.groupValues?.getOrNull(1)

        /**
         * Parses `wake_tasks:` and `runtime_wake_tasks:` blocks from legacy `state.yaml`
         * (zero secret material — only `fire_url` strings).
         */
        fun parseLegacyWakeTasksYaml(raw: String): Pair<Map<String, String>, Map<String, String>> {
            val coords = linkedMapOf<String, String>()
            val runtimes = linkedMapOf<String, String>()
            var section = "" // "wake_tasks" | "runtime_wake_tasks"
            var sectionIndent = -1
            var currentKey = ""
            var keyIndent = -1

            for (rawLine in raw.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val indent = rawLine.indexOfFirst { it != ' ' }.let { if (it < 0) 0 else it }

                if (trimmed == "wake_tasks:" || trimmed == "runtime_wake_tasks:") {
                    section = trimmed.removeSuffix(":")
                    sectionIndent = indent
                    currentKey = ""
                    keyIndent = -1
                    continue
                }
                if (section.isNotEmpty() && indent <= sectionIndent) {
                    section = ""
                    currentKey = ""
                    keyIndent = -1
                    continue
                }
                if (section.isEmpty()) continue

                if (trimmed.endsWith(":") && !trimmed.startsWith("fire_url:") && !trimmed.startsWith("token_enc:")) {
                    if (keyIndent < 0 || indent <= keyIndent) {
                        currentKey = trimmed.removeSuffix(":").trim().trim('"', '\'')
                        keyIndent = indent
                    }
                    continue
                }
                if (currentKey.isNotEmpty() && trimmed.startsWith("fire_url:")) {
                    val url = trimmed.removePrefix("fire_url:").trim().trim('"', '\'')
                    if (isValidFireUrl(url)) {
                        if (section == "wake_tasks") coords[currentKey] = url
                        else runtimes[currentKey] = url
                    }
                }
            }
            return coords to runtimes
        }
    }
}
