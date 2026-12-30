package space.ditto.server.core.auth

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLQueryComponent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.OutsideRefusal
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.receiveBoundedText
import space.ditto.server.core.reports.clientAddress
import space.ditto.server.core.respondOutsideRefusal

private const val SESSION_DAYS = 14
private const val SESSION_MAX_AGE_SECONDS = SESSION_DAYS * 24 * 3600

@Serializable
private data class SessionRequest(
    val idToken: String = "",
)

@Serializable
internal data class IdentityProviderInfo(
    val providerId: String = "",
    val displayName: String = "",
    val screenName: String = "",
    val rawId: String = "",
    val email: String = "",
)

@Serializable
internal data class IdentityAccount(
    val localId: String = "",
    val displayName: String = "",
    val email: String = "",
    val emailVerified: Boolean = false,
    val customAttributes: String = "",
    @SerialName("providerUserInfo") val providers: List<IdentityProviderInfo> = emptyList(),
)

@Serializable
private data class LookupResponse(
    val users: List<IdentityAccount> = emptyList(),
)

@Serializable
private data class SessionCookieResponse(
    val sessionCookie: String = "",
)

/**
 * Verifies the `__session` cookie on incoming API requests and maps it
 * to a [MemberPrincipal].
 */
fun interface SessionVerifier {
    suspend fun verify(cookieValue: String): MemberPrincipal?
}

/**
 * Marker implemented ONLY by the localhost-only companion local vault verifier.
 * Production verifiers NEVER implement this interface.
 */
interface UnauthenticatedSessionVerifier : SessionVerifier

/** Resolves the authenticated [MemberPrincipal] from the `__session` cookie (or local no-auth verifier). */
suspend fun ApplicationCall.resolveMember(verifier: SessionVerifier): MemberPrincipal? {
    val cookie = request.cookies["__session"]
    if (!cookie.isNullOrBlank()) {
        return verifier.verify(cookie)
    }
    return if (verifier is UnauthenticatedSessionVerifier) {
        verifier.verify("")
    } else {
        null
    }
}

/**
 * Enforces signed-in member authentication and JSON-only CSRF protection on
 * non-GET/HEAD writes (exact parity with Go `webapp.Verifier.Require`).
 */
suspend fun ApplicationCall.requireMember(
    verifier: SessionVerifier,
    block: suspend (MemberPrincipal) -> Unit,
) {
    val principal = resolveMember(verifier)
    if (principal == null) {
        respondJson(HttpStatusCode.Unauthorized, """{"error":"not_signed_in"}""")
        return
    }
    val method = request.local.method
    if (method != HttpMethod.Get && method != HttpMethod.Head) {
        val rawCt = request.headers[HttpHeaders.ContentType].orEmpty()
        val mime = rawCt.substringBefore(';').trim()
        if (!mime.equals("application/json", ignoreCase = true)) {
            respondJson(HttpStatusCode.UnsupportedMediaType, """{"error":"json_only"}""")
            return
        }
    }
    block(principal)
}

suspend fun ApplicationCall.respondJson(status: HttpStatusCode, json: String) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(json, ContentType.Application.Json, status)
}

/**
 * Kotlin/Native port of Go `webapp.Session` (`POST /api/session`).
 * Verifies a Firebase ID token against Identity Toolkit, checks membership in
 * `members.yaml`, updates custom claims when needed, and sets `__session`.
 */
