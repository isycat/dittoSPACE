package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.CachedMembersProvider
import space.ditto.server.core.auth.InMemoryMemberStore
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberAdmin
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.Roles
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.profile.DataAction
import space.ditto.server.core.profile.DataLogEntry
import space.ditto.server.core.profile.DataLogMonth
import space.ditto.server.core.profile.FirestorePersonalDataLogStore
import space.ditto.server.core.profile.InMemoryPersonalDataLogStore
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.MemberProfile
import space.ditto.server.core.profile.PersonalDataLog
import space.ditto.server.core.profile.PersonalDataLogStore
import space.ditto.server.core.profile.PrivacyFacts
import space.ditto.server.core.profile.ProfileRoutes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The log of who opened or changed people's sign-in details, and the privacy notice (DS-98). */
class PersonalDataLogTest {
    private val alex = Member(id = "alex", name = "Alex", role = "owner", google = "alex@example.com")
    private val corin = Member(id = "corin", name = "Corin", role = "manager", google = "corin@example.com")
    private val dana = Member(id = "dana", name = "Dana", role = Roles.CONTRIBUTOR, google = "dana@example.com")
    private val vera = Member(id = "vera", name = "Vera", role = Roles.VISITOR, google = "vera@example.com")

    /** Corin manages people and is no owner. */
    private val config = AccessConfig.DEFAULT.copy(
        roles = AccessConfig.DEFAULT.roles + ("manager" to AccessConfig.DEFAULT.roles.getValue(Roles.CONTRIBUTOR) + Permission.MEMBERS_WRITE + Permission.MEMBERS_REMOVE),
    )
    private var now = 1_798_600_000_000L // 2026-12-30

    private lateinit var routes: ProfileRoutes
    private val profiles = InMemoryProfileStore()

    private suspend fun ApplicationTestBuilder.start(log: PersonalDataLogStore = InMemoryPersonalDataLogStore(), privacy: PrivacyFacts = PrivacyFacts()) {
        lateinit var admin: MemberAdmin
        val cache = CachedMembersProvider(loader = { admin.load() })
        val access = AccessControl(initialConfig = config, membersProvider = { cache.getMembers() })
        val store = InMemoryMemberStore()
        admin = MemberAdmin(store, { listOf(alex) }, access) { now }
        admin.keepCurrent(cache)
        for (m in listOf(corin, dana, vera)) store.saveMember(m)
        routes = ProfileRoutes(
            verifier = SessionVerifier { tok -> cache.getMembers().firstOrNull { it.id == tok }?.let { MemberPrincipal(it) } },
            membersProvider = { cache.getMembers() },
            store = profiles,
            accessControl = access,
            addMemberHandler = { m, _ -> admin.add(m) },
            deleteMemberHandler = { id, _ -> admin.erase(id) },
            isHandleRetired = admin::isHandleRetired,
            memberAdmin = admin,
            dataLog = PersonalDataLog(log) { now },
            privacy = privacy,
        )
        application { routing { routes.install(this) } }
    }

