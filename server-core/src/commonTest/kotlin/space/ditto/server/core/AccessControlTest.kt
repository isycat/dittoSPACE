package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.core.ProjectDto
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.BacklogStore
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.chat.ChatException
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatRoutes
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiRoutes
import space.ditto.server.core.wiki.WikiService
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccessControlTest {
    @Test
    fun defaultRoleIsReadOnlyCreatesUnapprovedIssuesAndOwnerApproves() = testApplication {
        val guest = Member(id = "guest1", name = "Guest", role = "default")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "guest" -> MemberPrincipal(guest)
                "bob" -> MemberPrincipal(bob)
                "remy" -> MemberPrincipal(remy)
                else -> null
            }
        }
        val ac = AccessControl()
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = ac)
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)
        chat.createChannel("dittospace", project = "dittospace", actorRole = "owner") // defaults public = true

        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("dittoSPACE", "DS")
        val wiki = WikiService(InMemoryWikiStore())
        wiki.putPage("dittospace", "public/intro", "# Welcome", "remy")
        wiki.putPage("dittospace", "internal/secret", "# Secret", "remy")

        application {
            routing {
                ac.install(this, verifier)
                ChatRoutes(verifier, chat, chatExt, ac).install(this)
                BacklogRoutes(verifier, backlog, ac).install(this)
                OverviewRoutes(verifier, backlog, accessControl = ac).install(this)
                WikiRoutes(verifier, wiki, ac).install(this)
            }
        }

        // 0. Default human CAN read public/* wiki (WIKI_READ_PUBLIC) and /api/wiki/recent (filtered),
        // CANNOT read private wiki pages (403 WIKI_READ_PRIVATE), CANNOT write wiki, and CANNOT read backlog, chat, or overview (403)
        assertEquals(HttpStatusCode.OK, client.get("/api/wiki/spaces") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/wiki/dittospace/pages/public/intro") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/wiki/dittospace/pages/internal/secret") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/wiki/dittospace/pages/internal/secret") { cookie("__session", "bob") }.status)
        val guestRecent = client.get("/api/wiki/recent?limit=12") { cookie("__session", "guest") }
        assertEquals(HttpStatusCode.OK, guestRecent.status)
        val guestRecentPages = CoreJson.parseToJsonElement(guestRecent.bodyAsText()).jsonObject["pages"]!!.jsonArray
        assertEquals(1, guestRecentPages.size)
        assertEquals("public/intro", guestRecentPages[0].jsonObject["path"]?.jsonPrimitive?.content)
        val bobRecent = client.get("/api/wiki/recent?limit=12") { cookie("__session", "bob") }
        assertEquals(2, CoreJson.parseToJsonElement(bobRecent.bodyAsText()).jsonObject["pages"]!!.jsonArray.size)
        val wikiWriteForbid = client.put("/api/wiki/dittospace/pages/public/intro") {
            cookie("__session", "guest")
            contentType(ContentType.Application.Json)
            setBody("""{"body_md":"# Home"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, wikiWriteForbid.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/items") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/chat/channels") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/overview") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/items") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/chat/channels") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/overview") { cookie("__session", "bob") }.status)

        // 1. Default human cannot post to public channel (403 CHANNELS_POST_PUBLIC)
        val postForbid = client.post("/api/chat/channels/dittospace/messages") {
            cookie("__session", "guest")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"hello"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, postForbid.status)
        assertTrue(postForbid.bodyAsText().contains("CHANNELS_POST_PUBLIC"))

        // 2. Default human creates an UNAPPROVED issue (approved == false)
        val created = client.post("/api/items") {
            cookie("__session", "guest")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"dittospace","title":"Bug report from default user"}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        val createdObj = CoreJson.parseToJsonElement(created.bodyAsText()).jsonObject
        assertEquals(false, createdObj["approved"]?.jsonPrimitive?.booleanOrNull)
        val itemId = createdObj["id"]!!.jsonPrimitive.content

        // 3. Default human cannot approve own issue (403 ITEMS_APPROVE)
        val approveForbid = client.post("/api/items/dittospace/$itemId/approve") {
            cookie("__session", "guest")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Forbidden, approveForbid.status)
        assertTrue(approveForbid.bodyAsText().contains("ITEMS_APPROVE"))

        // 4. Owner approves issue -> approved == true
        val review = client.get("/api/items/dittospace/$itemId/review") { cookie("__session", "remy") }
        val version = CoreJson.parseToJsonElement(review.bodyAsText()).jsonObject["version"]!!.jsonPrimitive.content
        val approveOk = client.post("/api/items/dittospace/$itemId/approve") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"version":"$version"}""")
        }
        assertEquals(HttpStatusCode.OK, approveOk.status)
        assertEquals(true, CoreJson.parseToJsonElement(approveOk.bodyAsText()).jsonObject["approved"]?.jsonPrimitive?.booleanOrNull)
    }

    @Test
    fun robotPermissionsAllowPreApprovedIssuesAndPublicChatButBlockPrivateChannelsAndRobotDms() = runTest {
        val ac = AccessControl()
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = ac)
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)
        chatExt.addRobotTargetResolver { id -> id.startsWith("ds-") }
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("dittoSPACE", "DS")
        chat.createChannel("dittospace", project = "dittospace", actorRole = "owner")

        // Robot creates pre-approved issue (ITEMS_CREATE_APPROVED)
        val item = backlog.createItem("dittospace", "Automated task", actorId = "ds-ag", actorRole = "robot")
        assertTrue(item.approved)

        // Robot can post in public channel (CHANNELS_POST_PUBLIC)
        val msg = chat.postMessage("dittospace", "ds-ag", "status update", actorRole = "robot")
        assertEquals(1L, msg.seq)

        // Robot cannot create private channel (lacks CHANNELS_CREATE_PRIVATE)
        val privErr = assertFailsWith<AccessDeniedException> {
            chat.createChannel("secret-bot-room", public = false, actorId = "ds-ag", actorRole = "robot")
        }
        assertEquals(Permission.CHANNELS_CREATE_PRIVATE, privErr.permission)

        // Robot cannot DM another robot, but can DM a person
        assertFailsWith<ChatException> { chatExt.openDm("ds-ag", listOf("ds-claude"), actorRole = "robot") }
        assertFalse(chatExt.openDm("ds-ag", listOf("remy"), actorRole = "robot").public)

        // Owner CAN DM a robot (has CHAT_DM_ROBOT via owner role)
        val ownerDm = chatExt.openDm("remy", listOf("ds-ag"), actorRole = "owner")
        assertFalse(ownerDm.public)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun customAccessYamlOverridesAndApiEndpointsWork() = testApplication {
        val customYaml = """
            roles:
              default: [PROJECTS_READ, CHANNELS_READ_PUBLIC, ITEMS_CREATE]
              power_member: [PROJECTS_READ, CHANNELS_READ_PUBLIC, CHANNELS_POST_PUBLIC, ROBOTS_TALK, ITEMS_CREATE, ITEMS_CREATE_APPROVED]
              owner: [ADMIN]
            actors:
              alice: [power_member]
        """.trimIndent()
        val files = mutableMapOf("config/access.yaml" to ("sha-1" to customYaml))
        val mockHttp = HttpClient(MockEngine { req ->
            val rel = req.url.encodedPath.substringAfter("/contents/")
            when (req.method) {
                HttpMethod.Get -> {
                    val entry = files[rel] ?: return@MockEngine respond("{}", HttpStatusCode.NotFound)
                    val b64 = Base64.encode(entry.second.encodeToByteArray())
                    val body = buildJsonObject {
                        put("path", rel)
                        put("sha", entry.first)
                        put("encoding", "base64")
                        put("content", b64)
                    }
                    respond(CoreJson.encodeToString(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                }
                HttpMethod.Put -> {
                    val obj = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                    val decoded = Base64.decode(obj["content"]!!.jsonPrimitive.content).decodeToString()
                    files[rel] = "sha-2" to decoded
                    respond("""{"content":{"sha":"sha-2"}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                }
                else -> respond("", HttpStatusCode.MethodNotAllowed)
            }
        })
        val gh = GitHubClient(http = mockHttp, owner = "org", repo = "data", tokenProvider = { "tok" })
        val ac = AccessControl(github = gh)

        // Alice gets power_member permissions from config/access.yaml
        assertTrue(ac.can("alice", "contributor", Permission.ROBOTS_TALK))
        assertTrue(ac.can("alice", "contributor", Permission.ITEMS_CREATE_APPROVED))
        assertFalse(ac.can("alice", "contributor", Permission.ADMIN))

        val alice = Member(id = "alice", name = "Alice", role = "contributor")
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "alice" -> MemberPrincipal(alice)
                "remy" -> MemberPrincipal(remy)
                else -> null
            }
        }
        application {
            routing { ac.install(this, verifier) }
        }

        // GET /api/access for non-admin returns own permissions without full config
        val aliceRes = client.get("/api/access") { cookie("__session", "alice") }
        assertEquals(HttpStatusCode.OK, aliceRes.status)
        val aliceJson = CoreJson.parseToJsonElement(aliceRes.bodyAsText()).jsonObject
        assertTrue(aliceJson["permissions"]!!.jsonArray.any { it.jsonPrimitive.content == "ROBOTS_TALK" })
        assertFalse("config" in aliceJson)

        // PUT /api/access forbidden for non-admin, allowed for owner
        val forbidPut = client.put("/api/access") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"roles":{"default":["PROJECTS_READ"]}}""")
        }
        assertEquals(HttpStatusCode.Forbidden, forbidPut.status)

        val okPut = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"roles":{"default":["PROJECTS_READ","CHANNELS_READ_PUBLIC"],"owner":["ADMIN"]},"actors":{"bob":["owner"]}}""")
        }
        assertEquals(HttpStatusCode.OK, okPut.status)
        assertTrue(files["config/access.yaml"]!!.second.contains("bob: [owner]"))
        assertTrue(ac.can("bob", "contributor", Permission.ADMIN))
    }

    @Test
    fun overviewReadsBoardsFromFirestoreWithoutCallingBacklogListItems() = testApplication {
        val bob = Member(id = "bob", name = "Bob", role = "contributor")
        val verifier = SessionVerifier { if (it == "bob") MemberPrincipal(bob) else null }

        // BacklogStore that explodes if listItems is called — proving Firestore fast-path was used!
        val explodingStore = object : BacklogStore {
            override suspend fun listProjects(): List<ProjectDto> = emptyList()
            override suspend fun getProject(id: String): ProjectDto? = null
            override suspend fun saveProject(project: ProjectDto) {}
            override suspend fun listItems(project: String?): List<ItemRecord> =
                error("backlog.listItems must not be called when Firestore boards are available")
            override suspend fun getItem(project: String, id: String): ItemRecord? = null
            override suspend fun saveItem(item: ItemRecord) {}
            override suspend fun nextSeq(projectId: String): Int = 1
        }
        val backlog = BacklogService(explodingStore)

        val mockFsHttp = HttpClient(MockEngine { _ ->
            val payload = buildJsonObject {
                put("documents", buildJsonArray {
                    add(buildJsonObject {
                        put("name", "projects/proj/databases/(default)/documents/boards/dittospace")
                        put("fields", FirestoreClient.encodeFields(buildJsonObject {
                            put("items", buildJsonArray {
                                add(buildJsonObject { put("id", "DS-1"); put("state", "in_progress") })
                                add(buildJsonObject { put("id", "DS-2"); put("state", "ready") })
                                add(buildJsonObject { put("id", "DS-3"); put("state", "done") })
                            })
                        }))
                    })
                    add(buildJsonObject {
                        put("name", "projects/proj/databases/(default)/documents/boards/examplecad")
                        put("fields", FirestoreClient.encodeFields(buildJsonObject {
                            put("items", buildJsonArray {
                                add(buildJsonObject { put("id", "CAD-1"); put("state", "ready") })
                                add(buildJsonObject { put("id", "CAD-2"); put("state", "wontfix") })
                            })
                        }))
                    })
                })
            }
            respond(
                content = CoreJson.encodeToString(payload),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        })
        val fs = FirestoreClient(
            http = mockFsHttp,
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "gcp-tok" },
            projectId = "proj",
        )
        application {
            routing {
                OverviewRoutes(verifier, backlog, firestore = fs).install(this)
            }
        }

        val resp = client.get("/api/overview") { cookie("__session", "bob") }
        assertEquals(HttpStatusCode.OK, resp.status)
        val obj = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject
        val items = obj["items"]!!.jsonObject
        assertEquals(3, items["open"]?.jsonPrimitive?.intOrNull)
        assertEquals(2, items["by_project"]!!.jsonObject["dittospace"]?.jsonPrimitive?.intOrNull)
        assertEquals(1, items["by_project"]!!.jsonObject["examplecad"]?.jsonPrimitive?.intOrNull)
        assertEquals(2, items["by_state"]!!.jsonObject["ready"]?.jsonPrimitive?.intOrNull)
        assertEquals(1, items["by_state"]!!.jsonObject["in_progress"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun putAccessRefusesLeavingNobodyWithAdmin() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val alice = Member(id = "alice", name = "Alice", role = "contributor")
        val ac = AccessControl(membersProvider = { listOf(remy, alice) })
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "remy" -> MemberPrincipal(remy)
                "alice" -> MemberPrincipal(alice)
                else -> null
            }
        }
        application { routing { ac.install(this, verifier) } }

        // 1. Removing ADMIN from owner role via JSON is refused
        val dropAdminPerm = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"roles":{"default":["PROJECTS_READ"],"contributor":["PROJECTS_READ"],"owner":["PROJECTS_READ"]}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, dropAdminPerm.status)
        assertTrue(dropAdminPerm.bodyAsText().contains("no_admin_remaining"))

        // 2. Demoting the last owner via actors JSON is refused
        val demoteLastOwner = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"actors":{"remy":["contributor"]}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, demoteLastOwner.status)
        assertTrue(demoteLastOwner.bodyAsText().contains("no_admin_remaining"))

        // 3. Removing ADMIN via raw YAML is refused
        val yamlLockout = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(buildJsonObject {
                put("yaml", "roles:\n  owner: [PROJECTS_READ]\nactors:\n  remy: [member]\n")
            }))
        }
        assertEquals(HttpStatusCode.BadRequest, yamlLockout.status)
        assertTrue(yamlLockout.bodyAsText().contains("no_admin_remaining"))

        // 4. Promoting alice to owner while demoting remy is allowed because an admin remains
        val handoff = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"actors":{"remy":["contributor"],"alice":["owner"]}}""")
        }
        assertEquals(HttpStatusCode.OK, handoff.status)
        assertTrue(ac.can("alice", "contributor", Permission.ADMIN))
        assertFalse(ac.can("remy", "owner", Permission.ADMIN))
    }

    @Test
    fun oneChangeToAPersonOrProjectLeavesTheOthersAsTheyAre() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val pat = Member(id = "pat", name = "Pat", role = "hider")
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(roles = AccessConfig.DEFAULT.roles + ("hider" to setOf(Permission.PROJECTS_VISIBILITY))),
            membersProvider = { listOf(remy, pat) },
        )
        application { routing { ac.install(this, SessionVerifier { MemberPrincipal(if (it == "remy") remy else pat) }) } }
        suspend fun put(body: String, who: String = "remy") = client.put("/api/access") {
            cookie("__session", who)
            contentType(ContentType.Application.Json)
            setBody(body)
        }.status

        // Any number of robots can have the role, also when they get it at the same moment.
        val robots = listOf("alpha-1", "alpha-2", "alpha-3")
        coroutineScope {
            robots.map { async { put("""{"set_actors":{"$it":["dittospace assistant"]}}""") } }.awaitAll()
        }.forEach { assertEquals(HttpStatusCode.OK, it) }
        for (robot in robots) assertTrue(ac.can(robot, "robot", Permission.LAWBOOK_WRITE), robot)
        assertEquals(HttpStatusCode.OK, put("""{"set_actors":{"Alpha-2":[]}}"""))
        assertEquals(setOf("alpha-1", "alpha-3"), ac.config().actors.keys)

        assertEquals(HttpStatusCode.OK, put("""{"set_projects":{"one":{"pat":["owner"]}}}"""))
        assertEquals(HttpStatusCode.OK, put("""{"set_projects":{"two":{"pat":["owner"]}}}"""))
        assertEquals(setOf("one", "two"), ac.config().projects.keys)
        assertEquals(HttpStatusCode.OK, put("""{"set_projects":{"one":{}}}"""))
        assertEquals(setOf("two"), ac.config().projects.keys)

        // The same guards as for replacing everything.
        assertEquals(HttpStatusCode.BadRequest, put("""{"set_actors":{"remy":["default"]}}"""))
        assertEquals(HttpStatusCode.BadRequest, put("""{"set_actors":{"alpha-1":["nobody"]}}"""))
        assertEquals(HttpStatusCode.Forbidden, put("""{"set_actors":{"pat":["owner"]},"private_projects":[]}""", who = "pat"))
        assertEquals(HttpStatusCode.Forbidden, put("""{"set_projects":{"two":{}},"private_projects":[]}""", who = "pat"))
    }

    @Test
    fun privateProjectGrantsOwnRobotsAndRemembersOwnerRemoval() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val ac = AccessControl(membersProvider = { listOf(remy) })
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        ac.setProjectRobotsProvider { proj -> if (proj == "secret") listOf("secret-claude") else emptyList() }
        application { routing { ac.install(this, verifier) } }

        // Confirm baseline: a robot without a project grant cannot view a private project
        assertFalse(ac.canViewProject("secret-claude", "robot", "secret", isPrivate = true))

        // Making the project private automatically grants its own robot access, not other projects' robots
        ac.setProjectPrivate("secret", true, "remy")
        assertTrue(ac.canViewProject("secret-claude", "robot", "secret", isPrivate = true))
        assertFalse(ac.canViewProject("other-claude", "robot", "secret", isPrivate = true))

        // A robot registering later for the private project also gets access
        ac.ensureProjectRobotsAccess("secret", listOf("secret-codex"), authorId = "secret-codex")
        assertTrue(ac.canViewProject("secret-codex", "robot", "secret", isPrivate = true))

        // Owner removes secret-claude via PUT /api/access; it stays out even if it registers again
        val removeRes = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"projects":{"secret":{"secret-codex":["robot"]}}}""")
        }
        assertEquals(HttpStatusCode.OK, removeRes.status)
        assertFalse(ac.canViewProject("secret-claude", "robot", "secret", isPrivate = true))
        assertTrue(ac.canViewProject("secret-codex", "robot", "secret", isPrivate = true))

        // Re-registering does not silently re-add a robot removed by an owner
        ac.ensureProjectRobotsAccess("secret", listOf("secret-claude"), authorId = "secret-claude")
        assertFalse(ac.canViewProject("secret-claude", "robot", "secret", isPrivate = true))

        // YAML round-trip preserves revoked_project_robots
        val yaml = AccessControl.renderAccessYaml(ac.config())
        val reparsed = AccessControl.parseAccessYaml(yaml)
        assertTrue("secret-claude" in reparsed.revokedProjectRobots["secret"].orEmpty())
    }

    /** A data repo with a saved access.yaml that cannot be read while [broken] is set. */
    private class SavedAccess(var yaml: String) {
        var broken = true
        var saves = 0

        @OptIn(ExperimentalEncodingApi::class)
        val github = GitHubClient(
            http = HttpClient(MockEngine { req ->
                val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                when {
                    req.method == HttpMethod.Put -> {
                        val body = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                        yaml = Base64.decode(body["content"]!!.jsonPrimitive.content).decodeToString()
                        saves++
                        respond("""{"content":{"sha":"sha-new"}}""", HttpStatusCode.OK, json)
                    }
                    broken -> respond("", HttpStatusCode.BadGateway)
                    else -> {
                        val body = buildJsonObject {
                            put("path", "config/access.yaml")
                            put("sha", "sha-old")
                            put("encoding", "base64")
                            put("content", Base64.encode(yaml.encodeToByteArray()))
                        }
                        respond(CoreJson.encodeToString(body), HttpStatusCode.OK, json)
                    }
                }
            }),
            owner = "org",
            repo = "data",
            tokenProvider = { "tok" },
        )
    }

    @Test
    fun nothingIsSavedOverRolesThatWereNotReadYet() = testApplication {
        val saved = SavedAccess(
            """
            version: 3
            roles:
              robot: [PROJECTS_READ]
              helper: [PROJECTS_READ, ROBOTS_MANAGE]
              owner: [ADMIN]
            actors:
              alpha-1: [helper]
            """.trimIndent(),
        )
        val before = saved.yaml
        val sam = Member(id = "sam", name = "Sam", role = "owner")
        val ac = AccessControl(github = saved.github, membersProvider = { listOf(sam) })
        application { routing { ac.install(this, SessionVerifier { if (it == "sam") MemberPrincipal(sam) else null }) } }
        suspend fun put() = client.put("/api/access") {
            cookie("__session", "sam")
            contentType(ContentType.Application.Json)
            setBody("""{"set_actors":{"beta-1":["helper"]}}""")
        }.status

        assertFalse(ac.isSavedConfigRead())
        assertFailsWith<IllegalStateException> { ac.ensureProjectRobotsAccess("one", listOf("beta-1")) }
        assertFailsWith<IllegalStateException> { ac.setProjectPrivate("one", true, "sam") }
        assertFailsWith<IllegalStateException> { ac.removeActor("beta-1", "sam") }
        assertFailsWith<IllegalStateException> { ac.saveConfig(AccessConfig.DEFAULT, "sam") }
        assertEquals(HttpStatusCode.ServiceUnavailable, put())
        assertEquals(0, saved.saves)
        assertEquals(before, saved.yaml)

        // Once the file can be read, changes are added to what it holds.
        saved.broken = false
        assertTrue(ac.isSavedConfigRead())
        ac.ensureProjectRobotsAccess("one", listOf("beta-1"))
        assertEquals(HttpStatusCode.OK, put())
        val after = AccessControl.parseAccessYaml(saved.yaml)
        assertEquals(mapOf("alpha-1" to listOf("helper"), "beta-1" to listOf("helper")), after.actors)
        assertEquals(mapOf("beta-1" to listOf("robot")), after.projects["one"])
        assertTrue("helper" in after.roles)
    }

    @Test
    fun dittospaceAssistantRoleHasRobotsManageAndLawbookWriteAndRoundTripsYaml() = runTest {
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                actors = mapOf("ds-assistant-bot" to listOf("dittospace assistant")),
            ),
        )

        // Normal robot lacks ROBOTS_MANAGE and LAWBOOK_WRITE
        assertFalse(ac.can("plain-bot", "robot", Permission.ROBOTS_MANAGE))
        assertFalse(ac.can("plain-bot", "robot", Permission.LAWBOOK_WRITE))

        // dittospace assistant has both plus standard robot permissions
        assertTrue(ac.can("ds-assistant-bot", "robot", Permission.ROBOTS_MANAGE))
        assertTrue(ac.can("ds-assistant-bot", "robot", Permission.LAWBOOK_WRITE))
        assertTrue(ac.can("ds-assistant-bot", "robot", Permission.ROBOTS_TALK))
        assertFalse(ac.can("ds-assistant-bot", "robot", Permission.ADMIN))

        // Owner has everything
        assertTrue(ac.can("remy", "owner", Permission.ROBOTS_MANAGE))
        assertTrue(ac.can("remy", "owner", Permission.LAWBOOK_WRITE))

        // YAML round-trip preserves role name with space
        val yaml = AccessControl.renderAccessYaml(ac.config())
        val reparsed = AccessControl.parseAccessYaml(yaml)
        assertTrue(Permission.ROBOTS_MANAGE in reparsed.roles["dittospace assistant"].orEmpty())
        assertTrue(Permission.LAWBOOK_WRITE in reparsed.roles["dittospace assistant"].orEmpty())
        assertEquals(listOf("dittospace assistant"), reparsed.actors["ds-assistant-bot"])
    }

    @Test
    fun firestoreAccessSummaryMatchesAccessControlForEveryRoleAndOverride() = runTest {
        val customConfig = AccessConfig(
            roles = mapOf(
                "default" to setOf(Permission.PROJECTS_READ, Permission.WIKI_READ_PUBLIC),
                "contributor" to setOf(Permission.PROJECTS_READ, Permission.BACKLOG_READ),
                "chat_only" to setOf(Permission.CHANNELS_READ_PUBLIC),
                "owner" to setOf(Permission.ADMIN),
            ),
            actors = mapOf(
                "alice" to listOf("chat_only"),
                "bob" to listOf("contributor", "chat_only"),
                "remy" to listOf("owner"),
            ),
        )
        val ac = AccessControl(initialConfig = customConfig)
        val (rolesMap, actorsMap) = AccessControl.firestoreAccessSummary(customConfig)

        fun evalRules(actorId: String, tokenRole: String, permKey: String): Boolean {
            val perms = actorsMap[actorId] ?: rolesMap[tokenRole] ?: rolesMap["default"].orEmpty()
            return perms["admin"] == true || perms[permKey] == true
        }

        val cases = listOf(
            "stranger" to "default",
            "plain_member" to "contributor",
            "old_token" to "member", // signed in before "member" became "contributor"
            "alice" to "contributor", // token still says contributor, live override says chat_only!
            "bob" to "default", // token still says default, live override says contributor + chat_only!
            "remy" to "contributor", // promoted to owner without re-login!
        )
        for ((actorId, tokenRole) in cases) {
            assertEquals(ac.can(actorId, tokenRole, Permission.ADMIN), evalRules(actorId, tokenRole, "admin"), "ADMIN for $actorId")
            assertEquals(ac.can(actorId, tokenRole, Permission.PROJECTS_READ), evalRules(actorId, tokenRole, "projects_read"), "PROJECTS_READ for $actorId")
            assertEquals(ac.can(actorId, tokenRole, Permission.BACKLOG_READ), evalRules(actorId, tokenRole, "backlog_read"), "BACKLOG_READ for $actorId")
            assertEquals(ac.can(actorId, tokenRole, Permission.CHANNELS_READ_PUBLIC), evalRules(actorId, tokenRole, "channels_read_public"), "CHANNELS_READ_PUBLIC for $actorId")
        }
    }

    /** `deploy/firestore.rules` looks roles up as plain maps, so a value that is encoded twice locks everybody out. */
    @Test
    fun accessDocumentIsStoredTheWayTheRulesReadIt() = runTest {
        var sent = ""
        val fs = FirestoreClient(
            http = HttpClient(MockEngine { request ->
                sent = request.body.toByteArray().decodeToString()
                respond("""{"name":"sys/access","fields":{}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }),
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "gcp-tok" },
            projectId = "proj",
        )
        val cfg = AccessConfig(
            roles = mapOf("default" to setOf(Permission.PROJECTS_READ), "owner" to setOf(Permission.ADMIN)),
            actors = mapOf("bob" to listOf("owner")),
        )
        fs.patchDocument("sys/access", AccessControl.firestoreAccessFields(cfg))

        val fields = CoreJson.parseToJsonElement(sent).jsonObject["fields"]!!.jsonObject
        fun flag(map: String, name: String, flag: String) = listOf(map, name).fold(fields) { at, key ->
            at[key]!!.jsonObject["mapValue"]!!.jsonObject["fields"]!!.jsonObject
        }[flag]!!.jsonObject["booleanValue"]!!.jsonPrimitive.booleanOrNull
        assertEquals(true, flag("roles", "owner", "admin"))
        assertEquals(true, flag("roles", "owner", "trusted"))
        assertEquals(true, flag("roles", "default", "projects_read"))
        assertEquals(false, flag("roles", "default", "trusted"))
        assertEquals(true, flag("actors", "bob", "admin"))
    }

    @Test
    fun createChannelForPrivateProjectEnforcesProjectViewPermission() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")
        val cara = Member(id = "cara", name = "Cara", role = "contributor")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "remy" -> MemberPrincipal(remy)
                "bob" -> MemberPrincipal(bob)
                "cara" -> MemberPrincipal(cara)
                else -> null
            }
        }
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                privateProjects = setOf("secret"),
                projects = mapOf("secret" to mapOf("cara" to listOf("contributor"))),
            ),
        )
        val chatStore = InMemoryChatStore()
        val chat = ChatService(
            store = chatStore,
            accessControl = ac,
            projectPrivateResolver = { id -> id.equals("secret", ignoreCase = true) },
        )

        application {
            routing {
                ChatRoutes(verifier, chat, accessControl = ac).install(this)
            }
        }

        // Direct service calls: non-member and unrelated robot are denied (including mixed-case project name)
        val bobErr = assertFailsWith<AccessDeniedException> {
            chat.createChannel("secret-ops", project = "secret", actorId = "bob", actorRole = "contributor")
        }
        assertEquals(Permission.PROJECTS_READ, bobErr.permission)
        val mixedCaseErr = assertFailsWith<AccessDeniedException> {
            chat.createChannel("secret-ops-2", project = "Secret", actorId = "bob", actorRole = "contributor")
        }
        assertEquals(Permission.PROJECTS_READ, mixedCaseErr.permission)
        val robotErr = assertFailsWith<AccessDeniedException> {
            chat.createChannel("secret-bot", project = "secret", actorId = "bot-1", actorRole = "robot")
        }
        assertEquals(Permission.PROJECTS_READ, robotErr.permission)

        // Owner and project-scoped member are allowed, and non-member can still create a public-project channel
        val ownerCh = chat.createChannel("secret-owner", project = "secret", actorId = "remy", actorRole = "owner")
        assertEquals("secret", ownerCh.project)
        val caraCh = chat.createChannel("secret-cara", project = "secret", actorId = "cara", actorRole = "contributor")
        assertEquals("secret", caraCh.project)
        val pubCh = chat.createChannel("pub-room", project = "pub", actorId = "bob", actorRole = "contributor")
        assertEquals("pub", pubCh.project)

        // HTTP POST /api/chat/channels enforces the same rule
        val bobHttp = client.post("/api/chat/channels") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"secret-http-bob","project":"secret"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, bobHttp.status)

        val caraHttp = client.post("/api/chat/channels") {
            cookie("__session", "cara")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"secret-http-cara","project":"secret"}""")
        }
        assertEquals(HttpStatusCode.Created, caraHttp.status)

        val ownerHttp = client.post("/api/chat/channels") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"secret-http-owner","project":"secret"}""")
        }
        assertEquals(HttpStatusCode.Created, ownerHttp.status)
    }

    @Test
    fun nonOwnerServiceCallersEnforceTheirActualRole() = runTest {
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                privateProjects = setOf("secret"),
            ),
        )
        val chatStore = InMemoryChatStore()
        val chat = ChatService(
            store = chatStore,
            accessControl = ac,
            projectPrivateResolver = { id -> id.equals("secret", ignoreCase = true) },
        )
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Alpha", "AL")

        chat.createChannel("general", actorId = "remy", actorRole = "owner")
        chat.createChannel("secret-room", project = "secret", actorId = "remy", actorRole = "owner")
        val secretMsg = chat.postMessage("secret-room", "remy", "classified needle", actorRole = "owner")

        // ChatService enforces actual non-owner role across operations
        assertEquals(false, chat.canAccessChannel(chat.getChannel("secret-room")!!, "bob", actorRole = "contributor"))
        assertEquals(listOf("general"), chat.listChannels("bob", actorRole = "contributor").map { it.id })
        assertFailsWith<ChatException> { chat.readMessages("secret-room", "bob", actorRole = "contributor") }
        assertFailsWith<ChatException> { chat.postMessage("secret-room", "bob", "hi", actorRole = "contributor") }
        assertFailsWith<ChatException> { chat.markRead("secret-room", "bob", actorRole = "contributor") }
        assertFailsWith<ChatException> { chat.patchChannel("secret-room", "bob", topic = "nope", actorRole = "contributor") }
        assertFailsWith<ChatException> { chat.toggleReaction("secret-room", secretMsg.seq, "bob", "+1", true, actorRole = "contributor") }
        assertFailsWith<ChatException> { chat.togglePin("secret-room", secretMsg.seq, true, actorId = "bob", actorRole = "contributor") }
        assertFailsWith<ChatException> { chat.deleteMessage("secret-room", secretMsg.seq, "bob", actorRole = "contributor") }
        val delChErr = assertFailsWith<AccessDeniedException> { chat.deleteChannel("secret-room", actorRole = "contributor", actorId = "bob") }
        assertEquals(Permission.CHANNELS_DELETE, delChErr.permission)
        assertFailsWith<AccessDeniedException> { chat.postMessage("general", "guest1", "nope", actorRole = "default") }
        assertEquals(listOf(secretMsg.seq), chat.togglePin("secret-room", secretMsg.seq, true, actorId = "remy", actorRole = "owner"))

        // ChatExtensions enforces actual non-owner role across search, DMs, and announcements
        assertTrue(chatExt.search("needle", actorId = "bob", actorRole = "contributor").isEmpty())
        assertEquals(1, chatExt.search("needle", actorId = "remy", actorRole = "owner").size)
        assertFailsWith<AccessDeniedException> { chatExt.openDm("guest1", listOf("bob"), actorRole = "default") }

        val ann = chatExt.createAnnouncement(author = "remy", kind = "info", text = "Owner only", recipients = listOf("remy"))
        assertFalse(chatExt.canViewAnnouncement(ann, "bob", actorRole = "contributor"))
        assertTrue(chatExt.listAnnouncements(actorId = "bob", actorRole = "contributor").isEmpty())
        assertFailsWith<ChatException> { chatExt.getAnnouncement(ann.id, "bob", actorRole = "contributor") }
        assertFailsWith<ChatException> { chatExt.markAnnouncement(ann.id, "bob", ack = true, actorRole = "contributor") }
        assertEquals(1, chatExt.listAnnouncements(actorId = "remy", actorRole = "owner").size)
        assertTrue("remy" in chatExt.markAnnouncement(ann.id, "remy", ack = true, actorRole = "owner").ackedBy)

        // BacklogService enforces actual non-owner role across mutations and approvals
        val report = backlog.createItem("alpha", "Unapproved report", actorId = "guest1", actorRole = "default")
        assertFalse(report.approved)
        assertFailsWith<AccessDeniedException> {
            backlog.updateItem("alpha", report.id, "guest1", priority = "p1", actorRole = "default")
        }
        assertFailsWith<AccessDeniedException> {
            backlog.addComment("alpha", report.id, "guest1", "nope", actorRole = "default")
        }
        assertFailsWith<AccessDeniedException> {
            backlog.deleteItem("alpha", report.id, "guest1", actorRole = "default")
        }
        assertFailsWith<AccessDeniedException> {
            backlog.approveItem("alpha", report.id, "bob", actorRole = "contributor")
        }
        assertFailsWith<AccessDeniedException> {
            backlog.dismissItem("alpha", report.id, "bob", actorRole = "contributor")
        }
        assertFailsWith<AccessDeniedException> {
            backlog.migrateItemId("alpha", report.id, explicitPrefix = "AL-X", actorId = "bob", actorRole = "contributor")
        }
        val approved = backlog.approveItem("alpha", report.id, "remy", actorRole = "owner")
        assertTrue(approved.approved)
    }
}
