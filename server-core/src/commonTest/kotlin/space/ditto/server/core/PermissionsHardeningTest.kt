package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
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
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.chat.ChannelRecord
import space.ditto.server.core.chat.ChatException
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.gcp.FirestoreChatStore
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitWorker
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PermissionsHardeningTest {

    private class FakeFirestore(private val projectId: String = "test-proj") {
        val docs = SharedMap<String, JsonObject>()
        private val rootPrefix = "/v1/projects/$projectId/databases/(default)/documents/"

        fun seed(path: String, fields: JsonObject) {
            docs[path.trimStart('/')] = fields
        }

        private fun encodeDoc(path: String, fields: JsonObject): String = CoreJson.encodeToString(
            buildJsonObject {
                put("name", "projects/$projectId/databases/(default)/documents/$path")
                put("fields", FirestoreClient.encodeFields(fields))
            },
        )

        fun client(): FirestoreClient {
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            val http = HttpClient(MockEngine { req ->
                val rel = req.url.encodedPath.removePrefix(rootPrefix).trimStart('/')
                when (req.method) {
                    HttpMethod.Get -> {
                        val direct = docs[rel]
                        if (direct != null) {
                            respond(encodeDoc(rel, direct), HttpStatusCode.OK, jsonHeaders)
                        } else {
                            val prefix = "$rel/"
                            val children = docs.entries.filter { (k, _) ->
                                k.startsWith(prefix) && '/' !in k.removePrefix(prefix)
                            }
                            if (children.isNotEmpty() || rel == "channels" || rel == "boards") {
                                val body = CoreJson.encodeToString(
                                    buildJsonObject {
                                        put("documents", buildJsonArray {
                                            for ((path, f) in children) {
                                                add(buildJsonObject {
                                                    put("name", "projects/$projectId/databases/(default)/documents/$path")
                                                    put("fields", FirestoreClient.encodeFields(f))
                                                })
                                            }
                                        })
                                    },
                                )
                                respond(body, HttpStatusCode.OK, jsonHeaders)
                            } else {
                                respond("{}", HttpStatusCode.NotFound, jsonHeaders)
                            }
                        }
                    }

                    HttpMethod.Patch -> {
                        val rawBody = req.body.toByteArray().decodeToString()
                        val rawFields = CoreJson.parseToJsonElement(rawBody).jsonObject["fields"]?.jsonObject
                            ?: JsonObject(emptyMap())
                        val incoming = FirestoreClient.decodeFields(rawFields)
                        val mask = req.url.parameters.getAll("updateMask.fieldPaths").orEmpty()
                        val merged = if (mask.isNotEmpty() && rel in docs) {
                            val existing = docs[rel]!!.toMutableMap()
                            for (field in mask) {
                                incoming[field]?.let { existing[field] = it }
                            }
                            JsonObject(existing)
                        } else {
                            incoming
                        }
                        docs[rel] = merged
                        respond(encodeDoc(rel, merged), HttpStatusCode.OK, jsonHeaders)
                    }

                    HttpMethod.Delete -> {
                        val existed = docs.remove(rel) != null
                        respond("{}", if (existed) HttpStatusCode.OK else HttpStatusCode.NotFound, jsonHeaders)
                    }

                    else -> respond("[]", HttpStatusCode.OK, jsonHeaders)
                }
            })
            return FirestoreClient(
                http = http,
                tokenProvider = object : TokenProvider {
                    override suspend fun accessToken(): String = "fake-tok"
                },
                projectId = projectId,
            )
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun projectVisibilityAndPeopleChangesImmediatelyUpdateLiveBoardAndChannel() = runTest {
        val projectsYaml = """
            projects:
              - id: stealth
                key: STL
                name: Stealth
        """.trimIndent()
        val ghFiles = SharedMap<String, Pair<String, String>>()
        ghFiles["config/projects.yaml"] = "sha-p1" to projectsYaml
        ghFiles["config/access.yaml"] = "sha-a1" to AccessControl.renderAccessYaml(AccessConfig.DEFAULT)

        val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        val ghHttp = HttpClient(MockEngine { req ->
            val rel = req.url.encodedPath.substringAfter("/contents/", "")
            when (req.method) {
                HttpMethod.Get -> {
                    val entry = ghFiles[rel] ?: return@MockEngine respond("{}", HttpStatusCode.NotFound, jsonHeaders)
                    val body = buildJsonObject {
                        put("path", rel)
                        put("sha", entry.first)
                        put("encoding", "base64")
                        put("content", Base64.encode(entry.second.encodeToByteArray()))
                    }
                    respond(CoreJson.encodeToString(body), HttpStatusCode.OK, jsonHeaders)
                }

                HttpMethod.Put -> {
                    val obj = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                    val decoded = Base64.decode(obj["content"]!!.jsonPrimitive.content).decodeToString()
                    val nextSha = "sha-${decoded.length}"
                    ghFiles[rel] = nextSha to decoded
                    respond("""{"content":{"sha":"$nextSha"}}""", HttpStatusCode.OK, jsonHeaders)
                }

                else -> respond("{}", HttpStatusCode.MethodNotAllowed, jsonHeaders)
            }
        })

        val fsServer = FakeFirestore()
        fsServer.seed(
            "boards/stealth",
            buildJsonObject {
                put("rows", buildJsonArray {
                    add(buildJsonObject { put("id", "STL-1"); put("title", "Top secret"); put("state", "ready") })
                })
                put("counts", buildJsonObject { put("ready", 1) })
                put("private", false)
                put("allowed_members", JsonArray(emptyList()))
            },
        )
        fsServer.seed(
            "channels/stealth",
            buildJsonObject {
                put("kind", "channel")
                put("name", "stealth")
                put("project", "stealth")
                put("public", true)
                put("public_visible", true)
                put("private_project", false)
                put("owners", JsonArray(listOf(JsonPrimitive("remy"))))
                put("members", JsonArray(emptyList()))
                put("seq", 7L)
            },
        )
        fsServer.seed(
            "channels/stealth-ops",
            buildJsonObject {
                put("kind", "channel")
                put("name", "stealth-ops")
                put("project", "stealth")
                put("public", true)
                put("public_visible", true)
                put("private_project", false)
                put("owners", JsonArray(listOf(JsonPrimitive("remy"))))
                put("members", JsonArray(emptyList()))
                put("seq", 2L)
            },
        )

        val gh = GitHubClient(http = ghHttp, owner = "org", repo = "data", tokenProvider = { "tok" })
        val fs = fsServer.client()
        val ac = AccessControl(github = gh, git = GitWorker(retryDelays = emptyList()))
        val backlogStore = GitHubBacklogStore(gh = gh, firestore = fs, accessControl = ac, git = GitWorker(retryDelays = emptyList()))
        val chatStore = FirestoreChatStore(
            fs = fs,
            projectAccessResolver = { projId ->
                val dtoPriv = runCatching { backlogStore.getProject(projId)?.private == true }.getOrDefault(true)
                val isPriv = ac.isProjectPrivate(projId, dtoPriv)
                isPriv to if (isPriv) ac.allowedMembersForProject(projId) else emptyList()
            },
            accessControl = ac,
        )
        assertNotNull(chatStore)

        // 1. Grant bob & carol access and make stealth private — BOTH board and project channels update immediately!
        ac.saveConfig(
            ac.config().copy(
                roles = AccessConfig.DEFAULT.roles + ("viewer" to setOf(Permission.PROJECTS_READ)),
                projects = mapOf("stealth" to mapOf("bob" to listOf("contributor"), "carol" to listOf("viewer"))),
            ),
            authorId = "remy",
        )
        ac.setProjectPrivate("stealth", true, "remy")

        val boardAfterPriv = fsServer.docs["boards/stealth"]!!
        assertEquals(true, boardAfterPriv["private"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(listOf("bob", "carol"), boardAfterPriv["allowed_members"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(1, boardAfterPriv["rows"]!!.jsonArray.size, "Existing board rows must be preserved")

        val chanAfterPriv = fsServer.docs["channels/stealth"]!!
        assertEquals(true, chanAfterPriv["private_project"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, chanAfterPriv["public_visible"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(listOf("remy", "bob", "carol"), chanAfterPriv["members"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(7L, chanAfterPriv["seq"]?.jsonPrimitive?.longOrNull, "Existing channel seq must be preserved")

        val opsChanAfterPriv = fsServer.docs["channels/stealth-ops"]!!
        assertEquals(true, opsChanAfterPriv["private_project"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, opsChanAfterPriv["public_visible"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(listOf("remy", "bob", "carol"), opsChanAfterPriv["members"]!!.jsonArray.map { it.jsonPrimitive.content })

        // 2. Remove bob from stealth via saveConfig — BOTH live board and live channels drop bob immediately!
        ac.saveConfig(
            ac.config().copy(
                projects = mapOf("stealth" to mapOf("carol" to listOf("viewer"))),
            ),
            authorId = "remy",
        )

        val boardAfterRemove = fsServer.docs["boards/stealth"]!!
        assertEquals(true, boardAfterRemove["private"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(listOf("carol"), boardAfterRemove["allowed_members"]!!.jsonArray.map { it.jsonPrimitive.content })

        val chanAfterRemove = fsServer.docs["channels/stealth"]!!
        assertEquals(listOf("remy", "carol"), chanAfterRemove["members"]!!.jsonArray.map { it.jsonPrimitive.content })
        val opsChanAfterRemove = fsServer.docs["channels/stealth-ops"]!!
        assertEquals(listOf("remy", "carol"), opsChanAfterRemove["members"]!!.jsonArray.map { it.jsonPrimitive.content })

        // 3. Changing role permissions (removing PROJECTS_READ from 'viewer') immediately revokes carol from board & channel!
        ac.saveConfig(
            ac.config().copy(
                roles = ac.config().roles + ("viewer" to setOf(Permission.WIKI_READ_PUBLIC)),
            ),
            authorId = "remy",
        )

        assertEquals(emptyList(), fsServer.docs["boards/stealth"]!!["allowed_members"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("remy"), fsServer.docs["channels/stealth"]!!["members"]!!.jsonArray.map { it.jsonPrimitive.content })

        // 4. Making stealth public again immediately updates board and channel back to public!
        ac.setProjectPrivate("stealth", false, "remy")

        val boardAfterPublic = fsServer.docs["boards/stealth"]!!
        assertEquals(false, boardAfterPublic["private"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(emptyList(), boardAfterPublic["allowed_members"]!!.jsonArray.map { it.jsonPrimitive.content })

        val chanAfterPublic = fsServer.docs["channels/stealth"]!!
        assertEquals(false, chanAfterPublic["private_project"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, chanAfterPublic["public_visible"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(emptyList(), chanAfterPublic["members"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun projectAccessFieldsFailClosedWhenMetadataCannotBeRead() = runTest {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

        // 1. GitHub returning 503 on projects.yaml -> GitHubBacklogStore.projectAccessFields fails closed (private = true)
        val brokenGhHttp = HttpClient(MockEngine { _ ->
            respond("{}", HttpStatusCode.ServiceUnavailable, jsonHeaders)
        })
        val brokenGh = GitHubClient(http = brokenGhHttp, owner = "org", repo = "data", tokenProvider = { "tok" })
        val acBroken = AccessControl(github = brokenGh, git = GitWorker(retryDelays = emptyList()))
        val backlogBroken = GitHubBacklogStore(gh = brokenGh, accessControl = acBroken, git = GitWorker(retryDelays = emptyList()))

        assertTrue(acBroken.isProjectPrivate("any-project"), "AccessControl must fail closed when access.yaml cannot be read")
        val (isPrivBroken, allowedBroken) = backlogBroken.projectAccessFields("any-project")
        assertTrue(isPrivBroken, "projectAccessFields must fail closed when projects.yaml cannot be loaded")
        assertEquals(emptyList(), allowedBroken)

        // 2. projects.yaml loads cleanly but omits 'missing-proj' -> fails closed (private = true)
        val validProjectsYaml = "projects:\n  - id: known\n    key: KNW\n    name: Known\n"
        val partialGhHttp = HttpClient(MockEngine { req ->
            val rel = req.url.encodedPath.substringAfter("/contents/", "")
            if (rel == "config/projects.yaml") {
                val body = buildJsonObject {
                    put("path", rel)
                    put("sha", "s1")
                    put("encoding", "base64")
                    put("content", Base64.encode(validProjectsYaml.encodeToByteArray()))
                }
                respond(CoreJson.encodeToString(body), HttpStatusCode.OK, jsonHeaders)
            } else {
                respond("{}", HttpStatusCode.NotFound, jsonHeaders)
            }
        })
        val partialGh = GitHubClient(http = partialGhHttp, owner = "org", repo = "data", tokenProvider = { "tok" })
        val acLocal = AccessControl()
        val backlogPartial = GitHubBacklogStore(gh = partialGh, accessControl = acLocal, git = GitWorker(retryDelays = emptyList()))
        assertEquals(false to emptyList(), backlogPartial.projectAccessFields("known"))
        assertEquals(true to emptyList(), backlogPartial.projectAccessFields("missing-proj"))

        // 3. FirestoreChatStore.saveChannel fails closed when projectAccessResolver throws
        val fsServer = FakeFirestore()
        val chatStore = FirestoreChatStore(
            fs = fsServer.client(),
            projectAccessResolver = { error("visibility backend unavailable") },
        )
        chatStore.saveChannel(
            ChannelRecord(
                id = "stealth",
                name = "stealth",
                project = "stealth",
                owners = listOf("remy"),
                public = true,
            ),
        )
        val doc = fsServer.docs["channels/stealth"]!!
        assertEquals(true, doc["private_project"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, doc["public_visible"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(listOf("remy"), doc["members"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun announcementsVisibleOnlyToRecipientsAuthorAndOwners() = runTest {
        val ac = AccessControl()
        val store = InMemoryChatStore()
        val service = ChatService(store, accessControl = ac)
        val ext = ChatExtensions(service, store, accessControl = ac)

        val annForBob = ext.createAnnouncement(
            author = "alice",
            kind = "info",
            text = "Private heads-up for Bob",
            recipients = listOf("bob"),
        )
        val annForTeam = ext.createAnnouncement(
            author = "alice",
            kind = "release",
            text = "Team Alpha only",
            recipients = listOf("dave", "erin"),
        )
        val annNoRecipients = ext.createAnnouncement(
            author = "alice",
            kind = "info",
            text = "Draft with no recipients",
            recipients = emptyList(),
        )

        // Non-recipient member 'charlie' sees NONE in list view and is forbidden on single view for all
        assertEquals(emptyList(), ext.listAnnouncements(actorId = "charlie", actorRole = "contributor"))
        for (id in listOf(annForBob.id, annForTeam.id, annNoRecipients.id)) {
            val err = assertFailsWith<ChatException> { ext.getAnnouncement(id, actorId = "charlie", actorRole = "contributor") }
            assertEquals("forbidden", err.code)
        }

        // Recipient 'bob' sees ONLY annForBob in list and single view; forbidden on others
        val bobList = ext.listAnnouncements(actorId = "bob", actorRole = "contributor")
        assertEquals(listOf(annForBob.id), bobList.map { it.id })
        assertEquals(annForBob.id, ext.getAnnouncement(annForBob.id, actorId = "bob", actorRole = "contributor").id)
        assertEquals(annForBob.id, ext.getAnnouncement(annForBob.id, actorId = "BOB", actorRole = "contributor").id)
        assertEquals("forbidden", assertFailsWith<ChatException> { ext.getAnnouncement(annForTeam.id, actorId = "bob", actorRole = "contributor") }.code)
        assertEquals("forbidden", assertFailsWith<ChatException> { ext.getAnnouncement(annNoRecipients.id, actorId = "bob", actorRole = "contributor") }.code)

        // Group recipient 'dave' sees ONLY annForTeam
        assertEquals(listOf(annForTeam.id), ext.listAnnouncements(actorId = "dave", actorRole = "contributor").map { it.id })
        assertEquals(annForTeam.id, ext.getAnnouncement(annForTeam.id, actorId = "dave", actorRole = "contributor").id)
        assertEquals("forbidden", assertFailsWith<ChatException> { ext.getAnnouncement(annForBob.id, actorId = "dave", actorRole = "contributor") }.code)

        // Author 'alice' (plain member) sees all of her own announcements in list & single view
        val aliceList = ext.listAnnouncements(actorId = "alice", actorRole = "contributor").map { it.id }.toSet()
        assertEquals(setOf(annForBob.id, annForTeam.id, annNoRecipients.id), aliceList)
        for (id in listOf(annForBob.id, annForTeam.id, annNoRecipients.id)) {
            assertEquals(id, ext.getAnnouncement(id, actorId = "alice", actorRole = "contributor").id)
        }

        // Owner 'remy' (Permission.ADMIN) sees all announcements in list & single view
        val ownerList = ext.listAnnouncements(actorId = "remy", actorRole = "owner").map { it.id }.toSet()
        assertEquals(setOf(annForBob.id, annForTeam.id, annNoRecipients.id), ownerList)
        for (id in listOf(annForBob.id, annForTeam.id, annNoRecipients.id)) {
            assertEquals(id, ext.getAnnouncement(id, actorId = "remy", actorRole = "owner").id)
        }

        // Missing announcement still returns not_found
        val missingErr = assertFailsWith<ChatException> { ext.getAnnouncement("an_999", actorId = "remy", actorRole = "owner") }
        assertEquals("not_found", missingErr.code)
    }

    @Test
    fun putAccessRefusesUnknownRolesInActorsProjectsAndYamlAndAcceptsValidRoles() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")
        val ac = AccessControl(membersProvider = { listOf(remy, bob) })
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "remy" -> MemberPrincipal(remy)
                "bob" -> MemberPrincipal(bob)
                else -> null
            }
        }
        application { routing { ac.install(this, verifier) } }

        // 1. Unknown role in JSON actors -> 400 invalid_role naming the unknown role
        val badActorRole = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"actors":{"bob":["super_wizard"]}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badActorRole.status)
        val badActorJson = CoreJson.parseToJsonElement(badActorRole.bodyAsText()).jsonObject
        assertEquals("invalid_role", badActorJson["error"]?.jsonPrimitive?.content)
        assertTrue(badActorJson["message"]!!.jsonPrimitive.content.contains("super_wizard"))
        assertFalse("bob" in ac.config().actors, "Rejected change must not be saved")

        // 2. Unknown role in JSON projects -> 400 invalid_role naming the unknown role
        val badProjectRole = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"projects":{"stealth":{"bob":["ghost_role"]}}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badProjectRole.status)
        val badProjectJson = CoreJson.parseToJsonElement(badProjectRole.bodyAsText()).jsonObject
        assertEquals("invalid_role", badProjectJson["error"]?.jsonPrimitive?.content)
        assertTrue(badProjectJson["message"]!!.jsonPrimitive.content.contains("ghost_role"))
        assertFalse("stealth" in ac.config().projects, "Rejected change must not be saved")

        // 3. Unknown roles in YAML mode (actors and projects) -> 400 invalid_role naming all unknown roles
        val badYaml = """
            roles:
              owner: [ADMIN]
              member: [PROJECTS_READ]
            actors:
              remy: [owner]
              bob: [mystery_role]
            projects:
              stealth:
                bob: [secret_ninja]
        """.trimIndent()
        val badYamlRes = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(buildJsonObject { put("yaml", badYaml) }))
        }
        assertEquals(HttpStatusCode.BadRequest, badYamlRes.status)
        val badYamlJson = CoreJson.parseToJsonElement(badYamlRes.bodyAsText()).jsonObject
        assertEquals("invalid_role", badYamlJson["error"]?.jsonPrimitive?.content)
        val badYamlMsg = badYamlJson["message"]!!.jsonPrimitive.content
        assertTrue(badYamlMsg.contains("mystery_role"), "Expected mystery_role in: $badYamlMsg")
        assertTrue(badYamlMsg.contains("secret_ninja"), "Expected secret_ninja in: $badYamlMsg")

        // 4. Valid role acceptance (case-insensitive) via JSON
        val okJsonRes = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"actors":{"bob":["Contributor"]},"projects":{"stealth":{"bob":["Dittospace Assistant"]}}}""")
        }
        assertEquals(HttpStatusCode.OK, okJsonRes.status)
        assertEquals(listOf("Contributor"), ac.config().actors["bob"])
        assertEquals(listOf("Dittospace Assistant"), ac.config().projects["stealth"]?.get("bob"))

        // 5. Removing a role from roles while still referenced by an actor/project -> 400 invalid_role
        val dropReferencedRole = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"roles":{"default":["PROJECTS_READ"],"contributor":["PROJECTS_READ"],"owner":["ADMIN"]}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, dropReferencedRole.status)
        val dropJson = CoreJson.parseToJsonElement(dropReferencedRole.bodyAsText()).jsonObject
        assertEquals("invalid_role", dropJson["error"]?.jsonPrimitive?.content)
        assertTrue(dropJson["message"]!!.jsonPrimitive.content.contains("Dittospace Assistant"))

        // 6. Valid custom role defined and referenced in YAML mode (case-insensitive) -> 200 OK
        val okYaml = """
            roles:
              default: [PROJECTS_READ]
              owner: [ADMIN]
              triager: [PROJECTS_READ, BACKLOG_READ]
            actors:
              remy: [owner]
              bob: [Triager]
            projects:
              stealth:
                bob: [TRIAGER]
        """.trimIndent()
        val okYamlRes = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(buildJsonObject { put("yaml", okYaml) }))
        }
        assertEquals(HttpStatusCode.OK, okYamlRes.status)
        assertTrue(ac.can("bob", "default", Permission.BACKLOG_READ))
    }
}
