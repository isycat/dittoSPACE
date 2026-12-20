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
    private val revokedJwtTokens = mutableSetOf<String>()
    private val clients = linkedMapOf<String, OAuthClient>()
    private val codes = linkedMapOf<String, AuthCodeGrant>()
    private val tokens = linkedMapOf<String, IssuedToken>()
    private val refreshIndex = linkedMapOf<String, String>()
    private val consumedLegacyHashes = mutableSetOf<String>()

    override suspend fun authenticate(bearerToken: String): String? {
        if (bearerToken.isBlank() || bearerToken.length > 16_384) return null
        val pubKey = es256PublicKey
        if (pubKey != null && bearerToken.indexOf('.') >= 0) {
            if (bearerToken in revokedJwtTokens) return null
            val nowSec = nowMillis() / 1000L
            verifiedJwtCache[bearerToken]?.let { cached ->
                if (nowSec < cached.exp) return cached.sub
                verifiedJwtCache.remove(bearerToken)
                return null
            }
            val claims = Es256Verifier.verifyJwt(
                token = bearerToken,
                key = pubKey,
                nowEpochSeconds = nowSec,
            )
            if (claims != null) {
                mutex.withLock {
                    if (verifiedJwtCache.size >= MAX_JWT_CACHE) {
                        verifiedJwtCache.entries.removeAll { it.value.exp <= nowSec }
                        while (verifiedJwtCache.size >= MAX_JWT_CACHE) {
                            val oldest = verifiedJwtCache.keys.firstOrNull() ?: break
                            verifiedJwtCache.remove(oldest)
                        }
                    }
                    verifiedJwtCache[bearerToken] = claims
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
                    if (reqClientId.isNotBlank() && reqClientId != grant.clientId) {
                        call.respondJson(HttpStatusCode.BadRequest, """{"error":"invalid_grant"}""")
                        return@post
                    }
                    if (reqRedirectUri.isNotBlank() && reqRedirectUri != grant.redirectUri) {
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
                    val issued = mutex.withLock {
                        val old = loadTokenByRefresh(rt)
                        if (old != null) {
                            if (reqClientId.isNotBlank() && reqClientId != old.clientId) {
                                return@withLock null
                            }
                            removeToken(old)
                            return@withLock issueToken(old.coordinatorId, old.clientId)
                        }
                        val migrated = matchLegacyRefreshGrant(rt)
                        if (migrated != null) {
                            return@withLock issueToken(migrated.first, migrated.second)
                        }
                        null
                    }
                    if (issued != null) {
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
            if (tok.isNotBlank()) {
                mutex.withLock {
                    if (tok.indexOf('.') >= 0) {
                        verifiedJwtCache.remove(tok)
                        revokedJwtTokens += tok
                    }
                    val byAccess = loadTokenByAccess(tok)
                    if (byAccess != null) {
                        removeToken(byAccess)
                    } else {
                        val byRefresh = loadTokenByRefresh(tok)
                        if (byRefresh != null) {
                            removeToken(byRefresh)
                        } else if (legacyStateLoader != null) {
                            consumedLegacyHashes += sha256Hex(tok)
                        }
                    }
                }
            }
            call.respondJson(HttpStatusCode.OK, """{"revoked":true}""")
        }
    }

    private suspend fun loadClient(clientId: String): OAuthClient? {
        val safeId = SecurityValidators.safePathSegment(clientId) ?: return null
        clients[safeId]?.let { return it }
        val fs = firestore ?: return null
        val doc = runCatching { fs.getDocument("$COLLECTION_CLIENTS/$safeId") }.getOrNull() ?: return null
        val f = doc.fields
        val client = OAuthClient(
            clientId = f["client_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: doc.id,
            clientName = f["client_name"]?.jsonPrimitive?.content.orEmpty().ifBlank { doc.id },
            redirectUris = f["redirect_uris"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList(),
        )
        clients[client.clientId] = client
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
        val safeTok = SecurityValidators.safePathSegment(accessToken) ?: return null
        tokens[safeTok]?.let { return it }
        val fs = firestore ?: return null
        val doc = runCatching { fs.getDocument("$COLLECTION_TOKENS/$safeTok") }.getOrNull() ?: return null
        val tok = decodeToken(doc.id, doc.fields) ?: return null
        cacheToken(tok)
        return tok
    }

    private suspend fun loadTokenByRefresh(refreshToken: String): IssuedToken? {
        val safeRt = SecurityValidators.safePathSegment(refreshToken) ?: return null
        refreshIndex[safeRt]?.let { access -> tokens[access]?.let { return it } }
        // Only scan Firestore for structurally valid ds_rt_ tokens to prevent unauthenticated scan amplification.
        if (!safeRt.startsWith("ds_rt_")) return null
        val fs = firestore ?: return null
        val docs = runCatching { fs.listDocuments(COLLECTION_TOKENS) }.getOrDefault(emptyList())
        var found: IssuedToken? = null
        for (doc in docs) {
            val tok = decodeToken(doc.id, doc.fields) ?: continue
            cacheToken(tok)
            if (SecurityValidators.constantTimeEquals(tok.refreshToken, safeRt)) {
                found = tok
            }
        }
        return found
    }

    private suspend fun matchLegacyRefreshGrant(refreshToken: String): Pair<String, String>? {
        val loader = legacyStateLoader ?: return null
        if (refreshToken.isBlank()) return null
        val hash = sha256Hex(refreshToken)
        if (hash in consumedLegacyHashes) return null
        val yaml = runCatching { loader() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val grant = findLegacyGrantByRefreshHash(yaml, hash) ?: return null
        consumedLegacyHashes += hash
        return grant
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

    private fun cacheToken(tok: IssuedToken) {
        tokens[tok.accessToken] = tok
        if (tok.refreshToken.isNotBlank()) {
            refreshIndex[tok.refreshToken] = tok.accessToken
        }
    }

    private suspend fun removeToken(tok: IssuedToken) {
        tokens.remove(tok.accessToken)
        refreshIndex.remove(tok.refreshToken)
        val fs = firestore ?: return
        runCatching { fs.deleteDocument("$COLLECTION_TOKENS/${tok.accessToken}") }
    }

    private suspend fun issueToken(coordinatorId: String, clientId: String): IssuedToken {
        val access = nextSecret("ds_at")
        val refresh = nextSecret("ds_rt")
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
            val fields = buildJsonObject {
                put("access_token", tok.accessToken)
                put("refresh_token", tok.refreshToken)
                put("coordinator_id", tok.coordinatorId)
                put("client_id", tok.clientId)
                put("expires_at_millis", tok.expiresAtMillis)
            }
            runCatching { fs.patchDocument("$COLLECTION_TOKENS/${tok.accessToken}", fields) }
        }
        return tok
    }

    private fun decodeToken(docId: String, f: JsonObject): IssuedToken? {
        val coordinatorId = f["coordinator_id"]?.jsonPrimitive?.content.orEmpty()
        if (coordinatorId.isBlank()) return null
        return IssuedToken(
            accessToken = f["access_token"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: docId,
            refreshToken = f["refresh_token"]?.jsonPrimitive?.content.orEmpty(),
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

        fun s256Challenge(verifier: String): String =
            Base64.UrlSafe.encode(Rs256Verifier.sha256(verifier.encodeToByteArray())).trimEnd('=')
    }
}
