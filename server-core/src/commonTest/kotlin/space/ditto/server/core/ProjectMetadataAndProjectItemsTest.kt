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
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.core.ProjectDto
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProjectMetadataAndProjectItemsTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun testVerifier(memberId: String = "erin", role: String = "owner"): SessionVerifier =
        SessionVerifier { token ->
            if (token == "ok") MemberPrincipal(Member(id = memberId, name = memberId, role = role)) else null
        }

    @Test
    fun projectDescriptionAndTagsYamlRoundTripAndNormalization() {
        val originalYaml = """
            # Workspace projects
            projects:
              - key: DS
                id: dittospace
                name: dittoSPACE
                description: 'Main workspace: human-first backlog & chat'
                tags: [Core, ' web ', '', core, 'API,v2']
                repos: [example-org/dittoSPACE]
              - key: MOB
                id: mobile
                name: Mobile App
                description: |
                  Native mobile client
                  for daily reviews
                tags:
                  - iOS
                  - Android
                  - ios
        """.trimIndent()

        val parsed = GitHubBacklogStore.parseProjectsYaml(originalYaml)
        assertEquals(2, parsed.size)
        assertEquals("Main workspace: human-first backlog & chat", parsed[0].dto.description)
        assertEquals(listOf("Core", "web", "API,v2"), parsed[0].dto.tags)
        assertEquals("Native mobile client\nfor daily reviews", parsed[1].dto.description)
        assertEquals(listOf("iOS", "Android"), parsed[1].dto.tags)

        // Updating description & tags preserves comments and other projects
        val updatedDs = parsed[0].dto.copy(
            description = "Updated summary: clean & fast",
            tags = listOf(" Platform ", "platform", "Core", " "),
        )
        val afterUpdate = GitHubBacklogStore.upsertProjectInYaml(originalYaml, updatedDs)
        assertTrue(afterUpdate.contains("# Workspace projects"))
        val reparsed1 = GitHubBacklogStore.parseProjectsYaml(afterUpdate)
        assertEquals("Updated summary: clean & fast", reparsed1[0].dto.description)
        assertEquals(listOf("Platform", "Core"), reparsed1[0].dto.tags)
        assertEquals("Native mobile client\nfor daily reviews", reparsed1[1].dto.description)
        assertEquals(listOf("iOS", "Android"), reparsed1[1].dto.tags)

        // Clearing description and tags omits both keys from YAML cleanly
        val clearedMobile = reparsed1[1].dto.copy(description = "   ", tags = emptyList())
        val afterClear = GitHubBacklogStore.upsertProjectInYaml(afterUpdate, clearedMobile)
        val mobileBlock = afterClear.substringAfter("id: mobile")
        assertFalse(mobileBlock.contains("description:"), "Blank description should be omitted:\n$afterClear")
        assertFalse(mobileBlock.contains("tags:"), "Empty tags should be omitted:\n$afterClear")
        val reparsed2 = GitHubBacklogStore.parseProjectsYaml(afterClear)
        assertEquals("", reparsed2[1].dto.description)
        assertEquals(emptyList(), reparsed2[1].dto.tags)

        // Appending a brand-new project with description and tags round-trips cleanly
        val added = ProjectDto(
            id = "docs-hub",
            key = "DHUB",
            name = "Docs Hub",
            description = "Public guides & reference",
            tags = listOf("Docs", "public", "docs"),
        )
        val afterAdd = GitHubBacklogStore.upsertProjectInYaml(afterClear, added)
        val reparsed3 = GitHubBacklogStore.parseProjectsYaml(afterAdd)
        assertEquals(3, reparsed3.size)
        assertEquals("Public guides & reference", reparsed3[2].dto.description)
        assertEquals(listOf("Docs", "public"), reparsed3[2].dto.tags)

        // Appending a project without description/tags omits both keys
        val bare = ProjectDto(id = "bare", key = "BARE", name = "Bare Project")
        val afterBare = GitHubBacklogStore.upsertProjectInYaml(afterAdd, bare)
        val bareBlock = afterBare.substringAfter("id: bare")
        assertFalse(bareBlock.contains("description:"))
        assertFalse(bareBlock.contains("tags:"))
    }

    @Test
    fun projectApiCreatePatchGetReturnsNormalizedDescriptionAndTags() = testApplication {
        val store = InMemoryBacklogStore()
        val backlog = BacklogService(store)
        val ac = AccessControl()
        application {
            routing { BacklogRoutes(testVerifier(), backlog, ac).install(this) }
        }

        // POST /api/projects accepts description and tags and normalizes tags
        val createRes = client.post("/api/projects") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Roadmap Hub","key":"RHUB","description":"  Tracks top-level initiatives  ","tags":[" Strategy ","ops","","strategy","Q1"]}""")
        }
        assertEquals(HttpStatusCode.Created, createRes.status)
        val created = json.parseToJsonElement(createRes.bodyAsText()).jsonObject
        assertEquals("Tracks top-level initiatives", created["description"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("Strategy", "ops", "Q1"),
            created["tags"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        // PATCH /api/projects/{id} updates description and tags
        val patchRes = client.patch("/api/projects/roadmap-hub") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"description":"Portfolio view","tags":["portfolio","Portfolio","  ","exec"]}""")
        }
        assertEquals(HttpStatusCode.OK, patchRes.status)
        val patched = json.parseToJsonElement(patchRes.bodyAsText()).jsonObject
        assertEquals("Portfolio view", patched["description"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("portfolio", "exec"),
            patched["tags"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        // GET /api/projects includes description and tags
        val listRes = client.get("/api/projects") { cookie("__session", "ok") }
        assertEquals(HttpStatusCode.OK, listRes.status)
        val projects = json.parseToJsonElement(listRes.bodyAsText()).jsonObject["projects"]!!.jsonArray
        assertEquals(1, projects.size)
        val p0 = projects[0].jsonObject
        assertEquals("Portfolio view", p0["description"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("portfolio", "exec"),
            p0["tags"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun projectItemsValidationBoardRowsFilteringAndTargetImmutability() = testApplication {
        val store = InMemoryBacklogStore()
        store.saveProject(
            ProjectDto(
                id = "portfolio",
                key = "PORT",
                name = "Portfolio",
                description = "Top-level portfolio board",
                tags = listOf("exec"),
            ),
        )
        store.saveProject(
            ProjectDto(
                id = "planning",
                key = "PLAN",
                name = "Quarterly Planning",
                description = "Quarterly planning board",
            ),
        )
        store.saveProject(
            ProjectDto(
                id = "mobile",
                key = "MOB",
                name = "Mobile App",
                status = "active",
                description = "Native iOS and Android client",
                tags = listOf("iOS", "Android"),
            ),
        )
        val backlog = BacklogService(store)
        val ac = AccessControl()
        application {
            routing { BacklogRoutes(testVerifier(), backlog, ac).install(this) }
        }

        // 1. Missing linked_project -> 400
        val missingLink = client.post("/api/items") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"portfolio","kind":"project","title":""}""")
        }
        assertEquals(HttpStatusCode.BadRequest, missingLink.status)

        // 2. Unknown linked_project -> 400
        val unknownLink = client.post("/api/items") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"portfolio","kind":"project","linked_project":"does-not-exist"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, unknownLink.status)

        // 3. Assignees on create -> 400 with clear message
        val assignedCreate = client.post("/api/items") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"portfolio","kind":"project","linked_project":"mobile","assignees":["erin"]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, assignedCreate.status)
        assertEquals(
            "Project items cannot be assigned",
            json.parseToJsonElement(assignedCreate.bodyAsText()).jsonObject["message"]!!.jsonPrimitive.content,
        )

        // 4. Non-project item still requires non-blank title
        val blankTask = client.post("/api/items") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"portfolio","kind":"task","title":"   "}""")
        }
        assertEquals(HttpStatusCode.BadRequest, blankTask.status)

        // 5. Creating a project item with blank title and markdown body succeeds
        val longBody = "# Q2 Goal\nShip **offline sync** and [push alerts](https://example.com/push). " + "Detail ".repeat(50)
        val create1 = client.post("/api/items") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody(
                CoreJson.encodeToString(
                    buildJsonObject {
                        put("project", "portfolio")
                        put("kind", "project")
                        put("linked_project", "mobile")
                        put("title", "")
                        put("tags", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("q2")) })
                        put("body_md", longBody)
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.Created, create1.status)
        val created1 = json.parseToJsonElement(create1.bodyAsText()).jsonObject
        val id1 = created1["id"]!!.jsonPrimitive.content
        assertEquals("project", created1["kind"]!!.jsonPrimitive.content)
        assertEquals("mobile", created1["linked_project"]!!.jsonPrimitive.content)
        assertEquals("", created1["title"]!!.jsonPrimitive.content)

        // 6. Another project can link the exact same target project (blank body -> empty description preview)
        val create2 = client.post("/api/items") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"planning","kind":"project","linked_project":"mobile","title":""}""")
        }
        assertEquals(HttpStatusCode.Created, create2.status)
        val created2 = json.parseToJsonElement(create2.bodyAsText()).jsonObject
        assertEquals("mobile", created2["linked_project"]!!.jsonPrimitive.content)

        // 7. Assigning via PATCH (assignees or assign_add) is rejected with 400
        val patchAssign = client.patch("/api/items/portfolio/$id1") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"assignees":["erin"]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, patchAssign.status)
        assertEquals(
            "Project items cannot be assigned",
            json.parseToJsonElement(patchAssign.bodyAsText()).jsonObject["message"]!!.jsonPrimitive.content,
        )

        val patchAssignAdd = client.patch("/api/items/portfolio/$id1") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"assign_add":["erin"]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, patchAssignAdd.status)

        // 8. Converting an assigned task to kind=project fails unless assignees are cleared in the same patch
        val normalTaskRes = client.post("/api/items") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"portfolio","kind":"task","title":"Regular task","assignees":["erin"]}""")
        }
        val normalId = json.parseToJsonElement(normalTaskRes.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
        val badConvert = client.patch("/api/items/portfolio/$normalId") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"kind":"project","linked_project":"mobile"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badConvert.status)
        val okConvert = client.patch("/api/items/portfolio/$normalId") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"kind":"project","linked_project":"mobile","assignees":[],"title":""}""")
        }
        assertEquals(HttpStatusCode.OK, okConvert.status)
        val converted = json.parseToJsonElement(okConvert.bodyAsText()).jsonObject
        assertEquals("project", converted["kind"]!!.jsonPrimitive.content)
        assertEquals("", converted["title"]!!.jsonPrimitive.content)
        assertEquals("mobile", converted["linked_project"]!!.jsonPrimitive.content)

        // 9. Changing project item state/priority/tags does NOT mutate the linked target project
        val beforeTarget = store.getProject("mobile")!!
        val moveRes = client.patch("/api/items/portfolio/$id1") {
            cookie("__session", "ok")
            contentType(ContentType.Application.Json)
            setBody("""{"state":"done","priority":"p0","tags_add":["shipped"]}""")
        }
        assertEquals(HttpStatusCode.OK, moveRes.status)
        val afterTarget = store.getProject("mobile")!!
        assertEquals(beforeTarget, afterTarget, "Updating a project item must never modify the linked project")

        // 10. GET /api/items returns linked_project & plain-text description preview (<= 280 chars) for project items
        val listPortfolio = client.get("/api/items?project=portfolio") { cookie("__session", "ok") }
        assertEquals(HttpStatusCode.OK, listPortfolio.status)
        val rows = json.parseToJsonElement(listPortfolio.bodyAsText()).jsonObject["rows"]!!.jsonArray
        val row1 = rows.first { it.jsonObject["id"]!!.jsonPrimitive.content == id1 }.jsonObject
        assertEquals("mobile", row1["linked_project"]!!.jsonPrimitive.content)
        val preview1 = row1["description"]!!.jsonPrimitive.content
        assertTrue(preview1.startsWith("Q2 Goal Ship offline sync and push alerts."), "Unexpected preview: $preview1")
        assertTrue(preview1.length <= 280, "Preview must be capped at 280 chars, was ${preview1.length}")

        val listPlanning = client.get("/api/items?project=planning") { cookie("__session", "ok") }
        val planRow = json.parseToJsonElement(listPlanning.bodyAsText()).jsonObject["rows"]!!.jsonArray[0].jsonObject
        assertEquals("mobile", planRow["linked_project"]!!.jsonPrimitive.content)
        assertEquals("", planRow["description"]!!.jsonPrimitive.content)

        // 11. Server-side tag filtering merges linked project's tags for kind="project" items
        val byLinkedTag = client.get("/api/items?project=portfolio&tag=ios") { cookie("__session", "ok") }
        assertEquals(HttpStatusCode.OK, byLinkedTag.status)
        val matchedIds = json.parseToJsonElement(byLinkedTag.bodyAsText()).jsonObject["items"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertTrue(id1 in matchedIds, "Expected project item $id1 to match linked project tag 'ios', got $matchedIds")
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun projectItemMarkdownAndFirestoreBoardRowRoundTrip() = runTest {
        // 1. Markdown frontmatter round-trip with blank title and linked_project
        val item = ItemRecord(
            id = "PORT-1",
            project = "portfolio",
            title = "",
            kind = "project",
            state = "in_progress",
            priority = "P1",
            linkedProject = "mobile",
            bodyMd = "## Focus\nShip **v2** build.",
            createdAt = "2026-12-20T10:00:00Z",
            updatedAt = "2026-12-21T10:00:00Z",
        )
        val md = GitHubBacklogStore.renderItemMarkdown(item)
        assertTrue(md.contains("kind: project"), "Expected kind: project in:\n$md")
        assertTrue(md.contains("linked_project: mobile"), "Expected linked_project in:\n$md")
        val parsed = GitHubBacklogStore.parseItemMarkdown("portfolio", "PORT-1", "sha-1", md)
        assertEquals("project", parsed.kind)
        assertEquals("mobile", parsed.linkedProject)
        assertEquals("", parsed.title, "Blank title must stay blank for kind=project items")

        // Non-project item omits linked_project in YAML frontmatter
        val taskMd = GitHubBacklogStore.renderItemMarkdown(
            ItemRecord(id = "PORT-2", project = "portfolio", title = "Task", kind = "task"),
        )
        assertFalse(taskMd.contains("linked_project:"))

        // 2. Firestore board row includes linked_project and description preview
        val projectsYaml = """
            projects:
              - id: portfolio
                key: PORT
                name: Portfolio
              - id: mobile
                key: MOB
                name: Mobile App
        """.trimIndent()
        val ghFiles = mutableMapOf(
            "config/projects.yaml" to ("sha-p" to projectsYaml),
            "items/portfolio/PORT-1.md" to ("sha-1" to md),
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
        val fsDocs = SharedMap<String, JsonObject>()
        val fsMock = HttpClient(MockEngine { req ->
            val relPath = req.url.encodedPath.substringAfter("/documents/")
            when (req.method) {
                HttpMethod.Get -> {
                    val doc = fsDocs[relPath]
                    if (doc == null) respond("{}", HttpStatusCode.NotFound)
                    else {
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
                    fsDocs[relPath] = FirestoreClient.decodeFields(fields)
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
                HttpMethod.Post -> respond("[]", HttpStatusCode.OK)
                else -> respond("{}", HttpStatusCode.OK)
            }
        })
        val gh = GitHubClient(http = ghMock, owner = "example-org", repo = "data", tokenProvider = { "tok" })
        val fs = FirestoreClient(
            http = fsMock,
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "fs-tok" },
            projectId = "test",
        )
        val store = GitHubBacklogStore(gh = gh, firestore = fs)
        store.resyncAll("portfolio")

        val boardDoc = fsDocs["boards/portfolio"]
        assertNotNull(boardDoc)
        val rows = boardDoc["rows"]!!.jsonArray
        assertEquals(1, rows.size)
        val row = rows[0].jsonObject
        assertEquals("PORT-1", row["id"]!!.jsonPrimitive.content)
        assertEquals("project", row["kind"]!!.jsonPrimitive.content)
        assertEquals("", row["title"]!!.jsonPrimitive.content)
        assertEquals("mobile", row["linked_project"]!!.jsonPrimitive.content)
        assertEquals("Focus Ship v2 build.", row["description"]!!.jsonPrimitive.content)
    }
}
