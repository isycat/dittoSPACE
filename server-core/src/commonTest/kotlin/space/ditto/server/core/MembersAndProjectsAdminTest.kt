package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.request.cookie
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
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
import space.ditto.server.core.auth.MemberStore
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.RemovedMember
import space.ditto.server.core.auth.Roles
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.gcp.DocumentStore
import space.ditto.server.core.gcp.FirestoreDocument
import space.ditto.server.core.gcp.FirestoreMemberStore
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitWorker
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.MemberProfile
import space.ditto.server.core.profile.ProfileRoutes
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiRoutes
import space.ditto.server.core.wiki.WikiService
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Editing and removing people, and deleting projects, from Settings. Both can be undone. */
class MembersAndProjectsAdminTest {
    private val alex = Member(id = "alex", name = "Alex", role = "owner", google = "alex@example.com")
    private val rowan = Member(id = "rowan", name = "Rowan", role = "owner", google = "rowan@example.com")
    private val dana = Member(id = "dana", name = "Dana", role = Roles.CONTRIBUTOR, google = "dana@example.com", githubId = 7L, firebaseUid = "u-dana")
    private val corin = Member(id = "corin", name = "Corin", role = "manager", google = "corin@example.com")
    private val plain = Member(id = "plain", name = "Plain", role = Roles.CONTRIBUTOR, google = "plain@example.com")

    private val config = AccessConfig.DEFAULT.copy(
        roles = AccessConfig.DEFAULT.roles + mapOf(
            "manager" to AccessConfig.DEFAULT.roles.getValue(Roles.CONTRIBUTOR) +
                setOf(Permission.MEMBERS_WRITE, Permission.MEMBERS_REMOVE, Permission.PROJECTS_DELETE),
        ),
    )

    private suspend fun HttpClient.call(method: String, path: String, by: String, body: String? = null): HttpResponse =
        request(path) {
            this.method = HttpMethod.parse(method)
            cookie("__session", by)
            if (method != "GET") contentType(ContentType.Application.Json)
            if (body != null) setBody(body)
        }

    private suspend fun HttpResponse.json(): JsonObject = CoreJson.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpResponse.refused(status: HttpStatusCode, code: String) {
        assertEquals(status, this.status, bodyAsText())
        assertContains(bodyAsText(), code)
    }

    private inner class People(val store: MemberStore = InMemoryMemberStore()) {
        val access = AccessControl(initialConfig = config)
        val profiles = InMemoryProfileStore()
        val forgotten = mutableListOf<String>()
        val admin = MemberAdmin(store, { listOf(alex) }, access, forget = { forgotten += it.id })
        val cache = CachedMembersProvider(loader = { admin.load() }, ownerGoogle = "", ownerGithubId = 0L)

        suspend fun ApplicationTestBuilder.start() {
            for (m in listOf(rowan, dana, corin, plain)) store.saveMember(m)
            admin.keepCurrent(cache)
            val verifier = SessionVerifier { tok -> cache.getMembers().firstOrNull { it.id == tok }?.let { MemberPrincipal(it) } }
            val routes = ProfileRoutes(
                verifier = verifier,
                membersProvider = cache::getMembers,
                store = profiles,
                accessControl = access,
                addMemberHandler = { m, _ -> admin.add(m) },
                deleteMemberHandler = { id, _ -> admin.erase(id) },
                isHandleRetired = admin::isHandleRetired,
                memberAdmin = admin,
            )
            application {
                routing {
                    routes.install(this)
                    access.install(this, verifier)
                }
            }
            startApplication()
        }
    }

