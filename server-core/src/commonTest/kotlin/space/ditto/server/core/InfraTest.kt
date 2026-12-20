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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.GcpTokenProvider
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubClient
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
}