    private suspend fun ApplicationTestBuilder.call(method: String, path: String, who: String, body: String? = null): HttpResponse =
        client.request(path) {
            this.method = HttpMethod.parse(method)
            cookie("__session", who)
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

    private suspend fun ApplicationTestBuilder.log(query: String = ""): JsonObject =
        CoreJson.parseToJsonElement(call("GET", "/api/personal-data-log$query", "alex").bodyAsText()).jsonObject

    private fun JsonObject.lines() = getValue("entries").jsonArray.map { e ->
        fun str(k: String) = e.jsonObject[k]?.jsonPrimitive?.content.orEmpty()
        val fields = e.jsonObject["fields"]?.jsonArray?.joinToString(",") { it.jsonPrimitive.content }
        listOfNotNull(str("by"), str("action"), str("person"), fields).joinToString(" ")
    }

    @Test
    fun itSaysWhoOpenedAndChangedWhoseDetailsAndNothingOfThem() = testApplication {
        start()
        suspend fun ok(method: String, path: String, who: String, body: String? = null) {
            now += 1000
            val r = call(method, path, who, body)
            assertTrue(r.status.value in 200..201, "$method $path: ${r.status} ${r.bodyAsText()}")
        }
        ok("GET", "/api/members/dana", "corin")
        ok("GET", "/api/members/dana", "corin") // the same look again
        ok("PATCH", "/api/members/dana", "corin", """{"name":"Dana Doe","google":"new@example.com"}""")
        ok("PATCH", "/api/members/dana", "corin", """{"name":"Dana Doe"}""") // changes nothing
        ok("POST", "/api/members", "alex", """{"id":"kim","name":"Kim","google":"kim@example.com"}""")
        ok("POST", "/api/members/dana/remove", "corin", "{}")
        ok("POST", "/api/members/dana/restore", "alex", "{}")
        ok("DELETE", "/api/members/dana", "alex", "{}")
        ok("GET", "/api/me/export", "kim")
        ok("DELETE", "/api/me", "kim", """{"confirm_handle":"kim"}""")

        val month = log()
        assertEquals("2026-12", month.getValue("month").jsonPrimitive.content)
        assertEquals(
            listOf(
                "kim erased kim", "kim downloaded kim", "alex erased dana", "alex restored dana", "corin removed dana",
                "alex added kim", "corin changed dana name,google", "corin opened dana",
            ),
            month.lines(),
        )
        assertFalse("example.com" in month.toString() || "Doe" in month.toString(), month.toString())
    }

    @Test
    fun refusedRequestsAreNotLoggedAndOnlyOwnersReadTheLog() = testApplication {
        start()
        assertEquals(HttpStatusCode.Forbidden, call("GET", "/api/members/corin", "dana").status)
        assertEquals(HttpStatusCode.Forbidden, call("GET", "/api/members/alex", "corin").status)
        assertTrue(log().lines().isEmpty())
        for (who in listOf("corin", "dana", "vera")) assertEquals(HttpStatusCode.Forbidden, call("GET", "/api/personal-data-log", who).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/personal-data-log").status)
        assertEquals(HttpStatusCode.BadRequest, call("GET", "/api/personal-data-log?before=x", "alex").status)
    }

    @Test
    fun detailsStayClosedWhileTheLogCannotBeWritten() = testApplication {
        start(object : PersonalDataLogStore {
            override suspend fun append(atMillis: Long, entry: DataLogEntry) = error("down")
            override suspend fun newest(before: String?): DataLogMonth? = null
            override suspend fun deleteBefore(month: String) = Unit
        })
        val opened = call("GET", "/api/members/dana", "corin")
        assertEquals(HttpStatusCode.ServiceUnavailable, opened.status)
        assertFalse("dana@example.com" in opened.bodyAsText())
        // A change that was made is not undone, and people always get their own data.
        assertEquals(HttpStatusCode.OK, call("POST", "/api/members/dana/remove", "corin", "{}").status)
        assertEquals(HttpStatusCode.OK, call("GET", "/api/me/export", "vera").status)
    }

    @Test
    fun olderMonthsAreReadOneAtATime() = testApplication {
        start()
        call("GET", "/api/members/dana", "alex")
        now += 60L * 86_400_000
        call("GET", "/api/members/dana", "alex")
        assertEquals("2027-02", log().getValue("month").jsonPrimitive.content)
        assertEquals("2026-12", log("?before=2027-02").getValue("month").jsonPrimitive.content)
        assertEquals("", log("?before=2026-12").getValue("month").jsonPrimitive.content)
    }

    @Test
    fun removedPeopleAreDeletedAfter30Days() = testApplication {
        start()
        val day = 86_400_000L
        profiles.saveProfile("dana", MemberProfile(status = "Away"))
        call("POST", "/api/members/dana/remove", "corin", "{}")
        now += 20 * day
        call("POST", "/api/members/vera/remove", "corin", "{}")
        now += 10 * day
        routes.deleteOldData()
        suspend fun removed() = CoreJson.parseToJsonElement(call("GET", "/api/removed-members", "alex").bodyAsText())
            .jsonObject.getValue("members").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }.sorted()
        assertEquals(listOf("dana", "vera"), removed(), "30 days are not over yet")
        now += 1000
        routes.deleteOldData()
        assertEquals(listOf("vera"), removed())
        assertEquals("", profiles.getProfile("dana").status)
        assertEquals(" expired dana", log().lines().first())
        assertEquals(HttpStatusCode.NotFound, call("POST", "/api/members/dana/restore", "alex", "{}").status)
        assertFalse(call("POST", "/api/members", "alex", """{"id":"dana","name":"Dana","google":"d@example.com"}""").status.value in 200..299, "the handle stays taken")
        assertEquals(HttpStatusCode.OK, call("POST", "/api/members/vera/restore", "alex", "{}").status)
    }

    @Test
    fun anAccountStaysUntilTheRestOfItIsDeleted() = runTest {
        val store = InMemoryMemberStore()
        store.saveMember(dana)
        val admin = MemberAdmin(store, { listOf(alex) }, AccessControl(initialConfig = config, membersProvider = { store.listMembers() })) { now }
        admin.remove("dana", "alex")
        now += 31L * 86_400_000
        assertTrue(runCatching { admin.eraseExpired({ error("down") }, {}) }.isFailure)
        assertEquals(1, admin.removed().size)
        val erased = mutableListOf<String>()
        admin.eraseExpired({}, { erased += it })
        assertEquals(listOf("dana"), erased)
        assertTrue(admin.removed().isEmpty())
    }

    @Test
    fun theLogKeeps12Months() = testApplication {
        start() // 2026-12
        call("GET", "/api/members/dana", "alex")
        now += 365L * 86_400_000 // 2027-12
        routes.deleteOldData()
        assertEquals("2026-12", log().getValue("month").jsonPrimitive.content)
        now += 5L * 86_400_000 // 2028-01
        routes.deleteOldData()
        assertEquals("", log().getValue("month").jsonPrimitive.content)
    }

    @Test
    fun dailyWorkRunsOnceADay() = runTest {
        var runs = 0
        val work = DailyWork(CoroutineScope(Dispatchers.Unconfined), { now }) { runs++; error("down") }
        repeat(3) { work.runIfDue() }
        assertEquals(1, runs)
        now += 86_400_000
        repeat(3) { work.runIfDue() }
        assertEquals(2, runs)
    }

    @Test
    fun anEntryIsOneWriteAndAMonthOneRead() = runTest {
        val calls = mutableListOf<Pair<String, String>>()
        val paths = mutableListOf<String>()
        val http = HttpClient(MockEngine { req ->
            paths += req.method.value + " " + req.url.encodedPath
            calls += req.url.encodedPath.substringAfterLast(':') to req.body.toByteArray().decodeToString()
            val answer = if (req.url.encodedPath.endsWith(":runQuery")) {
                """[{"document":{"name":"projects/p/databases/d/documents/personal_data_log/2026-12","fields":{"month":{"stringValue":"2026-12"},
                    "entries":{"mapValue":{"fields":{"e1_a":{"stringValue":"2026-12-30T01:00:00Z|alex|opened|dana|"},
                    "e2_b":{"stringValue":"2026-12-30T02:00:00Z|alex|changed|dana|name,google"},"e3_c":{"stringValue":"broken"}}}}}}}]"""
            } else {
                "{}"
            }
            respond(answer, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val store = FirestorePersonalDataLogStore(FirestoreClient(http, object : TokenProvider { override suspend fun accessToken() = "t" }, "p", "d"))
        PersonalDataLog(store) { now }.add("alex", DataAction.CHANGED, "dana", listOf("name", "google"))
        val (kind, sent) = calls.single()
        assertEquals("commit", kind)
        val write = CoreJson.parseToJsonElement(sent).jsonObject.getValue("writes").jsonArray.single().jsonObject
        val mask = write.getValue("updateMask").jsonObject.getValue("fieldPaths").jsonArray.map { it.jsonPrimitive.content }
        assertTrue(mask.size == 2 && mask[0] == "month" && Regex("entries\\.e${now}_[a-z0-9]+").matches(mask[1]), mask.toString())
        assertContains(write.getValue("update").toString(), "|alex|changed|dana|name,google")
        assertContains(write.getValue("update").toString(), "documents/personal_data_log/2026-12")

        calls.clear()
        val month = store.newest("2027-01")!!
        assertEquals(1, calls.size)
        assertContains(calls.single().second, "\"limit\":1")
        assertEquals(listOf("changed", "opened"), month.entries.map { it.action })
        assertEquals(listOf("name", "google"), month.entries.first().fields)

        calls.clear()
        paths.clear()
        store.deleteBefore("2027-01")
        assertEquals(2, paths.size, "one read and one delete: $paths")
        assertTrue(paths.last().startsWith("DELETE") && paths.last().endsWith("/personal_data_log/2026-12"), paths.toString())
    }

    @Test
    fun theNoticeSaysWhatThisServerDoes() = testApplication {
        start(privacy = PrivacyFacts(contact = "Example Ltd (privacy@example.com)", googleCloud = true, github = true, robots = true))
        val text = client.get("/api/privacy").bodyAsText()
        for (part in listOf("Example Ltd (privacy@example.com)", "GitHub hosts", "Robots can", "Firebase Authentication", "__session")) assertContains(text, part)
    }

    @Test
    fun theNoticeLeavesOutWhatThisServerDoesNotDo() = testApplication {
        start()
        val text = client.get("/api/privacy").bodyAsText()
        for (part in listOf("Who runs this", "GitHub hosts", "Robots")) assertFalse(part in text, part)
    }
}