    @Test
    fun theRolesOfferedAreTheOnesThatMayBeGiven() = testApplication {
        with(People()) { start() }
        suspend fun offered(by: String, query: String = "") =
            client.call("GET", "/api/access$query", by).json()["grantable_roles"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet()

        assertEquals(config.roles.keys, offered("alex"))
        assertNull(offered("plain"), "who can't add people is told nothing")
        assertNull(offered("corin", "?project=one"))
        val byCorin = assertNotNull(offered("corin"))
        assertTrue("owner" !in byCorin && Roles.VISITOR in byCorin && Roles.CONTRIBUTOR in byCorin, "$byCorin")
        config.roles.keys.forEachIndexed { i, role ->
            val added = client.call("POST", "/api/members", "corin", """{"id":"new$i","name":"N","google":"new$i@example.com","role":"$role"}""")
            if (role in byCorin) assertTrue(added.status.value in 200..299, "$role: ${added.bodyAsText()}")
            else added.refused(HttpStatusCode.Forbidden, "privilege_escalation")
        }
    }

    @Test
    fun aPersonsNameAndSignInCanBeChanged() = testApplication {
        val people = People()
        with(people) { start() }
        people.profiles.saveProfile("dana", MemberProfile(name = "Dee"))

        val before = client.call("GET", "/api/members/dana", "alex").json()
        assertEquals("Dee", before["name"]!!.jsonPrimitive.content)
        assertEquals("7", before["github_id"]!!.jsonPrimitive.content)

        // Only the name: they stay signed in.
        assertEquals(HttpStatusCode.OK, client.call("PATCH", "/api/members/dana", "alex", """{"name":"Dana Doe"}""").status)
        assertEquals("Dana Doe", client.call("GET", "/api/members/dana", "alex").json()["name"]!!.jsonPrimitive.content)
        assertEquals("u-dana", people.cache.getMembers().first { it.id == "dana" }.firebaseUid)
        assertTrue(people.forgotten.isEmpty())

        // Another account: the old one must not let anybody in as them.
        val changed = client.call("PATCH", "/api/members/dana", "alex", """{"google":"dana.new@example.com","github_id":""}""")
        assertEquals(HttpStatusCode.OK, changed.status, changed.bodyAsText())
        val now = people.cache.getMembers().first { it.id == "dana" }
        assertEquals(listOf("dana.new@example.com", "", "0"), listOf(now.google, now.firebaseUid, now.githubId.toString()))
        assertFalse(now.matchesEmail("dana@example.com"))
        assertEquals(listOf("dana"), people.forgotten)
        assertEquals("Dana Doe", now.name)
    }

    @Test
    fun changesThatWouldLockOutOrConfuseAreRefused() = testApplication {
        val people = People()
        with(people) { start() }
        suspend fun edit(id: String, body: String, by: String = "alex") = client.call("PATCH", "/api/members/$id", by, body)

        edit("dana", """{"google":"CORIN@example.com"}""").refused(HttpStatusCode.Conflict, "duplicate_google")
        edit("dana", """{"google":"","github_id":""}""").refused(HttpStatusCode.BadRequest, "missing_identity")
        edit("dana", """{"google":"nonsense"}""").refused(HttpStatusCode.BadRequest, "bad_google")
        edit("dana", """{"github_id":"-3"}""").refused(HttpStatusCode.BadRequest, "bad_github_id")
        edit("dana", """{"name":"  "}""").refused(HttpStatusCode.BadRequest, "bad_name")
        edit("nobody", """{"name":"X"}""").refused(HttpStatusCode.NotFound, "not_found")
        edit("alex", """{"name":"X"}""").refused(HttpStatusCode.BadRequest, "yourself")
        edit("alex", """{"name":"X"}""", by = "rowan").refused(HttpStatusCode.Conflict, "static_account")
        // Changing how an owner signs in would make anybody an owner.
        edit("rowan", """{"google":"corin2@example.com"}""", by = "corin").refused(HttpStatusCode.Forbidden, "privilege_escalation")
        edit("dana", """{"name":"X"}""", by = "plain").refused(HttpStatusCode.Forbidden, "forbidden")
        assertEquals(HttpStatusCode.OK, edit("dana", """{"name":"X"}""", by = "corin").status)
    }

    @Test
    fun theListSaysWhatTheReaderMayDo() = testApplication {
        val people = People()
        with(people) { start() }
        suspend fun flags(by: String): Map<String, Pair<Boolean, Boolean>> {
            val body = CoreJson.parseToJsonElement(client.call("GET", "/api/members", by).bodyAsText())
            val rows = (body as? JsonObject)?.get("members")?.jsonArray ?: body.jsonArray
            return rows.associate { row ->
                fun flag(name: String) = row.jsonObject[name]?.jsonPrimitive?.booleanOrNull == true
                row.jsonObject["id"]!!.jsonPrimitive.content to (flag("can_edit") to flag("can_remove"))
            }
        }
        val alexSees = flags("alex")
        assertEquals(false to false, alexSees["alex"])
        assertEquals(true to false, alexSees["rowan"], "owners can be edited, not removed")
        assertEquals(true to true, alexSees["dana"])
        assertEquals(false to false, flags("corin")["rowan"])
        assertTrue(flags("plain").values.all { it == (false to false) })
    }

    @Test
    fun aRemovedPersonLosesAccessAndGetsItBackWithTheirRoles() = testApplication {
        val people = People()
        with(people) { start() }
        people.access.restoreRoles("dana", mapOf("" to listOf("manager")), "alex")
        val rolesBefore = people.access.rolesOf("dana")
        assertTrue(rolesBefore.isNotEmpty())

        client.call("POST", "/api/members/dana/remove", "plain").refused(HttpStatusCode.Forbidden, "forbidden")
        client.call("POST", "/api/members/rowan/remove", "alex").refused(HttpStatusCode.Conflict, "owner_protected")
        client.call("POST", "/api/members/alex/remove", "alex").refused(HttpStatusCode.BadRequest, "yourself")

        val gone = client.call("POST", "/api/members/dana/remove", "alex")
        assertEquals(HttpStatusCode.OK, gone.status, gone.bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, client.call("GET", "/api/members", "dana").status)
        assertEquals(listOf("dana"), people.forgotten)
        assertTrue(people.access.rolesOf("dana").isEmpty())

        // Their handle and account stay theirs.
        client.call("POST", "/api/members", "alex", """{"id":"dana","name":"D","google":"d@example.com"}""")
            .refused(HttpStatusCode.Conflict, "removed_handle")
        val again = client.call("POST", "/api/members", "alex", """{"id":"dana2","name":"D","google":"dana@example.com"}""")
        again.refused(HttpStatusCode.Conflict, "duplicate_google")
        assertContains(again.bodyAsText(), "Restore them")

        val listed = client.call("GET", "/api/removed-members", "alex").json()["members"]!!.jsonArray.single().jsonObject
        assertEquals("dana", listed["id"]!!.jsonPrimitive.content)
        assertEquals("alex", listed["removed_by"]!!.jsonPrimitive.content)
        client.call("GET", "/api/removed-members", "plain").refused(HttpStatusCode.Forbidden, "forbidden")

        assertEquals(HttpStatusCode.OK, client.call("POST", "/api/members/dana/restore", "alex").status)
        assertEquals(rolesBefore, people.access.rolesOf("dana"))
        assertEquals(HttpStatusCode.OK, client.call("GET", "/api/members", "dana").status)
        assertEquals(dana, people.cache.getMembers().first { it.id == "dana" })
        client.call("POST", "/api/members/dana/restore", "alex").refused(HttpStatusCode.NotFound, "not_found")
    }

    @Test
    fun aRemovedPersonCanBeDeletedForGood() = testApplication {
        val people = People()
        with(people) { start() }
        assertEquals(HttpStatusCode.OK, client.call("POST", "/api/members/dana/remove", "alex").status)
        client.call("DELETE", "/api/members/dana", "plain").refused(HttpStatusCode.Forbidden, "forbidden")
        val erased = client.call("DELETE", "/api/members/dana", "alex")
        assertEquals(HttpStatusCode.OK, erased.status, erased.bodyAsText())
        assertTrue(people.admin.removed().isEmpty())
        assertTrue(people.admin.isHandleRetired("dana"))
        client.call("POST", "/api/members/dana/restore", "alex").refused(HttpStatusCode.NotFound, "not_found")
    }

    @Test
    fun noOneRestoresMoreThanTheyMayGive() = testApplication {
        val people = People()
        with(people) { start() }
        people.store.removeMember(RemovedMember(rowan, "2026-01-01T00:00:00Z", "alex", mapOf("" to listOf("owner"))))
        people.admin.load().let { people.cache.updateCache(it) }
        assertTrue(client.call("GET", "/api/removed-members", "corin").json()["members"]!!.jsonArray.isEmpty())
        client.call("POST", "/api/members/rowan/restore", "corin").refused(HttpStatusCode.Forbidden, "privilege_escalation")
        assertEquals(HttpStatusCode.OK, client.call("POST", "/api/members/rowan/restore", "alex").status)
    }

    @Test
    fun aRemovedAccountKeepsAllOfItInFirestore() = runTest {
        val docs = linkedMapOf<String, FirestoreDocument>()
        val fs = object : DocumentStore {
            override suspend fun getDocument(path: String) = docs[path]
            override suspend fun patchDocument(path: String, fields: JsonObject, updateMask: List<String>?, timestampFields: Set<String>): FirestoreDocument {
                val merged = if (updateMask.isNullOrEmpty()) fields else JsonObject(docs[path]?.fields.orEmpty() + fields.filterKeys { it in updateMask })
                return FirestoreDocument(name = path, fields = merged).also { docs[path] = it }
            }
            override suspend fun deleteDocument(path: String) = docs.remove(path) != null
            override suspend fun listDocuments(collectionPath: String, pageSize: Int) =
                docs.entries.filter { it.key.startsWith("$collectionPath/") }.map { it.value }
        }
        val store = FirestoreMemberStore(fs)
        store.saveMember(dana)
        val removed = RemovedMember(dana, "2026-01-01T00:00:00Z", "alex", mapOf("" to listOf("manager"), "web" to listOf("viewer")))
        assertTrue(store.removeMember(removed))
        assertTrue(store.listMembers().isEmpty())
        assertTrue(store.isHandleRetired("dana"))
        assertFailsWith<IllegalStateException> { store.saveMember(dana.copy(google = "other@example.com")) }

        val read = FirestoreMemberStore(fs).listRemoved().single()
        assertEquals(removed.roles, read.roles)
        assertEquals(removed.removedAt, read.removedAt)
        assertEquals(dana.google, read.member.google)
        assertEquals(dana.githubId, read.member.githubId)

        assertEquals("dana", store.restoreMember("dana")?.id)
        assertEquals(listOf("dana"), store.listMembers().map { it.id })
        assertTrue(store.listRemoved().isEmpty())
        assertFalse(store.isHandleRetired("dana"))

        store.removeMember(removed)
        assertTrue(store.deleteMember("dana"))
        assertEquals(setOf("id", "deleted"), docs.getValue("members/dana").fields.keys)
        assertTrue(store.listRemoved().isEmpty())
    }

    private class Projects(config: AccessConfig) {
        val access = AccessControl(initialConfig = config)
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = access)
        val wiki = WikiService(InMemoryWikiStore())
        val chat = ChatService(
            InMemoryChatStore(),
            projectPrivateResolver = { id -> backlog.listProjects().firstOrNull { it.id == id }?.private ?: false },
            accessControl = access,
        )
    }

