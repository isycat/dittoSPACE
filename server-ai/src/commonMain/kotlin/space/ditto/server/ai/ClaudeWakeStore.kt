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
import space.ditto.server.core.gcp.FirestoreClient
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
    private val firestore: FirestoreClient? = null,
    private val legacyStateLoader: (suspend () -> String?)? = null,
    private val secretManagerBase: String = "https://secretmanager.googleapis.com",
    private val fireOverride: (suspend (fireUrl: String, token: String, text: String) -> Result<String>)? = null,
) {
    private val mutex = Mutex()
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
        val fetchedTokens = fetchSecretTokens()
        val (fsCoords, fsRuntimes) = fetchFirestoreFireUrls()
        val (legacyCoords, legacyRuntimes) = fetchLegacyStateFireUrls()

        mutex.withLock {
            if (loaded) return
            secretTokens.clear()
            secretTokens.putAll(fetchedTokens)
            coordinatorFireUrls.clear()
            coordinatorFireUrls.putAll(legacyCoords)
            coordinatorFireUrls.putAll(fsCoords)
            runtimeFireUrls.clear()
            runtimeFireUrls.putAll(legacyRuntimes)
            runtimeFireUrls.putAll(fsRuntimes)
            loaded = true
        }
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

    suspend fun hasRuntimeWakeTask(runtimeId: String): Boolean {
        ensureLoaded()
        val id = runtimeId.trim()
        if (id.isEmpty()) return false
        return mutex.withLock {
            val url = runtimeFireUrls[id].orEmpty()
            val tok = secretTokens["runtime:$id"].orEmpty()
            isValidFireUrl(url) && tok.isNotBlank()
        }
    }

    suspend fun saveCoordinatorWakeTask(coordinatorId: String, fireUrl: String, token: String): String {
        ensureLoaded()
        val safeId = SecurityValidators.safePathSegment(coordinatorId.trim())
            ?: throw IllegalArgumentException("invalid coordinator id")
        val cleanUrl = fireUrl.trim()
        val cleanToken = token.trim()
        require(isValidFireUrl(cleanUrl)) { "fire_url must be https://api.anthropic.com/v1/claude_code/routines/trig_.../fire" }
        require(cleanToken.isNotBlank()) { "token is required" }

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
        return extractTriggerId(cleanUrl).orEmpty()
    }

    suspend fun saveRuntimeWakeTask(runtimeId: String, fireUrl: String, token: String): String {
        ensureLoaded()
        val safeId = SecurityValidators.safePathSegment(runtimeId.trim())
            ?: throw IllegalArgumentException("invalid runtime id")
        val cleanUrl = fireUrl.trim()
        val cleanToken = token.trim()
        require(isValidFireUrl(cleanUrl)) { "fire_url must be https://api.anthropic.com/v1/claude_code/routines/trig_.../fire" }
        require(cleanToken.isNotBlank()) { "token is required" }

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
        return extractTriggerId(cleanUrl).orEmpty()
    }

    /**
     * Fires the Claude routine for [coordinatorId], falling back to the runtime's relay routine
     * if no per-coordinator routine is configured.
     */
    suspend fun fireCoordinator(coordinatorId: String, runtimeId: String): Result<String> {
        ensureLoaded()
        val cid = coordinatorId.trim()
        val rid = runtimeId.trim()
        val pair = mutex.withLock {
            val cUrl = coordinatorFireUrls[cid].orEmpty()
            val cTok = secretTokens["coordinator:$cid"].orEmpty()
            if (isValidFireUrl(cUrl) && cTok.isNotBlank()) {
                cUrl to cTok
            } else {
                val rUrl = runtimeFireUrls[rid].orEmpty()
                val rTok = secretTokens["runtime:$rid"].orEmpty()
                if (isValidFireUrl(rUrl) && rTok.isNotBlank()) rUrl to rTok else null
            }
        } ?: return Result.failure(IllegalStateException("no wake routine configured for $cid"))

        val text = "dittoSPACE wake for coordinator: $cid"
        return fireRoutine(pair.first, pair.second, text)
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
                error("Anthropic routine fire failed: HTTP ${resp.status.value}: ${body.take(200)}")
            }
            val obj = runCatching { CoreJson.parseToJsonElement(body).jsonObject }.getOrNull()
            obj?.get("claude_code_session_id")?.jsonPrimitive?.contentOrNull.orEmpty()
        }
    }

    private suspend fun fetchSecretTokens(): Map<String, String> {
        val client = http ?: return emptyMap()
        val tp = tokenProvider ?: return emptyMap()
        if (cleanSecretResource.isBlank()) return emptyMap()
        return runCatching {
            val tok = tp.accessToken()
            val resp = client.get("${secretManagerBase.trimEnd('/')}/v1/$cleanSecretResource/versions/latest:access") {
                header(HttpHeaders.Authorization, "Bearer $tok")
            }
            if (resp.status != HttpStatusCode.OK) return@runCatching emptyMap()
            val root = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject
            val b64 = root["payload"]?.jsonObject?.get("data")?.jsonPrimitive?.content.orEmpty()
            if (b64.isBlank()) return@runCatching emptyMap()
            val decoded = Base64.decode(b64).decodeToString()
            val mapObj = CoreJson.parseToJsonElement(decoded).jsonObject
            buildMap {
                for ((k, v) in mapObj) {
                    val s = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (k.isNotBlank() && s.isNotBlank()) put(k, s)
                }
            }
        }.getOrDefault(emptyMap())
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
            error("Secret Manager addVersion failed: HTTP ${resp.status.value}: ${resp.bodyAsText().take(200)}")
        }
    }

    private suspend fun fetchFirestoreFireUrls(): Pair<Map<String, String>, Map<String, String>> {
        val fs = firestore ?: return emptyMap<String, String>() to emptyMap()
        val doc = runCatching { fs.getDocument(DOC_WAKE_TASKS) }.getOrNull() ?: return emptyMap<String, String>() to emptyMap()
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
        runCatching { fs.patchDocument(DOC_WAKE_TASKS, fields) }
    }

    private suspend fun fetchLegacyStateFireUrls(): Pair<Map<String, String>, Map<String, String>> {
        val loader = legacyStateLoader ?: return emptyMap<String, String>() to emptyMap()
        val raw = runCatching { loader() }.getOrNull().orEmpty()
        if (raw.isBlank()) return emptyMap<String, String>() to emptyMap()
        return parseLegacyWakeTasksYaml(raw)
    }

    companion object {
        private const val DOC_WAKE_TASKS = "sys/wake_tasks"
        const val ANTHROPIC_VERSION = "2023-06-01"
        private val FIRE_URL_RE = Regex("""^https://api\.anthropic\.com/v1/claude_code/routines/(trig_[A-Za-z0-9_-]+)/fire$""")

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
