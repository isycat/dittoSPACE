package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.CoreServerConfig
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiService
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class AiSecurityHardeningTest {
    private val validPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    @Test
    fun oauthHardeningEnforcesAdminAuthzRedirectAllowlistClientBindingAndCsprng() = testApplication {
        val owner = Member(id = "erin", name = "Erin", role = "owner")
        val member = Member(id = "bob", name = "Bob", role = "contributor")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "erin" -> MemberPrincipal(owner)
                "bob" -> MemberPrincipal(member)
                else -> null
            }
        }
        val fixedNow = 1_700_000_000_000L
        val oauth = OAuthServer(
            sessionVerifier = verifier,
            nowMillis = { fixedNow },
            accessControl = AccessControl(),
        )
        application {
            configureCoreServer(CoreServerConfig(version = "oauth-sec"))
            routing { oauth.install(this) }
        }

        // 1. Unsafe redirect_uris rejected at /oauth/register
        for (badUri in listOf("javascript:alert(1)", "data:text/html,xss", "http://evil.example/cb")) {
            val regBad = client.post("/oauth/register") {
                contentType(ContentType.Application.Json)
                setBody("""{"client_name":"evil","redirect_uris":["$badUri"]}""")
            }
            assertEquals(HttpStatusCode.BadRequest, regBad.status, "Should reject redirect_uri: $badUri")
        }

        // 2. Valid loopback client registration succeeds
        val reg1 = client.post("/oauth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"client_name":"mcp-cli","redirect_uris":["http://127.0.0.1:4321/cb"]}""")
        }
        assertEquals(HttpStatusCode.Created, reg1.status)
        val clientId1 = CoreJson.parseToJsonElement(reg1.bodyAsText()).jsonObject["client_id"]!!.jsonPrimitive.content

        val reg2 = client.post("/oauth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"client_name":"mcp-cli-2","redirect_uris":["http://127.0.0.1:4321/cb"]}""")
        }
        assertEquals(HttpStatusCode.Created, reg2.status)
        val clientId2 = CoreJson.parseToJsonElement(reg2.bodyAsText()).jsonObject["client_id"]!!.jsonPrimitive.content
        assertNotEquals(clientId1, clientId2, "CSPRNG client IDs at identical timestamp must be distinct")

        val pkceVerifier = "super-strong-pkce-verifier-string-0123456789abcdef"
        val challenge = OAuthServer.s256Challenge(pkceVerifier)

        // 3. Non-admin member CANNOT mint OAuth authorization codes
        val authForbid = client.post("/oauth/authorize") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"client_id":"$clientId1","redirect_uri":"http://127.0.0.1:4321/cb","code_challenge":"$challenge","coordinator":"ds-ag"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, authForbid.status)

        // 4. Traversal coordinator ID rejected
        val authTrav = client.post("/oauth/authorize") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"client_id":"$clientId1","redirect_uri":"http://127.0.0.1:4321/cb","code_challenge":"$challenge","coordinator":"../members/erin"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, authTrav.status)

        // 5. Missing redirect_uri rejected
        val authNoUri = client.post("/oauth/authorize") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"client_id":"$clientId1","redirect_uri":"","code_challenge":"$challenge","coordinator":"ds-ag"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, authNoUri.status)

        // 6. Valid authorize -> mismatched client_id on /oauth/token rejected
        val authOk = client.post("/oauth/authorize") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"client_id":"$clientId1","redirect_uri":"http://127.0.0.1:4321/cb","code_challenge":"$challenge","coordinator":"ds-ag"}""")
        }
        assertEquals(HttpStatusCode.OK, authOk.status)
        val code1 = CoreJson.parseToJsonElement(authOk.bodyAsText()).jsonObject["code"]!!.jsonPrimitive.content

        val wrongClient = client.post("/oauth/token") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("grant_type=authorization_code&code=$code1&code_verifier=$pkceVerifier&client_id=$clientId2&redirect_uri=http%3A%2F%2F127.0.0.1%3A4321%2Fcb")
        }
        assertEquals(HttpStatusCode.BadRequest, wrongClient.status)

        // Missing client_id or mismatched redirect_uri also rejected
        val authOk2 = client.post("/oauth/authorize") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"client_id":"$clientId1","redirect_uri":"http://127.0.0.1:4321/cb","code_challenge":"$challenge","coordinator":"ds-ag"}""")
        }
        val code2 = CoreJson.parseToJsonElement(authOk2.bodyAsText()).jsonObject["code"]!!.jsonPrimitive.content
        val missingClient = client.post("/oauth/token") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("grant_type=authorization_code&code=$code2&code_verifier=$pkceVerifier")
        }
        assertEquals(HttpStatusCode.BadRequest, missingClient.status)
    }

    @Test
    fun mcpBlocksSsrfSvgUploadsPrivateProjectsTraversalAndCrossCoordSpoofing() = testApplication {
        val owner = Member(id = "erin", name = "Erin", role = "owner")
        val member = Member(id = "bob", name = "Bob", role = "contributor")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "erin" -> MemberPrincipal(owner)
                "bob" -> MemberPrincipal(member)
                else -> null
            }
        }
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(privateProjects = setOf("secret")),
        )
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, accessControl = ac, projectPrivateResolver = { it == "secret" })
        val chatExt = ChatExtensions(chat, chatStore, accessControl = ac)
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Public", "PUB")
        backlog.createProject("Secret", "SEC")
        backlog.createItem("public", "Public item", "erin", actorRole = "owner")
        val secItem = backlog.createItem("secret", "Secret item", "erin", actorRole = "owner")
        val roadmap = RoadmapService()
        roadmap.create("secret", "secret-plan", "Secret Plan", "Now", "", "", "Classified", "erin")
        val wiki = WikiService(InMemoryWikiStore())
        wiki.putPage("secret", "home", "# Secret Wiki", "erin")

        // Create a human DM between erin and bob
        val dm = chatExt.openDm("erin", listOf("bob"), actorRole = "owner")
        chat.postMessage(dm.id, "erin", "private human conversation", actorRole = "owner")

        val mockExternalHttp = HttpClient(MockEngine { req ->
            when (req.url.toString()) {
                "https://cdn.example.com/redirect-to-meta.png" -> respond(
                    content = "",
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "http://169.254.169.254/computeMetadata/v1/"),
                )
                "https://cdn.example.com/evil.svg" -> respond(
                    content = "<svg onload=alert(1)></svg>",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "image/svg+xml"),
                )
                "https://cdn.example.com/ok.png" -> respond(
                    content = validPng,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "image/png"),
                )
                else -> error("SSRF guard failed! Unexpected outbound fetch to: ${req.url}")
            }
        })

        val plugin = AiServerPlugin(
            verifier = verifier,
            mcpAuth = McpAuthenticator { tok ->
                when (tok) {
                    "tok-bot1" -> "bot-1"
                    "tok-bot2" -> "bot-2"
                    else -> null
                }
            },
            companionAuth = CompanionAuthenticator { tok -> if (tok == "comp-1") "dev-1" else null },
            chat = chat,
            chatExtensions = chatExt,
            backlog = backlog,
            roadmap = roadmap,
            wiki = wiki,
            imageStore = InMemoryImageStore(),
            publicOrigin = "https://dittospace.example",
            http = mockExternalHttp,
            accessControl = ac,
            dnsResolver = { host ->
                when (host) {
                    "cdn.example.com" -> listOf("93.184.216.34")
                    "rebind.example.com" -> listOf("127.0.0.1")
                    "meta-rebind.example.com" -> listOf("169.254.169.254")
                    "v6-rebind.example.com" -> listOf("::ffff:169.254.169.254")
                    else -> emptyList()
                }
            },
        )
        plugin.coordinators.register(CoordinatorRecord(id = "bot-1", project = "public", runtime = "antigravity"))
        plugin.coordinators.register(CoordinatorRecord(id = "bot-2", project = "secret", runtime = "claude"))
        plugin.coordinators.pause("bot-1", "admin pause")

        application {
            configureCoreServer(CoreServerConfig(version = "ai-sec"), listOf(plugin))
        }
        startApplication()

        // Trigger a wake on secret project for bot-2 after plugin listener is attached
        chat.createChannel("public", project = "public", owners = listOf("bot-2"), actorRole = "owner")
        chat.postMessage("public", "erin", "@bot-2 check secret", actorRole = "owner")
        val bot2WakeId = plugin.coordinators.pendingFor("bot-2").single().id

        suspend fun mcpTool(token: String, tool: String, args: JsonObject): String {
            val resp = client.post("/mcp") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(
                    CoreJson.encodeToString(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", 1)
                            put("method", "tools/call")
                            put(
                                "params",
                                buildJsonObject {
                                    put("name", tool)
                                    put("arguments", args)
                                },
                            )
                        },
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            return CoreJson.parseToJsonElement(resp.bodyAsText())
                .jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        }

        // 1. SSRF & DNS-rebinding attempts via image_upload_url are blocked BEFORE making outbound requests (and 302 redirects are not followed!)
        for (ssrfUrl in listOf(
            "http://169.254.169.254/computeMetadata/v1/",
            "https://metadata.google.internal/computeMetadata/v1/",
            "https://127.0.0.1/secret.png",
            "http://cdn.example.com/ok.png",
            "https://cdn.example.com/redirect-to-meta.png",
            "https://rebind.example.com/a.png",
            "https://meta-rebind.example.com/a.png",
            "https://v6-rebind.example.com/a.png",
        )) {
            val res = mcpTool("tok-bot1", "image_upload_url", buildJsonObject { put("url", ssrfUrl) })
            assertTrue(res.startsWith("error:"), "Expected SSRF rejection for $ssrfUrl, got: $res")
        }

        // 2. SVG upload via image_upload, image_upload_url, and project_set_icon is strictly rejected
        val svgB64 = Base64.encode("<svg onload=alert(1)></svg>".encodeToByteArray())
        val upSvg = mcpTool(
            "tok-bot1",
            "image_upload",
            buildJsonObject { put("data_base64", svgB64); put("content_type", "image/png") },
        )
        assertTrue(upSvg.startsWith("error:"), "Fake-PNG SVG upload must be rejected: $upSvg")

        val upSvgUrl = mcpTool("tok-bot1", "image_upload_url", buildJsonObject { put("url", "https://cdn.example.com/evil.svg") })
        assertTrue(upSvgUrl.startsWith("error:"), "Remote SVG upload must be rejected: $upSvgUrl")

        val badIcon = mcpTool(
            "tok-bot1",
            "project_set_icon",
            buildJsonObject { put("project", "public"); put("icon", "javascript:alert(1)") },
        )
        assertTrue(badIcon.startsWith("error:"), "javascript: project icon must be rejected: $badIcon")

        // 3. Private project isolation across MCP project_list, task_list, task_get, roadmap_list, wiki_get
        val projList = mcpTool("tok-bot1", "project_list", JsonObject(emptyMap()))
        assertFalse(projList.contains("secret"), "Private project must not appear in MCP project_list: $projList")

        val taskList = mcpTool("tok-bot1", "task_list", JsonObject(emptyMap()))
        assertFalse(taskList.contains("Secret item"), "Private project items must not appear in MCP task_list: $taskList")

        val taskGetSecret = mcpTool("tok-bot1", "task_get", buildJsonObject { put("project", "secret"); put("id", secItem.id) })
        assertTrue(taskGetSecret.startsWith("error:"), "bot-1 must not read private project item: $taskGetSecret")

        val rmSecret = mcpTool("tok-bot1", "roadmap_list", buildJsonObject { put("project", "secret") })
        assertTrue(rmSecret.startsWith("error:"), "bot-1 must not read private roadmap: $rmSecret")

        val wikiSecret = mcpTool("tok-bot1", "wiki_get", buildJsonObject { put("space", "secret"); put("path", "home") })
        assertTrue(wikiSecret.startsWith("error:"), "bot-1 must not read private wiki: $wikiSecret")

        // 4. Path traversal in task_get and wake_error rejected
        val travTask = mcpTool("tok-bot1", "task_get", buildJsonObject { put("project", ".."); put("id", "config/members.yaml?x=1") })
        assertTrue(travTask.startsWith("error:"), "Traversal task_get must fail: $travTask")

        val travWake = mcpTool("tok-bot1", "wake_error", buildJsonObject { put("wake_id", "../oauth_tokens/pwn"); put("error", "boom") })
        assertTrue(travWake.startsWith("error:"), "Traversal wake_error must fail: $travWake")

        // 5. MCP chat_search must NOT leak human DMs
        val dmSearch = mcpTool("tok-bot1", "chat_search", buildJsonObject { put("q", "private human") })
        assertEquals("[]", dmSearch, "MCP chat_search must not expose private human DMs")

        // 6. Cross-coordinator wake ack & status tampering blocked; paused coordinator cannot self-unpause
        mcpTool("tok-bot1", "wake_error", buildJsonObject { put("wake_id", bot2WakeId); put("coordinator", "bot-2"); put("error", "hijack") })
        assertEquals(1, plugin.coordinators.pendingFor("bot-2").size, "bot-1 must not ack bot-2's wake")

        mcpTool("tok-bot1", "agent_status", buildJsonObject { put("coordinator", "bot-2"); put("status", "hijacked") })
        val bot2Status = mcpTool("tok-bot2", "agent_status", JsonObject(emptyMap()))
        assertFalse(bot2Status.contains("hijacked"), "bot-1 must not overwrite bot-2's status: $bot2Status")

        mcpTool("tok-bot1", "register", buildJsonObject { put("project", "public") })
        assertTrue(plugin.coordinators.get("bot-1")!!.paused, "Paused coordinator must not self-unpause via register")

        // 7. WWW-Authenticate header strips unsafe {rt} injection
        val unauthInj = client.post("/mcp/evil%22realm%3D%22pwn") {
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauthInj.status)
        val wwwAuth = unauthInj.headers[HttpHeaders.WWWAuthenticate].orEmpty()
        assertFalse(wwwAuth.contains("realm"), "WWW-Authenticate must not reflect injected quotes/params: $wwwAuth")

        // 8. Non-admin member cannot pause/resume coordinators, and GET /api/deliveries hides private-project wakes
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/coordinators/bot-1/pause") {
                cookie("__session", "bob")
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"dos"}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/coordinators/bot-1/resume") {
                cookie("__session", "bob")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }.status,
        )
        val bobDelivs = client.get("/api/deliveries") { cookie("__session", "bob") }
        assertEquals(HttpStatusCode.OK, bobDelivs.status)
        assertFalse(bobDelivs.bodyAsText().contains("check secret"), "Private-project coordinator wake must be hidden from bob")

        // 9. Companion device spoofing & cross-device coordinator access rejected
        val spoofDev = client.post("/companion/presence") {
            header(HttpHeaders.Authorization, "Bearer comp-1")
            contentType(ContentType.Application.Json)
            setBody("""{"device":"other-victim-device","label":"spoof"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, spoofDev.status)

        val compCoords = client.get("/companion/coordinators") {
            header(HttpHeaders.Authorization, "Bearer comp-1")
        }
        assertEquals(HttpStatusCode.OK, compCoords.status)
        assertFalse(compCoords.bodyAsText().contains("bot-2"), "Companion must not list coordinators belonging to other devices")

        val spoofAck = client.post("/companion/ack") {
            header(HttpHeaders.Authorization, "Bearer comp-1")
            contentType(ContentType.Application.Json)
            setBody("""{"wake_id":"$bot2WakeId","coordinator":"bot-2"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, spoofAck.status)

        // 10. MCP register/chat_join/claim_acquire cannot attach to or probe private project 'secret'
        val regSecret = mcpTool("tok-bot1", "register", buildJsonObject { put("project", "secret") })
        assertTrue(regSecret.startsWith("error:"), "bot-1 must not register onto private project: $regSecret")

        chat.createChannel("secret-room", project = "secret", owners = listOf("erin"), actorRole = "owner")
        val joinSecret = mcpTool("tok-bot1", "chat_join", buildJsonObject { put("channel", "secret-room") })
        assertTrue(joinSecret.startsWith("error:"), "bot-1 must not join private-project channel: $joinSecret")

        val claimSecret = mcpTool("tok-bot1", "claim_acquire", buildJsonObject { put("id", secItem.id) })
        assertTrue(claimSecret.startsWith("error:"), "bot-1 must not claim private item: $claimSecret")
        assertFalse(claimSecret.contains("secret", ignoreCase = true), "claim_acquire must not leak private project name: $claimSecret")

        // 11. @all in private-project channel must NOT wake unauthorized bot-1
        val beforeBot1Pending = plugin.coordinators.pendingFor("bot-1").size
        chat.postMessage("secret-room", "erin", "@all classified update", actorRole = "owner")
        assertEquals(beforeBot1Pending, plugin.coordinators.pendingFor("bot-1").size, "@all in private channel must not wake unauthorized coordinator")

        // 12. GET /api/coordinators hides private-project coordinator bot-2 from bob
        val bobCoords = client.get("/api/coordinators") { cookie("__session", "bob") }
        assertEquals(HttpStatusCode.OK, bobCoords.status)
        assertFalse(bobCoords.bodyAsText().contains("bot-2"), "Private-project coordinator must be hidden from bob: ${bobCoords.bodyAsText()}")

        // 13. MCP announcement_ack enforces robot role (non-recipient robot cannot ack another recipient's announcement)
        val secretAnn = chatExt.createAnnouncement(
            author = "erin",
            kind = "info",
            text = "Only for bot-2",
            recipients = listOf("bot-2"),
        )
        val bot1Ack = mcpTool("tok-bot1", "announcement_ack", buildJsonObject { put("id", secretAnn.id) })
        assertTrue(bot1Ack.startsWith("error:"), "Non-recipient robot must not ack announcement: $bot1Ack")
        val bot2Ack = mcpTool("tok-bot2", "announcement_ack", buildJsonObject { put("id", secretAnn.id) })
        assertEquals("acked ${secretAnn.id}", bot2Ack)
    }

    @Test
    fun peopleApproveAtTheMainAddressAndProgramsKeepTheirs() = testApplication {
        val owner = Member(id = "erin", name = "Erin", role = "owner")
        val verifier = SessionVerifier { tok -> if (tok == "erin") MemberPrincipal(owner) else null }
        val oauth = OAuthServer(verifier, publicOrigin = "https://old.example.org", webOrigin = "https://example.com/space")
        application {
            configureCoreServer(CoreServerConfig())
            routing { oauth.install(this) }
        }
        val http = createClient { followRedirects = false }
        val cb = "https://claude.ai/api/mcp/auth_callback"
        val reg = http.post("/oauth/register") { contentType(ContentType.Application.Json); setBody("""{"client_name":"Robot","redirect_uris":["$cb"]}""") }
        val id = CoreJson.parseToJsonElement(reg.bodyAsText()).jsonObject["client_id"]!!.jsonPrimitive.content
        val challenge = OAuthServer.s256Challenge("verifier_abcdefghijklmnopqrstuvwxyz_0123456789_ABCDEF")
        val asked = "/space/oauth/authorize?response_type=code&client_id=$id&redirect_uri=$cb&code_challenge=$challenge&code_challenge_method=S256&resource=https://old.example.org/mcp/robot-1"

        val stranger = http.get(asked).bodyAsText()
        assertTrue("""href="https://example.com/space/?next=""" in stranger, stranger)
        val page = http.get(asked) { cookie("__session", "erin") }.bodyAsText()
        assertTrue("""action="/space/oauth/authorize"""" in page && """value="robot-1"""" in page, page)

        suspend fun approve(from: String) = http.post("/space/oauth/authorize") {
            cookie("__session", "erin")
            header("Origin", from)
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("client_id=$id&redirect_uri=$cb&code_challenge=$challenge&runtime=robot-1")
        }
        assertEquals(HttpStatusCode.Forbidden, approve("https://evil.example").status)
        for (from in listOf("https://example.com", "https://old.example.org")) {
            val done = approve(from)
            assertEquals(HttpStatusCode.Found, done.status, from)
            assertTrue("old.example.org" in done.headers[HttpHeaders.Location].orEmpty().substringAfter("iss=", ""), "the issuer that the program knows")
        }
    }

    @Test
    fun oauthRfc7591RegistrationMetadataAndBrowserConsentFlowWorks() = testApplication {
        val owner = Member(id = "erin", name = "Erin", role = "owner")
        val verifier = SessionVerifier { tok -> if (tok == "erin") MemberPrincipal(owner) else null }
        val origin = "https://space.example.test"
        val oauth = OAuthServer(verifier, publicOrigin = origin)
        val meta = OAuthMetadataRoutes(publicOrigin = origin)
        application {
            configureCoreServer(CoreServerConfig(version = "oauth-dcr"))
            routing {
                meta.install(this)
                oauth.install(this)
            }
        }

        // 1. Per-runtime Protected Resource Metadata returns the exact /mcp/{rt} resource URL
        val prmRt = client.get("/.well-known/oauth-protected-resource/mcp/claude-1")
        assertEquals(HttpStatusCode.OK, prmRt.status)
        val prmJson = CoreJson.parseToJsonElement(prmRt.bodyAsText()).jsonObject
        assertEquals("$origin/mcp/claude-1", prmJson["resource"]?.jsonPrimitive?.content)

        // 2. RFC 7591 DCR MUST echo back redirect_uris, grant_types, response_types, client_id_issued_at
        val cb = "https://claude.ai/api/mcp/auth_callback"
        val reg = client.post("/oauth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"client_name":"Claude","redirect_uris":["$cb"]}""")
        }
        assertEquals(HttpStatusCode.Created, reg.status)
        val regObj = CoreJson.parseToJsonElement(reg.bodyAsText()).jsonObject
        val clientId = regObj["client_id"]!!.jsonPrimitive.content
        val echoedRedirects = regObj["redirect_uris"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        assertEquals(listOf(cb), echoedRedirects, "POST /oauth/register MUST echo redirect_uris per RFC 7591")
        assertEquals("none", regObj["token_endpoint_auth_method"]?.jsonPrimitive?.content)
        assertTrue(regObj["client_id_issued_at"] != null)

        // 3. Browser GET /oauth/authorize renders Material 3 consent HTML with runtime hint pre-filled
        val pkceVerifier = "verifier_abcdefghijklmnopqrstuvwxyz_0123456789_ABCDEF"
        val challenge = OAuthServer.s256Challenge(pkceVerifier)
        val noRedirectClient = createClient { followRedirects = false }
        val getConsent = noRedirectClient.get(
            "/oauth/authorize?response_type=code&client_id=$clientId&redirect_uri=https%3A%2F%2Fclaude.ai%2Fapi%2Fmcp%2Fauth_callback&code_challenge=$challenge&code_challenge_method=S256&state=st123&resource=https%3A%2F%2Fspace.example.test%2Fmcp%2Fclaude-1",
        ) {
            cookie("__session", "erin")
        }
        assertEquals(HttpStatusCode.OK, getConsent.status)
        val consentHtml = getConsent.bodyAsText()
        assertTrue(consentHtml.contains("Approve"), "Consent HTML should render Approve button")
        assertTrue(consentHtml.contains("value=\"claude-1\""), "Consent HTML should pre-fill runtime hint from resource")

        // 4. Browser form POST /oauth/authorize issues code and 302-redirects to redirect_uri with state + iss
        val postConsent = noRedirectClient.post("/oauth/authorize") {
            cookie("__session", "erin")
            header("Sec-Fetch-Site", "same-origin")
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("client_id=$clientId&redirect_uri=https%3A%2F%2Fclaude.ai%2Fapi%2Fmcp%2Fauth_callback&code_challenge=$challenge&state=st123&resource=https%3A%2F%2Fspace.example.test%2Fmcp%2Fclaude-1&runtime=claude-1")
        }
        assertEquals(HttpStatusCode.Found, postConsent.status)
        val loc = postConsent.headers[HttpHeaders.Location].orEmpty()
        assertTrue(loc.startsWith("$cb?"), "Expected redirect to $cb, got $loc")
        assertTrue(loc.contains("state=st123"), "Expected state=st123 in $loc")
        val issuedCode = loc.substringAfter("code=").substringBefore("&")
        assertTrue(issuedCode.startsWith("code_"), "Expected code_ prefix, got $issuedCode")

        // 5. Exchange code for access + refresh token
        val tokResp = client.post("/oauth/token") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("grant_type=authorization_code&code=$issuedCode&code_verifier=$pkceVerifier&client_id=$clientId&redirect_uri=https%3A%2F%2Fclaude.ai%2Fapi%2Fmcp%2Fauth_callback")
        }
        assertEquals(HttpStatusCode.OK, tokResp.status)
        val tokObj = CoreJson.parseToJsonElement(tokResp.bodyAsText()).jsonObject
        val accessTok = tokObj["access_token"]!!.jsonPrimitive.content
        assertEquals("claude-1", oauth.authenticate(accessTok))

        // 6. Claude CIMD flow (exact client_id URL Claude sends when client_id_metadata_document_supported=true)
        val cimdGet = noRedirectClient.get(
            "/oauth/authorize?response_type=code&client_id=https%3A%2F%2Fclaude.ai%2Foauth%2Fmcp-oauth-client-metadata&redirect_uri=https%3A%2F%2Fclaude.ai%2Fapi%2Fmcp%2Fauth_callback&code_challenge=$challenge&code_challenge_method=S256&state=cimd1&resource=https%3A%2F%2Fspace.example.test%2Fmcp%2Fclaude-1&scope=offline_access",
        ) {
            cookie("__session", "erin")
        }
        assertEquals(HttpStatusCode.OK, cimdGet.status, "Claude CIMD GET /oauth/authorize must succeed: ${cimdGet.bodyAsText()}")
        assertTrue(cimdGet.bodyAsText().contains("Connect Claude"))
        val cimdPost = noRedirectClient.post("/oauth/authorize") {
            cookie("__session", "erin")
            header("Sec-Fetch-Site", "same-origin")
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("client_id=https%3A%2F%2Fclaude.ai%2Foauth%2Fmcp-oauth-client-metadata&redirect_uri=https%3A%2F%2Fclaude.ai%2Fapi%2Fmcp%2Fauth_callback&code_challenge=$challenge&state=cimd1&resource=https%3A%2F%2Fspace.example.test%2Fmcp%2Fclaude-1&runtime=claude-1")
        }
        assertEquals(HttpStatusCode.Found, cimdPost.status)
        val cimdCode = cimdPost.headers[HttpHeaders.Location]!!.substringAfter("code=").substringBefore("&")
        val cimdTok = client.post("/oauth/token") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("grant_type=authorization_code&code=$cimdCode&code_verifier=$pkceVerifier&client_id=https%3A%2F%2Fclaude.ai%2Foauth%2Fmcp-oauth-client-metadata&redirect_uri=https%3A%2F%2Fclaude.ai%2Fapi%2Fmcp%2Fauth_callback")
        }
        assertEquals(HttpStatusCode.OK, cimdTok.status)
        val cimdAccess = CoreJson.parseToJsonElement(cimdTok.bodyAsText()).jsonObject["access_token"]!!.jsonPrimitive.content
        assertEquals("claude-1", oauth.authenticate(cimdAccess))
    }
}
