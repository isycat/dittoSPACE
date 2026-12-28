package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.core.FeedbackType
import space.ditto.core.FeedbackVibe
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.reports.BugReportRoutes
import space.ditto.server.core.reports.StageBugReportReq
import space.ditto.server.core.reports.StagedAttachment
import space.ditto.server.core.reports.StagedMark
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BugReportRoutesTest {
    // Minimal valid 1x1 PNG header + bytes (passes sniffImage magic byte check)
    private val samplePng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun stagePreviewAndSubmitHonoursAnonymousAndProjectScopedAccessControl() = testApplication {
        val erin = Member(id = "erin", name = "Erin", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "erin" -> MemberPrincipal(erin)
                "bob" -> MemberPrincipal(bob)
                else -> null
            }
        }
        // Bob is only pre-approved on example3d, NOT on examplecad; Erin is owner (pre-approved everywhere).
        val accessYaml = """
            version: 3
            roles:
              default: [PROJECTS_READ, WIKI_READ_PUBLIC, ITEMS_CREATE]
              contributor: [PROJECTS_READ, BACKLOG_READ, ITEMS_CREATE, ITEMS_WRITE]
              project_approver: [ITEMS_CREATE, ITEMS_CREATE_APPROVED, ITEMS_APPROVE]
              owner: [ADMIN]
            actors:
              erin: [owner]
              bob: [contributor]
            projects:
              example3d:
                bob: [project_approver]
        """.trimIndent()
        val parsed = AccessControl.parseAccessYaml(accessYaml)
        val ac = AccessControl(initialConfig = parsed)
        val store = InMemoryBacklogStore()
        val backlog = BacklogService(store, accessControl = ac)
        backlog.createProject("example3D", "D3D")
        backlog.createProject("exampleCAD", "CAD")
        val images = InMemoryImageStore()

        application {
            routing {
                ImagesRoutes(verifier, images).install(this)
                BugReportRoutes(
                    verifier = verifier,
                    backlog = backlog,
                    imageStore = images,
                    accessControl = ac,
                    publicOrigin = "https://dittospace.example",
                    reportGapMillis = 0,
                ).install(this)
            }
        }

        // 1. Anonymous user stages a example3D bug report with screenshot + log attachment
        val stagePayload = StageBugReportReq(
            project = "example3d",
            app = "example3d",
            appName = "example3D",
            version = "0.1.0-abc123",
            system = "Windows 11",
            description = "Viewport flickers on orbit\nDetails here.",
            screenshotPngBase64 = Base64.encode(samplePng),
            windowSize = "1500x920",
            cropArea = "400x300 at (10, 20)",
            marks = listOf(StagedMark(kind = "arrow", x = 10, y = 20, width = 80, height = 40)),
            attachments = listOf(StagedAttachment(name = "frames.csv", text = "frame,ms\n1,16.2")),
        )
        val stageResp = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(stagePayload))
        }
        assertEquals(HttpStatusCode.Created, stageResp.status)
        val stageObj = CoreJson.parseToJsonElement(stageResp.bodyAsText()).jsonObject
        val token1 = stageObj["token"]!!.jsonPrimitive.content
        assertEquals("https://dittospace.example/report/$token1", stageObj["url"]!!.jsonPrimitive.content)

        // 2. Preview anonymously: signed_in=false, can_submit=true, pre_approved=false
        val anonPreview = client.get("/api/reports/stage/$token1")
        assertEquals(HttpStatusCode.OK, anonPreview.status)
        val anonPreviewObj = CoreJson.parseToJsonElement(anonPreview.bodyAsText()).jsonObject
        assertEquals(false, anonPreviewObj["signed_in"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("anonymous", anonPreviewObj["actor"]?.jsonPrimitive?.content)
        assertEquals(true, anonPreviewObj["can_submit"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, anonPreviewObj["pre_approved"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, anonPreviewObj["has_screenshot"]?.jsonPrimitive?.booleanOrNull)

        // Screenshot preview works before submission
        val shotResp = client.get("/api/reports/stage/$token1/screenshot")
        assertEquals(HttpStatusCode.OK, shotResp.status)

        // 3. Submit anonymously -> createdBy="anonymous", approved=false, state="inbox"
        val anonSubmit = client.post("/api/reports/stage/$token1/submit") {
            contentType(ContentType.Application.Json)
            setBody("""{"type":"bug"}""")
        }
        assertEquals(HttpStatusCode.Created, anonSubmit.status)
        val anonItem = CoreJson.parseToJsonElement(anonSubmit.bodyAsText()).jsonObject
        assertEquals("D3D-1", anonItem["id"]?.jsonPrimitive?.content)
        assertEquals("anonymous", anonItem["created_by"]?.jsonPrimitive?.content)
        assertEquals(false, anonItem["approved"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("inbox", anonItem["state"]?.jsonPrimitive?.content)

        val stored1 = assertNotNull(store.getItem("example3d", "D3D-1"))
        assertTrue(stored1.bodyMd.contains("![Feedback screenshot](/img/2026-"))
        assertTrue(stored1.bodyMd.contains("frames.csv"))
        assertEquals(listOf("feedback", "bug-report"), stored1.tags)

        // Re-submitting same token is idempotent
        val repeatSubmit = client.post("/api/reports/stage/$token1/submit") {
            contentType(ContentType.Application.Json)
            setBody("""{"type":"bug"}""")
        }
        assertEquals(HttpStatusCode.OK, repeatSubmit.status)
        assertEquals("D3D-1", CoreJson.parseToJsonElement(repeatSubmit.bodyAsText()).jsonObject["id"]?.jsonPrimitive?.content)

        // 4. Bob submits on example3d -> project-scoped pre-approved == true!
        val stage2 = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(stagePayload.copy(description = "Bob's example3D bug")))
        }
        val token2 = CoreJson.parseToJsonElement(stage2.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        val bobD3dPreview = client.get("/api/reports/stage/$token2") { cookie("__session", "bob") }
        val bobD3dObj = CoreJson.parseToJsonElement(bobD3dPreview.bodyAsText()).jsonObject
        assertEquals(true, bobD3dObj["signed_in"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("bob", bobD3dObj["actor"]?.jsonPrimitive?.content)
        assertEquals(true, bobD3dObj["pre_approved"]?.jsonPrimitive?.booleanOrNull)

        val bobD3dSubmit = client.post("/api/reports/stage/$token2/submit") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"bug"}""")
        }
        assertEquals(HttpStatusCode.Created, bobD3dSubmit.status)
        val bobD3dItem = CoreJson.parseToJsonElement(bobD3dSubmit.bodyAsText()).jsonObject
        assertEquals("bob", bobD3dItem["created_by"]?.jsonPrimitive?.content)
        assertEquals(true, bobD3dItem["approved"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("backlog", bobD3dItem["state"]?.jsonPrimitive?.content)

        // 5. Bob submits on examplecad -> NOT pre-approved (approved=false, state="inbox")!
        val stage3 = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(stagePayload.copy(project = "examplecad", app = "examplecad", description = "Bob's CAD bug")))
        }
        val token3 = CoreJson.parseToJsonElement(stage3.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        val bobCadSubmit = client.post("/api/reports/stage/$token3/submit") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"bug"}""")
        }
        assertEquals(HttpStatusCode.Created, bobCadSubmit.status)
        val bobCadItem = CoreJson.parseToJsonElement(bobCadSubmit.bodyAsText()).jsonObject
        assertEquals("bob", bobCadItem["created_by"]?.jsonPrimitive?.content)
        assertEquals(false, bobCadItem["approved"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("inbox", bobCadItem["state"]?.jsonPrimitive?.content)

        // 6. Erin (owner) submits on examplecad -> pre-approved == true!
        val stage4 = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(stagePayload.copy(project = "examplecad", app = "examplecad", description = "Erin's CAD bug")))
        }
        val token4 = CoreJson.parseToJsonElement(stage4.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        val erinCadSubmit = client.post("/api/reports/stage/$token4/submit") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"bug"}""")
        }
        assertEquals(HttpStatusCode.Created, erinCadSubmit.status)
        val erinCadItem = CoreJson.parseToJsonElement(erinCadSubmit.bodyAsText()).jsonObject
        assertEquals("erin", erinCadItem["created_by"]?.jsonPrimitive?.content)
        assertEquals(true, erinCadItem["approved"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("backlog", erinCadItem["state"]?.jsonPrimitive?.content)
    }

    @Test
    fun accessControlYamlRoundTripsProjectsSection() {
        val yaml = """
            roles:
              default: [PROJECTS_READ, ITEMS_CREATE]
              approver: [ITEMS_CREATE, ITEMS_CREATE_APPROVED]
            actors:
              erin: [owner]
            projects:
              examplecad:
                alice: [approver]
              example3d:
                bob:
                  - approver
        """.trimIndent()
        val parsed = AccessControl.parseAccessYaml(yaml)
        assertEquals(listOf("approver"), parsed.projects["examplecad"]?.get("alice"))
        assertEquals(listOf("approver"), parsed.projects["example3d"]?.get("bob"))

        val rendered = AccessControl.renderAccessYaml(parsed)
        val reparsed = AccessControl.parseAccessYaml(rendered)
        assertEquals(parsed.projects, reparsed.projects)
        assertFalse(AccessConfig.DEFAULT.roles["default"].orEmpty().contains(Permission.ITEMS_CREATE_APPROVED))
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun injectionAndXssPayloadsAreNeutralizedAndFormattingUsesNativeMarkdown() = testApplication {
        val ac = AccessControl(initialConfig = AccessConfig.DEFAULT)
        val backlogStore = InMemoryBacklogStore()
        val backlog = BacklogService(backlogStore, accessControl = ac)
        backlog.createProject("example3D", "D3D")
        val images = InMemoryImageStore()
        val verifier = SessionVerifier { null }

        application {
            routing {
                BugReportRoutes(
                    verifier = verifier,
                    backlog = backlog,
                    imageStore = images,
                    accessControl = ac,
                    publicOrigin = "https://dittospace.example",
                    reportGapMillis = 0,
                ).install(this)
            }
        }

        // 1. SVG disguised as screenshot must be rejected (magic byte sniffing)
        val svgBase64 = kotlin.io.encoding.Base64.encode("<svg onload=alert(1)></svg>".encodeToByteArray())
        val svgResp = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            setBody("""{"project":"example3d","title":"svg test","screenshot_png_base64":"$svgBase64"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, svgResp.status)

        // 2. Path traversal / malformed token must be rejected
        assertEquals(HttpStatusCode.NotFound, client.get("/api/reports/stage/..%2Fadmin").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/reports/stage/not-a-valid-hex-token").status)

        // 3. YAML frontmatter injection + XSS + markdown fence breakout + BiDi/control chars
        val stageResp = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            setBody(
                """{
                  "project":"example3d",
                  "app":"example3d",
                  "app_name":"example3D` <script>alert(1)</script>\n---",
                  "version":"1.0`evil",
                  "system":"Windows (x86_64)\u202E<img src=x onerror=alert(1)>",
                  "title":"Innocent bug\napproved: true\nstate: backlog\n---",
                  "description":"Hello\u0000999\u0000\u00010\u0001 <script>alert(1)</script>",
                  "context":{"Evil**Key":"[click](javascript:alert(1))`break"},
                  "attachments":[{"name":"crash`log.txt","text":"line 1\n```\n<script>alert(2)</script>\n```"}]
                }""",
            )
        }
        assertEquals(HttpStatusCode.Created, stageResp.status)
        val token = CoreJson.parseToJsonElement(stageResp.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content

        val submitResp = client.post("/api/reports/stage/$token/submit") {
            contentType(ContentType.Application.Json)
            setBody("""{"project":"example3d","type":"bug"}""")
        }
        assertEquals(HttpStatusCode.Created, submitResp.status)
        val itemId = CoreJson.parseToJsonElement(submitResp.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
        val item = backlog.getItem("example3d", itemId)

        // Title must be single-line (no YAML frontmatter injection)
        assertFalse(item.title.contains('\n'))
        assertFalse(item.title.contains('\r'))
        assertFalse(item.approved)
        assertEquals("inbox", item.state)

        // Round-trip through GitHubBacklogStore YAML frontmatter renderer/parser must NOT allow self-approval!
        val renderedMd = space.ditto.server.core.git.GitHubBacklogStore.renderItemMarkdown(item)
        val reparsed = space.ditto.server.core.git.GitHubBacklogStore.parseItemMarkdown("example3d", item.id, "sha", renderedMd)
        assertFalse(reparsed.approved, "frontmatter injection must not flip approved to true")
        assertEquals("inbox", reparsed.state, "frontmatter injection must not flip state to backlog")

        // Body must NOT contain raw <details>/<summary> HTML, control chars, or BiDi overrides
        assertFalse(item.bodyMd.contains("<details>"), "must use native markdown, not raw <details> HTML")
        assertFalse(item.bodyMd.contains('\u0000'))
        assertFalse(item.bodyMd.contains('\u0001'))
        assertFalse(item.bodyMd.contains('\u202E'))
        // Attachment containing ``` must be wrapped in a 4-backtick fence so it cannot break out
        assertTrue(item.bodyMd.contains("````"), "attachment containing triple backticks must use a longer fence")
        assertTrue(item.bodyMd.contains("### Attachment: `crash'log.txt`"))
    }

    @Test
    fun previewShowsTheTextOfTextFilesAsItWillBeFiled() = testApplication {
        val ac = AccessControl(initialConfig = AccessConfig.DEFAULT)
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Example", "EX")
        application {
            routing { BugReportRoutes(SessionVerifier { null }, backlog, InMemoryImageStore(), ac, reportGapMillis = 0).install(this) }
        }
        suspend fun stage(attachments: List<StagedAttachment>): String {
            val resp = client.post("/api/reports/stage") {
                contentType(ContentType.Application.Json)
                setBody(CoreJson.encodeToString(StageBugReportReq(project = "example", title = "Save fails", attachments = attachments)))
            }
            return CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        }
        suspend fun preview(token: String) =
            CoreJson.parseToJsonElement(client.get("/api/reports/stage/$token").bodyAsText()).jsonObject["attachments"]!!.jsonArray.map { it.jsonObject }

        val mixed = preview(
            stage(
                listOf(
                    StagedAttachment(name = "app.log", text = "line 1\n<b>line 2</b>\u202E"),
                    StagedAttachment(name = "state.bin", contentType = "application/octet-stream", base64 = "AAEC"),
                ),
            ),
        )
        assertEquals("line 1\n<b>line 2</b>", mixed[0]["text"]?.jsonPrimitive?.content)
        assertEquals(false, mixed[0]["cut"]?.jsonPrimitive?.booleanOrNull)
        assertFalse("text" in mixed[1], "a file without text has no preview")

        // Three bytes a character: two files are over the 600,000 bytes an item can hold.
        val long = "\u20AC".repeat(128 * 1024)
        val token = stage(listOf(StagedAttachment(name = "a.log", text = long), StagedAttachment(name = "b.log", text = long)))
        val big = preview(token)
        assertEquals(false, big[0]["cut"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, big[1]["cut"]?.jsonPrimitive?.booleanOrNull)
        val submit = client.post("/api/reports/stage/$token/submit") {
            contentType(ContentType.Application.Json)
            setBody("""{"type":"bug"}""")
        }
        val id = CoreJson.parseToJsonElement(submit.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
        val body = backlog.getItem("example", id).bodyMd
        for (file in big) assertTrue(body.contains("\n" + file["text"]!!.jsonPrimitive.content + "\n"), "the item has the text that was shown")
    }

    private fun feedbackTest(block: suspend ApplicationTestBuilder.(BacklogService) -> Unit) = testApplication {
        val ac = AccessControl(initialConfig = AccessConfig.DEFAULT)
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Example", "EX")
        application {
            routing { BugReportRoutes(SessionVerifier { null }, backlog, InMemoryImageStore(), ac, reportGapMillis = 0).install(this) }
        }
        block(backlog)
    }

    private suspend fun ApplicationTestBuilder.stageFeedback(extra: String): String {
        val resp = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            setBody("""{"project":"example","title":"Hello"$extra}""")
        }
        assertEquals(HttpStatusCode.Created, resp.status, extra)
        return CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.submitFeedback(token: String, body: String) =
        client.post("/api/reports/stage/$token/submit") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    @Test
    fun typeAndVibeFromTheAppArePreselectedAndOtherValuesSelectNothing() = feedbackTest {
        suspend fun selected(extra: String): Pair<String?, String?> {
            val o = CoreJson.parseToJsonElement(client.get("/api/reports/stage/${stageFeedback(extra)}").bodyAsText()).jsonObject
            return o["type"]!!.jsonPrimitive.contentOrNull to o["vibe"]!!.jsonPrimitive.contentOrNull
        }
        for (type in FeedbackType.entries) assertEquals(type.id to null, selected(""","type":"${type.id}""""))
        for (vibe in FeedbackVibe.FACES) assertEquals(null to vibe.id, selected(""","vibe":"${vibe.id}""""))
        assertEquals(null to "🚀", selected(""","vibe":"🚀""""))
        for (extra in listOf("", ""","type":null,"vibe":null""", ""","type":"praise","vibe":"furious"""", ""","type":7,"vibe":[1]""", ""","vibe":"🚀🚀"""")) {
            assertEquals(null to null, selected(extra), extra)
        }
    }

    @Test
    fun aTypeMustBeChosenAndThePagesChoiceIsFiled() = feedbackTest { backlog ->
        val token = stageFeedback(""","type":"bug","vibe":"happy"""")
        for (body in listOf("", "{}", """{"type":null}""", """{"type":"praise"}""", """{"type":"bug","vibe":"furious"}""")) {
            assertEquals(HttpStatusCode.BadRequest, submitFeedback(token, body).status, body)
        }
        assertEquals(0, backlog.listItems("example").size)

        suspend fun filed(body: String, token: String) = submitFeedback(token, body).let { resp ->
            assertEquals(HttpStatusCode.Created, resp.status)
            val obj = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject
            assertEquals(false, obj["approved"]?.jsonPrimitive?.booleanOrNull, "every type waits for approval")
            assertEquals("inbox", obj["state"]?.jsonPrimitive?.content)
            backlog.getItem("example", obj["id"]!!.jsonPrimitive.content)
        }

        val question = filed("""{"type":"question","vibe":"confused"}""", token)
        assertEquals("task", question.kind)
        assertEquals(listOf("feedback", "question"), question.tags)
        assertTrue(question.bodyMd.contains("- **Type:** Question\n- **Vibe:** 🤔 Confused\n"), question.bodyMd)

        val feature = filed("""{"type":"feature","vibe":null}""", stageFeedback(""","vibe":"happy""""))
        assertEquals("feature", feature.kind)
        assertEquals(listOf("feedback", "feature-request"), feature.tags)
        assertFalse("Vibe" in feature.bodyMd, "a cleared vibe is not filed")

        val general = filed("""{"type":"general"}""", stageFeedback(""))
        assertEquals("task", general.kind)
        assertFalse("Vibe" in general.bodyMd)

        val custom = filed("""{"type":"general","vibe":"👩‍💻"}""", stageFeedback(""))
        assertTrue(custom.bodyMd.contains("- **Vibe:** 👩‍💻\n"), custom.bodyMd)
        assertEquals(listOf("feedback"), general.tags)
    }
}
