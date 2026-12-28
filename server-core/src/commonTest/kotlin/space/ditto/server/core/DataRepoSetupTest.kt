package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.core.ProjectDto
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.firstOwner
import space.ditto.server.core.auth.parseMembersYaml
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.DataRepoSetupRoutes
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitHubEventsAppStore
import space.ditto.server.core.git.StoredGitHubAppTokens
import space.ditto.server.core.git.loadMembers
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalEncodingApi::class)
class DataRepoSetupTest {
    private val alex = firstOwner(id = "Alex", name = "Alex: the first", google = "alex@example.com")!!

    /** GitHub and Secret Manager, as far as a new server uses them. */
    private inner class Cloud(var secret: String? = null, var installed: Boolean = false, val organization: Boolean = false) {
        val files = mutableMapOf<String, String>()
        var secretStatus = HttpStatusCode.NotFound
        var githubDown = false

        val http = HttpClient(MockEngine { req ->
            val url = req.url.toString()
            fun json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
                respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            when {
                url.contains(":addVersion") -> {
                    val sent = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                    secret = sent["payload"]!!.jsonObject["data"]!!.jsonPrimitive.content
                    json("{}")
                }
                url.contains(":access") ->
                    secret?.let { json("""{"payload":{"data":"$it"}}""") } ?: json("{}", secretStatus)
                githubDown -> json("{}", HttpStatusCode.ServiceUnavailable)
                url.contains("/app-manifests/good-code/conversions") ->
                    json("""{"id":42,"slug":"dittospace-data-example","pem":${CoreJson.encodeToString(TEST_KEY)},"webhook_secret":"hook"}""", HttpStatusCode.Created)
                url.contains("/users/") -> json("""{"type":"${if (organization) "Organization" else "User"}"}""")
                url.endsWith("/installation") -> if (installed) json("""{"id":7}""") else json("{}", HttpStatusCode.NotFound)
                url.endsWith("/access_tokens") -> json("""{"token":"repo-token"}""", HttpStatusCode.Created)
                url.contains("/contents/") -> {
                    assertEquals("Bearer repo-token", req.headers[HttpHeaders.Authorization])
                    val path = req.url.encodedPath.substringAfter("/contents/")
                    if (req.method == HttpMethod.Put) {
                        val sent = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                        files[path] = Base64.decode(sent["content"]!!.jsonPrimitive.content).decodeToString()
                        json("""{"content":{"sha":"s"}}""", HttpStatusCode.Created)
                    } else {
                        files[path]?.let { json("""{"path":"$path","sha":"s","encoding":"base64","content":"${Base64.encode(it.encodeToByteArray())}"}""") }
                            ?: json("{}", HttpStatusCode.NotFound)
                    }
                }
                else -> json("{}", HttpStatusCode.NotFound)
            }
        })
        val store = GitHubEventsAppStore(http, "projects/p/secrets/data", object : TokenProvider { override suspend fun accessToken() = "gcp" })
        private val tokens = StoredGitHubAppTokens(http, store, "example", "data")
        val gh = GitHubClient(http = http, owner = "example", repo = "data", tokenProvider = { tokens.accessToken() })
    }

    private fun ApplicationTestBuilder.serve(cloud: Cloud) {
        val verifier = SessionVerifier {
            when (it) {
                "alex" -> MemberPrincipal(alex)
                "sam" -> MemberPrincipal(Member(id = "sam", role = "contributor"))
                else -> null
            }
        }
        val routes = DataRepoSetupRoutes(
            verifier = verifier,
            accessControl = AccessControl(github = cloud.gh),
            http = cloud.http,
            store = cloud.store,
            gh = cloud.gh,
            dataRepo = "example/data",
            publicOrigin = "https://dittospace.example.com",
            firstOwner = alex,
            firstProject = ProjectDto(id = "example-team", key = "EXAM", name = "Example Team"),
        )
        application { routing { routes.install(this) } }
    }

    private suspend fun ApplicationTestBuilder.open(path: String, who: String = "alex"): HttpResponse =
        createClient { followRedirects = false }.get(path) { cookie("__session", who) }

