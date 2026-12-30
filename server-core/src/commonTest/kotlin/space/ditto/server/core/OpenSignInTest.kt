package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.InMemoryMemberStore
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberAdmin
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.MemberStore
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Roles
import space.ditto.server.core.auth.SelfSignUp
import space.ditto.server.core.auth.SessionHandler
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.mergeMembers
import space.ditto.server.core.gcp.DocumentStore
import space.ditto.server.core.gcp.FirestoreDocument
import space.ditto.server.core.gcp.FirestoreMemberStore
import space.ditto.server.core.gcp.FirestoreProfileStore
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.MemberProfile
import space.ditto.server.core.profile.ProfileRoutes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** DS-111: anyone can sign in when an owner turned that on, and becomes a visitor. */
class OpenSignInTest {
    private val owner = Member(id = "alex", name = "Alex", role = "owner", google = "alex@example.com")
    private val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    /** Firebase's answers. A token `google:<name>` or `github:<id>` signs in as that account. */
    private val firebase = HttpClient(MockEngine { req ->
        val body = (req.body as? io.ktor.http.content.TextContent)?.text.orEmpty()
        when {
            req.url.encodedPath.endsWith("/accounts:lookup") -> {
                val (provider, who) = CoreJson.parseToJsonElement(body).jsonObject["idToken"]!!.jsonPrimitive.content.split(":")
                val user = when (provider) {
                    "github" -> """{"localId":"gh-$who","providerUserInfo":[{"providerId":"github.com","rawId":"$who","screenName":"octo$who"}]}"""
                    "unverified" -> """{"localId":"un-$who","email":"$who@example.com","providerUserInfo":[{"providerId":"google.com","email":"$who@example.com"}]}"""
                    "password" -> """{"localId":"pw-$who","email":"$who@example.com","emailVerified":true,"providerUserInfo":[{"providerId":"password","email":"$who@example.com"}]}"""
                    else -> """{"localId":"go-$who","displayName":"Name of $who","email":"$who@example.com","emailVerified":true,"providerUserInfo":[{"providerId":"google.com","email":"$who@example.com"}]}"""
                }
                respond("""{"users":[$user]}""", HttpStatusCode.OK, json)
            }
            else -> respond("""{"sessionCookie":"c"}""", HttpStatusCode.OK, json)
        }
    })

