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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionHandler
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.SignInInfo
import space.ditto.server.core.auth.parseMembersYaml
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.ProfileRoutes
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
            setBody("""{"name":"Remy Cat","status":"migrating to kotlin/native"}""")
        }
        assertEquals(HttpStatusCode.OK, patched.status)
        val patchedJson = CoreJson.parseToJsonElement(patched.bodyAsText()).jsonObject
        assertEquals("Remy Cat", patchedJson["name"]?.jsonPrimitive?.content)
        assertEquals("migrating to kotlin/native", patchedJson["status"]?.jsonPrimitive?.content)

        // GET /api/members reflects updated profile
        val members = client.get("/api/members") { cookie("__session", "valid-cookie") }
        assertEquals(HttpStatusCode.OK, members.status)
        val arr = CoreJson.parseToJsonElement(members.bodyAsText()).jsonObject["members"]!!.jsonArray
        assertEquals(1, arr.size)
        assertEquals("Remy Cat", arr[0].jsonObject["name"]?.jsonPrimitive?.content)
    }
}
