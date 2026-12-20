package space.ditto.server.ai

import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.parseUrlEncodedParameters
import io.ktor.server.routing.Routing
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
) : McpAuthenticator {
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
                put("client_name", client.clientName)
                put("token_endpoint_auth_method", "none")
            }
            call.respondJson(HttpStatusCode.Created, CoreJson.encodeToString(out))
        }

        routing.post("/oauth/authorize") {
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
                val safeClientId = SecurityValidators.safePathSegment(req.clientId.trim())
                val safeCoord = SecurityValidators.safePathSegment(req.coordinator.trim())
                if (safeClientId == null || safeCoord == null) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_request"}""")
                    return@requireMember
                }
                val client = loadClient(safeClientId)
                if (client == null || req.redirectUri.isBlank() || req.redirectUri !in client.redirectUris) {
                    call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_client"}""")
                    return@requireMember
                }
                val now = nowMillis()
                val code = nextSecret("code")
                mutex.withLock {
                    codes.entries.removeAll { it.value.expiresAtMillis <= now }
                    while (codes.size >= MAX_OAUTH_CODES) {
                        val oldest = codes.keys.firstOrNull() ?: break
                        codes.remove(oldest)
                    }
                    codes[code] = AuthCodeGrant(
                        code = code,
                        clientId = safeClientId,
                        redirectUri = req.redirectUri,
                        codeChallenge = req.codeChallenge,
                        coordinatorId = safeCoord,
                        expiresAtMillis = now + 5 * 60 * 1000L,
                    )
                }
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

            when (params["grant_type"]) {
                "authorization_code" -> {
                    val code = params["code"].orEmpty()
                    val verifier = params["code_verifier"].orEmpty()
                    val reqClientId = params["client_id"].orEmpty()
                    val reqRedirectUri = params["redirect_uri"].orEmpty()
                    val grant = mutex.withLock { codes.remove(code) }
                    if (grant == null || nowMillis() > grant.expiresAtMillis) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_grant"}""")
                        return@post
                    }
                    if (reqClientId != grant.clientId) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_grant"}""")
                        return@post
                    }
                    if (reqRedirectUri != grant.redirectUri) {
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
                    val reqClientId = params["client_id"].orEmpty()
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
        const val COLLECTION_CLIENTS = "oauth_clients"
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