    @Test
    fun aDeletedProjectIsGoneForEverybodyUntilItIsRestored() = testApplication {
        val s = Projects(config)
        s.backlog.createProject("Alpha", "AL")
        s.backlog.createProject("Beta", "BE")
        val item = s.backlog.createItem("alpha", "Findable words", "alex", actorRole = "owner")
        s.backlog.createItem("beta", "Other", "alex", actorRole = "owner")
        s.wiki.putPage("alpha", "notes", "# Notes", "alex")
        s.chat.ensureProjectChannel("alpha")
        val verifier = SessionVerifier { tok -> listOf(alex, corin, plain).firstOrNull { it.id == tok }?.let { MemberPrincipal(it) } }
        application {
            routing {
                BacklogRoutes(verifier, s.backlog, s.access).install(this)
                WikiRoutes(verifier, s.wiki, s.access, s.backlog).install(this)
            }
        }

        client.call("DELETE", "/api/projects/alpha", "plain").refused(HttpStatusCode.Forbidden, "PROJECTS_DELETE")
        assertEquals(HttpStatusCode.NotFound, client.call("DELETE", "/api/projects/nope", "alex").status)
        val deleted = client.call("DELETE", "/api/projects/alpha", "corin")
        assertEquals(HttpStatusCode.OK, deleted.status, deleted.bodyAsText())

        for (who in listOf("alex", "corin", "plain")) {
            assertFalse("alpha" in client.call("GET", "/api/projects", who).bodyAsText())
            assertFalse("Findable" in client.call("GET", "/api/items", who).bodyAsText())
            assertFalse(client.call("GET", "/api/items/alpha/${item.id}", who).status == HttpStatusCode.OK)
            assertFalse(client.call("GET", "/api/wiki/alpha/pages/notes", who).status == HttpStatusCode.OK)
            assertTrue(s.chat.listChannels(who, if (who == "alex") "owner" else Roles.CONTRIBUTOR).none { it.id == "alpha" })
        }
        assertFailsWith<BacklogException> { s.backlog.getItem("alpha", item.id) }
        assertNull(s.backlog.findItemById(item.id))
        assertFailsWith<BacklogException> { s.backlog.createItem("alpha", "New", "alex", actorRole = "owner") }
        assertContains(assertFailsWith<BacklogException> { s.backlog.createProject("Alpha", "AX") }.message.orEmpty(), "Restore it")
        assertFailsWith<BacklogException> { s.backlog.createProject("Gamma", "AL") }

        val list = client.call("GET", "/api/deleted-projects", "corin").json()["projects"]!!.jsonArray.single().jsonObject
        assertEquals("corin", list["deleted_by"]!!.jsonPrimitive.content)
        assertTrue(client.call("GET", "/api/deleted-projects", "plain").json()["projects"]!!.jsonArray.isEmpty())
        assertEquals(HttpStatusCode.NotFound, client.call("POST", "/api/projects/alpha/restore", "plain").status)

        val back = client.call("POST", "/api/projects/alpha/restore", "corin")
        assertEquals(HttpStatusCode.OK, back.status, back.bodyAsText())
        assertNotNull(s.backlog.getItem("alpha", item.id))
        assertEquals(HttpStatusCode.OK, client.call("GET", "/api/wiki/alpha/pages/notes", "plain").status)
        assertTrue(s.chat.listChannels("plain", Roles.CONTRIBUTOR).any { it.id == "alpha" })
        assertEquals(HttpStatusCode.NotFound, client.call("POST", "/api/projects/alpha/restore", "corin").status)
    }

