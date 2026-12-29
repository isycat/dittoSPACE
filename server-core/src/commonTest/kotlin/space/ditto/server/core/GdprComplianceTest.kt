package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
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
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.InMemoryMemberStore
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Roles
import space.ditto.server.core.auth.SessionHandler
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.deleteStored
import space.ditto.server.core.auth.mergeMembers
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.BacklogStore
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.chat.ReadCursorRecord
import space.ditto.server.core.gcp.DocumentStore
import space.ditto.server.core.gcp.FirestoreDocument
import space.ditto.server.core.gcp.FirestoreMemberStore
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.profile.HandleChanger
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.MemberProfile
import space.ditto.server.core.profile.ProfileRoutes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** GDPR compliance tests (DS-98): privacy notice, self-service data export, and account erasure. */
class GdprComplianceTest {

    @Test
    fun privacyNoticeAndDataExportRespectProjectAndChannelAccess() = testApplication {
        val owner = Member(id = "alex", name = "Alex", role = "owner", google = "alex@example.com")
        val contrib = Member(id = "corin", name = "Corin", role = Roles.CONTRIBUTOR, google = "corin@example.com")
        val access = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(privateProjects = setOf("secret")),
        )
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = access)
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = access)
        val profiles = InMemoryProfileStore()
        profiles.saveProfile("corin", MemberProfile(name = "Corin Display", status = "working", avatar = "initial"))

        backlog.createProject("pub", "PB", private = false)
        backlog.createProject("secret", "SC", private = true)
        val pubItem = backlog.createItem("pub", "Corin bug", bodyMd = "my details", actorId = "corin", actorRole = Roles.CONTRIBUTOR)
        backlog.addComment("pub", pubItem.id, "corin", "my comment", actorRole = Roles.CONTRIBUTOR)
        backlog.createItem("secret", "Owner secret item", bodyMd = "classified", actorId = "alex", actorRole = "owner")

        chat.createChannel("pub", "pub", "pub", actorRole = "owner")
        chat.postMessage("pub", "corin", "hello public world", actorRole = Roles.CONTRIBUTOR)
        chat.postMessage("pub", "alex", "alex message", actorRole = "owner")
        chat.createChannel("secret", "secret", "secret", public = false, owners = listOf("alex"), actorRole = "owner")
        chat.postMessage("secret", "alex", "top secret chat", actorRole = "owner")

        val verifier = SessionVerifier { tok ->
            when (tok) {
                "owner" -> MemberPrincipal(owner)
                "corin" -> MemberPrincipal(contrib)
                else -> null
            }
        }
        val routes = ProfileRoutes(
            verifier = verifier,
            membersProvider = { listOf(owner, contrib) },
            store = profiles,
            accessControl = access,
            chat = chat,
            backlog = backlog,
            nowMillis = { 1_700_000_000_000L },
        )
        application { routing { routes.install(this) } }

        // Public privacy notice requires no login and discloses Firebase sign-in retention + retired handles
        val privacyResp = client.get("/api/privacy")
        assertEquals(HttpStatusCode.OK, privacyResp.status)
        val privacyBody = privacyResp.bodyAsText()
        assertContains(privacyBody, "dittoSPACE")
        assertContains(privacyBody, "/api/me/export")
        assertContains(privacyBody, "DELETE /api/me")
        assertContains(privacyBody, "Firebase Authentication")
        assertContains(privacyBody, "shared with other apps")
        assertContains(privacyBody, "retires your handle")

        // Export requires authentication
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/me/export").status)

        // Authenticated export contains only caller's personal data & authored records
        val exportResp = client.get("/api/me/export") { cookie("__session", "corin") }
        assertEquals(HttpStatusCode.OK, exportResp.status)
        assertContains(exportResp.headers[HttpHeaders.ContentDisposition].orEmpty(), "dittospace-data-corin.json")
        assertEquals("no-store", exportResp.headers[HttpHeaders.CacheControl])

        val doc = CoreJson.parseToJsonElement(exportResp.bodyAsText()).jsonObject
        assertEquals("corin", doc["account"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("corin@example.com", doc["account"]!!.jsonObject["google"]!!.jsonPrimitive.content)
        assertEquals("Corin Display", doc["profile"]!!.jsonObject["name"]!!.jsonPrimitive.content)

        val msgs = doc["chat_messages"]!!.jsonArray
        assertEquals(1, msgs.size)
        assertEquals("hello public world", msgs[0].jsonObject["text"]!!.jsonPrimitive.content)

        val items = doc["backlog_items"]!!.jsonArray
        assertEquals(1, items.size)
        assertEquals("Corin bug", items[0].jsonObject["title"]!!.jsonPrimitive.content)

        val comments = doc["backlog_comments"]!!.jsonArray
        assertEquals(1, comments.size)
        assertEquals("my comment", comments[0].jsonObject["text_md"]!!.jsonPrimitive.content)

        // Must never leak other people's messages or private project data
        assertFalse("top secret chat" in exportResp.bodyAsText())
        assertFalse("Owner secret item" in exportResp.bodyAsText())
        assertFalse("alex@example.com" in exportResp.bodyAsText())
    }

    @Test
    fun selfDeleteAndAdminDeleteEraseRuntimePersonalDataAndGuardLastOwner() = testApplication {
        val owner = Member(id = "alex", name = "Alex", role = "owner", google = "alex@example.com")
        val memberStore = InMemoryMemberStore()
        val corin = Member(id = "corin", name = "Corin", role = Roles.CONTRIBUTOR, google = "corin@example.com")
        val erin = Member(id = "erin", name = "Erin", role = Roles.VISITOR, google = "erin@example.com")
        memberStore.saveMember(corin)
        memberStore.saveMember(erin)

        val access = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                actors = mapOf("corin" to listOf(Roles.CONTRIBUTOR), "erin" to listOf(Roles.VISITOR)),
            ),
        )
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = access)
        chatStore.saveCursor("general", "corin", ReadCursorRecord(lastReadSeq = 42L, starred = true))
        chatStore.saveCursor("general", "erin", ReadCursorRecord(lastReadSeq = 12L))

        val images = InMemoryImageStore()
        val corinHash = "abcdef0123456789"
        images.put("avatars/$corinHash", "image/png", byteArrayOf(1, 2, 3))
        val profiles = InMemoryProfileStore()
        profiles.saveProfile("corin", MemberProfile(name = "Corin", avatar = "upload", avatarHash = corinHash))
        profiles.saveProfile("erin", MemberProfile(name = "Erin", status = "visiting"))

        val membersProvider: suspend () -> List<Member> = { mergeMembers(listOf(owner), memberStore.listMembers()) }
        val verifier = SessionVerifier { tok ->
            membersProvider().firstOrNull { it.id == tok }?.let { MemberPrincipal(it) }
        }
        val routes = ProfileRoutes(
            verifier = verifier,
            membersProvider = membersProvider,
            store = profiles,
            images = images,
            accessControl = access,
            deleteMemberHandler = { id, _ -> memberStore.deleteMember(id) },
            chat = chat,
        )
        application { routing { routes.install(this) } }

        // /api/me reports can_delete_account = false for sole owner, true for contributor
        val ownerMe = CoreJson.parseToJsonElement(
            client.get("/api/me") { cookie("__session", "alex") }.bodyAsText(),
        ).jsonObject
        assertFalse(ownerMe["can_delete_account"]!!.jsonPrimitive.boolean)

        val corinMe = CoreJson.parseToJsonElement(
            client.get("/api/me") { cookie("__session", "corin") }.bodyAsText(),
        ).jsonObject
        assertTrue(corinMe["can_delete_account"]!!.jsonPrimitive.boolean)

        // Sole owner cannot self-delete
        val ownerDel = client.delete("/api/me") {
            cookie("__session", "alex")
            contentType(ContentType.Application.Json)
            setBody("""{"confirm_handle":"alex"}""")
        }
        assertEquals(HttpStatusCode.Conflict, ownerDel.status)

        // Missing or wrong confirm_handle is rejected
        val badConfirm = client.delete("/api/me") {
            cookie("__session", "corin")
            contentType(ContentType.Application.Json)
            setBody("""{"confirm_handle":"wrong"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badConfirm.status)

        // Valid self-delete erases member, profile, uploaded avatar, chat cursors, access override, and clears cookie
        val okDel = client.delete("/api/me") {
            cookie("__session", "corin")
            contentType(ContentType.Application.Json)
            setBody("""{"confirm_handle":"@corin"}""")
        }
        assertEquals(HttpStatusCode.OK, okDel.status)
        assertContains(okDel.headers[HttpHeaders.SetCookie].orEmpty(), "__session=")
        assertTrue(memberStore.listMembers().none { it.id == "corin" })
        assertEquals(MemberProfile(), profiles.getProfile("corin"))
        assertNull(images.get("avatars/$corinHash"))
        assertEquals(0L, chatStore.getCursor("general", "corin").lastReadSeq)
        assertFalse("corin" in access.config().actors)

        // Non-owner cannot delete another member
        val nonOwnerDel = client.delete("/api/members/alex") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, nonOwnerDel.status)

        // Owner can delete a runtime member (e.g. GDPR request on their behalf)
        val adminDel = client.delete("/api/members/erin") {
            cookie("__session", "alex")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, adminDel.status)
        assertTrue(memberStore.listMembers().none { it.id == "erin" })
        assertEquals(MemberProfile(), profiles.getProfile("erin"))
        assertEquals(0L, chatStore.getCursor("general", "erin").lastReadSeq)
        assertFalse("erin" in access.config().actors)
    }

    /** Like the store on GitHub: the list holds rows of the board, and only a single item has its text and comments. */
    private class RowsOnlyStore(private val inner: InMemoryBacklogStore = InMemoryBacklogStore()) : BacklogStore by inner {
        override suspend fun listItems(project: String?) = inner.listItems(project).map { it.copy(bodyMd = "", comments = emptyList()) }
    }

    @Test
    fun exportHasTheTextAndCommentsThatTheBoardLeavesOut() = testApplication {
        val corin = Member(id = "corin", role = Roles.CONTRIBUTOR)
        val vera = Member(id = "vera", role = Roles.VISITOR)
        val access = AccessControl()
        val backlog = BacklogService(RowsOnlyStore(), accessControl = access)
        backlog.createProject("pub", "PB")
        val mine = backlog.createItem("pub", "Mine", bodyMd = "my details", actorId = "corin", actorRole = Roles.CONTRIBUTOR)
        backlog.addComment("pub", mine.id, "corin", "my comment", actorRole = Roles.CONTRIBUTOR)
        backlog.createItem("pub", "Waiting", bodyMd = "sent in", actorId = "vera", actorRole = Roles.VISITOR)
        val people = listOf(corin, vera)
        val routes = ProfileRoutes(
            verifier = { tok -> people.firstOrNull { it.id == tok }?.let { MemberPrincipal(it) } },
            membersProvider = { people },
            store = InMemoryProfileStore(),
            accessControl = access,
            backlog = backlog,
        )
        application { routing { routes.install(this) } }

        val corins = client.get("/api/me/export") { cookie("__session", "corin") }.bodyAsText()
        assertContains(corins, "my details")
        assertContains(corins, "my comment")
        assertFalse("sent in" in corins)
        val veras = client.get("/api/me/export") { cookie("__session", "vera") }.bodyAsText()
        assertContains(veras, "sent in")
        assertFalse("my details" in veras)
    }

    @Test
    fun theLastOwnerIsTheLastWhoCanAdministrate() = testApplication {
        // alex has the account of an owner but was made a contributor in Settings; corin the other way round.
        val alex = Member(id = "alex", role = "owner")
        val corin = Member(id = "corin", role = Roles.CONTRIBUTOR)
        val dana = Member(id = "dana", role = "owner")
        val people = mutableListOf(alex, corin)
        val access = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                actors = mapOf("alex" to listOf(Roles.CONTRIBUTOR), "corin" to listOf("owner")),
            ),
        )
        val routes = ProfileRoutes(
            verifier = { tok -> people.firstOrNull { it.id == tok }?.let { MemberPrincipal(it) } },
            membersProvider = { people.toList() },
            store = InMemoryProfileStore(),
            accessControl = access,
            deleteMemberHandler = { id, _ -> people.removeAll { it.id == id } },
        )
        application { routing { routes.install(this) } }
        suspend fun leave(id: String) = client.delete("/api/me") {
            cookie("__session", id)
            contentType(ContentType.Application.Json)
            setBody("""{"confirm_handle":"$id"}""")
        }.status

        assertEquals(HttpStatusCode.Conflict, leave("corin"))
        people += dana
        // Owners by a role from Settings cannot be removed by another owner either.
        assertEquals(
            HttpStatusCode.Conflict,
            client.delete("/api/members/corin") {
                cookie("__session", "dana")
                contentType(ContentType.Application.Json)
            }.status,
        )
        assertEquals(HttpStatusCode.OK, leave("corin"))
        assertEquals(HttpStatusCode.Conflict, leave("dana"))
    }

    @Test
    fun aForgedRequestDeletesNobody() = testApplication {
        val alex = Member(id = "alex", role = "owner")
        val corin = Member(id = "corin", role = Roles.CONTRIBUTOR)
        val deleted = mutableListOf<String>()
        val routes = ProfileRoutes(
            verifier = { tok -> listOf(alex, corin).firstOrNull { it.id == tok }?.let { MemberPrincipal(it) } },
            membersProvider = { listOf(alex, corin) },
            store = InMemoryProfileStore(),
            accessControl = AccessControl(),
            deleteMemberHandler = { id, _ -> deleted.add(id) },
        )
        application { routing { routes.install(this) } }

        // Another site can only send a form or plain text with the cookie.
        val form = client.delete("/api/me") {
            cookie("__session", "corin")
            contentType(ContentType.Text.Plain)
            setBody("""{"confirm_handle":"corin"}""")
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, form.status)
        assertEquals(HttpStatusCode.UnsupportedMediaType, client.delete("/api/members/corin") { cookie("__session", "alex") }.status)
        // A robot's token is no session.
        val robot = client.delete("/api/me") {
            header(HttpHeaders.Authorization, "Bearer corin")
            contentType(ContentType.Application.Json)
            setBody("""{"confirm_handle":"corin"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, robot.status)
        assertEquals(emptyList(), deleted)
    }

    @Test
    fun onlyStoredAccountsAreDeletedAndNothingWhenSignInCannotBeEnded() = runTest {
        val alex = Member(id = "alex", role = "owner")
        val store = InMemoryMemberStore()
        store.saveMember(alex)
        store.saveMember(Member(id = "corin"))

        assertNull(store.deleteStored("Alex", base = listOf(alex)), "somebody in the config only comes back")
        assertNull(store.deleteStored("nobody", base = listOf(alex)))
        assertFailsWith<IllegalStateException> { store.deleteStored("corin", listOf(alex)) { error("sign-in service is down") } }
        assertEquals(setOf("alex", "corin"), store.listMembers().map { it.id }.toSet())
        assertEquals("corin", store.deleteStored("corin", listOf(alex))?.id)
        assertEquals(listOf("alex"), store.listMembers().map { it.id })
    }

    @Test
    fun aRemovedPersonLosesLiveReadsUntilAddedAgain() = runTest {
        val access = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(actors = mapOf("vera" to listOf(Roles.VISITOR))),
        )
        var live = JsonObject(emptyMap())
        access.addOnConfigChangedListener { live = access.liveAccessFields(it) }

        // Without an entry of their own the live rules would use the role in their token.
        access.endLiveAccess("vera")
        access.removeActor("vera", "alex")
        val flags = live["actors"]!!.jsonObject["vera"]!!.jsonObject
        assertTrue(flags.isNotEmpty() && flags.values.none { it.jsonPrimitive.boolean })

        access.allowLiveAccess("vera")
        assertFalse("vera" in live["actors"]!!.jsonObject)
    }

    @Test
    fun forgettingAMemberClearsOnlyOurClaimsOfOnlyThatPerson() = runTest {
        val changes = mutableListOf<String>()
        val http = HttpClient(MockEngine { req ->
            val body = req.body.toByteArray().decodeToString()
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            if (req.url.encodedPath.endsWith("accounts:lookup")) {
                assertContains(body, "corin@example.com")
                respond(
                    """{"users":[
                        {"localId":"u1","customAttributes":"{\"member\":true,\"role\":\"contributor\",\"mid\":\"corin\",\"other\":1}"},
                        {"localId":"u2","customAttributes":"{\"member\":true,\"mid\":\"dana\"}"},
                        {"localId":"u3"}]}""",
                    HttpStatusCode.OK, json,
                )
            } else {
                changes += body
                respond("{}", HttpStatusCode.OK, json)
            }
        })
        val handler = SessionHandler(http, "example-project", "pk-test", { emptyList() }, object : TokenProvider {
            override suspend fun accessToken() = "gcp-tok"
        })
        handler.forget(Member(id = "corin", google = "corin@example.com"))
        val sent = CoreJson.parseToJsonElement(changes.single()).jsonObject
        assertEquals("u1", sent["localId"]!!.jsonPrimitive.content)
        assertEquals("""{"other":1}""", sent["customAttributes"]!!.jsonPrimitive.content)
    }

    @Test
    fun removedHandleIsPermanentlyRetiredWithZeroPiiTombstone() = testApplication {
        val docs = linkedMapOf<String, FirestoreDocument>()
        val fakeFs = object : DocumentStore {
            override suspend fun getDocument(path: String): FirestoreDocument? = docs[path]
            override suspend fun patchDocument(
                path: String,
                fields: JsonObject,
                updateMask: List<String>?,
                timestampFields: Set<String>,
            ): FirestoreDocument {
                val merged = if (updateMask.isNullOrEmpty()) {
                    fields
                } else {
                    val prev = docs[path]?.fields ?: JsonObject(emptyMap())
                    JsonObject(prev + fields.filterKeys { it in updateMask })
                }
                val doc = FirestoreDocument(name = path, fields = merged)
                docs[path] = doc
                return doc
            }
            override suspend fun deleteDocument(path: String): Boolean = docs.remove(path) != null
            override suspend fun listDocuments(collectionPath: String, pageSize: Int): List<FirestoreDocument> =
                docs.entries.filter { it.key.startsWith("$collectionPath/") }.map { it.value }
        }

        val owner = Member(id = "alex", name = "Alex", role = "owner", google = "alex@example.com")
        val memberStore = FirestoreMemberStore(fakeFs)
        val corin = Member(id = "corin", name = "Corin", role = Roles.CONTRIBUTOR, google = "corin@example.com", githubId = 42L)
        val dana = Member(id = "dana", name = "Dana", role = Roles.CONTRIBUTOR, google = "dana@example.com")
        memberStore.saveMember(corin)
        memberStore.saveMember(dana)

        val membersProvider: suspend () -> List<Member> = { mergeMembers(listOf(owner), memberStore.listMembers()) }
        val routes = ProfileRoutes(
            verifier = SessionVerifier { tok ->
                membersProvider().firstOrNull { it.id == tok }?.let { MemberPrincipal(it) }
            },
            membersProvider = membersProvider,
            store = InMemoryProfileStore(),
            handles = HandleChanger { m, to -> m.copy(id = to) },
            addMemberHandler = { m, _ -> memberStore.saveMember(m); m },
            deleteMemberHandler = { id, _ -> memberStore.deleteMember(id) },
            isHandleRetired = { id -> memberStore.isHandleRetired(id) },
        )
        application { routing { routes.install(this) } }

        // Remove corin via owner DELETE /api/members/corin
        val delResp = client.delete("/api/members/corin") {
            cookie("__session", "alex")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delResp.status)
        assertTrue(memberStore.listMembers().none { it.id == "corin" })
        assertTrue(memberStore.isHandleRetired("corin"))
        assertTrue(memberStore.isHandleRetired("CORIN"))

        // Firestore tombstone keeps ONLY id + deleted=true (zero PII)
        val tombstone = docs["members/corin"]!!
        assertEquals(setOf("id", "deleted"), tombstone.fields.keys)
        assertEquals("corin", tombstone.fields["id"]!!.jsonPrimitive.content)
        assertTrue(tombstone.fields["deleted"]!!.jsonPrimitive.boolean)

        // Re-adding someone else with @corin fails with 409 retired_handle
        val readdResp = client.post("/api/members") {
            cookie("__session", "alex")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"corin","name":"New Corin","google":"new-corin@example.com"}""")
        }
        assertEquals(HttpStatusCode.Conflict, readdResp.status)
        assertContains(readdResp.bodyAsText(), "retired_handle")

        // Another member cannot switch their handle to retired @corin either
        val renameResp = client.patch("/api/me") {
            cookie("__session", "dana")
            contentType(ContentType.Application.Json)
            setBody("""{"handle":"corin"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, renameResp.status)
        assertContains(renameResp.bodyAsText(), "previously used")

        // Direct store write also refuses a retired handle
        assertFailsWith<IllegalStateException> {
            memberStore.saveMember(Member(id = "corin", name = "Bypass", google = "bypass@example.com"))
        }
    }
}
