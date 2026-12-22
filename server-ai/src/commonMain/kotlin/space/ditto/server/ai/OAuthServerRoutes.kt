package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.encodeURLQueryComponent
import io.ktor.http.parseUrlEncodedParameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.queryString
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Es256Verifier
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Rs256Verifier
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.requireMember
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.receiveBoundedText
import space.ditto.server.core.secureRandomBytes
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private const val MAX_OAUTH_BODY_BYTES = 16 * 1024
private const val MAX_OAUTH_CLIENTS_CACHE = 500
private const val MAX_OAUTH_CODES = 500
private const val MAX_JWT_CACHE = 1000
private const val MAX_REDIRECT_URIS_PER_CLIENT = 10

@Serializable
private data class OAuthRegisterReq(
    @SerialName("client_name") val clientName: String = "",
    @SerialName("redirect_uris") val redirectUris: List<String> = emptyList(),
)

@Serializable
private data class OAuthAuthorizeReq(
    @SerialName("client_id") val clientId: String = "",
    @SerialName("redirect_uri") val redirectUri: String = "",
    @SerialName("code_challenge") val codeChallenge: String = "",
    @SerialName("coordinator") val coordinator: String = "",
)

private data class OAuthClient(
    val clientId: String,
    val clientName: String,
    val redirectUris: List<String>,
)

private data class AuthCodeGrant(
    val code: String,
    val clientId: String,
    val redirectUri: String,
    val codeChallenge: String,
    val coordinatorId: String,
    val expiresAtMillis: Long,
)

private data class IssuedToken(
    val accessToken: String,
    val refreshToken: String,
    val coordinatorId: String,
    val clientId: String,
    val expiresAtMillis: Long,
)

/**
 * Full OAuth 2.1 + PKCE S256 authorization server for MCP clients, isolated
 * strictly inside :server-ai. Implements [McpAuthenticator] directly.
 *
 * When [firestore] is provided, persists OAuth clients (`oauth_clients`) and issued
 * tokens (`oauth_tokens`) so MCP sessions survive Cloud Run cold starts.
 */