    @Test
    fun aDeletedPrivateProjectIsOnlyKnownToWhoCouldSeeIt() = testApplication {
        val s = Projects(config)
        s.backlog.createProject("Secret", "SE", private = true)
        s.backlog.deleteProject("secret", "alex")
        val verifier = SessionVerifier { tok -> listOf(alex, corin).firstOrNull { it.id == tok }?.let { MemberPrincipal(it) } }
        application { routing { BacklogRoutes(verifier, s.backlog, s.access).install(this) } }
        assertTrue(client.call("GET", "/api/deleted-projects", "corin").json()["projects"]!!.jsonArray.isEmpty())
        assertEquals(HttpStatusCode.NotFound, client.call("POST", "/api/projects/secret/restore", "corin").status)
        assertEquals(HttpStatusCode.OK, client.call("POST", "/api/projects/secret/restore", "alex").status)
        assertTrue(s.backlog.listProjects().single().private)
    }

    @Test
    fun projectsYamlKeepsDeletionAndClearedRepositories() = runBlocking {
        val repo = FakeDataRepo(
            mapOf(
                "config/projects.yaml" to
                    "projects:\n  - id: web\n    name: Web\n    key: WEB\n    # kept\n    repos:\n      - example/one\n      - example/two\n",
            ),
        )
        fun service() = BacklogService(GitHubBacklogStore(repo.client, git = GitWorker()))
        val yaml = { repo.files.getValue("config/projects.yaml") }
        suspend fun pushed(commits: Int) = withTimeout(10.seconds) { while (repo.commits.size < commits) delay(5) }
        val s = service()
        s.updateProject("web", repos = listOf("https://github.com/example/three.git"))
        pushed(2)
        assertEquals(listOf("example/three"), service().listProjects().single().repos)
        s.updateProject("web", repos = emptyList())
        pushed(3)
        assertFalse("repos" in yaml(), yaml())
        s.deleteProject("web", "alex")
        pushed(4)
        assertContains(yaml(), "deleted_by: alex")
        assertContains(yaml(), "# kept")

        // A server that has read nothing yet knows it too.
        assertFailsWith<BacklogException> { service().createItem("web", "New", "alex", actorRole = "owner") }
        val fresh = service()
        assertTrue(fresh.listProjects().isEmpty())
        assertEquals("alex", fresh.listDeletedProjects().single().deletedBy)
        fresh.restoreProject("web")
        pushed(5)
        assertFalse("deleted" in yaml(), yaml())
        assertEquals(listOf("web"), service().listProjects().map { it.id })
    }

    @Test
    fun repositoriesAreOwnerSlashName() {
        assertEquals(
            listOf("example/one", "example/two.js"),
            BacklogService.sanitizeRepos(listOf(" github.com/example/one/ ", "example/two.js", "Example/One", "")),
        )
        assertEquals(listOf("old style"), BacklogService.sanitizeRepos(listOf("old style"), keep = listOf("old style")))
        for (bad in listOf("one", "a/b/c", "https://example.com/a/b", "a b/c")) {
            assertFailsWith<BacklogException> { BacklogService.sanitizeRepos(listOf(bad)) }
        }
    }
}
