package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.GcpTokenProvider
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitHubWikiStore
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InfraTest {
    @Test
    fun staticWebServesConfigJsGzipAndSpaFallback() = testApplication {
        val fakeFiles = mapOf(
            "/web/index.html" to "<html><body>dittoSPACE</body></html>".encodeToByteArray(),
            "/web/app.js" to "console.log('plain');".encodeToByteArray(),
            "/web/app.js.gz" to "GZIPPED_BYTES".encodeToByteArray(),
        )
        application {
            routing {
                installStaticWeb(
                    webDir = "/web",
                    clientConfig = ClientConfig(
                        projectId = "example-project",
                        apiKey = "pk-test",
                        authDomain = "dittospace.example.com",
                        database = "dittospace",
                        providers = listOf("google.com"),
                        authDomains = listOf("space.example.com"),
                        board = "dittospace",
                        boardName = "dittoSPACE",
                    ),
                    readBytes = { fakeFiles[it] },
                    exists = { it in fakeFiles },
                )
            }
        }

        val cfg = client.get("/config.js")
        assertEquals(HttpStatusCode.OK, cfg.status)
        assertTrue(cfg.bodyAsText().contains("window.DITTOSPACE_CONFIG ="))
        assertTrue(cfg.bodyAsText().contains("dittospace.example.com"))
        assertTrue(cfg.bodyAsText().contains(""""authDomains":["space.example.com"]"""))

        val gz = client.get("/app.js") {
            header(HttpHeaders.AcceptEncoding, "gzip, deflate")
        }
        assertEquals(HttpStatusCode.OK, gz.status)
        assertEquals("gzip", gz.headers[HttpHeaders.ContentEncoding])
        assertEquals("GZIPPED_BYTES", gz.bodyAsText())

        val spa = client.get("/chat/general")
        assertEquals(HttpStatusCode.OK, spa.status)
        assertTrue(spa.bodyAsText().contains("dittoSPACE"))

        val apiMiss = client.get("/api/does-not-exist")
        assertEquals(HttpStatusCode.NotFound, apiMiss.status)
    }

    @Test
    fun gcpTokenProviderCachesUntilNearExpiry() = runTest {
        var calls = 0
        var now = 1_000_000L
        val mock = HttpClient(MockEngine { req ->
            calls++
            assertEquals("Google", req.headers["Metadata-Flavor"])
            respond(
                content = """{"access_token":"tok-$calls","expires_in":120,"token_type":"Bearer"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        })
        val provider = GcpTokenProvider(mock, nowMillis = { now })
        assertEquals("tok-1", provider.accessToken())
        now += 30_000L
        assertEquals("tok-1", provider.accessToken())
        assertEquals(1, calls)
        now += 40_000L // within 60s expiry window
        assertEquals("tok-2", provider.accessToken())
        assertEquals(2, calls)
    }

    @Test
    fun firestoreRoundTripsJsonValuesAndDocuments() = runTest {
        val sample = buildJsonObject {
            put("title", "Migrate backend")
            put("seq", 42L)
            put("done", true)
            put("empty", JsonNull)
            put("tags", JsonArray(listOf(JsonPrimitive("core"), JsonPrimitive("kotlin"))))
            put("meta", buildJsonObject { put("owner", "remy") })
        }
        val encoded = FirestoreClient.encodeFields(sample)
        val decoded = FirestoreClient.decodeFields(encoded)
        assertEquals("Migrate backend", decoded["title"]?.jsonPrimitive?.content)
        assertEquals(42L, decoded["seq"]?.jsonPrimitive?.content?.toLong())
        assertEquals(true, decoded["done"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals(JsonNull, decoded["empty"])
        assertEquals(listOf("core", "kotlin"), decoded["tags"]?.jsonArray?.map { it.jsonPrimitive.content })
        assertEquals("remy", decoded["meta"]?.jsonObject?.get("owner")?.jsonPrimitive?.content)

        val mock = HttpClient(MockEngine { req ->
            assertEquals("Bearer test-tok", req.headers[HttpHeaders.Authorization])
            if (req.url.encodedPath.endsWith("/chat/general")) {
                respond(
                    content = """{"name":"projects/example-project/databases/(default)/documents/chat/general","fields":{"head_seq":{"integerValue":"54"}}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                respond("{}", HttpStatusCode.NotFound)
            }
        })
        val fs = FirestoreClient(
            http = mock,
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "test-tok" },
            projectId = "example-project",
        )
        val doc = fs.getDocument("chat/general")
        assertNotNull(doc)
        assertEquals("general", doc.id)
        assertEquals(54L, doc.fields["head_seq"]?.jsonPrimitive?.content?.toLong())
        assertNull(fs.getDocument("chat/missing"))
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun gitHubClientReadsAndWritesBase64Files() = runTest {
        val rawYaml = "members:\n  - id: remy\n"
        val b64 = Base64.encode(rawYaml.encodeToByteArray())
        val mock = HttpClient(MockEngine { req ->
            assertEquals("Bearer gh-tok", req.headers[HttpHeaders.Authorization])
            when (req.method.value) {
                "GET" -> respond(
                    content = """{"path":"config/members.yaml","sha":"abc123","encoding":"base64","content":"$b64"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                "PUT" -> respond(
                    content = """{"content":{"sha":"def456"}}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                else -> respond("", HttpStatusCode.MethodNotAllowed)
            }
        })
        val gh = GitHubClient(
            http = mock,
            owner = "example-org",
            repo = "dittoSPACE-data",
            tokenProvider = { "gh-tok" },
        )
        val file = gh.getFile("config/members.yaml")
        assertNotNull(file)
        assertEquals("abc123", file.sha)
        assertEquals(rawYaml, file.content)

        val newSha = gh.putFile("config/members.yaml", rawYaml + "  - id: bob\n", "add bob", sha = file.sha)
        assertEquals("def456", newSha)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun gitHubBacklogAndWikiStoresHydrateColdStartFromTreeAndProjectsYaml() = runTest {
        val projectsYaml = """
            projects:
              - id: dittospace
                key: DS
                name: dittoSPACE
                repos:
                  - org/dittoSPACE
                icon: 🚀
              - id: example-cad
                key: CAD
                name: exampleCAD
                id_prefixes:
                  - prefix: KB
                    name: Kernel
                shared: true
                icon: icons/examplecad.png
        """.trimIndent()
        val ds26Md = """
            ---
            id: DS-26
            project: dittospace
            title: Kotlin Native Cutover
            kind: feature
            state: in_progress
            priority: p1
            ---

            Ship 100% live traffic.
        """.trimIndent()
        val wikiPageMd = "# Architecture\n\nKotlin/Native + Cloud Run."
        val files = mapOf(
            "config/projects.yaml" to ("sha-proj" to projectsYaml),
            "config/icons/examplecad.png" to ("sha-icon" to "PNG_BYTES"),
            "items/dittospace/DS-26.md" to ("sha-ds26" to ds26Md),
            "wiki/dittospace/arch/overview.md" to ("sha-wiki1" to wikiPageMd),
        )
        val mock = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/git/trees/main") -> {
                    val tree = buildJsonObject {
                        put("tree", buildJsonArray {
                            for ((p, pair) in files) {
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
                    val entry = files[rel]
                    if (entry == null) {
                        respond("{}", HttpStatusCode.NotFound)
                    } else {
                        val b64 = Base64.encode(entry.second.encodeToByteArray())
                        val body = buildJsonObject {
                            put("path", rel)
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
                else -> respond("{}", HttpStatusCode.NotFound)
            }
        })
        val gh = GitHubClient(http = mock, owner = "org", repo = "data", tokenProvider = { "tok" })

        // Backlog hydration on cold start
        val backlogStore = GitHubBacklogStore(gh)
        val projs = backlogStore.listProjects()
        assertEquals(2, projs.size)
        assertEquals("dittospace", projs[0].id)
        assertEquals("DS", projs[0].key)
        assertEquals(listOf("org/dittoSPACE"), projs[0].repos)
        assertEquals("🚀", projs[0].icon)
        assertEquals("", projs[0].iconImage)
        assertTrue(projs[1].shared)
        assertEquals("", projs[1].icon)
        assertEquals("data:image/png;base64,${Base64.encode("PNG_BYTES".encodeToByteArray())}", projs[1].iconImage)
        val iconData = backlogStore.getProjectIcon("example-cad")
        assertNotNull(iconData)
        assertEquals("image/png", iconData.second)
        assertEquals("PNG_BYTES", iconData.first.decodeToString())

        // Prefix resolution with blank project: getItem("", "DS-26") -> dittospace/DS-26
        val resolved = backlogStore.getItem("", "DS-26")
        assertNotNull(resolved)
        assertEquals("dittospace", resolved.project)
        assertEquals("Kotlin Native Cutover", resolved.title)

        // listItems hydrates from tree
        val allItems = backlogStore.listItems("dittospace")
        assertEquals(1, allItems.size)
        assertEquals("DS-26", allItems[0].id)

        // Wiki hydration on cold start
        val wikiStore = GitHubWikiStore(gh)
        val pages = wikiStore.listPages()
        assertEquals(1, pages.size)
        assertEquals("dittospace", pages[0].space)
        assertEquals("arch/overview", pages[0].path)

        // getPage fetches full body lazily
        val fullPage = wikiStore.getPage("dittospace", "arch/overview")
        assertNotNull(fullPage)
        assertEquals("Architecture", fullPage.title)
        assertTrue(fullPage.bodyMd.contains("Kotlin/Native"))
    }
}