    private inner class Site(
        config: AccessConfig,
        val store: MemberStore = InMemoryMemberStore(),
        numbers: OutsideNumbers = OutsideNumbers(),
        members: (suspend () -> List<Member>)? = null,
        configMembers: suspend () -> List<Member> = { listOf(owner) },
    ) {
        val access = AccessControl(initialConfig = config, membersProvider = { people() })
        val people: suspend () -> List<Member> = members ?: { mergeMembers(listOf(owner), store.listMembers()) }
        val admin = MemberAdmin(store, configMembers, access)
        val joined = mutableListOf<String>()
        val sessions = SessionHandler(
            http = firebase,
            projectId = "example-project",
            apiKey = "pk-test",
            membersProvider = people,
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "t" },
            isOutsider = { !access.isTrusted(it.id, it.role) },
            selfSignUp = SelfSignUp(access, { admin }, people, OutsideLimits(numbers), onJoined = { joined += it.id }),
        )
        val verifier = SessionVerifier { id -> people().firstOrNull { it.id == id }?.let(::MemberPrincipal) }
    }

    private val open = AccessConfig.DEFAULT.copy(openSignIn = true)

    private fun ApplicationTestBuilder.start(site: Site) = application {
        routing {
            site.sessions.install(this)
            site.access.install(this, site.verifier)
        }
    }

    private suspend fun ApplicationTestBuilder.signIn(token: String, address: String = "10.0.0.1"): HttpResponse = client.post("/api/session") {
        header("X-Forwarded-For", address)
        contentType(ContentType.Application.Json)
        setBody("""{"idToken":"$token"}""")
    }

    private suspend fun ApplicationTestBuilder.turn(on: Boolean, who: String): HttpResponse = client.put("/api/access/sign-in") {
        cookie("__session", who)
        contentType(ContentType.Application.Json)
        setBody("""{"open":$on}""")
    }

    @Test
    fun strangersStayOutUnlessAnOwnerLetsThemIn() = testApplication {
        val site = Site(AccessConfig.DEFAULT)
        site.store.saveMember(Member(id = "corin", role = Roles.CONTRIBUTOR, google = "corin@example.com"))
        site.access.saveConfig(
            AccessConfig.DEFAULT.copy(
                roles = AccessConfig.DEFAULT.roles + ("lead" to AccessConfig.DEFAULT.roles.getValue(Roles.CONTRIBUTOR) + Permission.ACCESS_WRITE),
                actors = mapOf("corin" to listOf("lead")),
            ),
            "alex",
        )
        start(site)
        assertEquals(HttpStatusCode.Forbidden, signIn("google:vera").status, "off by default")
        assertEquals(HttpStatusCode.Forbidden, turn(true, "corin").status, "changing roles is not enough")
        val byYaml = client.put("/api/access") {
            cookie("__session", "corin")
            contentType(ContentType.Application.Json)
            setBody(JsonObject(mapOf("yaml" to JsonPrimitive(AccessControl.renderAccessYaml(site.access.config().copy(openSignIn = true))))).toString())
        }
        assertEquals(HttpStatusCode.OK, byYaml.status, byYaml.bodyAsText())
        assertFalse(site.access.config().openSignIn, "nor is saving the whole file")

        assertEquals(HttpStatusCode.OK, turn(true, "alex").status)
        assertTrue(site.access.isSignInOpen())
        val let = signIn("google:vera")
        assertEquals(HttpStatusCode.OK, let.status)
        val answer = CoreJson.parseToJsonElement(let.bodyAsText()).jsonObject
        assertEquals("visitor", answer["role"]!!.jsonPrimitive.content)
        assertEquals("true", answer["guest"]!!.jsonPrimitive.content)
        val vera = site.store.listMembers().single { it.google == "vera@example.com" }
        assertEquals("Name of vera", vera.name)
        assertFalse("vera" in vera.id, vera.id)
        assertEquals(listOf(vera.id), site.joined.toList())
        assertEquals(HttpStatusCode.Forbidden, turn(false, vera.id).status)
        assertEquals(HttpStatusCode.OK, signIn("github:77").status)
        assertEquals("octo77", site.store.listMembers().single { it.githubId == 77L }.name)

        // Another save keeps the setting, and turning it off stops new people only.
        site.access.setProjectPrivate("secret", true, "alex")
        assertTrue(site.access.isSignInOpen())
        assertEquals(HttpStatusCode.OK, turn(false, "alex").status)
        assertEquals(HttpStatusCode.Forbidden, signIn("google:viola").status)
        assertEquals(HttpStatusCode.OK, signIn("google:vera").status)
        assertEquals(3, site.store.listMembers().size)
    }

    @Test
    fun onePersonGetsOneAccountAndOnlyWithAProvenOne() = testApplication {
        val site = Site(open)
        start(site)
        coroutineScope { List(4) { async { signIn("google:vera") } }.awaitAll() }.forEach { assertEquals(HttpStatusCode.OK, it.status) }
        assertEquals(1, site.store.listMembers().size)
        assertEquals("alex", CoreJson.parseToJsonElement(signIn("google:alex").bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.Forbidden, signIn("unverified:vic").status)
        assertEquals(HttpStatusCode.Forbidden, signIn("password:vic").status)
        assertEquals(1, site.store.listMembers().size)
    }

    @Test
    fun removedPeopleStayOut() = testApplication {
        val site = Site(open)
        start(site)
        signIn("google:vera")
        site.admin.remove(site.store.listMembers().single().id, "alex")
        assertEquals(HttpStatusCode.Forbidden, signIn("google:vera").status)
        assertTrue(site.store.listMembers().isEmpty())
    }

    @Test
    fun nobodyJoinsWhileTheVisitorRoleIsGoneOrTrusted() = testApplication {
        val roles = AccessConfig.DEFAULT.roles
        val trusted = roles + (Roles.VISITOR to roles.getValue(Roles.VISITOR) + Permission.ITEMS_CREATE_APPROVED)
        val site = Site(open.copy(roles = trusted))
        start(site)
        suspend fun problem() = CoreJson.parseToJsonElement(client.get("/api/access") { cookie("__session", "alex") }.bodyAsText()).jsonObject["open_sign_in_problem"]?.jsonPrimitive?.content
        assertEquals(HttpStatusCode.Forbidden, signIn("google:vera").status)
        assertFalse(site.access.isSignInOpen())
        assertEquals("trusted", problem())
        assertEquals(HttpStatusCode.Conflict, turn(true, "alex").status)
        assertEquals(HttpStatusCode.OK, turn(false, "alex").status, "off always works")
        site.access.saveConfig(open.copy(roles = roles - Roles.VISITOR), "alex")
        assertEquals("gone", problem())
        assertEquals(HttpStatusCode.Forbidden, signIn("google:vera").status)
        site.access.saveConfig(open, "alex")
        assertEquals(null, problem())
        assertEquals(HttpStatusCode.OK, signIn("google:vera").status)
    }

    @Test
    fun newAccountsAreLimited() = testApplication {
        val site = Site(open, numbers = OutsideNumbers(joinsPerHour = 2, joinsPerDayTogether = 4))
        start(site)
        repeat(2) { assertEquals(HttpStatusCode.OK, signIn("google:a$it").status) }
        val refused = signIn("google:a2")
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertContains(refused.bodyAsText(), "no_new_accounts")
        assertEquals(HttpStatusCode.OK, signIn("google:a0").status, "who has an account isn't counted")
        repeat(2) { assertEquals(HttpStatusCode.OK, signIn("google:b$it", "10.0.0.2").status) }
        assertEquals(HttpStatusCode.TooManyRequests, signIn("google:c", "10.0.0.3").status, "all together")
        assertEquals(4, site.store.listMembers().size)
    }

    @Test
    fun theNumberOfPeopleFromOutsideIsLimited() = testApplication {
        val site = Site(open, numbers = OutsideNumbers(peopleTogether = 1))
        start(site)
        assertEquals(HttpStatusCode.OK, signIn("google:vera").status)
        assertEquals(HttpStatusCode.TooManyRequests, signIn("google:viola", "10.0.0.2").status)
    }

    /** A failed read must not turn somebody from the team into a second, new visitor. */
    @Test
    fun nobodyIsTakenForAStrangerWhileTheListIsIncomplete() = testApplication {
        val site = Site(open, members = { listOf(owner) })
        site.store.saveMember(Member(id = "corin", role = Roles.CONTRIBUTOR, google = "corin@example.com"))
        start(site)
        assertEquals("corin", CoreJson.parseToJsonElement(signIn("google:corin").bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content)

        val unread = Site(open, members = { emptyList() }, configMembers = { emptyList() })
        assertTrue(runCatching { unread.admin.loadAll() }.isFailure)
    }

    @Test
    fun theSettingIsSavedOnlyWhenItIsOn() {
        assertFalse("open_sign_in" in AccessControl.renderAccessYaml(AccessConfig.DEFAULT))
        assertTrue(AccessControl.parseAccessYaml(AccessControl.renderAccessYaml(open)).openSignIn)
        for (other in listOf("", "open_sign_in: false\n", "open_sign_in: maybe\n", "open_sign_in:\n")) {
            assertFalse(AccessControl.parseAccessYaml("version: 3\n${other}roles:\n  owner: [ADMIN]\n").openSignIn, other)
        }
        val shown = { on: Boolean -> ClientConfig(openSignIn = { on }).toScriptBytes().decodeToString() }
        assertContains(shown(true), "\"openSignIn\":true")
        assertContains(shown(false), "\"openSignIn\":false")
    }

    @Test
    fun peopleFromOutsideDontSeeEachOtherAndTheTeamSeesWhoTheyAre() = testApplication {
        val people = listOf(owner, Member(id = "vera", role = Roles.VISITOR), Member(id = "vic", role = Roles.VISITOR), Member(id = "wren", role = Roles.VISITOR))
        val access = AccessControl(initialConfig = AccessConfig.DEFAULT.copy(projects = mapOf("alpha" to mapOf("wren" to listOf(Roles.CONTRIBUTOR)))))
        val routes = ProfileRoutes(
            verifier = SessionVerifier { id -> people.firstOrNull { it.id == id }?.let(::MemberPrincipal) },
            membersProvider = { people },
            store = InMemoryProfileStore(),
            accessControl = access,
        )
        application { routing { routes.install(this) } }
        suspend fun seenBy(who: String) = CoreJson.parseToJsonElement(client.get("/api/members") { cookie("__session", who) }.bodyAsText())
            .jsonObject["members"]!!.jsonArray.associate { it.jsonObject["id"]!!.jsonPrimitive.content to it.jsonObject }
        assertEquals(setOf("alex", "vera", "wren"), seenBy("vera").keys)
        assertFalse(seenBy("vera").values.any { "outside" in it })
        val all = seenBy("alex")
        assertEquals(people.map { it.id }.toSet(), all.keys)
        assertEquals(setOf("vera", "vic", "wren"), all.filterValues { "outside" in it }.keys)
        assertEquals("[\"alpha\"]", all.getValue("wren")["trusted_in"].toString())
        assertEquals("[]", all.getValue("vera")["trusted_in"].toString())
    }

    @Test
    fun manyPeopleDontCostAReadEachTime() = runTest {
        var reads = 0
        var now = 0L
        val docs = linkedMapOf<String, FirestoreDocument>()
        val fs = object : DocumentStore {
            override suspend fun getDocument(path: String) = docs[path].also { reads++ }
            override suspend fun patchDocument(path: String, fields: JsonObject, updateMask: List<String>?, timestampFields: Set<String>) =
                FirestoreDocument(path, fields).also { docs[path] = it }
            override suspend fun deleteDocument(path: String) = docs.remove(path) != null
            override suspend fun listDocuments(collectionPath: String, pageSize: Int) =
                docs.filterKeys { it.startsWith("$collectionPath/") }.values.toList().also { reads += it.size }
        }
        val members = FirestoreMemberStore(fs) { now }
        val profiles = FirestoreProfileStore(fs) { now }
        members.saveMember(Member(id = "vera", google = "vera@example.com"))
        profiles.getProfile("vera")
        assertEquals("vera", members.listMembers().single().id)
        reads = 0
        repeat(5) { members.listMembers(); members.listRemoved(); profiles.getProfile("vera") }
        assertEquals(0, reads)
        // Changes show at once.
        members.saveMember(Member(id = "vic", google = "vic@example.com"))
        assertEquals(2, members.listMembers().size)
        profiles.saveProfile("vera", MemberProfile(name = "Vera"))
        assertEquals("Vera", profiles.getProfile("vera").name)
        members.deleteMember("vic")
        assertEquals(listOf("vera"), members.listMembers().map { it.id })
        profiles.deleteProfile("vera")
        assertEquals("", profiles.getProfile("vera").name)
        // And what somebody changed in the database itself, after a while.
        docs.remove("members/vera")
        now += 11 * 60_000L
        assertTrue(members.listMembers().isEmpty())
    }
}
