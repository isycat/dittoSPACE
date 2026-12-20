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
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
        val ella = Member(id = "ella", name = "Ella", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "member")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "ella" -> MemberPrincipal(ella)
                "bob" -> MemberPrincipal(bob)
                else -> null
            }
        }
        // Bob is only pre-approved on ditto3d, NOT on dittocad; Ella is owner (pre-approved everywhere).
        val accessYaml = """
            roles:
              default: [PROJECTS_READ, WIKI_READ_PUBLIC, ITEMS_CREATE]
              member: [PROJECTS_READ, BACKLOG_READ, ITEMS_CREATE, ITEMS_WRITE]
              project_approver: [ITEMS_CREATE, ITEMS_CREATE_APPROVED, ITEMS_APPROVE]
              owner: [ADMIN]
            actors:
              ella: [owner]
              bob: [member]
            projects:
              ditto3d:
                bob: [project_approver]
        """.trimIndent()
        val parsed = AccessControl.parseAccessYaml(accessYaml)
        val ac = AccessControl(initialConfig = parsed)
        val store = InMemoryBacklogStore()
        val backlog = BacklogService(store, accessControl = ac)
        backlog.createProject("ditto3D", "D3D")
        backlog.createProject("dittoCAD", "CAD")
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
                ).install(this)
            }
        }

        // 1. Anonymous user stages a ditto3D bug report with screenshot + log attachment
        val stagePayload = StageBugReportReq(
            project = "ditto3d",
            app = "ditto3d",
            appName = "ditto3D",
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

        // 3. Submit anonymously -> createdBy="anonymous", approved=false, state="triage"
        val anonSubmit = client.post("/api/reports/stage/$token1/submit") {
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Created, anonSubmit.status)
        val anonItem = CoreJson.parseToJsonElement(anonSubmit.bodyAsText()).jsonObject
        assertEquals("D3D-1", anonItem["id"]?.jsonPrimitive?.content)
        assertEquals("anonymous", anonItem["created_by"]?.jsonPrimitive?.content)
        assertEquals(false, anonItem["approved"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("triage", anonItem["state"]?.jsonPrimitive?.content)

        val stored1 = assertNotNull(store.getItem("ditto3d", "D3D-1"))
        assertTrue(stored1.bodyMd.contains("![Bug report screenshot](/img/2026-"))
        assertTrue(stored1.bodyMd.contains("frames.csv"))
        assertEquals(listOf("bug-report"), stored1.tags)

        // Re-submitting same token is idempotent
        val repeatSubmit = client.post("/api/reports/stage/$token1/submit") {
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.OK, repeatSubmit.status)
        assertEquals("D3D-1", CoreJson.parseToJsonElement(repeatSubmit.bodyAsText()).jsonObject["id"]?.jsonPrimitive?.content)

        // 4. Bob submits on ditto3d -> project-scoped pre-approved == true!
        val stage2 = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(stagePayload.copy(description = "Bob's ditto3D bug")))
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
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Created, bobD3dSubmit.status)
        val bobD3dItem = CoreJson.parseToJsonElement(bobD3dSubmit.bodyAsText()).jsonObject
        assertEquals("bob", bobD3dItem["created_by"]?.jsonPrimitive?.content)
        assertEquals(true, bobD3dItem["approved"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("backlog", bobD3dItem["state"]?.jsonPrimitive?.content)

        // 5. Bob submits on dittocad -> NOT pre-approved (approved=false, state="triage")!
        val stage3 = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(stagePayload.copy(project = "dittocad", app = "dittocad", description = "Bob's CAD bug")))
        }
        val token3 = CoreJson.parseToJsonElement(stage3.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        val bobCadSubmit = client.post("/api/reports/stage/$token3/submit") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Created, bobCadSubmit.status)
        val bobCadItem = CoreJson.parseToJsonElement(bobCadSubmit.bodyAsText()).jsonObject
        assertEquals("bob", bobCadItem["created_by"]?.jsonPrimitive?.content)
        assertEquals(false, bobCadItem["approved"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("triage", bobCadItem["state"]?.jsonPrimitive?.content)

        // 6. Ella (owner) submits on dittocad -> pre-approved == true!
        val stage4 = client.post("/api/reports/stage") {
            contentType(ContentType.Application.Json)
            setBody(CoreJson.encodeToString(stagePayload.copy(project = "dittocad", app = "dittocad", description = "Ella's CAD bug")))
        }
        val token4 = CoreJson.parseToJsonElement(stage4.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        val ellaCadSubmit = client.post("/api/reports/stage/$token4/submit") {
            cookie("__session", "ella")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Created, ellaCadSubmit.status)
        val ellaCadItem = CoreJson.parseToJsonElement(ellaCadSubmit.bodyAsText()).jsonObject
        assertEquals("ella", ellaCadItem["created_by"]?.jsonPrimitive?.content)
        assertEquals(true, ellaCadItem["approved"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("backlog", ellaCadItem["state"]?.jsonPrimitive?.content)
    }

    @Test
    fun accessControlYamlRoundTripsProjectsSection() {
        val yaml = """
            roles:
              default: [PROJECTS_READ, ITEMS_CREATE]
              approver: [ITEMS_CREATE, ITEMS_CREATE_APPROVED]
            actors:
              ella: [owner]
            projects:
              dittocad:
                alice: [approver]
              ditto3d:
                bob:
                  - approver
        """.trimIndent()
        val parsed = AccessControl.parseAccessYaml(yaml)
        assertEquals(listOf("approver"), parsed.projects["dittocad"]?.get("alice"))
        assertEquals(listOf("approver"), parsed.projects["ditto3d"]?.get("bob"))

        val rendered = AccessControl.renderAccessYaml(parsed)
        val reparsed = AccessControl.parseAccessYaml(rendered)
        assertEquals(parsed.projects, reparsed.projects)
        assertFalse(AccessConfig.DEFAULT.roles["default"].orEmpty().contains(Permission.ITEMS_CREATE_APPROVED))
    }
}
