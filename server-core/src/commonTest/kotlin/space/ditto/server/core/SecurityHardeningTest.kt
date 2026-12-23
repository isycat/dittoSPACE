package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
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
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Es256Verifier
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionHandler
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.SignInInfo
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemLink
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatRoutes
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubClient
import space.ditto.server.core.git.GitHubSyncRoutes
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.ProfileRoutes
import space.ditto.server.core.reports.BugReportRoutes
import space.ditto.server.core.reports.StageBugReportReq
import space.ditto.server.core.reports.StagedAttachment
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiException
import space.ditto.server.core.wiki.WikiRoutes
import space.ditto.server.core.wiki.WikiService
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecurityHardeningTest {
    private val validPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    @Test
    fun safeUrlBlocksAllXssAndSchemeInjectionPayloads() {
        val blocked = listOf(
            "",
            "   ",
            "<script>alert(1)</script>",
            "<img src=x onerror=alert(1)>",
            "<svg onload=alert(1)>",
            "javascript:alert(1)",
            "JaVaScRiPt:alert(1)",
            "&#106;avascript:alert(1)",
            "&#x6a;avascript:alert(1)",
            "vbscript:msgbox(1)",
            "data:text/html,<script>alert(1)</script>",
            "data:text/html;base64,PHNjcmlwdD5hbGVydCgxKTwvc2NyaXB0Pg==",
            "data:image/svg+xml;base64,PHN2ZyBvbmxvYWQ9YWxlcnQoMSk+PC9zdmc+",
            "//evil.com/phish",
            "/\\evil.com/phish",
            "https://evil.com\r\nX-Injected: 1",
            "https://evil.com\nfoo",
            "https://user@evil.com/phish",
            "https://",
            "http://",
            "mailto:",
            "file:///etc/passwd",
        )
        for (payload in blocked) {
            assertNull(SecurityValidators.safeUrl(payload), "Expected safeUrl to reject: $payload")
        }

        assertEquals("https://github.com/example-org/dittoSPACE/pull/42", SecurityValidators.safeUrl("https://github.com/example-org/dittoSPACE/pull/42"))
        assertEquals("http://127.0.0.1:8080/health", SecurityValidators.safeUrl("http://127.0.0.1:8080/health"))
        assertEquals("mailto:team@example.com", SecurityValidators.safeUrl("mailto:team@example.com"))
        assertEquals("/p/examplecad/items/CAD-1", SecurityValidators.safeUrl("/p/examplecad/items/CAD-1"))
        assertNull(SecurityValidators.safeUrl("/p/examplecad/items/CAD-1", allowRelative = false))
    }

    @Test
    fun safeImageUrlBlocksSvgAndJavascriptWhileAllowingSafeRasterSources() {
        val blocked = listOf(
            "javascript:alert(1)",
            "JaVaScRiPt:alert(1)",
            "data:image/svg+xml;base64,PHN2ZyBvbmxvYWQ9YWxlcnQoMSk+PC9zdmc+",
            "data:image/svg+xml,<svg onload=alert(1)>",
            "data:text/html,<script>alert(1)</script>",
            "http://insecure.example/a.png",
            "//evil.com/a.png",
            "/api/../../etc/passwd",
            "/api/%2e%2e/secret",
            "/not-api/foo.png",
            "https://lh3.googleusercontent.com/a\r\nX-Test: 1",
        )
        for (payload in blocked) {
            assertNull(SecurityValidators.safeImageUrl(payload), "Expected safeImageUrl to reject: $payload")
        }

        assertNotNull(SecurityValidators.safeImageUrl("https://lh3.googleusercontent.com/a/avatar"))
        assertNotNull(SecurityValidators.safeImageUrl("https://avatars.githubusercontent.com/u/42?v=4"))
        assertNotNull(SecurityValidators.safeImageUrl("/api/avatars/erin?v=abcdef123456"))
        assertNotNull(SecurityValidators.safeImageUrl("/img/2026-0123456789abcdef0123456789abcdef.png"))
        assertNotNull(SecurityValidators.safeImageUrl("data:image/png;base64,iVBORw0KGgo="))
        assertNotNull(SecurityValidators.safeImageUrl("data:image/webp;base64,UklGRh4="))
    }

    @Test
    fun pathSegmentAndWikiPathRejectTraversalAndControlChars() {
        val badSegments = listOf(
            "",
            "   ",
            ".",
            "..",
            "../secrets",
            "..%2f..%2fetc/passwd",
            "..%2F..%2Fetc%2Fpasswd",
            "%2e%2e",
            "a/b",
            "a\\b",
            "a%5cb",
            "foo\u0000bar",
            "foo%00bar",
            "foo\nbar",
            "foo\rbar",
            "C:secret",
            "a..b",
        )
        for (seg in badSegments) {
            assertNull(SecurityValidators.safePathSegment(seg), "Expected safePathSegment to reject: $seg")
        }
        assertEquals("dittospace", SecurityValidators.safePathSegment("dittospace"))
        assertEquals("_shared", SecurityValidators.safePathSegment("_shared"))
        assertEquals("CAD-142", SecurityValidators.safePathSegment("CAD-142"))
        assertEquals("2026-0123456789abcdef0123456789abcdef.png", SecurityValidators.safePathSegment("2026-0123456789abcdef0123456789abcdef.png"))

        val badWikiPaths = listOf(
            "",
            "   ",
            "/leading/slash",
            "trailing/slash/",
            "public/../../private",
            "../secrets",
            "arch/..%2fsecret",
            "arch\\design",
            "arch/a\u0000b",
            "arch/a\nb",
            "arch//design",
            "arch/./design",
        )
        for (wp in badWikiPaths) {
            assertNull(SecurityValidators.safeWikiPath(wp), "Expected safeWikiPath to reject: $wp")
        }
        assertEquals("arch/design", SecurityValidators.safeWikiPath("arch/design"))
        assertEquals("public/getting-started", SecurityValidators.safeWikiPath("public/getting-started"))
    }

    @Test
    fun yamlScalarNeutralizesFrontmatterBreakout() {
        val hostile = "title\nstate: done\n---\n<script>alert(1)</script>"
        val safe = SecurityValidators.safeYamlScalar(hostile)
        assertFalse(safe.contains('\n'), "YAML scalar must not contain LF")
        assertFalse(safe.contains('\r'), "YAML scalar must not contain CR")
        assertTrue(safe.startsWith("\"") && safe.endsWith("\""), "YAML scalar must be double-quoted")

        val quotesAndControl = "a\"b\\c\r\n---\u0000end"
        val safe2 = SecurityValidators.safeYamlScalar(quotesAndControl)
        assertFalse(safe2.contains('\u0000'))
        assertFalse(safe2.contains('\r'))
        assertFalse(safe2.contains('\n'))
        assertTrue(safe2.contains("\\\""))
        assertTrue(safe2.contains("\\\\"))
    }

    @Test
    fun headerValueStripsCrlfInjection() {
        val raw = "foo\r\nSet-Cookie: evil=1\nX-Bypass: true\u0000"
        val cleaned = SecurityValidators.safeHeaderValue(raw)
        assertFalse(cleaned.contains('\r'))
        assertFalse(cleaned.contains('\n'))
        assertFalse(cleaned.contains('\u0000'))
        assertEquals("fooSet-Cookie: evil=1X-Bypass: true", cleaned)
    }

    @Test
    fun imagesRoutesRejectsSvgAndHtmlUploadsAndSetsSandboxHeaders() = testApplication {
        val erin = Member(id = "erin", name = "Erin", role = "owner")
        val verifier = SessionVerifier { if (it == "erin") MemberPrincipal(erin) else null }
        val images = ImagesRoutes(verifier, InMemoryImageStore())
        application {
            routing { images.install(this) }
        }

        // 1. SVG payload with image/svg+xml content-type -> rejected
        val svgPayload = """<svg xmlns="http://www.w3.org/2000/svg" onload="alert(1)"></svg>"""
        val svgResp = client.post("/api/images") {
            cookie("__session", "erin")
            contentType(ContentType.Image.SVG)
            setBody(svgPayload)
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, svgResp.status)

        // 2. SVG payload masquerading as image/png -> rejected by magic-byte sniffer
        val fakePngSvg = client.post("/api/images") {
            cookie("__session", "erin")
            contentType(ContentType.Image.PNG)
            setBody(svgPayload)
        }
        assertEquals(HttpStatusCode.BadRequest, fakePngSvg.status)

        // 3. HTML payload -> rejected
        val htmlResp = client.post("/api/images") {
            cookie("__session", "erin")
            contentType(ContentType.Text.Html)
            setBody("<html><script>alert(1)</script></html>")
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, htmlResp.status)

        // 4. Valid PNG bytes sent with image/svg+xml -> rejected
        val polyglotCt = client.post("/api/images") {
            cookie("__session", "erin")
            contentType(ContentType.Image.SVG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, polyglotCt.status)

        // 5. Valid PNG upload -> 201 Created, served with strict nosniff + sandbox CSP
        val okUp = client.post("/api/images") {
            cookie("__session", "erin")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, okUp.status)
        val url = CoreJson.parseToJsonElement(okUp.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content

        val served = client.get(url) { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, served.status)
        assertEquals("nosniff", served.headers["X-Content-Type-Options"])
        assertEquals("sandbox; default-src 'none'", served.headers["Content-Security-Policy"])
        assertEquals("DENY", served.headers["X-Frame-Options"])

        // 6. Path traversal image ID -> 404
        val trav = client.get("/img/..%2fsecret.png") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.NotFound, trav.status)
    }

    @Test
    fun coreServerAttachesSecurityHeadersAndBlocksStaticPathTraversal() = testApplication {
        val virtualFiles = mapOf(
            "virtual-web/index.html" to "<!DOCTYPE html><html><head><title>dittoSPACE</title></head><body></body></html>".encodeToByteArray(),
            "virtual-web/app.js" to "console.log('ok');".encodeToByteArray(),
        )
        application {
            configureCoreServer(CoreServerConfig(version = "sec-test"))
            routing {
                installStaticWeb(
                    webDir = "virtual-web",
                    clientConfig = ClientConfig(projectId = "p"),
                    readBytes = { p -> virtualFiles[p] },
                    exists = { p -> p in virtualFiles },
                )
            }
        }

        // API/JSON response gets strict API CSP + security headers
        val apiResp = client.get("/api/health")
        assertEquals(HttpStatusCode.OK, apiResp.status)
        assertEquals("nosniff", apiResp.headers["X-Content-Type-Options"])
        assertEquals("DENY", apiResp.headers["X-Frame-Options"])
        assertEquals("strict-origin-when-cross-origin", apiResp.headers["Referrer-Policy"])
        assertNotNull(apiResp.headers["Permissions-Policy"])
        assertEquals("default-src 'none'; frame-ancestors 'none'", apiResp.headers["Content-Security-Policy"])

        // HTML response gets strict web CSP (no unsafe-inline in script-src, object-src 'none', base-uri 'none', frame-ancestors 'none')
        val htmlResp = client.get("/index.html")
        assertEquals(HttpStatusCode.OK, htmlResp.status)
        val csp = htmlResp.headers["Content-Security-Policy"].orEmpty()
        assertTrue(csp.contains("script-src 'self'"), "HTML CSP must lock script-src to 'self': $csp")
        assertFalse(csp.substringAfter("script-src").substringBefore(";").contains("'unsafe-inline'"), "script-src must not allow 'unsafe-inline': $csp")
        assertTrue(csp.contains("object-src 'none'"), "HTML CSP must block object-src: $csp")
        assertTrue(csp.contains("base-uri 'none'"), "HTML CSP must block base-uri: $csp")
        assertTrue(csp.contains("frame-ancestors 'none'"), "HTML CSP must block frame-ancestors: $csp")
        assertEquals("nosniff", htmlResp.headers["X-Content-Type-Options"])
        assertEquals("DENY", htmlResp.headers["X-Frame-Options"])

        // Static path traversal attempts blocked with 400 Bad Request
        assertEquals(HttpStatusCode.BadRequest, client.get("/%2e%2e/secrets").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/a/%2e%2e/b").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/a%5cb").status)
        assertNull(sanitizeStaticRelativePath("../secrets"))
        assertNull(sanitizeStaticRelativePath("..%2f..%2fetc/passwd"))
        assertNull(sanitizeStaticRelativePath("a\\b"))
        assertNull(sanitizeStaticRelativePath("a\u0000b"))
    }

    @Test
    fun wikiServiceBacklogProfileAndBugReportsEnforceSecurityValidators() = runTest {
        val wiki = WikiService(InMemoryWikiStore())
        assertFailsWith<WikiException> { wiki.putPage("dittospace", "public/../../private", "x", "erin") }
        assertFailsWith<WikiException> { wiki.putPage("../evil", "home", "x", "erin") }
        assertFailsWith<WikiException> { wiki.putPage("dittospace", "a\\b", "x", "erin") }
        assertFailsWith<WikiException> { wiki.putPage("dittospace", "a\u0000b", "x", "erin") }

        val backlog = BacklogService(InMemoryBacklogStore())
        assertFailsWith<BacklogException> {
            backlog.createProject(name = "Evil", key = "EVL", icon = "data:image/svg+xml;base64,PHN2Zz4=")
        }
        backlog.createProject(name = "Safe", key = "SAF", icon = "🚀")
        val item = backlog.createItem("safe", "Check links", "erin")
        assertFailsWith<BacklogException> {
            backlog.addLink("safe", item.id, ItemLink(type = "url", url = "javascript:alert(1)"))
        }
        assertFailsWith<BacklogException> {
            backlog.addLink("safe", item.id, ItemLink(type = "url", url = "//evil.com/phish"))
        }
        val okLinked = backlog.addLink("safe", item.id, ItemLink(type = "pr", url = "https://github.com/org/repo/pull/1"))
        assertEquals(1, okLinked.links.size)
    }

    @Test
    fun profileAndBugReportRoutesBlockUnsafeUrlsAndHeaderInjection() = testApplication {
        val erin = Member(id = "erin", name = "Erin", role = "owner", githubId = 42L)
        val verifier = SessionVerifier { tok ->
            if (tok == "erin") {
                MemberPrincipal(
                    erin,
                    SignInInfo(
                        providers = listOf("google.com"),
                        email = "erin@example.com",
                        picture = "javascript:alert(1)",
                    ),
                )
            } else {
                null
            }
        }
        val profileStore = InMemoryProfileStore()
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = AccessControl())
        backlog.createProject("dittoSPACE", "DS")
        val images = InMemoryImageStore()

        application {
            routing {
                ProfileRoutes(verifier, { listOf(erin) }, profileStore).install(this)
                BugReportRoutes(verifier, backlog, images).install(this)
            }
        }

        // ProfileRoutes rejects forged javascript: picture claim and strips CRLF in name/status
        val patched = client.patch("/api/me") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Erin\r\nEvil","status":"ok\nSet-Cookie: a=1","avatar":"provider","provider":"google.com"}""")
        }
        assertEquals(HttpStatusCode.OK, patched.status)
        val meObj = CoreJson.parseToJsonElement(patched.bodyAsText()).jsonObject
        assertEquals("EllaEvil", meObj["name"]?.jsonPrimitive?.content)
        assertEquals("okSet-Cookie: a=1", meObj["status"]?.jsonPrimitive?.content)
        assertEquals("", meObj["provider_photo"]?.jsonPrimitive?.content)
        assertFalse(meObj["provider_photos"]!!.jsonObject.containsKey("google.com"))

        // BugReportRoutes ignores untrusted Host / X-Forwarded-Proto headers when publicOrigin is unset (returns safe relative URL)
        val stagePayload = StageBugReportReq(
            project = "dittospace",
            title = "XSS test",
            description = "Checking attachment escaping",
            attachments = listOf(
                StagedAttachment(
                    name = "</summary><script>alert(1)</script><summary>",
                    text = "```\n<script>alert(2)</script>\n```",
                ),
            ),
        )
        val staged = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Host, "evil-phish.example")
            header("X-Forwarded-Proto", "javascript")
            setBody(CoreJson.encodeToString(stagePayload))
        }
        assertEquals(HttpStatusCode.Created, staged.status)
        val stagedObj = CoreJson.parseToJsonElement(staged.bodyAsText()).jsonObject
        val reviewUrl = stagedObj["url"]!!.jsonPrimitive.content
        val token = stagedObj["token"]!!.jsonPrimitive.content
        assertEquals("/report/$token", reviewUrl, "Without publicOrigin, reviewUrl must not trust Host header: $reviewUrl")

        val submitted = client.post("/api/reports/stage/$token/submit") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"bug"}""")
        }
        assertEquals(HttpStatusCode.Created, submitted.status)
        val itemId = CoreJson.parseToJsonElement(submitted.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
        val saved = backlog.getItem("dittospace", itemId)
        assertFalse(saved.bodyMd.contains("<details>"), "Attachment must not emit raw <details> HTML")
        assertTrue(saved.bodyMd.contains("### Attachment: `</summary><script>alert(1)</script><summary>`"), "Attachment name must be wrapped in an inline code span: ${saved.bodyMd}")
        assertTrue(saved.bodyMd.contains("````"), "Attachment with triple backticks must use a longer fence")
    }

    @Test
    fun ssrfOAuthRedirectQueryInjectionAndCsprngValidatorsHold() {
        val blockedSsrf = listOf(
            "http://cdn.example.com/a.png",
            "https://169.254.169.254/computeMetadata/v1/",
            "https://metadata.google.internal/computeMetadata/v1/",
            "https://metadata/computeMetadata/v1/",
            "https://127.0.0.1/secret.png",
            "https://localhost/secret.png",
            "https://foo.localhost/secret.png",
            "https://service.internal/a.png",
            "https://printer.local/a.png",
            "https://10.0.0.1/a.png",
            "https://172.16.0.1/a.png",
            "https://192.168.1.1/a.png",
            "https://100.64.0.1/a.png",
            "https://0.0.0.0/a.png",
            "https://[::1]/a.png",
            "https://2130706433/a.png",
            "https://0x7f000001/a.png",
            "https://0177.0.0.1/a.png",
            "https://cdn.example.com:8443/a.png",
            "https://user:pass@cdn.example.com/a.png",
            "file:///etc/passwd",
        )
        for (u in blockedSsrf) {
            assertNull(SecurityValidators.safePublicFetchUrl(u), "Expected safePublicFetchUrl to reject: $u")
        }
        assertNotNull(SecurityValidators.safePublicFetchUrl("https://cdn.example.com/logo.png"))
        assertNotNull(SecurityValidators.safePublicFetchUrl("https://cdn.example.com:443/logo.png"))

        val blockedOAuthUris = listOf(
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "http://evil.example/cb",
            "https://evil.example/cb#frag",
            "https://user@evil.example/cb",
            "file:///tmp/cb",
        )
        for (u in blockedOAuthUris) {
            assertNull(SecurityValidators.safeOAuthRedirectUri(u), "Expected safeOAuthRedirectUri to reject: $u")
        }
        assertNotNull(SecurityValidators.safeOAuthRedirectUri("https://claude.ai/api/mcp/auth_callback"))
        assertNotNull(SecurityValidators.safeOAuthRedirectUri("http://127.0.0.1:4242/callback"))
        assertNotNull(SecurityValidators.safeOAuthRedirectUri("http://localhost/cb"))
        assertNotNull(SecurityValidators.safeOAuthRedirectUri("http://[::1]:8080/cb"))
        assertNotNull(SecurityValidators.safeOAuthRedirectUri("dittospace://paired"))

        for (bad in listOf("foo?alt=json", "foo#frag", "foo%3fbar", "foo%23bar", "foo%25bar")) {
            assertNull(SecurityValidators.safePathSegment(bad), "safePathSegment must reject $bad")
            assertNull(SecurityValidators.safeWikiPath("dir/$bad"), "safeWikiPath must reject dir/$bad")
            assertNull(SecurityValidators.safeRelativePath("col/$bad"), "safeRelativePath must reject col/$bad")
        }
        assertEquals("items/dittospace~DS-1", SecurityValidators.safeRelativePath("items/dittospace~DS-1"))

        assertTrue(SecurityValidators.constantTimeEquals("secret-123", "secret-123"))
        assertFalse(SecurityValidators.constantTimeEquals("secret-123", "secret-124"))
        assertFalse(SecurityValidators.constantTimeEquals("short", "much-longer"))

        val r1 = secureRandomBytes(24)
        val r2 = secureRandomBytes(24)
        assertEquals(24, r1.size)
        assertFalse(r1.contentEquals(ByteArray(24)), "CSPRNG must not return all zeros")
        assertFalse(r1.contentEquals(r2), "Two 192-bit CSPRNG draws must not collide")
    }

    @Test
    fun firestoreAndGitHubClientsRejectPathTraversalAndQueryInjection() = runTest {
        val mockHttp = HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) })
        val fs = FirestoreClient(
            http = mockHttp,
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "tok" },
            projectId = "proj",
        )
        val gh = GitHubClient(http = mockHttp, owner = "org", repo = "data", tokenProvider = { "tok" })

        for (bad in listOf("../secrets/key", "oauth_tokens/../members/erin", "items/a?ref=evil", "items/a#frag", "a\\b")) {
            assertFailsWith<IllegalArgumentException>("Firestore getDocument must reject $bad") { fs.getDocument(bad) }
            assertFailsWith<IllegalArgumentException>("Firestore patchDocument must reject $bad") { fs.patchDocument(bad, JsonObject(emptyMap())) }
            assertFailsWith<IllegalArgumentException>("Firestore deleteDocument must reject $bad") { fs.deleteDocument(bad) }
            assertFailsWith<IllegalArgumentException>("GitHub getFile must reject $bad") { gh.getFile(bad) }
            assertFailsWith<IllegalArgumentException>("GitHub putFile must reject $bad") { gh.putFile(bad, "x", "msg") }
        }
    }

    @Test
    fun githubWebhooksFailClosedResyncRequiresAdminAndStatusHidesPrivateProjects() = testApplication {
        val owner = Member(id = "erin", name = "Erin", role = "owner")
        val member = Member(id = "bob", name = "Bob", role = "member")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "erin" -> MemberPrincipal(owner)
                "bob" -> MemberPrincipal(member)
                else -> null
            }
        }
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(privateProjects = setOf("secretproj")),
        )
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("PublicProj", "PUB", repos = listOf("org/public"))
        backlog.createProject("SecretProj", "SEC", repos = listOf("org/secret"))
        val ghNoSecret = GitHubSyncRoutes(
            verifier = verifier,
            webhookSecret = "",
            dataWebhookSecret = "",
            backlog = backlog,
            accessControl = ac,
        )
        application {
            routing { ghNoSecret.install(this) }
        }

        // Unconfigured webhook secret must FAIL CLOSED (503)
        val webhookResp = client.post("/github/webhook") {
            header("X-GitHub-Event", "push")
            setBody("""{"ref":"refs/heads/main"}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, webhookResp.status)

        // Non-admin member cannot trigger POST /api/github/resync
        val resyncForbid = client.post("/api/github/resync") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Forbidden, resyncForbid.status)

        // GET /api/github/status must NOT leak private projects/repos to bob
        val statusBob = client.get("/api/github/status") { cookie("__session", "bob") }
        assertEquals(HttpStatusCode.OK, statusBob.status)
        val bobRepos = CoreJson.parseToJsonElement(statusBob.bodyAsText()).jsonObject["repos"]!!.jsonArray
        assertFalse(bobRepos.toString().contains("secret"), "Private project must not leak in /api/github/status: $bobRepos")
    }

    @Test
    fun privateDmsAndChannelsAreStrictlyIsolatedFromOutsiders() = testApplication {
        val alice = Member(id = "alice", name = "Alice", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "member")
        val charlie = Member(id = "charlie", name = "Charlie", role = "member")
        val guest = Member(id = "guest", name = "Guest", role = "default")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "alice" -> MemberPrincipal(alice)
                "bob" -> MemberPrincipal(bob)
                "charlie" -> MemberPrincipal(charlie)
                "guest" -> MemberPrincipal(guest)
                else -> null
            }
        }
        val store = InMemoryChatStore()
        val ac = AccessControl()
        val chat = ChatService(store, accessControl = ac)
        val ext = ChatExtensions(chat, store, accessControl = ac)
        application {
            routing { ChatRoutes(verifier, chat, ext, ac).install(this) }
        }

        // Alice opens a private DM with Bob and posts a secret message
        val dmResp = client.post("/api/chat/dms") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"users":["bob"]}""")
        }
        assertEquals(HttpStatusCode.OK, dmResp.status)
        val dmId = CoreJson.parseToJsonElement(dmResp.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content

        val postOk = client.post("/api/chat/channels/$dmId/messages") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"top secret salary info"}""")
        }
        assertEquals(HttpStatusCode.Created, postOk.status)

        // Charlie (outsider) CANNOT list, read, post, react, pin, patch, or search Alice+Bob's DM!
        val charlieList = client.get("/api/chat/channels") { cookie("__session", "charlie") }
        assertFalse(charlieList.bodyAsText().contains(dmId), "Outsider must not see DM in channel list")

        assertEquals(HttpStatusCode.Forbidden, client.get("/api/chat/channels/$dmId/messages") { cookie("__session", "charlie") }.status)
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/chat/channels/$dmId/messages") {
                cookie("__session", "charlie")
                contentType(ContentType.Application.Json)
                setBody("""{"text":"intrusion"}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/chat/channels/$dmId/messages/1/reactions") {
                cookie("__session", "charlie")
                contentType(ContentType.Application.Json)
                setBody("""{"emoji":"eyes","add":true}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            client.patch("/api/chat/channels/$dmId") {
                cookie("__session", "charlie")
                contentType(ContentType.Application.Json)
                setBody("""{"owners":["alice","bob","charlie"]}""")
            }.status,
        )
        val charlieSearch = client.get("/api/chat/search?q=salary") { cookie("__session", "charlie") }
        assertEquals(HttpStatusCode.OK, charlieSearch.status)
        assertEquals(0, CoreJson.parseToJsonElement(charlieSearch.bodyAsText()).jsonObject["hits"]!!.jsonArray.size)

        // DM traversal participant rejected
        val badDm = client.post("/api/chat/dms") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"users":["../oauth_tokens/x"]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badDm.status)

        // Guest (default role) cannot create announcements
        val badAnn = client.post("/api/announcements") {
            cookie("__session", "guest")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"spam all"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, badAnn.status)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun sessionCsrfLogoutWikiPreviewBacklogWhitespaceAndAccessHardeningWork() = testApplication {
        val owner = Member(id = "erin", name = "Erin", role = "owner")
        val projAdmin = Member(id = "bob", name = "Bob", role = "member")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "erin" -> MemberPrincipal(owner)
                "bob" -> MemberPrincipal(projAdmin)
                else -> null
            }
        }
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                projects = mapOf("pub" to mapOf("bob" to listOf("owner"))),
                privateProjects = setOf("secret"),
            ),
        )
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Public", "PUB")
        backlog.createProject("Secret", "SEC")
        val secretItem = backlog.createItem("secret", "Classified", "erin")
        val wiki = WikiService(InMemoryWikiStore())
        val mockHttp = HttpClient(MockEngine { respond("{}", HttpStatusCode.BadRequest) })
        val sessionHandler = SessionHandler(
            http = mockHttp,
            projectId = "example-proj",
            apiKey = "pk-test",
            membersProvider = { listOf(owner, projAdmin) },
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "tok" },
        )

        application {
            configureCoreServer(CoreServerConfig(version = "sec-hardening-2"))
            routing {
                sessionHandler.install(this)
                ac.install(this, verifier)
                BacklogRoutes(verifier, backlog, ac).install(this)
                WikiRoutes(verifier, wiki, ac, backlog).install(this)
            }
        }

        // 1. Login CSRF on POST /api/session rejected when Content-Type is text/plain
        val loginCsrf = client.post("/api/session") {
            contentType(ContentType.Text.Plain)
            setBody("""{"idToken":"attacker-tok"}""")
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, loginCsrf.status)

        // 2. DELETE /api/session expires __session cookie
        val logout = client.delete("/api/session")
        assertEquals(HttpStatusCode.OK, logout.status)
        val clearCookie = logout.headers[HttpHeaders.SetCookie].orEmpty()
        assertTrue(clearCookie.contains("__session="), "Logout must clear __session: $clearCookie")
        assertTrue(clearCookie.contains("Max-Age=0"), "Logout must set Max-Age=0: $clearCookie")

        // 3. Project-scoped ADMIN on 'pub' must NOT leak global private_projects via GET /api/access?project=pub
        val accessBob = client.get("/api/access?project=pub") { cookie("__session", "bob") }
        assertEquals(HttpStatusCode.OK, accessBob.status)
        val accessBobObj = CoreJson.parseToJsonElement(accessBob.bodyAsText()).jsonObject
        assertFalse(accessBobObj.containsKey("private_projects"), "Project-scoped admin must not receive global private_projects")
        assertFalse(accessBobObj.containsKey("config"), "Project-scoped admin must not receive global config")

        // 4. AccessControl YAML renderer neutralizes newline / colon injection
        val evilCfg = AccessConfig.DEFAULT.copy(
            actors = mapOf("evil\nowner" to listOf("member]\n  victim: [owner")),
        )
        val renderedYaml = AccessControl.renderAccessYaml(evilCfg)
        assertFalse(renderedYaml.contains("victim: [owner]"), "YAML injection must be neutralized: $renderedYaml")

        // 5. Whitespace {project} (%20) MUST NOT bypass private project check on BacklogRoutes mutations
        val wsPatch = client.patch("/api/items/%20/${secretItem.id}") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"pwned"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, wsPatch.status)

        // 6. Wiki preview rejects XSS payload in space field
        val badPreview = client.post("/api/wiki/preview") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"space":"pub\" onmouseover=\"alert(1)","body_md":"[[home]]"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badPreview.status)

        // 7. HSTS emitted on X-Forwarded-Proto: https
        val httpsHealth = client.get("/api/health") { header("X-Forwarded-Proto", "https") }
        assertNotNull(httpsHealth.headers["Strict-Transport-Security"])

        // 8. Es256Verifier.verifyJwt never throws on non-primitive alg JSON array
        val badHeader = Base64.UrlSafe.encode("""{"alg":["ES256"]}""".encodeToByteArray()).trimEnd('=')
        val dummyPayload = Base64.UrlSafe.encode("""{"sub":"a","exp":9999999999}""".encodeToByteArray()).trimEnd('=')
        val dummySig = Base64.UrlSafe.encode(ByteArray(64)).trimEnd('=')
        val dummyKey = Es256Verifier.P256PublicKey(ByteArray(32), ByteArray(32))
        assertNull(Es256Verifier.verifyJwt("$badHeader.$dummyPayload.$dummySig", dummyKey, 1000L))
    }

    @Test
    fun bugReportsPrivateProjectIsolationChatPrivateChannelsAndDnsIpValidatorsHold() = testApplication {
        val owner = Member(id = "erin", name = "Erin", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "member")
        val charlie = Member(id = "charlie", name = "Charlie", role = "member")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "erin" -> MemberPrincipal(owner)
                "bob" -> MemberPrincipal(bob)
                "charlie" -> MemberPrincipal(charlie)
                else -> null
            }
        }
        val ac = AccessControl(initialConfig = AccessConfig.DEFAULT.copy(privateProjects = setOf("secret")))
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Public", "PUB")
        backlog.createProject("Secret", "SEC")
        val images = InMemoryImageStore()
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = ac, projectPrivateResolver = { it == "secret" })
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)
        chat.createChannel("secret-chat", project = "secret", owners = listOf("erin"))
        val dm = chatExt.openDm("erin", listOf("bob"), actorRole = "owner")
        val ann = chatExt.createAnnouncement(
            author = "erin",
            kind = "info",
            text = "Only for bob",
            recipients = listOf("bob"),
        )

        application {
            routing {
                BugReportRoutes(verifier, backlog, images, accessControl = ac, publicOrigin = "https://dittospace.example").install(this)
                ChatRoutes(verifier, chat, chatExt, ac).install(this)
                ImagesRoutes(verifier, images, accessControl = ac, chat = chat).install(this)
            }
        }

        // 1. BugReportRoutes: anonymous & non-member cannot enumerate or submit to private project 'secret'
        val stageResp = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(StageBugReportReq(project = "secret", title = "Probe", description = "Test")))
        }
        assertEquals(HttpStatusCode.Created, stageResp.status)
        val stageObj = CoreJson.parseToJsonElement(stageResp.bodyAsText()).jsonObject
        val tok = stageObj["token"]!!.jsonPrimitive.content
        assertEquals("https://dittospace.example/report/$tok", stageObj["url"]!!.jsonPrimitive.content)

        val anonView = client.get("/api/reports/stage/$tok")
        assertEquals(HttpStatusCode.OK, anonView.status)
        val anonObj = CoreJson.parseToJsonElement(anonView.bodyAsText()).jsonObject
        val anonProjects = anonObj["projects"]!!.jsonArray.toString()
        assertFalse(anonProjects.contains("secret", ignoreCase = true), "Anonymous report preview must not leak private project in projects list: $anonProjects")
        assertEquals("false", anonObj["can_submit"]?.jsonPrimitive?.content)

        val bobSubmitSecret = client.post("/api/reports/stage/$tok/submit") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"secret"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, bobSubmitSecret.status)
        assertTrue(bobSubmitSecret.bodyAsText().contains("unknown project"))

        // 2. Private-project chat channel is hidden and 403 for non-member bob
        val bobChans = client.get("/api/chat/channels") { cookie("__session", "bob") }
        assertFalse(bobChans.bodyAsText().contains("secret-chat"), "Private-project channel must not be listed for bob")
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/chat/channels/secret-chat/messages") { cookie("__session", "bob") }.status)

        // 3. 1-on-1 DM owners cannot be mutated even by participant erin
        val dmMutate = client.patch("/api/chat/channels/${dm.id}") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"owners":["erin","bob","charlie"]}""")
        }
        assertEquals(HttpStatusCode.Forbidden, dmMutate.status)

        // 4. Non-recipient charlie cannot mark bob's announcement read/ack
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/announcements/${ann.id}/read") {
                cookie("__session", "charlie")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/announcements/${ann.id}/ack") {
                cookie("__session", "charlie")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }.status,
        )

        // 5. Chat image upload into another user's DM is rejected
        val hijackImg = client.post("/api/chat/channels/${dm.id}/images") {
            cookie("__session", "charlie")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Forbidden, hijackImg.status)

        // 6. IPv4/IPv6 public IP literal & DNS rebinding validators
        for (privIp in listOf("127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "::1", "::", "::ffff:127.0.0.1", "::ffff:169.254.169.254", "fc00::1", "fd12::1", "fe80::1", "ff02::1")) {
            assertFalse(SecurityValidators.isPublicIpLiteral(privIp), "Expected non-public IP: $privIp")
        }
        for (pubIp in listOf("93.184.216.34", "8.8.8.8", "1.1.1.1", "2606:2800:220:1:248:1893:25c8:1946")) {
            assertTrue(SecurityValidators.isPublicIpLiteral(pubIp), "Expected public IP: $pubIp")
        }
        assertTrue(SecurityValidators.verifyPublicDnsResolution("https://cdn.example.com/a.png") { listOf("93.184.216.34") })
        assertFalse(SecurityValidators.verifyPublicDnsResolution("https://rebind.example.com/a.png") { listOf("93.184.216.34", "127.0.0.1") })
        assertFalse(SecurityValidators.verifyPublicDnsResolution("https://empty.example.com/a.png") { emptyList() })
    }
}
