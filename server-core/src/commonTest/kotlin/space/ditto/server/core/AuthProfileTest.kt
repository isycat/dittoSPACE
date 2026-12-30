package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.CachedMembersProvider
import space.ditto.server.core.auth.InMemoryMemberStore
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionHandler
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.SignInInfo
import space.ditto.server.core.auth.mergeMembers
import space.ditto.server.core.auth.parseMembersYaml
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.ProfileRoutes
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AuthProfileTest {
    @Test
    fun parsesMembersYamlCleanly() {
        val yaml = """
            # team members
            members:
              - id: remy
                name: "Remy"
                role: owner
                google: remy@example.com
                github_id: 12345
                github: example-user
              - id: alex
                role: member
                google: alex@example.com # inline comment
        """.trimIndent()
        val parsed = parseMembersYaml(yaml)
        assertEquals(2, parsed.size)
        assertEquals("remy", parsed[0].id)
        assertEquals("Remy", parsed[0].name)
        assertEquals("owner", parsed[0].role)
        assertEquals(12345L, parsed[0].githubId)
        assertEquals("alex", parsed[1].id)
        assertEquals("alex@example.com", parsed[1].google)
    }

    @Test
    fun sessionEndpointSetsCookieForMemberAndRejectsOutsider() = testApplication {
        val members = listOf(Member(id = "remy", name = "Remy", role = "owner", google = "remy@example.com"))
        val mockHttp = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/v1/accounts:lookup") -> {
                    val bodyText = req.body.toString()
                    if (bodyText.contains("bad")) {
                        respond("""{"error":"INVALID_ID_TOKEN"}""", HttpStatusCode.BadRequest)
                    } else if (bodyText.contains("outsider")) {
                        respond(
                            """{"users":[{"localId":"u2","email":"stranger@example.com","emailVerified":true,"providerUserInfo":[{"providerId":"google.com","email":"stranger@example.com"}]}]}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else {
                        respond(
                            """{"users":[{"localId":"u1","email":"remy@example.com","emailVerified":true,"providerUserInfo":[{"providerId":"google.com","email":"remy@example.com"}]}]}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }
                path.endsWith("/accounts:update") ->
                    respond("""{"localId":"u1"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                path.endsWith(":createSessionCookie") ->
                    respond("""{"sessionCookie":"signed-cookie-value"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                else -> respond("", HttpStatusCode.NotFound)
            }
        })
        val handler = SessionHandler(
            http = mockHttp,
            projectId = "example-project",
            apiKey = "pk-test",
            membersProvider = { members },
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "gcp-tok" },
        )
        application {
            routing { handler.install(this) }
        }

        val ok = client.post("/api/session") {
            contentType(ContentType.Application.Json)
            setBody("""{"idToken":"good-token"}""")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        val setCookie = ok.headers[HttpHeaders.SetCookie].orEmpty()
        assertTrue(setCookie.contains("__session=signed-cookie-value"))
        assertTrue(setCookie.contains("HttpOnly"))
        assertTrue(setCookie.contains("Secure"))

        val outsider = client.post("/api/session") {
            contentType(ContentType.Application.Json)
            setBody("""{"idToken":"outsider-token"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, outsider.status)
    }

    @Test
    fun somebodyFromOutsideIsMarkedInTheirSignInAndOthersAreNot() = testApplication {
        val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        var claims = ""
        val mockHttp = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath
            val body = (req.body as? io.ktor.http.content.TextContent)?.text.orEmpty()
            when {
                path.endsWith("/v1/accounts:lookup") -> {
                    val who = if ("vera" in body) "vera" else "sam"
                    respond("""{"users":[{"localId":"u-$who","email":"$who@example.com","emailVerified":true}]}""", HttpStatusCode.OK, json)
                }
                path.endsWith("/accounts:update") -> { claims = body; respond("{}", HttpStatusCode.OK, json) }
                else -> respond("""{"sessionCookie":"c"}""", HttpStatusCode.OK, json)
            }
        })
        val handler = SessionHandler(
            http = mockHttp,
            projectId = "example-project",
            apiKey = "pk-test",
            membersProvider = { listOf(Member(id = "vera", role = "visitor", google = "vera@example.com"), Member(id = "sam", google = "sam@example.com")) },
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "gcp-tok" },
            isOutsider = { it.role == "visitor" },
        )
        application { routing { handler.install(this) } }
        for ((who, guest) in listOf("vera" to true, "sam" to false)) {
            val r = client.post("/api/session") { contentType(ContentType.Application.Json); setBody("""{"idToken":"$who"}""") }
            assertTrue("\"guest\":$guest" in r.bodyAsText(), r.bodyAsText())
            assertEquals(guest, "guest" in claims, claims)
        }
    }

    @Test
    fun profileEndpointsEnforceAuthCsrfAndPersistPatch() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner", google = "remy@example.com", githubId = 42L, github = "example-user")
        val verifier = SessionVerifier { cookie ->
            if (cookie == "valid-cookie") {
                MemberPrincipal(remy, SignInInfo(providers = listOf("google.com"), email = "remy@example.com"))
            } else {
                null
            }
        }
        val routes = ProfileRoutes(
            verifier = verifier,
            membersProvider = { listOf(remy) },
            store = InMemoryProfileStore(),
        )
        application {
            routing { routes.install(this) }
        }

        // Unauthenticated -> 401
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/me").status)

        // Authenticated GET /api/me
        val me = client.get("/api/me") { cookie("__session", "valid-cookie") }
        assertEquals(HttpStatusCode.OK, me.status)
        val meJson = CoreJson.parseToJsonElement(me.bodyAsText()).jsonObject
        assertEquals("remy", meJson["id"]?.jsonPrimitive?.content)
        assertEquals("owner", meJson["role"]?.jsonPrimitive?.content)

        // Non-JSON PATCH -> 415 CSRF guard
        val badCt = client.patch("/api/me") {
            cookie("__session", "valid-cookie")
            contentType(ContentType.Text.Plain)
            setBody("""{"status":"shipping"}""")
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, badCt.status)

        // Valid PATCH /api/me
        val patched = client.patch("/api/me") {
            cookie("__session", "valid-cookie")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Remy Example","status":"migrating to kotlin/native"}""")
        }
        assertEquals(HttpStatusCode.OK, patched.status)
        val patchedJson = CoreJson.parseToJsonElement(patched.bodyAsText()).jsonObject
        assertEquals("Remy Example", patchedJson["name"]?.jsonPrimitive?.content)
        assertEquals("migrating to kotlin/native", patchedJson["status"]?.jsonPrimitive?.content)

        // GET /api/members reflects updated profile
        val members = client.get("/api/members") { cookie("__session", "valid-cookie") }
        assertEquals(HttpStatusCode.OK, members.status)
        val arr = CoreJson.parseToJsonElement(members.bodyAsText()).jsonObject["members"]!!.jsonArray
        assertEquals(1, arr.size)
        assertEquals("Remy Example", arr[0].jsonObject["name"]?.jsonPrimitive?.content)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun membersLoadLazilyFromGitHubWithCacheAndAuthenticateSession() = testApplication {
        val membersYaml = """
            members:
              - id: remy
                name: Remy
                role: owner
                emails: [remy@example.com, remy.alt@example.com]
                firebase_uid: uid-remy-1
              - id: bob
                name: Bob
                role: member
                email: bob@example.com
        """.trimIndent()
        val parsed = parseMembersYaml(membersYaml)
        assertEquals(2, parsed.size)
        assertEquals(listOf("remy@example.com", "remy.alt@example.com"), parsed[0].emails)
        assertEquals("uid-remy-1", parsed[0].firebaseUid)
        assertTrue(parsed[0].matchesEmail("REMY.ALT@example.com"))
        assertEquals("bob@example.com", parsed[1].google)

        var ghCalls = 0
        var now = 10_000L
        val mockGhHttp = HttpClient(MockEngine { req ->
            ghCalls++
            if (ghCalls == 1) {
                // Transient GitHub error on first attempt -> must NOT cache empty list!
                respond("server error", HttpStatusCode.InternalServerError)
            } else {
                val b64 = Base64.encode(membersYaml.encodeToByteArray())
                val body = buildJsonObject {
                    put("path", "config/members.yaml")
                    put("sha", "sha-m1")
                    put("encoding", "base64")
                    put("content", b64)
                }
                respond(
                    content = CoreJson.encodeToString(body),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        })
        val gh = GitHubClient(http = mockGhHttp, owner = "org", repo = "data", tokenProvider = { "gh-tok" })
        val cachedMembers = CachedMembersProvider(
            loader = { gh.getFile("config/members.yaml")?.content?.let(::parseMembersYaml) },
            cacheTtlMillis = 60_000L,
            nowMillis = { now },
        )

        // Attempt 1 fails transiently -> empty, NOT cached
        assertEquals(0, cachedMembers.getMembers().size)
        // Attempt 2 succeeds -> populated & cached
        assertEquals(2, cachedMembers.getMembers().size)
        assertEquals(2, ghCalls)
        // Attempt 3 within 60s hits cache
        now += 30_000L
        assertEquals(2, cachedMembers.getMembers().size)
        assertEquals(2, ghCalls)

        // SessionHandler authenticates using lazy GitHub-loaded members (via emails list)
        val mockAuthHttp = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/v1/accounts:lookup") ->
                    respond(
                        """{"users":[{"localId":"other-uid","email":"remy.alt@example.com","emailVerified":true,"providerUserInfo":[{"providerId":"google.com","email":"remy.alt@example.com"}]}]}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                path.endsWith("/accounts:update") ->
                    respond("""{"localId":"other-uid"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                path.endsWith(":createSessionCookie") ->
                    respond("""{"sessionCookie":"gh-member-cookie"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                else -> respond("", HttpStatusCode.NotFound)
            }
        })
        val handler = SessionHandler(
            http = mockAuthHttp,
            projectId = "example-project",
            apiKey = "pk-test",
            membersProvider = { cachedMembers.getMembers() },
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "gcp-tok" },
        )
        application {
            routing { handler.install(this) }
        }

        val ok = client.post("/api/session") {
            contentType(ContentType.Application.Json)
            setBody("""{"idToken":"remy-token"}""")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        val okJson = CoreJson.parseToJsonElement(ok.bodyAsText()).jsonObject
        assertEquals("remy", okJson["id"]?.jsonPrimitive?.content)
        assertEquals("owner", okJson["role"]?.jsonPrimitive?.content)
    }

    @Test
    fun addMemberPersistsToMemberStoreAndRefreshesCacheWithoutGitWrites() = testApplication {
        val owner = Member(id = "remy", name = "Remy", role = "owner", google = "remy@example.com")
        val memberStore = InMemoryMemberStore()
        val cachedMembers = CachedMembersProvider(
            loader = { mergeMembers(listOf(owner), memberStore.listMembers()) },
        )
        val verifier = SessionVerifier { cookie ->
            when (cookie) {
                "owner-cookie" -> MemberPrincipal(owner)
                "member-cookie" -> MemberPrincipal(Member(id = "alex", name = "Alex", role = "contributor", google = "alex@example.com"))
                else -> null
            }
        }
        val routes = ProfileRoutes(
            verifier = verifier,
            membersProvider = { cachedMembers.getMembers() },
            store = InMemoryProfileStore(),
            accessControl = AccessControl(),
            addMemberHandler = { newMember, _ ->
                memberStore.saveMember(newMember)
                val current = cachedMembers.getMembers()
                cachedMembers.updateCache(mergeMembers(current, listOf(newMember)))
                newMember
            },
        )
        application {
            routing { routes.install(this) }
        }

        // Non-owner cannot add members -> 403
        val forbidden = client.post("/api/members") {
            cookie("__session", "member-cookie")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"robin","name":"Robin","google":"robin@example.com","role":"contributor"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, forbidden.status)

        // Unknown role rejected -> 400
        val badRole = client.post("/api/members") {
            cookie("__session", "owner-cookie")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"robin","name":"Robin","google":"robin@example.com","role":"ghost"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badRole.status)

        // Owner adds member -> 201 Created, persisted in MemberStore & immediately visible
        val created = client.post("/api/members") {
            cookie("__session", "owner-cookie")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"robin","name":"Robin","google":"robin@example.com","role":"contributor"}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        val createdJson = CoreJson.parseToJsonElement(created.bodyAsText()).jsonObject["member"]!!.jsonObject
        assertEquals("robin", createdJson["id"]?.jsonPrimitive?.content)
        assertEquals("Robin", createdJson["name"]?.jsonPrimitive?.content)
        assertEquals("contributor", createdJson["role"]?.jsonPrimitive?.content)

        // Immediately listed by GET /api/members with no restart
        val listResp = client.get("/api/members") { cookie("__session", "owner-cookie") }
        assertEquals(HttpStatusCode.OK, listResp.status)
        val membersArr = CoreJson.parseToJsonElement(listResp.bodyAsText()).jsonObject["members"]!!.jsonArray
        assertEquals(setOf("remy", "robin"), membersArr.map { it.jsonObject["id"]!!.jsonPrimitive.content }.toSet())

        // Stored in runtime MemberStore
        assertEquals(1, memberStore.listMembers().size)
        assertEquals("robin@example.com", memberStore.listMembers().single().google)

        // Duplicate handle -> 409
        val dupHandle = client.post("/api/members") {
            cookie("__session", "owner-cookie")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"robin","name":"Robin 2","google":"other@example.com","role":"contributor"}""")
        }
        assertEquals(HttpStatusCode.Conflict, dupHandle.status)

        // Duplicate Google email -> 409
        val dupEmail = client.post("/api/members") {
            cookie("__session", "owner-cookie")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"robin2","name":"Robin 2","google":"robin@example.com","role":"contributor"}""")
        }
        assertEquals(HttpStatusCode.Conflict, dupEmail.status)
    }
}
