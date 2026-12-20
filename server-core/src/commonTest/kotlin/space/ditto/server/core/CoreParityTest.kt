package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.RoadmapRoutes
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.git.GitHubSyncRoutes
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.images.InMemoryImageStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CoreParityTest {
    @Test
    fun roadmapImagesGithubWebhookAndOverviewWork() = testApplication {
        val isy = Member(id = "isy", name = "Isy", role = "owner")
        val verifier = SessionVerifier { if (it == "isy") MemberPrincipal(isy) else null }
        val backlog = BacklogService(InMemoryBacklogStore())
        val roadmap = RoadmapService()
        val images = ImagesRoutes(verifier, InMemoryImageStore())
        val ghSync = GitHubSyncRoutes(verifier, webhookSecret = "top-secret")
        val overview = OverviewRoutes(verifier, backlog)

        application {
            routing {
                RoadmapRoutes(verifier, roadmap).install(this)
                images.install(this)
                ghSync.install(this)
                overview.install(this)
            }
        }

        // Roadmap create + patch + conflict
        val rmCreate = client.post("/api/roadmap/dittospace") {
            cookie("__session", "isy")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Kotlin Native Migration","section":"Now","target":"Q4"}""")
        }
        assertEquals(HttpStatusCode.Created, rmCreate.status)
        val rmObj = CoreJson.parseToJsonElement(rmCreate.bodyAsText()).jsonObject
        val slug = rmObj["slug"]!!.jsonPrimitive.content
        val sha = rmObj["sha"]!!.jsonPrimitive.content

        val rmPatch = client.patch("/api/roadmap/dittospace/$slug") {
            cookie("__session", "isy")
            contentType(ContentType.Application.Json)
            setBody("""{"base_sha":"$sha","state":"active"}""")
        }
        assertEquals(HttpStatusCode.OK, rmPatch.status)

        // Images: valid PNG upload & serve, invalid bytes rejected
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01)
        val up = client.post("/api/images") {
            cookie("__session", "isy")
            setBody(fakePng)
        }
        assertEquals(HttpStatusCode.Created, up.status)
        val imgUrl = CoreJson.parseToJsonElement(up.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content
        val got = client.get(imgUrl) { cookie("__session", "isy") }
        assertEquals(HttpStatusCode.OK, got.status)
        assertEquals(fakePng.size, got.readRawBytes().size)

        val badImg = client.post("/api/images") {
            cookie("__session", "isy")
            setBody("not an image".encodeToByteArray())
        }
        assertEquals(HttpStatusCode.BadRequest, badImg.status)

        // GitHub webhook HMAC-SHA256 verification
        val hookPayload = """{"ref":"refs/heads/main"}"""
        val badSig = client.post("/webhooks/github") {
            header("X-Hub-Signature-256", "sha256=deadbeef")
            setBody(hookPayload)
        }
        assertEquals(HttpStatusCode.Unauthorized, badSig.status)

        val goodSig = "sha256=" + GitHubSyncRoutes.hmacSha256Hex("top-secret".encodeToByteArray(), hookPayload.encodeToByteArray())
        val okHook = client.post("/webhooks/github") {
            header("X-Hub-Signature-256", goodSig)
            header("X-GitHub-Delivery", "deliv-1")
            setBody(hookPayload)
        }
        assertEquals(HttpStatusCode.OK, okHook.status)

        // Overview counts open items
        backlog.createProject("dittoSPACE", "DS")
        backlog.createItem("dittospace", "Open item", "isy", state = "in_progress")
        backlog.createItem("dittospace", "Done item", "isy", state = "done")
        val ov = client.get("/api/overview") { cookie("__session", "isy") }
        assertEquals(HttpStatusCode.OK, ov.status)
        assertEquals(1, CoreJson.parseToJsonElement(ov.bodyAsText()).jsonObject["open_total"]?.jsonPrimitive?.content?.toInt())
        assertTrue(ov.bodyAsText().contains("in_progress"))
    }
}