class SessionHandler(
    private val http: HttpClient,
    private val projectId: String,
    private val apiKey: String,
    private val membersProvider: suspend () -> List<Member>,
    private val tokenProvider: TokenProvider,
    private val identityToolkitBase: String = "https://identitytoolkit.googleapis.com",
    /** Whether somebody is from outside, so that their items need approval. They read through this server only. */
    private val isOutsider: suspend (Member) -> Boolean = { false },
    /** Gives an account to people who were never added, while the owners allow that. */
    private val selfSignUp: SelfSignUp? = null,
) {
    fun install(routing: Routing) {
        routing.post("/api/session") {
            try {
                handle(call)
            } catch (e: OutsideRefusal) {
                call.respondOutsideRefusal(e)
            }
        }
        routing.delete("/api/session") {
            call.response.cookies.append(
                Cookie(
                    name = "__session",
                    value = "",
                    path = "/",
                    httpOnly = true,
                    secure = true,
                    maxAge = 0,
                    extensions = mapOf("SameSite" to "Lax"),
                ),
            )
            call.respondJson(HttpStatusCode.OK, """{"signed_out":true}""")
        }
    }

    private suspend fun handle(call: ApplicationCall) {
        val rawCt = call.request.headers[HttpHeaders.ContentType].orEmpty()
        val mime = rawCt.substringBefore(';').trim()
        if (!mime.equals("application/json", ignoreCase = true)) {
            call.respondJson(HttpStatusCode.UnsupportedMediaType, """{"error":"json_only"}""")
            return
        }
        val body = call.receiveBoundedText(16 * 1024)
        if (body == null) {
            call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
            return
        }
        val req = runCatching { CoreJson.decodeFromString<SessionRequest>(body) }.getOrNull()
        if (req == null || req.idToken.isBlank()) {
            call.respondJson(HttpStatusCode.BadRequest, """{"error":"bad_json"}""")
            return
        }

        val lookupResp = http.post(
            "${identityToolkitBase.trimEnd('/')}/v1/accounts:lookup?key=${apiKey.encodeURLQueryComponent()}",
        ) {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("idToken", req.idToken) }.toString())
        }
        if (lookupResp.status == HttpStatusCode.BadRequest) {
            call.respondJson(HttpStatusCode.Unauthorized, """{"error":"bad_token"}""")
            return
        }
        if (lookupResp.status != HttpStatusCode.OK) {
            call.respondJson(HttpStatusCode.BadGateway, """{"error":"unavailable"}""")
            return
        }
        val users = runCatching { CoreJson.decodeFromString<LookupResponse>(lookupResp.bodyAsText()).users }
            .getOrNull().orEmpty()
        if (users.size != 1) {
            call.respondJson(HttpStatusCode.Unauthorized, """{"error":"bad_token"}""")
            return
        }
        val account = users[0]
        val member = matchMember(membersProvider(), account) ?: selfSignUp?.join(account, clientAddress(call))
        if (member == null) {
            call.respondJson(HttpStatusCode.Forbidden, """{"error":"not_a_member"}""")
            return
        }

        val accessToken = runCatching { tokenProvider.accessToken() }.getOrNull()
        if (accessToken.isNullOrBlank()) {
            call.respondJson(HttpStatusCode.BadGateway, """{"error":"unavailable"}""")
            return
        }

        val guest = isOutsider(member)
        val claims = buildJsonObject {
            put("member", true)
            put("role", member.role)
            put("mid", member.id)
            // deploy/firestore.rules refuses this before it reads anything, so such requests cost nothing.
            if (guest) put("guest", true)
        }.toString()
        if (account.customAttributes != claims) {
            val upd = http.post("${identityToolkitBase.trimEnd('/')}/v1/projects/$projectId/accounts:update") {
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                contentType(ContentType.Application.Json)
                setBody(
                    buildJsonObject {
                        put("localId", account.localId)
                        put("customAttributes", claims)
                    }.toString(),
                )
            }
            if (upd.status != HttpStatusCode.OK) {
                call.respondJson(HttpStatusCode.BadGateway, """{"error":"unavailable"}""")
                return
            }
        }

        val cookieResp = http.post("${identityToolkitBase.trimEnd('/')}/v1/projects/$projectId:createSessionCookie") {
            header(HttpHeaders.Authorization, "Bearer $accessToken")
            contentType(ContentType.Application.Json)
            setBody(
                buildJsonObject {
                    put("idToken", req.idToken)
                    put("validDuration", SESSION_MAX_AGE_SECONDS.toString())
                }.toString(),
            )
        }
        if (cookieResp.status != HttpStatusCode.OK) {
            call.respondJson(HttpStatusCode.BadGateway, """{"error":"unavailable"}""")
            return
        }
        val sessionCookie = runCatching {
            CoreJson.decodeFromString<SessionCookieResponse>(cookieResp.bodyAsText()).sessionCookie
        }.getOrNull().orEmpty()
        if (sessionCookie.isBlank()) {
            call.respondJson(HttpStatusCode.BadGateway, """{"error":"unavailable"}""")
            return
        }

        call.response.cookies.append(
            Cookie(
                name = "__session",
                value = sessionCookie,
                path = "/",
                httpOnly = true,
                secure = true,
                maxAge = SESSION_MAX_AGE_SECONDS,
                extensions = mapOf("SameSite" to "Lax"),
            ),
        )
        val ok = buildJsonObject {
            put("member", true)
            put("id", member.id)
            put("role", member.role)
            put("guest", guest)
        }
        call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(ok))
    }

    /**
     * Takes what makes [member] a member out of their sign-in tokens, so a page that is still open loses its live reads.
     * The Firebase account itself stays: other apps can use the same Firebase project.
     */
    suspend fun forget(member: Member) {
        val token = tokenProvider.accessToken()
        val base = "${identityToolkitBase.trimEnd('/')}/v1/projects/$projectId"
        val emails = (member.emails + member.google).map { it.trim() }.filter { '@' in it }.distinct()
        if (member.firebaseUid.isBlank() && emails.isEmpty() && member.githubId == 0L) return
        val found = http.post("$base/accounts:lookup") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(
                buildJsonObject {
                    if (member.firebaseUid.isNotBlank()) put("localId", buildJsonArray { add(JsonPrimitive(member.firebaseUid)) })
                    if (emails.isNotEmpty()) put("email", buildJsonArray { emails.forEach { add(JsonPrimitive(it)) } })
                    if (member.githubId != 0L) {
                        put(
                            "federatedUserId",
                            buildJsonArray {
                                add(buildJsonObject { put("providerId", "github.com"); put("rawId", member.githubId.toString()) })
                            },
                        )
                    }
                }.toString(),
            )
        }
        check(found.status == HttpStatusCode.OK) { "the sign-in service answered ${found.status.value} to the lookup" }
        for (account in CoreJson.decodeFromString<LookupResponse>(found.bodyAsText()).users) {
            val claims = runCatching { CoreJson.parseToJsonElement(account.customAttributes).jsonObject }.getOrNull() ?: continue
            val mid = (claims["mid"] as? JsonPrimitive)?.contentOrNull ?: continue
            if (!mid.equals(member.id, ignoreCase = true)) continue
            val changed = http.post("$base/accounts:update") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(
                    buildJsonObject {
                        put("localId", account.localId)
                        put("customAttributes", JsonObject(claims - setOf("member", "role", "mid", "guest")).toString())
                    }.toString(),
                )
            }
            check(changed.status == HttpStatusCode.OK) { "the sign-in service answered ${changed.status.value} to the change" }
        }
    }
}

/** The one of [members] whose sign-in [account] is. */
internal fun matchMember(members: List<Member>, account: IdentityAccount): Member? {
    if (account.localId.isNotBlank()) {
        members.firstOrNull { it.firebaseUid.isNotBlank() && it.firebaseUid == account.localId }?.let { return it }
    }
    for (p in account.providers) {
        for (m in members) {
            when (p.providerId) {
                "google.com" -> {
                    if (account.emailVerified && (m.matchesEmail(p.email) || m.matchesEmail(account.email))) {
                        return m
                    }
                }
                "github.com" -> {
                    if (m.githubId != 0L && p.rawId == m.githubId.toString()) {
                        return m
                    }
                    if (account.emailVerified && m.matchesEmail(account.email)) {
                        return m
                    }
                }
            }
        }
    }
    if (account.emailVerified && account.email.isNotBlank()) {
        members.firstOrNull { it.matchesEmail(account.email) }?.let { return it }
    }
    return null
}