    @Test
    fun ownerConnectsAnEmptyRepoFromStartToFinish() = testApplication {
        val cloud = Cloud()
        serve(cloud)

        val create = open("/github/setup").bodyAsText()
        assertContains(create, "&quot;contents&quot;:&quot;write&quot;")
        assertContains(create, "dittospace-data-example")
        // GitHub refuses a redirect_url with a query string.
        assertContains(create, "/github/setup/callback&quot;")
        val state = assertNotNull(Regex("""action="https://github\.com/settings/apps/new\?state=([A-Za-z0-9_-]+)"""").find(create)).groupValues[1]

        val back = open("/github/setup/callback?code=good-code&state=$state")
        assertEquals("https://github.com/apps/dittospace-data-example/installations/new", back.headers[HttpHeaders.Location])
        assertNotNull(cloud.secret)
        // The same answer does not count twice.
        assertEquals(HttpStatusCode.BadRequest, open("/github/setup/callback?code=good-code&state=$state").status)

        assertContains(open("/github/setup").bodyAsText(), "Install the GitHub App")
        assertEquals(emptyMap(), cloud.files.toMap())

        cloud.installed = true
        assertContains(open("/github/setup").bodyAsText(), "GitHub is connected")
        assertEquals(listOf(alex), parseMembersYaml(cloud.files.getValue("config/members.yaml")))
        val project = GitHubBacklogStore.parseProjectsYaml(cloud.files.getValue("config/projects.yaml")).single().dto
        assertEquals("example-team" to "Example Team", project.id to project.name)
    }

    @Test
    fun aRepoThatIsAlreadyInUseIsLeftAlone() = testApplication {
        val cloud = Cloud(secret = storedApp(), installed = true)
        cloud.files["config/members.yaml"] = "members:\n  - id: robin\n"
        serve(cloud)
        assertContains(open("/github/setup").bodyAsText(), "GitHub is connected")
        assertEquals(mapOf("config/members.yaml" to "members:\n  - id: robin\n"), cloud.files.toMap())
    }

    @Test
    fun onlyAnOwnerGetsIn() = testApplication {
        val cloud = Cloud()
        serve(cloud)
        for (path in listOf("/github/setup", "/github/setup/callback?code=good-code&state=x")) {
            assertEquals(HttpStatusCode.Unauthorized, open(path, who = "nobody").status)
            assertEquals(HttpStatusCode.Forbidden, open(path, who = "sam").status)
        }
        assertEquals(HttpStatusCode.BadRequest, open("/github/setup/callback?code=good-code&state=made-up").status)
        assertNull(cloud.secret)
    }

    @Test
    fun anAppForAnOrganizationIsMadeInThatOrganization() = testApplication {
        serve(Cloud(organization = true))
        assertContains(open("/github/setup").bodyAsText(), "action=\"https://github.com/organizations/example/settings/apps/new?state=")
    }

    @Test
    fun anUnreadableSecretIsNotMistakenForANewServer() = testApplication {
        val cloud = Cloud().apply { secretStatus = HttpStatusCode.ServiceUnavailable }
        serve(cloud)
        val page = open("/github/setup")
        assertEquals(HttpStatusCode.BadGateway, page.status)
        assertFalse(page.bodyAsText().contains("name=\"manifest\""))
    }

    @Test
    fun theNamedOwnerIsTheOnlyMemberUntilTheRepoHasAList() = runTest {
        assertEquals(listOf(alex), Cloud().let { loadMembers(it.gh, it.store, alex) })
        assertEquals(listOf(alex), Cloud(secret = storedApp()).let { loadMembers(it.gh, it.store, alex) })
        assertEquals(listOf(alex), Cloud(secret = storedApp(), installed = true).let { loadMembers(it.gh, it.store, alex) })

        val inUse = Cloud(secret = storedApp(), installed = true)
        inUse.files["config/members.yaml"] = "members:\n  - id: robin\n"
        assertEquals(listOf("robin"), loadMembers(inUse.gh, inUse.store, alex)?.map { it.id })
    }

    @Test
    fun aFailureDoesNotBringBackTheNamedOwner() = runTest {
        val noSecrets = Cloud().apply { secretStatus = HttpStatusCode.Forbidden }
        assertFailsWith<IllegalStateException> { loadMembers(noSecrets.gh, noSecrets.store, alex) }
        val noGitHub = Cloud(secret = storedApp(), installed = true).apply { githubDown = true }
        assertFailsWith<IllegalStateException> { loadMembers(noGitHub.gh, noGitHub.store, alex) }
    }

    @Test
    fun anOwnerNeedsAHandleAndAGoogleAccount() {
        assertEquals("alex", alex.id)
        assertEquals("owner", alex.role)
        assertNull(firstOwner(id = "", name = "Alex", google = "alex@example.com"))
        assertNull(firstOwner(id = "alex", name = "Alex", google = ""))
        assertNull(firstOwner(id = "a/b", name = "Alex", google = "alex@example.com"))
    }

    private fun storedApp(): String = Base64.encode(
        """{"app_id":42,"slug":"dittospace-data-example","webhook_secret":"hook","private_key_pem":${CoreJson.encodeToString(TEST_KEY)}}""".encodeToByteArray(),
    )
}
