package space.ditto.server.core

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
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitHubEventsAppStore
import space.ditto.server.core.git.GitHubSyncRoutes
import space.ditto.server.core.git.ResyncReport
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GitHubBacklogSyncTest {

    @Test
    fun parseAndRenderItemMarkdownHandlesYamlQuotingCanonicalIdAndMetadata() {
        // 1. Single-quoted title with colons & doubled single quotes + stale frontmatter ID + legacy metadata aliases
        val rawSingleQuoted = """
            ---
            id: DS-7
            project: dittospace
            title: 'Roadmap 4/4: GitHub events & items'' free-text parser'
            kind: feature
            state: in_progress
            priority: p1
            roadmap: github-sync
            reporter: remy
            created: '2026-01-10T09:00:00Z'
            updated: '2026-01-11T12:30:00Z'
            assignees: [remy, 'erin']
            tags:
              - 'ci:build'
              - github
            ---

            Body markdown with # heading.
        """.trimIndent()

        val parsed1 = GitHubBacklogStore.parseItemMarkdown("dittospace", "DS-12", "sha-12", rawSingleQuoted)
        assertEquals("DS-12", parsed1.id, "Canonical file ID must override stale frontmatter id")
        assertEquals("dittospace", parsed1.project)
        assertEquals("Roadmap 4/4: GitHub events & items' free-text parser", parsed1.title)
        assertEquals("P1", parsed1.priority, "p1 must normalize to uppercase P1")
        assertEquals("github-sync", parsed1.roadmap)
        assertEquals("remy", parsed1.createdBy)
        assertEquals("2026-01-10T09:00:00Z", parsed1.createdAt)
        assertEquals("2026-01-11T12:30:00Z", parsed1.updatedAt)
        assertEquals(listOf("remy", "erin"), parsed1.assignees)
        assertEquals(listOf("ci:build", "github"), parsed1.tags)
        assertEquals("Body markdown with # heading.", parsed1.bodyMd.trim())

        // 2. Double-quoted title with escaped quotes & backslashes
        val rawDoubleQuoted = """
            ---
            id: DS-99
            project: dittospace
            title: "Fix \"quoted\" path \\\\win\\share #12"
            priority: p0
            created_by: erin
            created_at: "2026-02-01T00:00:00Z"
            updated_at: "2026-02-02T00:00:00Z"
            ---

            Details.
        """.trimIndent()

        val parsed2 = GitHubBacklogStore.parseItemMarkdown("dittospace", "DS-99", "sha-99", rawDoubleQuoted)
        assertEquals("Fix \"quoted\" path \\\\win\\share #12", parsed2.title)
        assertEquals("P0", parsed2.priority)
        assertEquals("erin", parsed2.createdBy)
        assertEquals("2026-02-01T00:00:00Z", parsed2.createdAt)
        assertEquals("2026-02-02T00:00:00Z", parsed2.updatedAt)

        // 3. Round-trip renderItemMarkdown -> parseItemMarkdown with special chars & full metadata
        val original = ItemRecord(
            id = "DS-42",
            project = "dittospace",
            title = "GitHub events: handle 'quoted' & \"double\" #tags",
            kind = "bug",
            state = "ready",
            priority = "p3",
            assignees = listOf("remy"),
            tags = listOf("sync", "yaml:fix"),
            roadmap = "q1-stability",
            bodyMd = "Full body\nline 2",
            createdBy = "erin",
            createdAt = "2026-03-01T10:00:00Z",
            updatedAt = "2026-03-02T11:00:00Z",
        )
        val rendered = GitHubBacklogStore.renderItemMarkdown(original)
        assertTrue(rendered.contains("title: 'GitHub events: handle ''quoted'' & \"double\" #tags'"))
        assertTrue(rendered.contains("priority: P3"))
        assertTrue(rendered.contains("roadmap: q1-stability"))
        assertTrue(rendered.contains("created_by: erin"))
        assertTrue(rendered.contains("created_at: '2026-03-01T10:00:00Z'"))
        assertTrue(rendered.contains("updated_at: '2026-03-02T11:00:00Z'"))

        val roundTripped = GitHubBacklogStore.parseItemMarkdown("dittospace", "DS-42", "sha-42", rendered)
        assertEquals(original.id, roundTripped.id)
        assertEquals(original.title, roundTripped.title)
        assertEquals("P3", roundTripped.priority)
        assertEquals(original.roadmap, roundTripped.roadmap)
        assertEquals(original.createdBy, roundTripped.createdBy)
        assertEquals(original.createdAt, roundTripped.createdAt)
        assertEquals(original.updatedAt, roundTripped.updatedAt)
        assertEquals(original.assignees, roundTripped.assignees)
        assertEquals(original.tags, roundTripped.tags)
        assertEquals(original.bodyMd, roundTripped.bodyMd)
    }

    @Test
    fun parseProjectsYamlPreservesPrivateFlag() {
        val yaml = """
            projects:
              - id: dittospace
                key: DS
                name: dittoSPACE
                repos: [example-org/dittoSPACE]
              - id: secret-lab
                key: LAB
                name: Secret Lab
                private: true
        """.trimIndent()
        val parsed = GitHubBacklogStore.parseProjectsYaml(yaml)
        assertEquals(2, parsed.size)
        assertFalse(parsed[0].isPrivate)
        assertTrue(parsed[1].isPrivate)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun resyncAllReconcilesDriftedFirestoreBoardsAndItems() = runTest {
        val projectsYaml = """
            projects:
              - id: dittospace
                key: DS
                name: dittoSPACE
                repos:
                  - example-org/dittoSPACE
              - id: blaze
                key: BLA
                name: Blaze
        """.trimIndent()

        val ghFiles = mutableMapOf(
            "config/projects.yaml" to ("sha-p" to projectsYaml),
            "items/dittospace/DS-31.md" to ("sha-31" to """
                ---
                id: DS-31
                project: dittospace
                title: 'Completed item: already done'
                kind: task
                state: done
                priority: p1
                roadmap: parity
                ---

                Done in GitHub.
            """.trimIndent()),
            "items/dittospace/DS-32.md" to ("sha-32" to """
                ---
                id: DS-32
                project: dittospace
                title: Dropped item
                kind: task
                state: wontfix
                priority: p3
                ---

                Wontfix.
            """.trimIndent()),
            "items/dittospace/DS-33.md" to ("sha-33" to """
                ---
                id: DS-9
                project: dittospace
                title: 'Active item: items'' sync'
                kind: feature
                state: in_progress
                priority: p0
                ---

                Active work.
            """.trimIndent()),
            "items/dittospace/DS-34.md" to ("sha-34" to """
                ---
                id: DS-34
                project: dittospace
                title: Fresh ready task
                kind: task
                state: ready
                priority: p2
                ---

                Ready to go.
            """.trimIndent()),
            "items/blaze/BLA-1.md" to ("sha-b1" to """
                ---
                id: BLA-1
                project: blaze
                title: Blaze item
                kind: task
                state: backlog
                priority: p2
                ---

                Blaze body.
            """.trimIndent()),
        )

        val ghMock = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/git/trees/main") -> {
                    val tree = buildJsonObject {
                        put("tree", buildJsonArray {
                            for ((p, pair) in ghFiles) {
                                add(buildJsonObject {
                                    put("path", p)
                                    put("type", "blob")
                                    put("sha", pair.first)
                                })
                            }
                        })
                    }
                    respond(
                        content = CoreJson.encodeToString(tree),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
                path.contains("/contents/") -> {
                    val rel = path.substringAfter("/contents/")
                    val entry = ghFiles[rel]
                    if (entry == null) {
                        respond("{}", HttpStatusCode.NotFound)
                    } else {
                        val body = buildJsonObject {
                            put("path", rel)
                            put("sha", entry.first)
                            put("encoding", "base64")
                            put("content", Base64.encode(entry.second.encodeToByteArray()))
                        }
                        respond(
                            content = CoreJson.encodeToString(body),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }
                else -> respond("{}", HttpStatusCode.NotFound)
            }
        })

        // Seed Firestore with drifted board where DS-31 and DS-32 are still wrongly listed as open
        // Shared types: the store saves several documents at once.
        val fsDocs = SharedMap<String, JsonObject>()
        fsDocs["boards/dittospace"] = buildJsonObject {
            put("rows", buildJsonArray {
                add(buildJsonObject { put("id", "DS-31"); put("title", "Old DS-31"); put("state", "in_progress") })
                add(buildJsonObject { put("id", "DS-32"); put("title", "Old DS-32"); put("state", "ready") })
                add(buildJsonObject { put("id", "DS-33"); put("title", "Old DS-33"); put("state", "backlog") })
            })
            put("counts", buildJsonObject { put("in_progress", 1); put("ready", 1); put("backlog", 1) })
        }
        val deletedFsDocs = SharedList<String>()

        val fsMock = HttpClient(MockEngine { req ->
            val relPath = req.url.encodedPath.substringAfter("/documents/")
            when (req.method) {
                HttpMethod.Get -> {
                    val doc = fsDocs[relPath]
                    if (doc == null) {
                        respond("{}", HttpStatusCode.NotFound)
                    } else {
                        val wire = buildJsonObject {
                            put("name", "projects/test/databases/(default)/documents/$relPath")
                            put("fields", FirestoreClient.encodeFields(doc))
                        }
                        respond(
                            content = CoreJson.encodeToString(wire),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }
                HttpMethod.Patch -> {
                    val rawBody = (req.body as io.ktor.http.content.TextContent).text
                    val fields = CoreJson.parseToJsonElement(rawBody).jsonObject["fields"]!!.jsonObject
                    val decoded = FirestoreClient.decodeFields(fields)
                    fsDocs[relPath] = decoded
                    val wire = buildJsonObject {
                        put("name", "projects/test/databases/(default)/documents/$relPath")
                        put("fields", fields)
                    }
                    respond(
                        content = CoreJson.encodeToString(wire),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
                HttpMethod.Delete -> {
                    fsDocs.remove(relPath)
                    deletedFsDocs += relPath
                    respond("{}", HttpStatusCode.OK)
                }
                HttpMethod.Post -> respond("[]", HttpStatusCode.OK)
                else -> respond("{}", HttpStatusCode.MethodNotAllowed)
            }
        })

        val gh = GitHubClient(http = ghMock, owner = "example-org", repo = "dittoSPACE-data", tokenProvider = { "tok" })
        val fs = FirestoreClient(
            http = fsMock,
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "fs-tok" },
            projectId = "test",
        )
        val store = GitHubBacklogStore(gh, firestore = fs)

        // Full resync across all projects
        val report = store.resyncAll()
        assertEquals(2, report.projectsSynced)
        assertEquals(5, report.itemsSynced)
        assertTrue(report.errors.isEmpty(), "Expected no errors, got ${report.errors}")

        // boards/dittospace must now contain ONLY open items DS-33 and DS-34 (DS-31 done & DS-32 wontfix removed!)
        val dsBoard = fsDocs["boards/dittospace"]
        assertNotNull(dsBoard)
        val dsRows = dsBoard["rows"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("DS-33", "DS-34"), dsRows.map { it["id"]!!.jsonPrimitive.content })
        assertEquals("Active item: items' sync", dsRows[0]["title"]!!.jsonPrimitive.content)
        assertEquals("P0", dsRows[0]["priority"]!!.jsonPrimitive.content)

        val dsCounts = dsBoard["counts"]!!.jsonObject
        assertEquals(1, dsCounts["in_progress"]!!.jsonPrimitive.int)
        assertEquals(1, dsCounts["ready"]!!.jsonPrimitive.int)
        assertFalse("done" in dsCounts)
        assertFalse("wontfix" in dsCounts)

        // items/dittospace~DS-31 doc is updated with state=done and unquoted title
        val ds31Doc = fsDocs["items/dittospace~DS-31"]
        assertNotNull(ds31Doc)
        val ds31Front = ds31Doc["front"]!!.jsonObject
        assertEquals("done", ds31Front["state"]!!.jsonPrimitive.content)
        assertEquals("Completed item: already done", ds31Front["title"]!!.jsonPrimitive.content)
        assertEquals("P1", ds31Front["priority"]!!.jsonPrimitive.content)

        // Filtered resync only syncs blaze
        val blazeReport = store.resyncAll(projectFilter = "blaze")
        assertEquals(1, blazeReport.projectsSynced)
        assertEquals(1, blazeReport.itemsSynced)

        // Incremental resyncPaths: DS-34 transitions to done and DS-33 is removed in GitHub
        ghFiles["items/dittospace/DS-34.md"] = "sha-34-v2" to """
            ---
            id: DS-34
            project: dittospace
            title: Fresh ready task
            kind: task
            state: done
            priority: p2
            ---

            Now done.
        """.trimIndent()
        ghFiles.remove("items/dittospace/DS-33.md")

        val incReport = store.resyncPaths(listOf("items/dittospace/DS-34.md", "items/dittospace/DS-33.md"))
        assertEquals(1, incReport.projectsSynced)
        assertEquals(2, incReport.itemsSynced)
        assertTrue(incReport.errors.isEmpty())

        val dsBoardAfter = fsDocs["boards/dittospace"]!!
        assertEquals(0, dsBoardAfter["rows"]!!.jsonArray.size, "Both DS-33 (removed) and DS-34 (done) must be gone from open rows")
        assertTrue("items/dittospace~DS-33" in deletedFsDocs)
        assertEquals("done", fsDocs["items/dittospace~DS-34"]!!["front"]!!.jsonObject["state"]!!.jsonPrimitive.content)

        // DS-35 was created just before a restart and its commit failed: only Firestore has it, and its number stays taken.
        fsDocs["items/dittospace~DS-35"] = buildJsonObject { put("id", "DS-35") }
        assertEquals(36, store.nextSeqForPrefix("dittospace", "DS"))
    }

    @Test
    fun githubStatusResyncAndAllThreeWebhookPathsWithDualSecretsWork() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val backlog = BacklogService(InMemoryBacklogStore())
        backlog.createProject("dittoSPACE", "DS", repos = listOf("example-org/dittoSPACE"))
        backlog.createItem("dittospace", "Webhook parity", "remy", actorRole = "owner") // DS-1

        var lastResyncFilter: String? = "UNSET"
        val dataPushPaths = mutableListOf<List<String>>()
        var fakeNow = 1_766_190_000_000L

        val ghSync = GitHubSyncRoutes(
            verifier = verifier,
            webhookSecret = "events-sec",
            dataWebhookSecret = "data-sec",
            backlog = backlog,
            dataRepo = "example-org/dittoSPACE-data",
            dataBranch = "main",
            dataAppConfigured = true,
            eventsAppConfigured = true,
            publicOrigin = "https://dittospace.example.com/",
            onResync = { filter ->
                lastResyncFilter = filter
                ResyncReport(projectsSynced = 2, itemsSynced = 14, reposChecked = 1, commitsLinked = 3)
            },
            onDataPush = { paths ->
                dataPushPaths += paths
                ResyncReport(projectsSynced = 1, itemsSynced = paths.size)
            },
            nowMillis = { fakeNow },
        )
        application { routing { ghSync.install(this) } }

        // 1. GET /api/github/status returns full SettingsScreen.kt schema
        val status1 = client.get("/api/github/status") { cookie("__session", "remy") }
        assertEquals(HttpStatusCode.OK, status1.status)
        val s1 = CoreJson.parseToJsonElement(status1.bodyAsText()).jsonObject
        assertEquals("example-org/dittoSPACE-data", s1["data_repo"]!!.jsonPrimitive.content)
        assertEquals("main", s1["data_branch"]!!.jsonPrimitive.content)
        assertEquals(true, s1["data_app_configured"]!!.jsonPrimitive.boolean)
        assertEquals(true, s1["data_webhook_configured"]!!.jsonPrimitive.boolean)
        assertEquals(true, s1["events_app_configured"]!!.jsonPrimitive.boolean)
        assertEquals(true, s1["events_webhook_configured"]!!.jsonPrimitive.boolean)
        assertEquals("https://dittospace.example.com/github/webhook", s1["webhook_url"]!!.jsonPrimitive.content)
        assertEquals(true, s1["configured"]!!.jsonPrimitive.boolean)
        assertEquals(0, s1["resync_count"]!!.jsonPrimitive.int)
        val reposArr = s1["repos"]!!.jsonArray
        assertEquals(1, reposArr.size)
        assertEquals("dittospace", reposArr[0].jsonObject["project"]!!.jsonPrimitive.content)
        assertEquals("dittoSPACE", reposArr[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(listOf("example-org/dittoSPACE"), reposArr[0].jsonObject["repos"]!!.jsonArray.map { it.jsonPrimitive.content })

        // 2. All three webhook routes accept valid HMAC (events secret OR data secret) and reject invalid HMAC
        for (path in listOf("/github/webhook", "/github/events", "/webhooks/github")) {
            val bad = client.post(path) {
                header("X-GitHub-Event", "ping")
                header("X-Hub-Signature-256", "sha256=0000")
                setBody("""{"zen":"ok"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, bad.status, "Expected 401 on $path for bad signature")
        }

        // Data repo push signed with dataWebhookSecret hits /github/webhook -> triggers onDataPush (NOT item auto-link)
        val dataPushPayload = """
            {
              "ref": "refs/heads/main",
              "repository": {"full_name": "example-org/dittoSPACE-data"},
              "commits": [
                {
                  "id": "11111112222222",
                  "message": "backlog(dittospace): update DS-1",
                  "url": "https://github.com/example-org/dittoSPACE-data/commit/11111112222222",
                  "added": ["items/dittospace/DS-2.md"],
                  "modified": ["items/dittospace/DS-1.md"],
                  "removed": []
                }
              ]
            }
        """.trimIndent()
        val dataSig = "sha256=" + GitHubSyncRoutes.hmacSha256Hex("data-sec".encodeToByteArray(), dataPushPayload.encodeToByteArray())
        val dataResp = client.post("/github/webhook") {
            header("X-GitHub-Event", "push")
            header("X-GitHub-Delivery", "deliv-data-1")
            header("X-Hub-Signature-256", dataSig)
            setBody(dataPushPayload)
        }
        assertEquals(HttpStatusCode.OK, dataResp.status)
        assertEquals(1, dataPushPaths.size)
        assertEquals(listOf("items/dittospace/DS-2.md", "items/dittospace/DS-1.md"), dataPushPaths[0])
        assertEquals(0, backlog.getItem("dittospace", "DS-1").links.size, "Data repo commits must not auto-link onto items")

        // Project repo push signed with eventsWebhookSecret hits /github/events -> auto-links DS-1
        fakeNow += 5_000L
        val codePushPayload = """
            {
              "ref": "refs/heads/main",
              "repository": {"full_name": "example-org/dittoSPACE"},
              "commits": [
                {
                  "id": "abcdef12345678",
                  "message": "Fix DS-1 webhook routing",
                  "url": "https://github.com/example-org/dittoSPACE/commit/abcdef12345678"
                }
              ]
            }
        """.trimIndent()
        val eventsSig = "sha256=" + GitHubSyncRoutes.hmacSha256Hex("events-sec".encodeToByteArray(), codePushPayload.encodeToByteArray())
        val codeResp = client.post("/github/events") {
            header("X-GitHub-Event", "push")
            header("X-GitHub-Delivery", "deliv-code-1")
            header("X-Hub-Signature-256", eventsSig)
            setBody(codePushPayload)
        }
        assertEquals(HttpStatusCode.OK, codeResp.status)
        assertEquals(1, backlog.getItem("dittospace", "DS-1").links.size)

        // 3. POST /api/github/resync returns full SettingsScreen.kt response and passes optional project filter
        fakeNow += 10_000L
        val resyncResp = client.post("/api/github/resync") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"dittospace"}""")
        }
        assertEquals(HttpStatusCode.OK, resyncResp.status)
        assertEquals("dittospace", lastResyncFilter)
        val rJson = CoreJson.parseToJsonElement(resyncResp.bodyAsText()).jsonObject
        assertEquals(true, rJson["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, rJson["resync_count"]!!.jsonPrimitive.int)
        assertEquals(2, rJson["projects_synced"]!!.jsonPrimitive.int)
        assertEquals(14, rJson["items_synced"]!!.jsonPrimitive.int)
        assertEquals(true, rJson["events_app_configured"]!!.jsonPrimitive.boolean)
        assertEquals(1, rJson["repos_checked"]!!.jsonPrimitive.int)
        assertEquals(3, rJson["commits_linked"]!!.jsonPrimitive.int)
        assertEquals(0, rJson["prs_linked"]!!.jsonPrimitive.int)
        assertEquals(0, rJson["issues_linked"]!!.jsonPrimitive.int)
        assertEquals(0, rJson["errors"]!!.jsonArray.size)

        // 4. Status reflects last_data_push_at, last_event_at, last_event_summary, last_resync_at, resync_count
        val status2 = client.get("/api/github/status") { cookie("__session", "remy") }
        val s2 = CoreJson.parseToJsonElement(status2.bodyAsText()).jsonObject
        assertTrue(s2["last_data_push_at"]!!.jsonPrimitive.content.endsWith("Z"))
        assertTrue(s2["last_event_at"]!!.jsonPrimitive.content.endsWith("Z"))
        assertTrue(s2["last_resync_at"]!!.jsonPrimitive.content.endsWith("Z"))
        assertTrue(s2["last_event_summary"]!!.jsonPrimitive.content.contains("example-org/dittoSPACE"))
        assertEquals("deliv-code-1", s2["last_delivery_id"]!!.jsonPrimitive.content)
        assertEquals(1, s2["resync_count"]!!.jsonPrimitive.int)
    }

    @Test
    fun workflowRunFiltersTrackedBranchesAndFormatsClickableAlert() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val backlog = BacklogService(InMemoryBacklogStore())
        val chat = ChatService(InMemoryChatStore())
        backlog.createProject("dittoSPACE", "DS", repos = listOf("example-org/dittoSPACE"))
        chat.createChannel("dittospace", project = "dittospace", actorRole = "owner")

        val ghSync = GitHubSyncRoutes(verifier, webhookSecret = "sec", backlog = backlog, chat = chat)
        application { routing { ghSync.install(this) } }

        suspend fun sendWorkflowRun(payload: String) {
            val sig = "sha256=" + GitHubSyncRoutes.hmacSha256Hex("sec".encodeToByteArray(), payload.encodeToByteArray())
            val resp = client.post("/github/webhook") {
                header("X-GitHub-Event", "workflow_run")
                header("X-Hub-Signature-256", sig)
                setBody(payload)
            }
            assertEquals(HttpStatusCode.OK, resp.status)
        }

        // Ignored cases: feature branch, dev branch when default is main, cancelled, success, in_progress, pull_request, workflow_dispatch
        sendWorkflowRun("""{"action":"completed","repository":{"full_name":"example-org/dittoSPACE","default_branch":"main"},"workflow_run":{"name":"CI","event":"push","conclusion":"failure","head_branch":"feat/random-branch","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/10"}}""")
        sendWorkflowRun("""{"action":"completed","repository":{"full_name":"example-org/dittoSPACE","default_branch":"main"},"workflow_run":{"name":"CI","event":"push","conclusion":"failure","head_branch":"dev","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/16"}}""")
        sendWorkflowRun("""{"action":"completed","repository":{"full_name":"example-org/dittoSPACE","default_branch":"main"},"workflow_run":{"name":"CI","event":"push","conclusion":"failure","head_branch":"master","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/17"}}""")
        sendWorkflowRun("""{"action":"completed","repository":{"full_name":"example-org/dittoSPACE","default_branch":"main"},"workflow_run":{"name":"CI","event":"push","conclusion":"cancelled","head_branch":"main","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/11"}}""")
        sendWorkflowRun("""{"action":"completed","repository":{"full_name":"example-org/dittoSPACE","default_branch":"main"},"workflow_run":{"name":"CI","event":"push","conclusion":"success","head_branch":"main","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/12"}}""")
        sendWorkflowRun("""{"action":"in_progress","repository":{"full_name":"example-org/dittoSPACE","default_branch":"main"},"workflow_run":{"name":"CI","event":"push","conclusion":"failure","head_branch":"main","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/13"}}""")
        sendWorkflowRun("""{"action":"completed","repository":{"full_name":"example-org/dittoSPACE","default_branch":"main"},"workflow_run":{"name":"CI","event":"pull_request","conclusion":"failure","head_branch":"main","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/14"}}""")
        sendWorkflowRun("""{"action":"completed","repository":{"full_name":"example-org/dittoSPACE","default_branch":"main"},"workflow_run":{"name":"CI","event":"workflow_dispatch","conclusion":"failure","head_branch":"main","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/15"}}""")
        assertEquals(0, chat.readMessages("dittospace", "remy", actorRole = "owner").messages.size)

        // Alert 1: main branch push failure
        sendWorkflowRun("""{"action":"completed","repository":{"full_name":"example-org/dittoSPACE","default_branch":"main"},"workflow_run":{"name":"Kotlin CI","event":"push","conclusion":"failure","head_branch":"main","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/20","head_commit":{"message":"Break main build\n\nextra line"}}}""")

        // Alert 2: custom default_branch ("trunk") push failure
        sendWorkflowRun("""{"action":"completed","repository":{"full_name":"example-org/dittoSPACE","default_branch":"trunk"},"workflow_run":{"name":"Release","event":"push","conclusion":"failure","head_branch":"trunk","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/21","head_commit":{"message":"Fix trunk deploy"}}}""")

        val msgs = chat.readMessages("dittospace", "remy", actorRole = "owner").messages
        assertEquals(2, msgs.size)
        assertTrue(msgs[0].text.contains("example-org/dittoSPACE"))
        assertTrue(msgs[0].text.contains("main"))
        assertTrue(msgs[0].text.contains("Kotlin CI"))
        assertTrue(msgs[0].text.contains("Break main build"))
        assertTrue(msgs[0].text.contains("[View workflow run](https://github.com/example-org/dittoSPACE/actions/runs/20)"))

        assertTrue(msgs[1].text.contains("trunk"))
        assertTrue(msgs[1].text.contains("Release"))
        assertTrue(msgs[1].text.contains("Fix trunk deploy"))
        assertTrue(msgs[1].text.contains("[View workflow run](https://github.com/example-org/dittoSPACE/actions/runs/21)"))
    }

    @Test
    fun branchCreateAndPushAutoLinkBranchesOntoMatchingItems() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val backlog = BacklogService(InMemoryBacklogStore())
        backlog.createProject("exampleCODE", "CODE", repos = listOf("example-org/exampleCODE"))
        val item = backlog.createItem("examplecode", "Fix native start", "remy", actorRole = "owner")

        val ghSync = GitHubSyncRoutes(verifier, webhookSecret = "sec", backlog = backlog)
        application { routing { ghSync.install(this) } }

        val createPayload = """{"ref_type":"branch","ref":"feat/${item.id.lowercase()}-fast-boot","repository":{"full_name":"example-org/exampleCODE","html_url":"https://github.com/example-org/exampleCODE"}}"""
        val createSig = "sha256=" + GitHubSyncRoutes.hmacSha256Hex("sec".encodeToByteArray(), createPayload.encodeToByteArray())
        val resp = client.post("/github/webhook") {
            header("X-GitHub-Event", "create")
            header("X-Hub-Signature-256", createSig)
            setBody(createPayload)
        }
        assertEquals(HttpStatusCode.OK, resp.status)

        val updated = backlog.getItem("examplecode", item.id)
        val branchLink = updated.links.firstOrNull { it.type == "branch" }
        assertNotNull(branchLink, "Expected branch link to be auto-added on branch create")
        assertEquals("feat/${item.id.lowercase()}-fast-boot", branchLink.id)
        assertEquals("https://github.com/example-org/exampleCODE/tree/feat/${item.id.lowercase()}-fast-boot", branchLink.url)
    }

    @Test
    fun githubAppManifestFlowExchangesCodeSavesSecretAndActivatesWebhook() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")
        val verifier = SessionVerifier {
            when (it) {
                "remy" -> MemberPrincipal(remy)
                "bob" -> MemberPrincipal(bob)
                else -> null
            }
        }
        var savedSecretPayload = ""
        val mockHttp = HttpClient(
            MockEngine { req ->
                val url = req.url.toString()
                when {
                    url.contains("/app-manifests/gh-code-123/conversions") -> respond(
                        """{"id":998877,"slug":"dittospace-events","pem":"-----BEGIN RSA PRIVATE KEY-----\nTEST\n-----END RSA PRIVATE KEY-----\n","webhook_secret":"dyn-hook-secret"}""",
                        HttpStatusCode.Created,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                    url.contains(":addVersion") -> {
                        savedSecretPayload = req.body.toByteArray().decodeToString()
                        respond("""{"name":"projects/p/secrets/ev/versions/1"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                    }
                    url.contains(":access") -> respond("""{"error":"not_found"}""", HttpStatusCode.NotFound)
                    else -> respond("""{}""", HttpStatusCode.NotFound)
                }
            },
        )
        val eventsStore = GitHubEventsAppStore(
            http = mockHttp,
            secretResource = "projects/p/secrets/ev",
            tokenProvider = object : TokenProvider { override suspend fun accessToken(): String = "tok" },
        )
        val ghSync = GitHubSyncRoutes(
            verifier = verifier,
            publicOrigin = "https://dittospace.example.com",
            http = mockHttp,
            eventsAppStore = eventsStore,
        )
        application { routing { ghSync.install(this) } }

        // Non-owner rejected
        assertEquals(HttpStatusCode.Forbidden, client.get("/github/app-manifest/start") { cookie("__session", "bob") }.status)

        // Owner gets manifest form with CSRF state
        val startResp = client.get("/github/app-manifest/start") { cookie("__session", "remy") }
        assertEquals(HttpStatusCode.OK, startResp.status)
        val html = startResp.bodyAsText()
        assertTrue(html.contains("/github/app-manifest/callback&quot;"), "redirect_url must have no query string")
        val state = Regex("""action="https://github\.com/settings/apps/new\?state=([A-Za-z0-9_-]+)"""").find(html)?.groupValues?.get(1)
        assertNotNull(state, "Expected CSRF state in the form action")

        // Callback exchanges code, persists to Secret Manager, and redirects to GitHub installation page
        val noRedirectClient = createClient { followRedirects = false }
        val cbResp = noRedirectClient.get("/github/app-manifest/callback?code=gh-code-123&state=$state") {
            cookie("__session", "remy")
        }
        assertEquals(HttpStatusCode.Found, cbResp.status)
        assertEquals("https://github.com/apps/dittospace-events/installations/new", cbResp.headers[HttpHeaders.Location])
        assertTrue(savedSecretPayload.contains("data"), "Expected Secret Manager addVersion payload")

        // Hot-reloaded status reports events_app_configured=true & webhook accepts dyn-hook-secret immediately
        val stResp = client.get("/api/github/status") { cookie("__session", "remy") }
        val stJson = CoreJson.parseToJsonElement(stResp.bodyAsText()).jsonObject
        assertEquals(true, stJson["events_app_configured"]!!.jsonPrimitive.boolean)
        assertEquals(true, stJson["events_webhook_configured"]!!.jsonPrimitive.boolean)

        val pingPayload = """{"zen":"ok","repository":{"full_name":"example-org/dittoSPACE"}}"""
        val pingSig = "sha256=" + GitHubSyncRoutes.hmacSha256Hex("dyn-hook-secret".encodeToByteArray(), pingPayload.encodeToByteArray())
        val whResp = client.post("/github/webhook") {
            header("X-GitHub-Event", "ping")
            header("X-Hub-Signature-256", pingSig)
            setBody(pingPayload)
        }
        assertEquals(HttpStatusCode.OK, whResp.status)
    }
}
