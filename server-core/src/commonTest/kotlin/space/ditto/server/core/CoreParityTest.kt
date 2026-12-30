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
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.git.GitHubSyncRoutes
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.images.InMemoryImageStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoreParityTest {
    @Test
    fun roadmapImagesGithubWebhookAndOverviewWork() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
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
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Kotlin Native Migration","section":"Now","target":"Q4"}""")
        }
        assertEquals(HttpStatusCode.Created, rmCreate.status)
        val rmObj = CoreJson.parseToJsonElement(rmCreate.bodyAsText()).jsonObject
        val slug = rmObj["slug"]!!.jsonPrimitive.content
        val sha = rmObj["sha"]!!.jsonPrimitive.content

        val rmPatch = client.patch("/api/roadmap/dittospace/$slug") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"base_sha":"$sha","state":"active"}""")
        }
        assertEquals(HttpStatusCode.OK, rmPatch.status)

        // Images: valid PNG upload & serve, invalid bytes rejected
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01)
        val up = client.post("/api/images") {
            cookie("__session", "remy")
            setBody(fakePng)
        }
        assertEquals(HttpStatusCode.Created, up.status)
        val imgUrl = CoreJson.parseToJsonElement(up.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content
        val got = client.get(imgUrl) { cookie("__session", "remy") }
        assertEquals(HttpStatusCode.OK, got.status)
        assertEquals(fakePng.size, got.readRawBytes().size)

        val badImg = client.post("/api/images") {
            cookie("__session", "remy")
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
        backlog.createItem("dittospace", "Open item", "remy", state = "in_progress", actorRole = "owner")
        backlog.createItem("dittospace", "Done item", "remy", state = "done", actorRole = "owner")
        val ov = client.get("/api/overview") { cookie("__session", "remy") }
        assertEquals(HttpStatusCode.OK, ov.status)
        assertEquals(1, CoreJson.parseToJsonElement(ov.bodyAsText()).jsonObject["open_total"]?.jsonPrimitive?.content?.toInt())
        assertTrue(ov.bodyAsText().contains("in_progress"))
    }

    @Test
    fun githubWebhookAutoLinksPrAndAlertsOnlyOnPushCiFailure() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val backlog = BacklogService(InMemoryBacklogStore())
        val chat = ChatService(InMemoryChatStore())
        backlog.createProject("dittoSPACE", "DS", repos = listOf("example-org/dittoSPACE"))
        backlog.createItem("dittospace", "Test PR auto-link", "remy", actorRole = "owner")
        chat.createChannel("dittospace", project = "dittospace", actorRole = "owner")

        val ghSync = GitHubSyncRoutes(verifier, webhookSecret = "sec", backlog = backlog, chat = chat, writers = { _, _ -> true })
        application { routing { ghSync.install(this) } }

        // 1. PR webhook referencing DS-1 auto-links PR onto DS-1
        val prPayload = """{"action":"opened","pull_request":{"number":42,"title":"Fix DS-1 cleanly","html_url":"https://github.com/example-org/dittoSPACE/pull/42","body":"","head":{"ref":"fix/ds-1"}}}"""
        val prSig = "sha256=" + GitHubSyncRoutes.hmacSha256Hex("sec".encodeToByteArray(), prPayload.encodeToByteArray())
        val prResp = client.post("/webhooks/github") {
            header("X-GitHub-Event", "pull_request")
            header("X-Hub-Signature-256", prSig)
            setBody(prPayload)
        }
        assertEquals(HttpStatusCode.OK, prResp.status)
        val item = backlog.getItem("dittospace", "DS-1")
        assertEquals(1, item.links.size)
        assertEquals("https://github.com/example-org/dittoSPACE/pull/42", item.links[0].url)

        // 2. PR CI failure & manual workflow_dispatch failure must NOT post to chat
        val prCi = """{"action":"completed","repository":{"full_name":"example-org/dittoSPACE"},"workflow_run":{"name":"CI","event":"pull_request","conclusion":"failure","head_branch":"feat","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/1"}}"""
        client.post("/webhooks/github") {
            header("X-GitHub-Event", "workflow_run")
            header("X-Hub-Signature-256", "sha256=" + GitHubSyncRoutes.hmacSha256Hex("sec".encodeToByteArray(), prCi.encodeToByteArray()))
            setBody(prCi)
        }
        val manualCi = """{"action":"completed","repository":{"full_name":"example-org/dittoSPACE"},"workflow_run":{"name":"CI","event":"workflow_dispatch","conclusion":"failure","head_branch":"dev","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/2"}}"""
        client.post("/webhooks/github") {
            header("X-GitHub-Event", "workflow_run")
            header("X-Hub-Signature-256", "sha256=" + GitHubSyncRoutes.hmacSha256Hex("sec".encodeToByteArray(), manualCi.encodeToByteArray()))
            setBody(manualCi)
        }
        assertEquals(0, chat.readMessages("dittospace", "remy", actorRole = "owner").messages.size)

        // 3. Default branch push CI failure DOES alert in #dittospace as kind="app" without parsed mentions or waking listeners
        var listenerFired = false
        chat.addListener(object : space.ditto.server.core.chat.ChatEventListener {
            override suspend fun onMessagePosted(
                channel: space.ditto.server.core.chat.ChannelRecord,
                message: space.ditto.core.ChatMessageDto,
                mentions: List<String>,
                authorRole: String,
            ) {
                listenerFired = true
            }
        })
        val longCommit = "@owners (owner) break build " + "x".repeat(200)
        val pushCi = """{"action":"completed","repository":{"full_name":"example-org/dittoSPACE","default_branch":"main"},"workflow_run":{"name":"Build @demo-bot (owner)","event":"push","conclusion":"failure","head_branch":"main","html_url":"https://github.com/example-org/dittoSPACE/actions/runs/3","head_commit":{"message":"$longCommit"}}}"""
        client.post("/webhooks/github") {
            header("X-GitHub-Event", "workflow_run")
            header("X-Hub-Signature-256", "sha256=" + GitHubSyncRoutes.hmacSha256Hex("sec".encodeToByteArray(), pushCi.encodeToByteArray()))
            setBody(pushCi)
        }
        val msgs = chat.readMessages("dittospace", "remy", actorRole = "owner").messages
        assertEquals(1, msgs.size)
        assertEquals("app", msgs[0].kind)
        assertEquals(emptyList(), msgs[0].mentions)
        assertFalse(listenerFired, "GitHub CI post must not trigger chat listeners")
        assertTrue(msgs[0].text.contains("CI build failed"))
        assertTrue(msgs[0].text.contains("actions/runs/3"))
        assertFalse(msgs[0].text.contains("@owners"), "mentions in commit message must be defused")
        assertFalse(msgs[0].text.contains("@demo-bot"), "mentions in workflow name must be defused")
        assertFalse(msgs[0].text.contains("(owner)"), "owner tag in GitHub text must be defused")
        assertTrue(msgs[0].text.contains("(owner?)"))
        assertTrue(msgs[0].text.length < 360, "long commit message should be truncated")
    }
}