@OptIn(ExperimentalEncodingApi::class)
class OAuthServer(
    private val sessionVerifier: SessionVerifier,
    private val firestore: FirestoreClient? = null,
    signingKeyPem: String = "",
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val legacyStateLoader: (suspend () -> String?)? = null,
    private val accessControl: AccessControl = AccessControl(),
    publicOrigin: String = "https://dittospace.example.com",
    private val http: HttpClient? = null,
) : McpAuthenticator {
    private val origin = publicOrigin.trimEnd('/')
    private val cimdCache = linkedMapOf<String, Pair<OAuthClient, Long>>()
    private val es256PublicKey: Es256Verifier.P256PublicKey? =
        signingKeyPem.takeIf { it.isNotBlank() }?.let(Es256Verifier::parseKeyPem)
    private val mutex = Mutex()
    private val verifiedJwtCache = linkedMapOf<String, Es256Verifier.Es256JwtClaims>()
    // Keyed by SHA-256(jwt) -> expiryEpochSec; bounded and persisted to Firestore.
    private val revokedJwtHashes = linkedMapOf<String, Long>()
    private val clients = linkedMapOf<String, OAuthClient>()
    private val codes = linkedMapOf<String, AuthCodeGrant>()
    // In-memory maps keyed by SHA-256(token) so raw bearer/refresh tokens are never stored as Firestore doc IDs.
    private val tokensByAccessHash = linkedMapOf<String, IssuedToken>()
    private val refreshHashToAccessHash = linkedMapOf<String, String>()
    private val consumedLegacyHashes = linkedSetOf<String>()
    private var legacyYamlCache: String? = null
    private var legacyYamlCachedAtMillis: Long = 0L
    private var registerWindowStartMillis: Long = 0L
    private var registerCountInWindow: Int = 0

    override suspend fun authenticate(bearerToken: String): String? {
        if (bearerToken.isBlank() || bearerToken.length > 16_384) return null
        val pubKey = es256PublicKey
        if (pubKey != null && bearerToken.indexOf('.') >= 0) {
            val jwtHash = sha256Hex(bearerToken)
            val nowSec = nowMillis() / 1000L
            val revokedLocally = mutex.withLock {
                revokedJwtHashes.entries.removeAll { it.value <= nowSec }
                jwtHash in revokedJwtHashes
            }
            if (revokedLocally) return null
            val cachedClaim = mutex.withLock {
                val c = verifiedJwtCache[jwtHash]
                if (c != null && nowSec >= c.exp) {
                    verifiedJwtCache.remove(jwtHash)
                    null
                } else {
                    c
                }
            }
            if (cachedClaim != null) return cachedClaim.sub
            val claims = Es256Verifier.verifyJwt(
                token = bearerToken,
                key = pubKey,
                nowEpochSeconds = nowSec,
            )
            if (claims != null) {
                if (isJwtRevokedPersisted(jwtHash, claims.exp)) return null
                mutex.withLock {
                    if (verifiedJwtCache.size >= MAX_JWT_CACHE) {
                        verifiedJwtCache.entries.removeAll { it.value.exp <= nowSec }
                        while (verifiedJwtCache.size >= MAX_JWT_CACHE) {
                            val oldest = verifiedJwtCache.keys.firstOrNull() ?: break
                            verifiedJwtCache.remove(oldest)
                        }
                    }
                    verifiedJwtCache[jwtHash] = claims
                }
                return claims.sub
            }
        }
        val tok = loadTokenByAccess(bearerToken) ?: return null
        if (nowMillis() > tok.expiresAtMillis) {
            removeToken(tok)
            return null
        }
        return tok.coordinatorId
    }

    fun install(routing: Routing) {
        routing.post("/oauth/register") {
            val now = nowMillis()
            val allowed = mutex.withLock {
                if (now - registerWindowStartMillis > REGISTER_WINDOW_MS) {
                    registerWindowStartMillis = now
                    registerCountInWindow = 0
                }
                if (registerCountInWindow >= MAX_REGISTERS_PER_WINDOW) {
                    false
                } else {
                    registerCountInWindow++
                    true
                }
            }
            if (!allowed) {
                call.respondJson(HttpStatusCode.TooManyRequests, """{"error":"rate_limited"}""")
                return@post
            }
            val raw = call.receiveBoundedText(MAX_OAUTH_BODY_BYTES)
            if (raw == null) {
                call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                return@post
            }
            val req = runCatching { CoreJson.decodeFromString<OAuthRegisterReq>(raw) }.getOrNull()
            if (req == null || req.redirectUris.isEmpty() || req.redirectUris.size > MAX_REDIRECT_URIS_PER_CLIENT) {
                call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_client_metadata"}""")
                return@post
            }
            val validatedUris = mutableListOf<String>()
            for (u in req.redirectUris) {
                val safe = SecurityValidators.safeOAuthRedirectUri(u)
                if (safe == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_redirect_uri"}""")
                    return@post
                }
                validatedUris += safe
            }
            val id = nextSecret("cli")
            val cleanName = SecurityValidators.safeHeaderValue(req.clientName).trim().take(100).ifBlank { id }
            val client = OAuthClient(id, cleanName, validatedUris.distinct())
            mutex.withLock {
                while (clients.size >= MAX_OAUTH_CLIENTS_CACHE) {
                    val oldest = clients.keys.firstOrNull() ?: break
                    clients.remove(oldest)
                }
                clients[id] = client
            }
            persistClient(client)
            val out = buildJsonObject {
                put("client_id", id)
                put("client_id_issued_at", now / 1000L)
                put("client_name", client.clientName)
                put("redirect_uris", JsonArray(client.redirectUris.map(::JsonPrimitive)))
                put("grant_types", JsonArray(listOf("authorization_code", "refresh_token").map(::JsonPrimitive)))
                put("response_types", JsonArray(listOf("code").map(::JsonPrimitive)))
                put("token_endpoint_auth_method", "none")
            }
            call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(out))
        }

        routing.get("/oauth/authorize") {
            val q = call.request.queryParameters
            val responseType = q["response_type"].orEmpty()
            val clientId = q["client_id"].orEmpty().trim()
            val redirectUri = q["redirect_uri"].orEmpty().trim()
            val codeChallenge = q["code_challenge"].orEmpty().trim()
            val challengeMethod = q["code_challenge_method"].orEmpty().trim()
            val state = q["state"].orEmpty()
            val resource = q["resource"].orEmpty().trim()
            val scope = q["scope"].orEmpty().trim()

            if (responseType != "code" || clientId.isBlank() || redirectUri.isBlank()) {
                call.respondConsentError(HttpStatusCode.BadRequest, "Invalid authorization request: response_type=code, client_id, and redirect_uri are required.")
                return@get
            }
            if (challengeMethod.isNotEmpty() && challengeMethod != "S256") {
                call.respondConsentError(HttpStatusCode.BadRequest, "PKCE S256 (code_challenge_method=S256) is required.")
                return@get
            }
            val safeRedirect = SecurityValidators.safeOAuthRedirectUri(redirectUri)
            val client = resolveClient(clientId)
            if (safeRedirect == null || client == null || client.redirectUris.none { redirectMatches(it, safeRedirect) }) {
                call.respondConsentError(HttpStatusCode.BadRequest, "Unknown OAuth client or disallowed redirect_uri.")
                return@get
            }
            if (codeChallenge.length < 43) {
                call.respondRedirect(appendQuery(safeRedirect, buildList {
                    add("error" to "invalid_request")
                    add("error_description" to "PKCE S256 code_challenge required")
                    if (state.isNotEmpty()) add("state" to state)
                    add("iss" to origin)
                }))
                return@get
            }

            val cookie = call.request.cookies["__session"]
            val principal = if (!cookie.isNullOrBlank()) sessionVerifier.verify(cookie) else null
            val runtimeHint = extractRuntimeHint(resource)
            val backPath = "/oauth/authorize?" + call.request.queryString()
            call.respondConsentPage(
                status = HttpStatusCode.OK,
                client = client,
                redirectUri = safeRedirect,
                codeChallenge = codeChallenge,
                state = state,
                resource = resource,
                scope = scope,
                runtimeHint = runtimeHint,
                principal = principal,
                signInBackPath = backPath,
                errorMsg = null,
            )
        }

        routing.post("/oauth/authorize") {
            val ct = call.request.headers["Content-Type"].orEmpty()
            if (ct.contains("application/x-www-form-urlencoded", ignoreCase = true)) {
                val raw = call.receiveBoundedText(MAX_OAUTH_BODY_BYTES)
                if (raw == null) {
                    call.respondConsentError(HttpStatusCode.PayloadTooLarge, "Request body too large.")
                    return@post
                }
                val parsed = raw.parseUrlEncodedParameters()
                val clientId = parsed["client_id"].orEmpty().trim()
                val redirectUri = parsed["redirect_uri"].orEmpty().trim()
                val codeChallenge = parsed["code_challenge"].orEmpty().trim()
                val state = parsed["state"].orEmpty()
                val resource = parsed["resource"].orEmpty().trim()
                val scope = parsed["scope"].orEmpty().trim()
                val rawRuntime = parsed["runtime"].orEmpty().trim()
                    .ifBlank { parsed["coordinator"].orEmpty().trim() }
                    .ifBlank { extractRuntimeHint(resource) }
                    .ifBlank { "mcp" }

                val safeRedirect = SecurityValidators.safeOAuthRedirectUri(redirectUri)
                val client = resolveClient(clientId)
                if (safeRedirect == null || client == null || client.redirectUris.none { redirectMatches(it, safeRedirect) }) {
                    call.respondConsentError(HttpStatusCode.BadRequest, "Unknown OAuth client or disallowed redirect_uri.")
                    return@post
                }
                if (codeChallenge.length < 43) {
                    call.respondRedirect(appendQuery(safeRedirect, buildList {
                        add("error" to "invalid_request")
                        add("error_description" to "PKCE S256 code_challenge required")
                        if (state.isNotEmpty()) add("state" to state)
                        add("iss" to origin)
                    }))
                    return@post
                }

                // CSRF protection on browser form POST.
                val secFetchSite = call.request.headers["Sec-Fetch-Site"].orEmpty()
                val reqOrigin = call.request.headers["Origin"].orEmpty().trimEnd('/')
                val sameOriginOk = when {
                    secFetchSite.isNotEmpty() -> secFetchSite == "same-origin"
                    reqOrigin.isNotEmpty() -> reqOrigin.equals(origin, ignoreCase = true)
                    else -> true
                }
                if (!sameOriginOk) {
                    call.respondConsentError(HttpStatusCode.Forbidden, "Cross-site authorization POST rejected.")
                    return@post
                }

                val cookie = call.request.cookies["__session"]
                val principal = if (!cookie.isNullOrBlank()) sessionVerifier.verify(cookie) else null
                val backQuery = buildList {
                    add("response_type" to "code")
                    add("code_challenge_method" to "S256")
                    add("client_id" to clientId)
                    add("redirect_uri" to safeRedirect)
                    add("code_challenge" to codeChallenge)
                    if (state.isNotEmpty()) add("state" to state)
                    if (resource.isNotEmpty()) add("resource" to resource)
                    if (scope.isNotEmpty()) add("scope" to scope)
                }.joinToString("&") { (k, v) -> "${k.encodeURLQueryComponent()}=${v.encodeURLQueryComponent()}" }
                if (principal == null) {
                    call.respondConsentPage(
                        status = HttpStatusCode.Unauthorized,
                        client = client,
                        redirectUri = safeRedirect,
                        codeChallenge = codeChallenge,
                        state = state,
                        resource = resource,
                        scope = scope,
                        runtimeHint = rawRuntime,
                        principal = null,
                        signInBackPath = "/oauth/authorize?$backQuery",
                        errorMsg = "Your sign-in expired. Please sign in again.",
                    )
                    return@post
                }
                if (!accessControl.can(principal.member.id, principal.member.role, Permission.ADMIN)) {
                    call.respondConsentPage(
                        status = HttpStatusCode.Forbidden,
                        client = client,
                        redirectUri = safeRedirect,
                        codeChallenge = codeChallenge,
                        state = state,
                        resource = resource,
                        scope = scope,
                        runtimeHint = rawRuntime,
                        principal = principal,
                        signInBackPath = "/oauth/authorize?$backQuery",
                        errorMsg = "Only a workspace owner can approve MCP clients.",
                    )
                    return@post
                }
                val safeRuntime = connectionName(rawRuntime, principal.member.id)
                if (safeRuntime == null) {
                    call.respondConsentPage(
                        status = HttpStatusCode.BadRequest,
                        client = client,
                        redirectUri = safeRedirect,
                        codeChallenge = codeChallenge,
                        state = state,
                        resource = resource,
                        scope = scope,
                        runtimeHint = extractRuntimeHint(resource),
                        principal = principal,
                        signInBackPath = "/oauth/authorize?$backQuery",
                        errorMsg = "Invalid runtime identifier.",
                    )
                    return@post
                }
                val code = issueAuthCode(client.clientId, safeRedirect, codeChallenge, safeRuntime)
                val target = appendQuery(safeRedirect, buildList {
                    add("code" to code)
                    if (state.isNotEmpty()) add("state" to state)
                    add("iss" to origin)
                })
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondRedirect(target)
                return@post
            }

            call.requireMember(sessionVerifier) { p ->
                if (!accessControl.requireOrRespond(call, p.member.id, p.member.role, Permission.ADMIN)) {
                    return@requireMember
                }
                val raw = call.receiveBoundedText(MAX_OAUTH_BODY_BYTES)
                if (raw == null) {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                    return@requireMember
                }
                val req = runCatching { CoreJson.decodeFromString<OAuthAuthorizeReq>(raw) }.getOrNull()
                if (req == null || req.clientId.isBlank() || req.codeChallenge.isBlank() || req.coordinator.isBlank()) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_request"}""")
                    return@requireMember
                }
                val safeCoord = connectionName(req.coordinator, p.member.id)
                val safeRedirect = SecurityValidators.safeOAuthRedirectUri(req.redirectUri)
                val client = resolveClient(req.clientId.trim())
                if (safeCoord == null || safeRedirect == null || client == null || client.redirectUris.none { redirectMatches(it, safeRedirect) }) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_client"}""")
                    return@requireMember
                }
                val code = issueAuthCode(client.clientId, safeRedirect, req.codeChallenge, safeCoord)
                call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(buildJsonObject { put("code", code) }))
            }
        }

        routing.post("/oauth/token") {
            val raw = call.receiveBoundedText(MAX_OAUTH_BODY_BYTES)
            if (raw == null) {
                call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                return@post
            }
            val ct = call.request.headers["Content-Type"].orEmpty()
            val params: Map<String, String> = if (ct.contains("application/json", ignoreCase = true)) {
                runCatching {
                    val obj = CoreJson.parseToJsonElement(raw) as JsonObject
                    obj.mapValues { (it.value as? JsonPrimitive)?.content.orEmpty() }
                }.getOrDefault(emptyMap())
            } else {
                val parsed: Parameters = raw.parseUrlEncodedParameters()
                parsed.names().associateWith { parsed[it].orEmpty() }
            }

            val basicClientId = parseBasicAuthClientId(call.request.headers[HttpHeaders.Authorization])
            when (params["grant_type"]) {
                "authorization_code" -> {
                    val code = params["code"].orEmpty()
                    val verifier = params["code_verifier"].orEmpty()
                    val reqClientId = params["client_id"].orEmpty().ifBlank { basicClientId }
                    val reqRedirectUri = params["redirect_uri"].orEmpty()
                    val grant = consumeAuthCode(code)
                    if (grant == null || nowMillis() > grant.expiresAtMillis) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_grant"}""")
                        return@post
                    }
                    if (reqClientId != grant.clientId) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_grant"}""")
                        return@post
                    }
                    if (reqRedirectUri.isBlank() || !redirectMatches(grant.redirectUri, reqRedirectUri)) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_grant"}""")
                        return@post
                    }
                    if (verifier.isBlank() || !SecurityValidators.constantTimeEquals(s256Challenge(verifier), grant.codeChallenge)) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_grant","error_description":"pkce mismatch"}""")
                        return@post
                    }
                    val issued = issueToken(grant.coordinatorId, grant.clientId)
                    call.respondJson(HttpStatusCode.OK, tokenResponseJson(issued))
                }
                "refresh_token" -> {
                    val rt = params["refresh_token"].orEmpty()
                    val reqClientId = params["client_id"].orEmpty().ifBlank { basicClientId }
                    val old = loadTokenByRefresh(rt)
                    if (old != null) {
                        if (reqClientId.isNotBlank() && reqClientId != old.clientId) {
                            call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_grant"}""")
                            return@post
                        }
                        removeToken(old)
                        val issued = issueToken(old.coordinatorId, old.clientId)
                        call.respondJson(HttpStatusCode.OK, tokenResponseJson(issued))
                        return@post
                    }
                    val migrated = matchLegacyRefreshGrant(rt, reqClientId)
                    if (migrated != null) {
                        val issued = issueToken(migrated.first, migrated.second)
                        call.respondJson(HttpStatusCode.OK, tokenResponseJson(issued))
                        return@post
                    }
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_grant"}""")
                }
                else -> call.respondJson(HttpStatusCode.BadRequest, """{"error":"unsupported_grant_type"}""")
            }
        }

        routing.post("/oauth/revoke") {
            val raw = call.receiveBoundedText(MAX_OAUTH_BODY_BYTES)
            if (raw == null) {
                call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
                return@post
            }
            val params = raw.parseUrlEncodedParameters()
            val tok = params["token"].orEmpty()
            if (tok.isNotBlank() && tok.length <= 16_384) {
                val pubKey = es256PublicKey
                if (pubKey != null && tok.indexOf('.') >= 0) {
                    val nowSec = nowMillis() / 1000L
                    // Only record revocations for cryptographically valid, unexpired ES256 JWTs (prevents unauthenticated OOM DoS).
                    val claims = Es256Verifier.verifyJwt(tok, pubKey, nowEpochSeconds = nowSec)
                    if (claims != null) {
                        val jwtHash = sha256Hex(tok)
                        mutex.withLock {
                            verifiedJwtCache.remove(jwtHash)
                            recordRevokedJwtLocked(jwtHash, claims.exp, nowSec)
                        }
                        persistRevokedJwt(jwtHash, claims.exp)
                    }
                }
                val byAccess = loadTokenByAccess(tok)
                if (byAccess != null) {
                    removeToken(byAccess)
                } else {
                    val byRefresh = loadTokenByRefresh(tok)
                    if (byRefresh != null) {
                        removeToken(byRefresh)
                    } else if (legacyStateLoader != null) {
                        // Only consume/persist legacy hash if it actually matches a real grant.
                        matchLegacyRefreshGrant(tok, "")
                    }
                }
            }
            call.respondJson(HttpStatusCode.OK, """{"revoked":true}""")
        }
    }

    private suspend fun resolveClient(clientId: String): OAuthClient? {
        KNOWN_CIMD_CLIENTS[clientId]?.let { return it }
        if (clientId.startsWith("https://", ignoreCase = true)) {
            return resolveCimdClient(clientId)
        }
        return loadClient(clientId)
    }

    private suspend fun resolveCimdClient(clientId: String): OAuthClient? {
        val safeUrl = SecurityValidators.safePublicFetchUrl(clientId) ?: return null
        val host = SecurityValidators.extractHostFromHttpsUrl(safeUrl) ?: return null
        if (host !in ALLOWED_CIMD_HOSTS) return null
        val now = nowMillis()
        mutex.withLock {
            cimdCache[safeUrl]?.let { (cached, exp) ->
                if (now < exp) return cached
                cimdCache.remove(safeUrl)
            }
        }
        val hc = http ?: return null
        val text = runCatching {
            val resp = hc.get(safeUrl)
            if (resp.status.value !in 200..299) return@runCatching null
            resp.bodyAsText().take(64 * 1024)
        }.getOrNull() ?: return null
        val obj = runCatching { CoreJson.parseToJsonElement(text) as JsonObject }.getOrNull() ?: return null
        val docClientId = obj["client_id"]?.jsonPrimitive?.content.orEmpty()
        if (docClientId != clientId) return null
        val uris = obj["redirect_uris"]?.jsonArray
            ?.mapNotNull { SecurityValidators.safeOAuthRedirectUri(it.jsonPrimitive.content) }
            ?.distinct()
            .orEmpty()
        if (uris.isEmpty() || uris.size > MAX_REDIRECT_URIS_PER_CLIENT) return null
        val name = SecurityValidators.safeHeaderValue(
            obj["client_name"]?.jsonPrimitive?.content.orEmpty(),
        ).trim().take(100).ifBlank { host }
        val client = OAuthClient(clientId = clientId, clientName = name, redirectUris = uris)
        mutex.withLock {
            while (cimdCache.size >= 64) {
                val oldest = cimdCache.keys.firstOrNull() ?: break
                cimdCache.remove(oldest)
            }
            cimdCache[safeUrl] = client to (now + CIMD_CACHE_TTL_MS)
        }
        return client
    }

    private suspend fun issueAuthCode(
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        coordinatorId: String,
    ): String {
        val now = nowMillis()
        val code = nextSecret("code")
        val grant = AuthCodeGrant(
            code = code,
            clientId = clientId,
            redirectUri = redirectUri,
            codeChallenge = codeChallenge,
            coordinatorId = coordinatorId,
            expiresAtMillis = now + 5 * 60 * 1000L,
        )
        mutex.withLock {
            codes.entries.removeAll { it.value.expiresAtMillis <= now }
            while (codes.size >= MAX_OAUTH_CODES) {
                val oldest = codes.keys.firstOrNull() ?: break
                codes.remove(oldest)
            }
            codes[code] = grant
        }
        val fs = firestore
        if (fs != null) {
            val codeHash = sha256Hex(code)
            runCatching {
                fs.patchDocument(
                    "$COLLECTION_CODES/$codeHash",
                    buildJsonObject {
                        put("client_id", grant.clientId)
                        put("redirect_uri", grant.redirectUri)
                        put("code_challenge", grant.codeChallenge)
                        put("coordinator_id", grant.coordinatorId)
                        put("expires_at_millis", grant.expiresAtMillis)
                    },
                )
            }
        }
        return code
    }

    private suspend fun consumeAuthCode(code: String): AuthCodeGrant? {
        if (code.isBlank() || code.length > 512) return null
        val local = mutex.withLock { codes.remove(code) }
        val fs = firestore
        val codeHash = sha256Hex(code)
        if (local != null) {
            if (fs != null) runCatching { fs.deleteDocument("$COLLECTION_CODES/$codeHash") }
            return local
        }
        if (fs == null) return null
        val doc = runCatching { fs.getDocument("$COLLECTION_CODES/$codeHash") }.getOrNull() ?: return null
        runCatching { fs.deleteDocument("$COLLECTION_CODES/$codeHash") }
        val f = doc.fields
        val clientId = f["client_id"]?.jsonPrimitive?.content.orEmpty()
        val redirectUri = f["redirect_uri"]?.jsonPrimitive?.content.orEmpty()
        val codeChallenge = f["code_challenge"]?.jsonPrimitive?.content.orEmpty()
        val coordinatorId = f["coordinator_id"]?.jsonPrimitive?.content.orEmpty()
        val exp = f["expires_at_millis"]?.jsonPrimitive?.longOrNull ?: 0L
        if (clientId.isBlank() || redirectUri.isBlank() || codeChallenge.isBlank() || coordinatorId.isBlank()) return null
        return AuthCodeGrant(code, clientId, redirectUri, codeChallenge, coordinatorId, exp)
    }

    private fun extractRuntimeHint(resource: String): String {
        val clean = resource.trim().trimEnd('/')
        val prefix = "$origin/mcp/"
        if (!clean.startsWith(prefix, ignoreCase = true)) return ""
        val rest = clean.substring(prefix.length)
        return SecurityValidators.safePathSegment(rest).orEmpty()
    }

    private fun parseBasicAuthClientId(authHeader: String?): String {
        val h = authHeader?.trim().orEmpty()
        if (!h.startsWith("Basic ", ignoreCase = true)) return ""
        val decoded = runCatching { Base64.decode(h.substring(6).trim()).decodeToString() }.getOrNull() ?: return ""
        return decoded.substringBefore(':')
    }

    private fun redirectMatches(registered: String, requested: String): Boolean {
        if (registered == requested) return true
        val regLoop = parseLoopbackUri(registered) ?: return false
        val reqLoop = parseLoopbackUri(requested) ?: return false
        return regLoop.first == reqLoop.first && regLoop.second == reqLoop.second
    }

    private fun parseLoopbackUri(uri: String): Pair<String, String>? {
        if (!uri.startsWith("http://", ignoreCase = true)) return null
        val rest = uri.substring(7)
        val slashIdx = rest.indexOf('/')
        val authority = if (slashIdx >= 0) rest.substring(0, slashIdx) else rest.substringBefore('?')
        val path = if (slashIdx >= 0) rest.substring(slashIdx).substringBefore('?') else ""
        if (authority.contains('@')) return null
        val host = if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            if (end < 0) return null
            authority.substring(0, end + 1).lowercase()
        } else {
            authority.substringBefore(':').lowercase()
        }
        if (host != "127.0.0.1" && host != "localhost" && host != "[::1]") return null
        return host to path
    }

    private fun appendQuery(baseUrl: String, params: List<Pair<String, String>>): String {
        if (params.isEmpty()) return baseUrl
        val sep = if ('?' in baseUrl) "&" else "?"
        val encoded = params.joinToString("&") { (k, v) ->
            "${k.encodeURLQueryComponent()}=${v.encodeURLQueryComponent()}"
        }
        return "$baseUrl$sep$encoded"
    }

    private fun displayHost(uri: String): String {
        val afterScheme = uri.substringAfter("://", uri)
        return afterScheme.substringBefore('/').substringBefore('?').ifBlank { uri }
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

    private suspend fun ApplicationCall.respondConsentError(status: HttpStatusCode, message: String) {
        response.header(HttpHeaders.CacheControl, "no-store")
        response.header(
            "Content-Security-Policy",
            "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'",
        )
        val html = """
            <!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>dittoSPACE · Sign-in error</title>
            <style>body{margin:0;min-height:100vh;display:grid;place-items:center;background:#121318;color:#e4e2ea;font:15px/1.5 system-ui,-apple-system,sans-serif;padding:20px}
            .card{max-width:440px;width:100%;background:#1e1f26;border-radius:28px;padding:28px}.err{color:#ffb4ab;margin:12px 0 0}h1{margin:0;font-size:20px;font-weight:600}</style>
            </head><body><main class="card"><h1>Authorization error</h1><p class="err">${escapeHtml(message)}</p></main></body></html>
        """.trimIndent()
        respondText(html, ContentType.Text.Html, status)
    }

    private suspend fun ApplicationCall.respondConsentPage(
        status: HttpStatusCode,
        client: OAuthClient,
        redirectUri: String,
        codeChallenge: String,
        state: String,
        resource: String,
        scope: String,
        runtimeHint: String,
        principal: space.ditto.server.core.auth.MemberPrincipal?,
        signInBackPath: String,
        errorMsg: String?,
    ) {
        response.header(HttpHeaders.CacheControl, "no-store")
        response.header(
            "Content-Security-Policy",
            "default-src 'none'; style-src 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'; form-action 'self' https: http://127.0.0.1:* http://localhost:*",
        )
        val cancelUrl = appendQuery(redirectUri, buildList {
            add("error" to "access_denied")
            if (state.isNotEmpty()) add("state" to state)
            add("iss" to origin)
        })
        val signInUrl = "/?next=" + signInBackPath.encodeURLQueryComponent()
        val clientLabel = escapeHtml(client.clientName.ifBlank { "An MCP client" })
        val returnHost = escapeHtml(displayHost(redirectUri))
        val isOwner = principal != null && accessControl.can(principal.member.id, principal.member.role, Permission.ADMIN)
        val errHtml = if (!errorMsg.isNullOrBlank()) """<p class="err">${escapeHtml(errorMsg)}</p>""" else ""
        val defaultRuntime = runtimeHint.ifBlank {
            client.clientName.lowercase().replace(Regex("[^a-z0-9-]+"), "-").trim('-').ifBlank { "mcp" }
        }

        val bodyHtml = when {
            principal == null -> """
                <p class="mut">Sign in as a dittoSPACE owner to approve <b>$clientLabel</b> (returns to <code>$returnHost</code>).</p>
                $errHtml
                <div class="actions">
                  <a class="btn pri" href="${escapeHtml(signInUrl)}">Sign in to dittoSPACE</a>
                  <a class="btn txt" href="${escapeHtml(cancelUrl)}">Cancel</a>
                </div>
            """.trimIndent()
            !isOwner -> """
                <p class="mut">Signed in as <b>@${escapeHtml(principal.member.id)}</b>. Only a workspace owner can approve MCP clients.</p>
                $errHtml
                <div class="actions">
                  <a class="btn txt" href="${escapeHtml(cancelUrl)}">Cancel</a>
                </div>
            """.trimIndent()
            else -> """
                <p class="mut"><b>$clientLabel</b> wants to connect to dittoSPACE MCP (signed in as <b>@${escapeHtml(principal.member.id)}</b>, returns to <code>$returnHost</code>).</p>
                $errHtml
                <form method="POST" action="/oauth/authorize">
                  <input type="hidden" name="client_id" value="${escapeHtml(client.clientId)}">
                  <input type="hidden" name="redirect_uri" value="${escapeHtml(redirectUri)}">
                  <input type="hidden" name="code_challenge" value="${escapeHtml(codeChallenge)}">
                  <input type="hidden" name="state" value="${escapeHtml(state)}">
                  <input type="hidden" name="resource" value="${escapeHtml(resource)}">
                  <input type="hidden" name="scope" value="${escapeHtml(scope)}">
                  <label class="field">
                    <span>Runtime</span>
                    <input type="text" name="runtime" value="${escapeHtml(defaultRuntime)}" required autocomplete="off">
                  </label>
                  <div class="actions">
                    <button class="btn pri" type="submit">Approve</button>
                    <a class="btn txt" href="${escapeHtml(cancelUrl)}">Cancel</a>
                  </div>
                </form>
            """.trimIndent()
        }

        val html = """
            <!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>dittoSPACE · Approve $clientLabel</title>
            <style>
              body{margin:0;min-height:100vh;display:grid;place-items:center;background:#121318;color:#e4e2ea;font:15px/1.5 system-ui,-apple-system,sans-serif;padding:20px}
              .card{max-width:440px;width:100%;background:#1e1f26;border-radius:28px;padding:28px;box-sizing:border-box}
              .brand{font-size:16px;font-weight:500;letter-spacing:-.01em;margin-bottom:16px;color:#c7c5d0}.brand b{color:#c9bcff;font-weight:700}
              h1{margin:0 0 8px;font-size:22px;font-weight:600}
              .mut{color:#c7c5d0;margin:0 0 18px}
              .err{color:#ffb4ab;background:rgba(255,180,171,.12);padding:10px 14px;border-radius:14px;margin:0 0 16px;font-size:14px}
              code{font-family:ui-monospace,SFMono-Regular,Consolas,monospace;font-size:13px;background:#292a33;padding:2px 6px;border-radius:6px}
              .field{display:flex;flex-direction:column;gap:6px;margin-bottom:20px;font-size:13px;color:#c7c5d0}
              .field input{height:44px;padding:0 14px;border-radius:14px;border:0;background:#292a33;color:#e4e2ea;font:14px ui-monospace,SFMono-Regular,Consolas,monospace;outline:0}
              .field input:focus{box-shadow:inset 0 0 0 2px #c9bcff}
              .actions{display:flex;gap:10px;align-items:center;flex-wrap:wrap}
              .btn{display:inline-flex;align-items:center;justify-content:center;height:40px;padding:0 20px;border-radius:20px;border:0;font:500 14px/1 system-ui,-apple-system,sans-serif;text-decoration:none;cursor:pointer}
              .btn.pri{background:#c9bcff;color:#2f2162}
              .btn.txt{background:transparent;color:#c9bcff}
            </style>
            </head><body><main class="card">
              <div class="brand">ditto<b>SPACE</b></div>
              <h1>Connect $clientLabel</h1>
              $bodyHtml
            </main></body></html>
        """.trimIndent()
        respondText(html, ContentType.Text.Html, status)
    }

    private suspend fun loadClient(clientId: String): OAuthClient? {
        val safeId = SecurityValidators.safePathSegment(clientId) ?: return null
        mutex.withLock { clients[safeId] }?.let { return it }
        val fs = firestore ?: return null
        val doc = runCatching { fs.getDocument("$COLLECTION_CLIENTS/$safeId") }.getOrNull() ?: return null
        val f = doc.fields
        val client = OAuthClient(
            clientId = f["client_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: doc.id,
            clientName = f["client_name"]?.jsonPrimitive?.content.orEmpty().ifBlank { doc.id },
            redirectUris = f["redirect_uris"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList(),
        )
        mutex.withLock {
            while (clients.size >= MAX_OAUTH_CLIENTS_CACHE) {
                val oldest = clients.keys.firstOrNull() ?: break
                clients.remove(oldest)
            }
            clients[client.clientId] = client
        }
        return client
    }

    private suspend fun persistClient(client: OAuthClient) {
        val fs = firestore ?: return
        val safeId = SecurityValidators.safePathSegment(client.clientId) ?: return
        val fields = buildJsonObject {
            put("client_id", client.clientId)
            put("client_name", client.clientName)
            put("redirect_uris", JsonArray(client.redirectUris.map(::JsonPrimitive)))
        }
        runCatching { fs.patchDocument("$COLLECTION_CLIENTS/$safeId", fields) }
    }

    private suspend fun loadTokenByAccess(accessToken: String): IssuedToken? {
        if (accessToken.isBlank() || accessToken.length > 512) return null
        val accessHash = sha256Hex(accessToken)
        mutex.withLock { tokensByAccessHash[accessHash] }?.let { return it }
        val fs = firestore ?: return null
        // Primary lookup by SHA-256(access_token) so plaintext tokens never appear in Firestore paths.
        val hashedDoc = runCatching { fs.getDocument("$COLLECTION_TOKENS/$accessHash") }.getOrNull()
        if (hashedDoc != null) {
            val tok = decodeToken(accessHash, hashedDoc.fields) ?: return null
            cacheToken(tok)
            return tok
        }
        // Rollover compatibility for pre-hardening ds_at_* documents (no collection scan).
        val safeTok = SecurityValidators.safePathSegment(accessToken) ?: return null
        if (!safeTok.startsWith("ds_at_")) return null
        val legacyDoc = runCatching { fs.getDocument("$COLLECTION_TOKENS/$safeTok") }.getOrNull() ?: return null
        val tok = decodeToken(accessHash, legacyDoc.fields) ?: return null
        cacheToken(tok)
        return tok
    }

    private suspend fun loadTokenByRefresh(refreshToken: String): IssuedToken? {
        if (refreshToken.isBlank() || refreshToken.length > 512) return null
        val refreshHash = sha256Hex(refreshToken)
        mutex.withLock {
            refreshHashToAccessHash[refreshHash]?.let { ah -> tokensByAccessHash[ah] }
        }?.let { return it }
        if (!refreshToken.startsWith("ds_rt_")) return null
        val fs = firestore ?: return null
        // Direct O(1) lookup by SHA-256(refresh_token) — NEVER scans oauth_tokens collection.
        val idxDoc = runCatching { fs.getDocument("$COLLECTION_REFRESH_INDEX/$refreshHash") }.getOrNull() ?: return null
        val accessHash = idxDoc.fields["access_hash"]?.jsonPrimitive?.content.orEmpty()
        if (accessHash.isBlank() || SecurityValidators.safePathSegment(accessHash) == null) return null
        val tokDoc = runCatching { fs.getDocument("$COLLECTION_TOKENS/$accessHash") }.getOrNull() ?: return null
        val tok = decodeToken(accessHash, tokDoc.fields, refreshHashOverride = refreshHash) ?: return null
        cacheToken(tok)
        return tok
    }

    private suspend fun matchLegacyRefreshGrant(refreshToken: String, reqClientId: String): Pair<String, String>? {
        val loader = legacyStateLoader ?: return null
        if (refreshToken.isBlank() || refreshToken.length > 512) return null
        val hash = sha256Hex(refreshToken)
        if (mutex.withLock { hash in consumedLegacyHashes }) return null
        val fs = firestore
        if (fs != null && runCatching { fs.getDocument("$COLLECTION_LEGACY_CONSUMED/$hash") }.getOrNull() != null) {
            mutex.withLock { recordConsumedLegacyLocked(hash) }
            return null
        }
        val now = nowMillis()
        val cachedYaml = mutex.withLock {
            if (legacyYamlCache != null && (now - legacyYamlCachedAtMillis) < LEGACY_STATE_TTL_MS) legacyYamlCache else null
        }
        val yaml = cachedYaml ?: run {
            val loaded = runCatching { loader() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
            mutex.withLock {
                legacyYamlCache = loaded
                legacyYamlCachedAtMillis = nowMillis()
            }
            loaded
        }
        val grant = findLegacyGrantByRefreshHash(yaml, hash) ?: return null
        if (reqClientId.isNotBlank() && grant.second.isNotBlank() && reqClientId != grant.second) {
            return null
        }
        mutex.withLock { recordConsumedLegacyLocked(hash) }
        if (fs != null) {
            runCatching {
                fs.patchDocument(
                    "$COLLECTION_LEGACY_CONSUMED/$hash",
                    buildJsonObject { put("consumed_at_millis", nowMillis()) },
                )
            }
        }
        return grant
    }

    private suspend fun isJwtRevokedPersisted(jwtHash: String, expSec: Long): Boolean {
        val fs = firestore ?: return false
        val doc = runCatching { fs.getDocument("$COLLECTION_REVOKED_JWTS/$jwtHash") }.getOrNull() ?: return false
        val nowSec = nowMillis() / 1000L
        mutex.withLock { recordRevokedJwtLocked(jwtHash, expSec, nowSec) }
        return doc.id.isNotBlank()
    }

    private suspend fun persistRevokedJwt(jwtHash: String, expSec: Long) {
        val fs = firestore ?: return
        runCatching {
            fs.patchDocument(
                "$COLLECTION_REVOKED_JWTS/$jwtHash",
                buildJsonObject { put("exp", expSec) },
            )
        }
    }

    private fun recordRevokedJwtLocked(jwtHash: String, expSec: Long, nowSec: Long) {
        revokedJwtHashes.entries.removeAll { it.value <= nowSec }
        while (revokedJwtHashes.size >= MAX_REVOKED_JWTS) {
            val oldest = revokedJwtHashes.keys.firstOrNull() ?: break
            revokedJwtHashes.remove(oldest)
        }
        revokedJwtHashes[jwtHash] = expSec
    }

    private fun recordConsumedLegacyLocked(hash: String) {
        while (consumedLegacyHashes.size >= MAX_CONSUMED_LEGACY) {
            val oldest = consumedLegacyHashes.firstOrNull() ?: break
            consumedLegacyHashes.remove(oldest)
        }
        consumedLegacyHashes += hash
    }

    private fun sha256Hex(input: String): String {
        val digest = Rs256Verifier.sha256(input.encodeToByteArray())
        val hex = "0123456789abcdef"
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            sb.append(hex[v ushr 4]).append(hex[v and 0x0f])
        }
        return sb.toString()
    }

    private fun findLegacyGrantByRefreshHash(yaml: String, targetHash: String): Pair<String, String>? {
        var inGrants = false
        var currentRuntime = ""
        var currentClientId = ""
        var currentHash = ""
        var currentRevoked = false

        fun flush(): Pair<String, String>? {
            if (SecurityValidators.constantTimeEquals(currentHash.lowercase(), targetHash.lowercase()) &&
                !currentRevoked && currentRuntime.isNotBlank()
            ) {
                return currentRuntime to currentClientId.ifBlank { "legacy-oauth" }
            }
            return null
        }

        for (rawLine in yaml.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (line.isBlank() || line.trimStart().startsWith("#")) continue
            val indent = line.indexOfFirst { it != ' ' }.let { if (it < 0) line.length else it }
            val trimmed = line.trim()
            if (indent == 0) {
                if (inGrants) {
                    flush()?.let { return it }
                }
                inGrants = trimmed == "grants:"
                currentRuntime = ""
                currentClientId = ""
                currentHash = ""
                currentRevoked = false
                continue
            }
            if (!inGrants) continue
            if (indent in 1..4 && trimmed.endsWith(":")) {
                flush()?.let { return it }
                currentRuntime = ""
                currentClientId = ""
                currentHash = ""
                currentRevoked = false
                continue
            }
            val colon = trimmed.indexOf(':')
            if (colon <= 0) continue
            val key = trimmed.substring(0, colon).trim()
            val value = trimmed.substring(colon + 1).trim().trim('"', '\'')
            when (key) {
                "runtime" -> currentRuntime = value
                "client_id" -> currentClientId = value
                "refresh_hash" -> currentHash = value
                "revoked" -> currentRevoked = value.equals("true", ignoreCase = true)
            }
        }
        if (inGrants) {
            flush()?.let { return it }
        }
        return null
    }

    private suspend fun cacheToken(tok: IssuedToken) {
        val accessHash = if (tok.accessToken.startsWith("ds_at_")) sha256Hex(tok.accessToken) else tok.accessToken
        val refreshHash = if (tok.refreshToken.startsWith("ds_rt_")) sha256Hex(tok.refreshToken) else tok.refreshToken
        val now = nowMillis()
        mutex.withLock {
            if (tokensByAccessHash.size >= MAX_CACHED_TOKENS) {
                val expiredKeys = tokensByAccessHash.entries.filter { it.value.expiresAtMillis <= now }.map { it.key }
                for (k in expiredKeys) {
                    val rem = tokensByAccessHash.remove(k)
                    if (rem != null && rem.refreshToken.isNotBlank()) {
                        val rh = if (rem.refreshToken.startsWith("ds_rt_")) sha256Hex(rem.refreshToken) else rem.refreshToken
                        refreshHashToAccessHash.remove(rh)
                    }
                }
                while (tokensByAccessHash.size >= MAX_CACHED_TOKENS) {
                    val oldest = tokensByAccessHash.keys.firstOrNull() ?: break
                    val rem = tokensByAccessHash.remove(oldest)
                    if (rem != null && rem.refreshToken.isNotBlank()) {
                        val rh = if (rem.refreshToken.startsWith("ds_rt_")) sha256Hex(rem.refreshToken) else rem.refreshToken
                        refreshHashToAccessHash.remove(rh)
                    }
                }
            }
            tokensByAccessHash[accessHash] = tok
            if (refreshHash.isNotBlank()) {
                refreshHashToAccessHash[refreshHash] = accessHash
            }
        }
    }

    private suspend fun removeToken(tok: IssuedToken) {
        val accessHash = if (tok.accessToken.startsWith("ds_at_")) sha256Hex(tok.accessToken) else tok.accessToken
        val refreshHash = if (tok.refreshToken.startsWith("ds_rt_")) sha256Hex(tok.refreshToken) else tok.refreshToken
        mutex.withLock {
            tokensByAccessHash.remove(accessHash)
            if (refreshHash.isNotBlank()) refreshHashToAccessHash.remove(refreshHash)
        }
        val fs = firestore ?: return
        runCatching { fs.deleteDocument("$COLLECTION_TOKENS/$accessHash") }
        if (tok.accessToken.startsWith("ds_at_")) {
            runCatching { fs.deleteDocument("$COLLECTION_TOKENS/${tok.accessToken}") }
        }
        if (refreshHash.isNotBlank()) {
            runCatching { fs.deleteDocument("$COLLECTION_REFRESH_INDEX/$refreshHash") }
        }
    }

    /** The app or coordinator name a connection gets. Never the approving member's own, or it would post as them. */
    private fun connectionName(raw: String, memberId: String): String? =
        SecurityValidators.safePathSegment(raw.trim())?.takeUnless { it.equals(memberId, ignoreCase = true) }

    private suspend fun issueToken(coordinatorId: String, clientId: String): IssuedToken {
        val access = nextSecret("ds_at")
        val refresh = nextSecret("ds_rt")
        val accessHash = sha256Hex(access)
        val refreshHash = sha256Hex(refresh)
        val tok = IssuedToken(
            accessToken = access,
            refreshToken = refresh,
            coordinatorId = coordinatorId,
            clientId = clientId,
            expiresAtMillis = nowMillis() + 3600_000L,
        )
        cacheToken(tok)
        val fs = firestore
        if (fs != null) {
            // Store ONLY SHA-256 hashes in Firestore (never plaintext bearer or refresh tokens).
            val fields = buildJsonObject {
                put("access_hash", accessHash)
                put("refresh_hash", refreshHash)
                put("coordinator_id", tok.coordinatorId)
                put("client_id", tok.clientId)
                put("expires_at_millis", tok.expiresAtMillis)
            }
            runCatching { fs.patchDocument("$COLLECTION_TOKENS/$accessHash", fields) }
            runCatching {
                fs.patchDocument(
                    "$COLLECTION_REFRESH_INDEX/$refreshHash",
                    buildJsonObject {
                        put("access_hash", accessHash)
                        put("coordinator_id", tok.coordinatorId)
                        put("client_id", tok.clientId)
                        put("expires_at_millis", tok.expiresAtMillis)
                    },
                )
            }
        }
        return tok
    }

    private fun decodeToken(docId: String, f: JsonObject, refreshHashOverride: String = ""): IssuedToken? {
        val coordinatorId = f["coordinator_id"]?.jsonPrimitive?.content.orEmpty()
        if (coordinatorId.isBlank()) return null
        val accessKey = f["access_hash"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: f["access_token"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: docId
        val refreshKey = refreshHashOverride.ifBlank {
            f["refresh_hash"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: f["refresh_token"]?.jsonPrimitive?.content.orEmpty()
        }
        return IssuedToken(
            accessToken = accessKey,
            refreshToken = refreshKey,
            coordinatorId = coordinatorId,
            clientId = f["client_id"]?.jsonPrimitive?.content.orEmpty(),
            expiresAtMillis = f["expires_at_millis"]?.jsonPrimitive?.longOrNull ?: 0L,
        )
    }

    private fun tokenResponseJson(tok: IssuedToken): String = CoreJson.encodeToString(
        buildJsonObject {
            put("access_token", tok.accessToken)
            put("refresh_token", tok.refreshToken)
            put("token_type", "Bearer")
            put("expires_in", 3600)
        },
    )

    private fun nextSecret(prefix: String): String {
        val randomBytes = secureRandomBytes(24)
        return "${prefix}_${Base64.UrlSafe.encode(randomBytes).trimEnd('=')}"
    }

    companion object {
        const val ANTIGRAVITY_CIMD_ID = "https://antigravity.google/oauth/client-metadata.json"
        const val CLAUDE_CIMD_ID = "https://claude.ai/oauth/mcp-oauth-client-metadata"
        const val CLAUDE_COM_CIMD_ID = "https://claude.com/oauth/mcp-oauth-client-metadata"
        const val CHATGPT_CIMD_ID = "https://chatgpt.com/oauth/client-metadata.json"
        private val ALLOWED_CIMD_HOSTS = setOf(
            "claude.ai",
            "claude.com",
            "chatgpt.com",
            "openai.com",
            "antigravity.google",
        )
        private val KNOWN_CIMD_CLIENTS: Map<String, OAuthClient> = mapOf(
            CLAUDE_CIMD_ID to OAuthClient(
                clientId = CLAUDE_CIMD_ID,
                clientName = "Claude",
                redirectUris = listOf(
                    "https://claude.ai/api/mcp/auth_callback",
                    "https://claude.com/api/mcp/auth_callback",
                ),
            ),
            CLAUDE_COM_CIMD_ID to OAuthClient(
                clientId = CLAUDE_COM_CIMD_ID,
                clientName = "Claude",
                redirectUris = listOf(
                    "https://claude.com/api/mcp/auth_callback",
                    "https://claude.ai/api/mcp/auth_callback",
                ),
            ),
            ANTIGRAVITY_CIMD_ID to OAuthClient(
                clientId = ANTIGRAVITY_CIMD_ID,
                clientName = "Antigravity",
                redirectUris = listOf("https://antigravity.google/oauth-callback"),
            ),
            CHATGPT_CIMD_ID to OAuthClient(
                clientId = CHATGPT_CIMD_ID,
                clientName = "ChatGPT",
                redirectUris = listOf(
                    "https://chatgpt.com/connector_platform_oauth_redirect",
                    "http://localhost/callback",
                    "http://127.0.0.1/callback",
                ),
            ),
        )
        private const val CIMD_CACHE_TTL_MS = 10 * 60_000L
        const val COLLECTION_CLIENTS = "oauth_clients"
        const val COLLECTION_CODES = "oauth_codes"
        const val COLLECTION_TOKENS = "oauth_tokens"
        const val COLLECTION_REFRESH_INDEX = "oauth_refresh"
        const val COLLECTION_REVOKED_JWTS = "oauth_revoked"
        const val COLLECTION_LEGACY_CONSUMED = "oauth_legacy_consumed"
        private const val MAX_CACHED_TOKENS = 2_000
        private const val MAX_REVOKED_JWTS = 4_000
        private const val MAX_CONSUMED_LEGACY = 2_000
        private const val LEGACY_STATE_TTL_MS = 60_000L
        private const val REGISTER_WINDOW_MS = 60_000L
        private const val MAX_REGISTERS_PER_WINDOW = 60

        fun s256Challenge(verifier: String): String =
            Base64.UrlSafe.encode(Rs256Verifier.sha256(verifier.encodeToByteArray())).trimEnd('=')
    }
}
