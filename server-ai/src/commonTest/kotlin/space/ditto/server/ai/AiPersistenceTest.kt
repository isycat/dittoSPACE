package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.CoreServerConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.formatEpochMillisIso
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubClient
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class AiPersistenceTest {
    private class InMemoryGitHubMock(initial: Map<String, String> = emptyMap()) {
        val files = linkedMapOf<String, Pair<String, String>>() // path -> (sha, content)
        var getCalls = 0
        var putCalls = 0
        private var shaSeq = 1

        /** Completed when GitHub may answer. */
        var gate: CompletableDeferred<Unit>? = null

        /** While set, every request fails. */
        var down = false

        init {
            for ((k, v) in initial) {
                files[k] = "sha-${shaSeq++}" to v
            }
        }

        fun client(): GitHubClient {
            val http = HttpClient(MockEngine { req ->
                gate?.await()
                if (down) return@MockEngine respond("", HttpStatusCode.BadGateway)
                val prefix = "/repos/org/data/contents/"
                val path = req.url.encodedPath.removePrefix(prefix)
                when (req.method) {
                    HttpMethod.Get -> {
                        getCalls++
                        val entry = files[path]
                        if (entry == null) {
                            respond("{}", HttpStatusCode.NotFound)
                        } else {
                            val b64 = Base64.encode(entry.second.encodeToByteArray())
                            val body = buildJsonObject {
                                put("path", path)
                                put("sha", entry.first)
                                put("encoding", "base64")
                                put("content", b64)
                            }
                            respond(
                                content = CoreJson.encodeToString(body),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    }
                    HttpMethod.Put -> {
                        putCalls++
                        val bodyText = req.body.toByteArray().decodeToString()
                        val obj = CoreJson.parseToJsonElement(bodyText).jsonObject
                        val contentB64 = obj["content"]!!.jsonPrimitive.content
                        val decoded = Base64.decode(contentB64).decodeToString()
                        val newSha = "sha-${shaSeq++}"
                        files[path] = newSha to decoded
                        respond(
                            content = """{"content":{"sha":"$newSha"}}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                    else -> respond("", HttpStatusCode.MethodNotAllowed)
                }
            })
            return GitHubClient(http = http, owner = "org", repo = "data", tokenProvider = { "gh-tok" })
        }
    }

    private class InMemoryFirestoreMock {
        val docs = linkedMapOf<String, JsonObject>() // docPath -> raw Firestore fields JSON

        fun client(): FirestoreClient {
            val rootPrefix = "/v1/projects/proj/databases/(default)/documents/"
            val http = HttpClient(MockEngine { req ->
                val rel = req.url.encodedPath.removePrefix(rootPrefix).trim('/')
                when (req.method) {
                    HttpMethod.Get -> {
                        val exact = docs[rel]
                        if (exact != null) {
                            val body = buildJsonObject {
                                put("name", "projects/proj/databases/(default)/documents/$rel")
                                put("fields", exact)
                            }
                            respond(
                                content = CoreJson.encodeToString(body),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        } else {
                            // Treat as collection listing if rel has no slash (single collection segment)
                            val prefix = "$rel/"
                            val matches = docs.entries.filter { (k, _) ->
                                k.startsWith(prefix) && '/' !in k.removePrefix(prefix)
                            }
                            if (matches.isNotEmpty() || '/' !in rel) {
                                val body = buildJsonObject {
                                    put("documents", buildJsonArray {
                                        for ((k, fields) in matches) {
                                            add(buildJsonObject {
                                                put("name", "projects/proj/databases/(default)/documents/$k")
                                                put("fields", fields)
                                            })
                                        }
                                    })
                                }
                                respond(
                                    content = CoreJson.encodeToString(body),
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            } else {
                                respond("{}", HttpStatusCode.NotFound)
                            }
                        }
                    }
                    HttpMethod.Patch -> {
                        val bodyText = req.body.toByteArray().decodeToString()
                        val rawFields = CoreJson.parseToJsonElement(bodyText).jsonObject["fields"]!!.jsonObject
                        docs[rel] = rawFields
                        val body = buildJsonObject {
                            put("name", "projects/proj/databases/(default)/documents/$rel")
                            put("fields", rawFields)
                        }
                        respond(
                            content = CoreJson.encodeToString(body),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                    HttpMethod.Delete -> {
                        val existed = docs.remove(rel) != null
                        if (existed) respond("{}", HttpStatusCode.OK) else respond("{}", HttpStatusCode.NotFound)
                    }
                    else -> respond("", HttpStatusCode.MethodNotAllowed)
                }
            })
            return FirestoreClient(
                http = http,
                tokenProvider = object : TokenProvider { override suspend fun accessToken() = "gcp-tok" },
                projectId = "proj",
            )
        }
    }

    @Test
    fun lawbookFallsBackToLegacyCaches60sAndWritesAiPath() = runTest {
        var now = 10_000L
        val legacyWithFrontmatter = """
            ---
            updated: 2026-04-18T10:00:00Z
            updated_by: remy
            signature: sig-abc
            ---

            Legacy law #1
        """.trimIndent()
        val ghMock = InMemoryGitHubMock(mapOf("lawbook.md" to legacyWithFrontmatter))
        val svc = LawbookService(github = ghMock.client(), cacheTtlMillis = 60_000L, nowMillis = { now })

        // First read falls back to legacy lawbook.md, strips YAML frontmatter, and populates metadata
        val first = svc.current()
        assertEquals("Legacy law #1", first.bodyMd)
        assertEquals("remy", first.updatedBy)
        assertEquals("2026-04-18T10:00:00Z", first.updatedAt)
        val callsAfterFirst = ghMock.getCalls

        // Second read within 60s uses cache
        now += 30_000L
        assertEquals("Legacy law #1", svc.current().bodyMd)
        assertEquals(callsAfterFirst, ghMock.getCalls)

        // Update writes to ai/lawbook.md
        val updated = svc.update("New law #1", "remy")
        assertEquals("New law #1", updated.bodyMd)
        assertEquals(1, ghMock.putCalls)
        assertEquals("New law #1", ghMock.files["ai/lawbook.md"]?.second)

        // Cold start: brand new LawbookService reads ai/lawbook.md
        val coldSvc = LawbookService(github = ghMock.client(), nowMillis = { now })
        assertEquals("New law #1", coldSvc.current().bodyMd)
    }

    @Test
    fun coordinatorRegistrySeedsYamlAndSurvivesColdStartViaFirestore() = runTest {
        val yaml = """
            coordinators:
              - id: ds-ag
                project: dittospace
                runtime: antigravity
                enabled: true
        """.trimIndent()
        val ghMock = InMemoryGitHubMock(mapOf("config/coordinators.yaml" to yaml))
        val fsMock = InMemoryFirestoreMock()

        val reg1 = CoordinatorRegistry(github = ghMock.client(), firestore = fsMock.client(), quietMs = 0)
        assertNotNull(reg1.get("ds-ag"))
        reg1.pause("ds-ag", "maintenance")
        reg1.register(CoordinatorRecord(id = "ds-codex", project = "dittospace", runtime = "codex"))
        reg1.register(CoordinatorRecord(id = "ds-claude", project = "dittospace", runtime = "claude-2", wakeDirect = true, wakePrompt = "v1", wakePromptAt = "t", wakePromptAsked = "v2", wakeTarget = "main"))
        reg1.upsertCompanionDevice(CompanionDevice(id = "win-pc", label = "Remy PC", platform = "windows", lastSeen = "100"))

        // Cold start into a fresh CoordinatorRegistry
        val reg2 = CoordinatorRegistry(github = ghMock.client(), firestore = fsMock.client(), quietMs = 0)
        val ag = reg2.get("ds-ag")
        assertNotNull(ag)
        assertTrue(ag.paused)
        assertEquals("maintenance", ag.pauseReason)
        assertEquals(false, reg2.get("ds-codex")!!.wakeDirect)
        assertTrue(reg2.get("ds-claude")!!.wakeDirect)
        assertEquals(listOf("v1", "t", "v2", "main"), reg2.get("ds-claude")!!.let { listOf(it.wakePrompt, it.wakePromptAt, it.wakePromptAsked, it.wakeTarget) })
        assertEquals(1, reg2.listCompanionDevices().size)
        assertEquals("win-pc", reg2.listCompanionDevices()[0].id)
    }

    @Test
    fun aStartThatCannotReadTheSavedRolesLeavesThemAlone() = runTest {
        val yaml = """
            version: 3
            roles:
              robot: [PROJECTS_READ]
              helper: [ROBOTS_MANAGE]
              owner: [ADMIN]
            actors:
              open-1: [helper]
            private_projects: [secret]
        """.trimIndent()
        val access = InMemoryGitHubMock(mapOf("config/access.yaml" to yaml))
        val fsMock = InMemoryFirestoreMock()
        CoordinatorRegistry(firestore = fsMock.client(), quietMs = 0).run {
            register(CoordinatorRecord(id = "open-1", project = "open", runtime = "codex"))
            register(CoordinatorRecord(id = "secret-1", project = "secret", runtime = "codex"))
        }

        access.down = true
        val ac = AccessControl(github = access.client())
        val reg = CoordinatorRegistry(firestore = fsMock.client(), accessControl = ac, quietMs = 0)
        assertNotNull(reg.get("open-1"))
        access.down = false
        assertEquals(yaml, access.files["config/access.yaml"]?.second)

        // Read again: only the private project's robot gets access, and the given role stays.
        reg.syncPrivateProjectRobots()
        val saved = AccessControl.parseAccessYaml(access.files["config/access.yaml"]!!.second)
        assertEquals(mapOf("open-1" to listOf("helper")), saved.actors)
        assertEquals(mapOf("secret" to mapOf("secret-1" to listOf("robot"))), saved.projects)
        assertEquals(setOf("secret"), saved.privateProjects)
    }

    @Test
    fun aNewServerSendsTheWakesTheLastOneLeftWaiting() = runTest {
        val start = 1_797_900_000_000L
        val fs = InMemoryFirestoreMock()
        val fired = mutableListOf<String>()
        val tasks = ClaudeWakeStore(fireOverride = { _, _, text -> fired += text; Result.success("session_1") })
        tasks.saveCoordinatorWakeTask("demo-claude", "https://api.anthropic.com/v1/claude_code/routines/trig_test/fire", "test-token")
        CoordinatorRegistry(firestore = fs.client(), quietMs = 0).register(CoordinatorRecord(id = "demo-claude", project = "demo", runtime = "claude-2"))
        fun wake(id: String, state: String, ageMs: Long, sentWith: String = "") {
            val fields = mapOf("id" to id, "coordinator" to "demo-claude", "channel" to "demo", "author" to "erin", "text" to "text of $id",
                "state" to state, "created_at" to formatEpochMillisIso(start - ageMs), "sent_with" to sentWith)
            fs.docs["wake_deliveries/$id"] = JsonObject(fields.mapValues { buildJsonObject { put("stringValue", it.value) } })
        }
        wake("w_1", "queued", 2 * 3_600_000L)
        wake("w_2", "queued", 600_000)
        wake("w_3", "queued", 599_000, sentWith = "w_2")
        wake("w_4", "sent", 600_000)
        // The server before this one may still send it.
        wake("w_5", "queued", 10_000)

        val robots = CoordinatorRegistry(firestore = fs.client(), claudeWakeStore = tasks, nowMillis = { start }, quietMs = 0)
        // Reading the inbox flags late wakes as failed: not the ones that are about to be sent.
        robots.pendingFor("demo-claude")
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (robots.findDelivery("w_3")?.state != "sent") delay(20) } }
        assertEquals(1, fired.size, fired.toString())
        assertEquals(listOf("failed", "sent", "sent", "sent", "queued"), (1..5).map { robots.findDelivery("w_$it")?.state })
    }

    @Test
    fun wakeRecordsAreDeletedAfter30DaysAndIdsGoOn() = runTest {
        val start = 1_797_900_000_000L
        val fs = InMemoryFirestoreMock()
        fun wake(n: Int, days: Int) {
            val fields = mapOf("id" to "w_$n", "coordinator" to "demo-claude", "channel" to "demo", "author" to "erin", "text" to "text",
                "state" to "acked", "created_at" to formatEpochMillisIso(start - days * 86_400_000L))
            val doc = JsonObject(fields.mapValues { buildJsonObject { put("stringValue", it.value) } })
            fs.docs["wake_deliveries/w_$n"] = doc
            fs.docs["deliveries/w_$n"] = doc
        }
        suspend fun start(): CoordinatorRegistry =
            CoordinatorRegistry(firestore = fs.client(), nowMillis = { start }, quietMs = 0).also { it.pendingFor("demo-claude") }
        fun left(collection: String) = fs.docs.keys.filter { it.startsWith("$collection/") }.sorted()
        suspend fun waitFor(count: Int) =
            withContext(Dispatchers.Default) { withTimeout(10_000) { while (left("wake_deliveries").size != count) delay(20) } }

        wake(8, days = 40)
        wake(9, days = 31)
        wake(10, days = 29)
        val robots = start()
        assertNull(robots.findDelivery("w_9"))
        assertNotNull(robots.findDelivery("w_10"))
        waitFor(1)
        assertEquals(listOf("wake_deliveries/w_10"), left("wake_deliveries"))
        assertEquals(listOf("deliveries/w_10"), left("deliveries"))

        wake(11, days = 60)
        wake(12, days = 50)
        start()
        waitFor(2)
        assertEquals(listOf("wake_deliveries/w_10", "wake_deliveries/w_12"), left("wake_deliveries"), "the newest stays, as ids are counted from it")
    }

    @Test
    fun aConfigThatLoadsLateCompletesRobotsThatAreAlreadyLoaded() = runTest {
        val gh = InMemoryGitHubMock(
            mapOf(
                "config/coordinators.yaml" to """
                    coordinators:
                      - id: demo-codex
                        project: demo
                        runtime: codex-local
                        route: codex-app-server
                        address: thread-1
                        subscriptions: [host]
                      - id: demo-off
                        project: demo
                        runtime: codex-local
                        enabled: false
                      - id: demo-moved
                        project: demo
                        runtime: codex-local
                        address: old-thread
                """.trimIndent(),
            ),
        )
        val slow = CompletableDeferred<Unit>()
        gh.gate = slow
        val fs = InMemoryFirestoreMock()
        fs.docs["coordinators/demo-codex"] = buildJsonObject { put("counters", buildJsonObject { put("mapValue", buildJsonObject {}) }) }
        fs.docs["coordinators/demo-off"] = fs.docs.getValue("coordinators/demo-codex")
        fs.docs["coordinators/demo-moved"] = buildJsonObject {
            put("address_id", buildJsonObject { put("stringValue", "new-thread") })
            put("paused", buildJsonObject { put("booleanValue", true) })
        }
        val registry = CoordinatorRegistry(github = gh.client(), firestore = fs.client(), quietMs = 0)
        assertEquals("", assertNotNull(registry.get("demo-codex")).runtime)

        slow.complete(Unit)
        withContext(Dispatchers.Default) {
            withTimeout(10_000) { while (registry.get("demo-moved")?.runtime != "codex-local") delay(20) }
        }
        val codex = assertNotNull(registry.get("demo-codex"))
        assertEquals(listOf("demo", "codex-local", "codex-app-server", "thread-1"), listOf(codex.project, codex.runtime, codex.addressKind, codex.addressId))
        assertEquals(listOf("host"), codex.subscriptions)
        assertTrue(codex.enabled)
        assertTrue(!assertNotNull(registry.get("demo-off")).enabled)
        val moved = assertNotNull(registry.get("demo-moved"))
        assertEquals("new-thread", moved.addressId)
        assertTrue(moved.paused)
    }

    @Test
    fun oauthClientsAndTokensSurviveColdStartViaFirestore() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val fsMock = InMemoryFirestoreMock()

        val oauth1 = OAuthServer(verifier, firestore = fsMock.client())
        application {
            configureCoreServer(
                CoreServerConfig(version = "oauth-cold"),
                listOf(AiServerPlugin(verifier = verifier, firestore = fsMock.client())),
            )
        }

        val reg = client.post("/oauth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"client_name":"claude","redirect_uris":["http://127.0.0.1/cb"]}""")
        }
        assertEquals(HttpStatusCode.Created, reg.status)
        val clientId = CoreJson.parseToJsonElement(reg.bodyAsText()).jsonObject["client_id"]!!.jsonPrimitive.content

        val pkceVerifier = "cold-start-pkce-verifier-1234567890"
        val challenge = OAuthServer.s256Challenge(pkceVerifier)
        // A connection never gets the approving member's own name.
        val asMember = client.post("/oauth/authorize") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"client_id":"$clientId","redirect_uri":"http://127.0.0.1/cb","code_challenge":"$challenge","coordinator":"Remy"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, asMember.status)
        val auth = client.post("/oauth/authorize") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"client_id":"$clientId","redirect_uri":"http://127.0.0.1/cb","code_challenge":"$challenge","coordinator":"ds-claude"}""")
        }
        assertEquals(HttpStatusCode.OK, auth.status)
        val code = CoreJson.parseToJsonElement(auth.bodyAsText()).jsonObject["code"]!!.jsonPrimitive.content

        val tokResp = client.post("/oauth/token") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("grant_type=authorization_code&code=$code&code_verifier=$pkceVerifier&client_id=$clientId&redirect_uri=http%3A%2F%2F127.0.0.1%2Fcb")
        }
        assertEquals(HttpStatusCode.OK, tokResp.status)
        val tokObj = CoreJson.parseToJsonElement(tokResp.bodyAsText()).jsonObject
        val accessToken = tokObj["access_token"]!!.jsonPrimitive.content
        val refreshToken = tokObj["refresh_token"]!!.jsonPrimitive.content

        // Persisted Firestore docs must NEVER contain plaintext bearer or refresh tokens
        val dumpedDocs = fsMock.docs.entries.joinToString("\n") { "${it.key}=${it.value}" }
        assertTrue(!dumpedDocs.contains(accessToken), "Firestore must not persist plaintext access_token")
        assertTrue(!dumpedDocs.contains(refreshToken), "Firestore must not persist plaintext refresh_token")

        // Brand new OAuthServer instance (simulating Cloud Run cold start) authenticates the persisted token!
        assertEquals("ds-claude", oauth1.authenticate(accessToken))

        // Revoke removes it from Firestore too
        val rev = client.post("/oauth/revoke") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("token=$accessToken")
        }
        assertEquals(HttpStatusCode.OK, rev.status)
        val oauth2 = OAuthServer(verifier, firestore = fsMock.client())
        assertNull(oauth2.authenticate(accessToken))
    }

    @Test
    fun appNamesStoredAsCoordinatorsAreLeftOutWhenLoading() = runTest {
        val gh = InMemoryGitHubMock(
            mapOf(
                "config/coordinators.yaml" to """
                    coordinators:
                      - id: examplecad-antigravity
                        project: examplecad
                        runtime: antigravity
                      - id: antigravity
                        project: host
                        runtime: mcp
                      - id: helper-app
                        project: host
                        runtime: mcp
                """.trimIndent(),
                "config/runtimes.yaml" to "runtimes:\n  - id: helper-app\n    kind: other\n",
            ),
        )
        val registry = CoordinatorRegistry(github = gh.client(), quietMs = 0)
        assertEquals(listOf("examplecad-antigravity"), registry.list().map { it.id })
        assertTrue(registry.isApp("antigravity") && registry.isApp("helper-app"))
        assertTrue(!registry.isApp("examplecad-antigravity"))
    }

    @Test
    fun backlogMentionsEmitWakeDeliveriesForCreateUpdateAndComment() = runTest {
        val backlog = BacklogService(InMemoryBacklogStore())
        backlog.createProject("dittoSPACE", "DS")
        val registry = CoordinatorRegistry(quietMs = 0)
        registry.register(CoordinatorRecord(id = "ds-ag", project = "dittospace", runtime = "antigravity"))
        registry.register(CoordinatorRecord(id = "ds-claude", project = "dittospace", runtime = "claude"))
        backlog.addListener(registry)

        // Create with @ds-ag mention (and backticked `@ds-claude` which must be ignored)
        val item = backlog.createItem(
            project = "dittospace",
            title = "Wire persistence",
            actorId = "remy",
            bodyMd = "Hey @ds-ag please check this, ignore `@ds-claude`.",
            actorRole = "owner",
        )
        assertEquals(1, registry.pendingFor("ds-ag").size)
        assertEquals(0, registry.pendingFor("ds-claude").size)

        // Update adding @ds-claude should wake only ds-claude (not re-wake ds-ag)
        backlog.updateItem(
            project = "dittospace",
            id = item.id,
            actorId = "remy",
            bodyMd = "Hey @ds-ag please check this, also @ds-claude.",
            actorRole = "owner",
        )
        assertEquals(1, registry.pendingFor("ds-ag").size)
        assertEquals(1, registry.pendingFor("ds-claude").size)

        // Comment mentioning @ds-ag wakes ds-ag again; self-mention by ds-ag does not wake ds-ag
        backlog.addComment("dittospace", item.id, "remy", "Ping @ds-ag on this", actorRole = "owner")
        backlog.addComment("dittospace", item.id, "ds-ag", "Self note @ds-ag", actorRole = "robot")
        assertEquals(2, registry.pendingFor("ds-ag").size)
    }

    @Test
    fun mcpEndpointRefusesTokensItNeverIssuedAndSaysWhereToSignIn() = testApplication {
        val verifier = SessionVerifier { null }
        val plugin = AiServerPlugin(
            verifier = verifier,
            publicOrigin = "https://dittospace.example.com",
        )
        application {
            configureCoreServer(CoreServerConfig(version = "unknown-token-test"), listOf(plugin))
        }

        // A token that looks signed but was never issued returns 401 with WWW-Authenticate resource_metadata for /mcp/antigravity
        val unauth = client.post("/mcp/antigravity") {
            header(HttpHeaders.Authorization, "Bearer header.payload.signature")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)
        assertEquals(
            """Bearer resource_metadata="https://dittospace.example.com/.well-known/oauth-protected-resource/mcp/antigravity"""",
            unauth.headers[HttpHeaders.WWWAuthenticate],
        )
    }

    @Test
    fun accessControlGatesRobotWakesAndPreApprovesRobotMcpItems() = testApplication {
        val ac = AccessControl()
        val chat = ChatService(InMemoryChatStore(), accessControl = ac)
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("dittoSPACE", "DS")
        chat.createChannel("dittospace", project = "dittospace", owners = listOf("ds-ag"), actorRole = "owner")

        val plugin = AiServerPlugin(
            mcpAuth = McpAuthenticator { tok -> if (tok == "bot-tok") "ds-ag" else null },
            chat = chat,
            backlog = backlog,
            accessControl = ac,
        )
        plugin.coordinators.register(CoordinatorRecord(id = "ds-ag", project = "dittospace", runtime = "antigravity"))

        application {
            configureCoreServer(CoreServerConfig(version = "ac-ai-test"), listOf(plugin))
        }
        startApplication()

        // Member (lacks ROBOTS_TALK by default) mentioning @ds-ag in chat or backlog does NOT wake ds-ag
        chat.postMessage("dittospace", "bob", "hey @ds-ag wake up", actorRole = "contributor")
        backlog.createItem("dittospace", "User item", actorId = "bob", bodyMd = "ping @ds-ag", actorRole = "contributor")
        assertEquals(0, plugin.coordinators.pendingFor("ds-ag").size)

        // Owner (has ROBOTS_TALK) mentioning @ds-ag DOES wake ds-ag
        chat.postMessage("dittospace", "remy", "hey @ds-ag please check", actorRole = "owner")
        assertEquals(1, plugin.coordinators.pendingFor("ds-ag").size)

        // Robot calling MCP task_create creates a pre-approved item (approved == true via robot role)
        val createResp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer bot-tok")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"task_create","arguments":{"project":"dittospace","title":"Robot pre-approved task"}}}""")
        }
        assertEquals(HttpStatusCode.OK, createResp.status)
        val body = createResp.bodyAsText()
        assertTrue(body.contains("DS-2"))
        assertTrue(backlog.getItem("dittospace", "DS-2").approved)
    }

    @Test
    fun defaultRoleCannotReadCoordinatorsDeliveriesRuntimesOrLawbook() = testApplication {
        val guest = Member(id = "guest1", name = "Guest", role = "default")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "guest" -> MemberPrincipal(guest)
                "bob" -> MemberPrincipal(bob)
                else -> null
            }
        }
        val plugin = AiServerPlugin(verifier = verifier)
        application {
            configureCoreServer(CoreServerConfig(version = "ac-ai-read"), listOf(plugin))
        }

        for (path in listOf("/api/coordinators", "/api/deliveries", "/api/runtimes", "/api/lawbook")) {
            assertEquals(HttpStatusCode.Forbidden, client.get(path) { cookie("__session", "guest") }.status, "guest should be forbidden on $path")
            assertEquals(HttpStatusCode.OK, client.get(path) { cookie("__session", "bob") }.status, "member should be allowed on $path")
        }
    }

    @Test
    fun companionWakeMirrorsToDeliveriesAndHandlesGoCompanionAckAndCoordinators() = testApplication {
        val docs = linkedMapOf<String, JsonObject>(
            "devices/pc-test" to FirestoreClient.encodeFields(
                buildJsonObject {
                    put("device", "pc-test")
                    put("name", "test-pc")
                    put("revoked", false)
                    put("runtimes", kotlinx.serialization.json.buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("antigravity"))
                        add(kotlinx.serialization.json.JsonPrimitive("codex-local"))
                    })
                },
            ),
        )
        val mockFs = FirestoreClient(
            http = HttpClient(
                MockEngine { req ->
                    val path = req.url.encodedPath.substringAfter("/documents/", "")
                    when (req.method) {
                        HttpMethod.Get -> {
                            if (path in docs) {
                                val doc = buildJsonObject {
                                    put("name", "projects/p/databases/db/documents/$path")
                                    put("fields", docs[path]!!)
                                }
                                respond(doc.toString(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                            } else if ('/' !in path) {
                                val prefix = "$path/"
                                val matching = docs.entries.filter { it.key.startsWith(prefix) }.map { (k, v) ->
                                    buildJsonObject {
                                        put("name", "projects/p/databases/db/documents/$k")
                                        put("fields", v)
                                    }
                                }
                                val listObj = buildJsonObject {
                                    put("documents", kotlinx.serialization.json.JsonArray(matching))
                                }
                                respond(listObj.toString(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                            } else {
                                respond("""{"error":"not_found"}""", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                            }
                        }
                        HttpMethod.Patch -> {
                            val body = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                            val newFields = body["fields"]!!.jsonObject
                            val existing = docs[path]?.toMutableMap() ?: linkedMapOf()
                            for ((k, v) in newFields) existing[k] = v
                            docs[path] = JsonObject(existing)
                            val doc = buildJsonObject {
                                put("name", "projects/p/databases/db/documents/$path")
                                put("fields", docs[path]!!)
                            }
                            respond(doc.toString(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                        }
                        else -> respond("""{}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                    }
                },
            ),
            tokenProvider = object : TokenProvider {
                override suspend fun accessToken(): String = "fs-tok"
            },
            projectId = "p",
            databaseId = "db",
        )

        val parsed = CoordinatorRegistry.parseCoordinatorsYaml(
            """
            coordinators:
              - id: examplecode-antigravity
                project: examplecode
                runtime: antigravity
                route: antigravity-sidecar
                address: 00000000-0000-4000-8000-000000000001
                enabled: true
              - id: examplemesh-claude-1
                project: examplemesh
                runtime: claude-1
                route: claude-wake-task
                address: session_01
                enabled: true
            """.trimIndent(),
        )
        assertEquals(2, parsed.size)
        assertEquals("antigravity-sidecar", parsed[0].addressKind)
        assertEquals("00000000-0000-4000-8000-000000000001", parsed[0].addressId)

        val chat = ChatService(InMemoryChatStore())
        chat.createChannel("examplecode", project = "examplecode", actorRole = "owner")
        val owner = Member(id = "erin", name = "Erin", role = "owner")
        val verifier = SessionVerifier { if (it == "erin") MemberPrincipal(owner) else null }
        val plugin = AiServerPlugin(
            verifier = verifier,
            companionAuth = CompanionAuthenticator { if (it == "pc-id-tok") "pc-test" else null },
            chat = chat,
            firestore = mockFs,
        )
        application {
            configureCoreServer(CoreServerConfig(version = "comp-wake"), listOf(plugin))
        }
        startApplication()

        plugin.coordinators.register(parsed[0])
        plugin.coordinators.register(parsed[1])

        // Post an @mention to examplecode-antigravity -> must mirror to Firestore deliveries/{wakeId}
        chat.postMessage("examplecode", "erin", "@examplecode-antigravity wake up now", actorRole = "owner")
        val wake = plugin.coordinators.pendingFor("examplecode-antigravity").single()
        val mirrored = docs["deliveries/${wake.id}"]
        assertNotNull(mirrored, "Expected mirrored delivery in Firestore deliveries/${wake.id}")
        assertEquals("pc-test", mirrored["device"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)
        assertEquals("pending", mirrored["state"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)
        assertEquals("antigravity-sidecar", mirrored["route"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)
        assertEquals("00000000-0000-4000-8000-000000000001", mirrored["session"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)
        assertTrue(mirrored["digest"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content.contains("@erin (owner):"))
        assertNotNull(mirrored["created"]!!.jsonObject["timestampValue"], "created must be Firestore timestampValue")
        assertNotNull(mirrored["expires"]!!.jsonObject["timestampValue"], "expires must be Firestore timestampValue")

        // GET /companion/coordinators?claude=claude-1 returns both antigravity + claude-1 coordinators
        val coordsResp = client.get("/companion/coordinators?claude=claude-1") {
            header(HttpHeaders.Authorization, "Bearer pc-id-tok")
        }
        assertEquals(HttpStatusCode.OK, coordsResp.status)
        val coordsBody = coordsResp.bodyAsText()
        assertTrue(coordsBody.contains("examplecode-antigravity"), "Expected examplecode-antigravity in $coordsBody")
        assertTrue(coordsBody.contains("examplemesh-claude-1"), "Expected examplemesh-claude-1 in $coordsBody")

        // POST /companion/ack in Go companion format marks deliveries/{wakeId}.state = "sent"
        val ackResp = client.post("/companion/ack") {
            header(HttpHeaders.Authorization, "Bearer pc-id-tok")
            contentType(ContentType.Application.Json)
            setBody("""{"wake_id":"${wake.id}","result":"sent","presence":{"state":"online","version":"0.1.0"}}""")
        }
        assertEquals(HttpStatusCode.NoContent, ackResp.status)
        assertEquals("sent", docs["deliveries/${wake.id}"]!!["state"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)

        // Codex keeps wakes on a queue: once read, the companion is asked to take it off, and then it is done.
        plugin.coordinators.register(
            CoordinatorRecord(id = "examplecode-codex", project = "examplecode", runtime = "antigravity", addressKind = "codex-app-server", addressId = "thread-1"),
        )
        chat.postMessage("examplecode", "erin", "@examplecode-codex look", actorRole = "owner")
        val codex = plugin.coordinators.pendingFor("examplecode-codex").single()
        fun state() = docs["deliveries/${codex.id}"]!!["state"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content
        suspend fun companionSays(result: String) = client.post("/companion/ack") {
            header(HttpHeaders.Authorization, "Bearer pc-id-tok")
            contentType(ContentType.Application.Json)
            setBody("""{"wake_id":"${codex.id}","result":"$result"}""")
        }
        companionSays("sent")
        assertEquals("sent", state())
        assertEquals(1, plugin.coordinators.pendingFor("examplecode-codex").size)
        plugin.coordinators.confirmRead("examplecode-codex", "examplecode", setOf(codex.seq))
        assertEquals("read", state())
        companionSays("sent") // a late report does not undo it
        assertEquals("read", state())
        assertEquals(HttpStatusCode.NoContent, companionSays("withdrawn").status)
        assertEquals("done", state())
        assertEquals("acked", plugin.coordinators.findDelivery(codex.id)!!.state)

        // A cloud thread is woken through the same PC, once the app there says that it can.
        plugin.coordinators.register(
            CoordinatorRecord(id = "examplecode-cloud", project = "examplecode", runtime = "antigravity", addressKind = "antigravity-cloud", addressId = "conv-1"),
        )
        chat.postMessage("examplecode", "erin", "@examplecode-cloud look", actorRole = "owner")
        val tooOld = plugin.coordinators.pendingFor("examplecode-cloud").single()
        assertEquals("failed", tooOld.state)
        assertTrue("update it" in tooOld.lastError, tooOld.lastError)
        assertNull(docs["deliveries/${tooOld.id}"])
        client.post("/companion/presence") {
            header(HttpHeaders.Authorization, "Bearer pc-id-tok")
            contentType(ContentType.Application.Json)
            setBody("""{"state":"online","version":"1","routes":["antigravity-sidecar","antigravity-cloud","made-up"]}""")
        }
        assertEquals(listOf("antigravity-sidecar", "antigravity-cloud"), plugin.coordinators.listCompanionDevices().single { it.id == "pc-test" }.routes)
        chat.postMessage("examplecode", "erin", "@examplecode-cloud look again", actorRole = "owner")
        val cloud = plugin.coordinators.pendingFor("examplecode-cloud").last()
        assertEquals("antigravity-cloud", docs["deliveries/${cloud.id}"]!!["route"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)
        // Its program on the PC closes as soon as the robot has read the wake.
        plugin.coordinators.confirmRead("examplecode-cloud", "examplecode")
        assertEquals("read", docs["deliveries/${cloud.id}"]!!["state"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)
    }
}
