package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.git.GitHubSyncRoutes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GitHubAutoLinkAndPrefixTest {
    @Test
    fun extractItemIdsHandlesHashBareAndBranchRefs() {
        assertEquals(
            listOf("BLA-123", "DS-31", "D3D-7"),
            GitHubSyncRoutes.extractItemIds("Fix #bla-123, DS-31 and (#D3D-7); dup #BLA-123"),
        )
        assertEquals(
            emptyList(),
            GitHubSyncRoutes.extractItemIds("no match on foo-123 or barDS-1 or DS-1a or #a-1"),
        )
        assertEquals(
            listOf("DS-31", "BLA-9"),
            GitHubSyncRoutes.extractItemIdsFromBranch("refs/heads/feat/ds-31_and_bla-9-auto-link"),
        )
        assertEquals(
            emptyList(),
            GitHubSyncRoutes.extractItemIdsFromBranch("refs/heads/main"),
        )
    }

    @Test
    fun pushWebhookAutoLinksCommitsFromMessagesAndBranchNames() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val backlog = BacklogService(InMemoryBacklogStore())
        backlog.createProject("dittoSPACE", "DS")
        backlog.createProject("Blaze", "BLA")
        backlog.createItem("dittospace", "Item 1", "remy", actorRole = "owner") // DS-1
        backlog.createItem("blaze", "Item 1", "remy", actorRole = "owner") // BLA-1

        val ghSync = GitHubSyncRoutes(verifier, webhookSecret = "sec", backlog = backlog)
        application { routing { ghSync.install(this) } }

        val pushPayload = """
            {
              "ref": "refs/heads/feat/ds-1-github-linking",
              "commits": [
                {
                  "id": "abcdef1234567890",
                  "message": "Implement #BLA-1 parser\n\nExtra details",
                  "url": "https://github.com/example-org/dittoSPACE/commit/abcdef1234567890"
                },
                {
                  "id": "9876543210fedcba",
                  "message": "Follow-up polish without id in msg",
                  "url": "https://github.com/example-org/dittoSPACE/commit/9876543210fedcba"
                }
              ]
            }
        """.trimIndent()
        val sig = "sha256=" + GitHubSyncRoutes.hmacSha256Hex("sec".encodeToByteArray(), pushPayload.encodeToByteArray())
        val resp = client.post("/webhooks/github") {
            header("X-GitHub-Event", "push")
            header("X-Hub-Signature-256", sig)
            setBody(pushPayload)
        }
        assertEquals(HttpStatusCode.OK, resp.status)

        // DS-1 was referenced via branch ref on both commits
        val ds1 = backlog.getItem("dittospace", "DS-1")
        assertEquals(2, ds1.links.size)
        assertEquals("commit", ds1.links[0].type)
        assertEquals("abcdef1", ds1.links[0].id)
        assertEquals("Implement #BLA-1 parser", ds1.links[0].label)
        assertEquals("9876543", ds1.links[1].id)

        // BLA-1 was referenced via `#BLA-1` in commit 1 message
        val bla1 = backlog.getItem("blaze", "BLA-1")
        assertEquals(1, bla1.links.size)
        assertEquals("commit", bla1.links[0].type)
        assertEquals("https://github.com/example-org/dittoSPACE/commit/abcdef1234567890", bla1.links[0].url)
    }

    @Test
    fun pullRequestWebhookTracksLiveStatusAndUpdatesInPlace() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val backlog = BacklogService(InMemoryBacklogStore())
        backlog.createProject("dittoSPACE", "DS")
        backlog.createItem("dittospace", "Auto-link PRs", "remy", actorRole = "owner") // DS-1
        backlog.createItem("dittospace", "Branch-only PR ref", "remy", actorRole = "owner") // DS-2

        val ghSync = GitHubSyncRoutes(verifier, webhookSecret = "sec", backlog = backlog, writers = { _, _ -> true })
        application { routing { ghSync.install(this) } }

        suspend fun sendPr(payload: String) {
            val sig = "sha256=" + GitHubSyncRoutes.hmacSha256Hex("sec".encodeToByteArray(), payload.encodeToByteArray())
            val r = client.post("/webhooks/github") {
                header("X-GitHub-Event", "pull_request")
                header("X-Hub-Signature-256", sig)
                setBody(payload)
            }
            assertEquals(HttpStatusCode.OK, r.status)
        }

        // 1. Draft PR opened referencing #DS-1 in body and ds-2 in branch name
        sendPr(
            """{"action":"opened","pull_request":{"number":99,"title":"WIP auto linking","body":"Closes #DS-1","html_url":"https://github.com/example-org/dittoSPACE/pull/99","state":"open","draft":true,"merged":false,"head":{"ref":"feat/ds-2-ui"}}}""",
        )
        val ds1Draft = backlog.getItem("dittospace", "DS-1")
        assertEquals(1, ds1Draft.links.size)
        assertEquals("pr", ds1Draft.links[0].type)
        assertEquals("#99", ds1Draft.links[0].id)
        assertEquals("WIP auto linking", ds1Draft.links[0].label)
        assertEquals("draft", ds1Draft.links[0].status)
        assertEquals("draft", backlog.getItem("dittospace", "DS-2").links.single().status)

        // 2. Ready for review -> status becomes open (in-place update, no duplicate link)
        sendPr(
            """{"action":"ready_for_review","pull_request":{"number":99,"title":"Implement auto linking","body":"Closes #DS-1","html_url":"https://github.com/example-org/dittoSPACE/pull/99","state":"open","draft":false,"merged":false,"head":{"ref":"feat/ds-2-ui"}}}""",
        )
        val ds1Open = backlog.getItem("dittospace", "DS-1")
        assertEquals(1, ds1Open.links.size)
        assertEquals("open", ds1Open.links[0].status)
        assertEquals("Implement auto linking", ds1Open.links[0].label)

        // 3. Merged -> status becomes merged
        sendPr(
            """{"action":"closed","pull_request":{"number":99,"title":"Implement auto linking","body":"Closes #DS-1","html_url":"https://github.com/example-org/dittoSPACE/pull/99","state":"closed","draft":false,"merged":true,"head":{"ref":"feat/ds-2-ui"}}}""",
        )
        assertEquals("merged", backlog.getItem("dittospace", "DS-1").links.single().status)
        assertEquals("merged", backlog.getItem("dittospace", "DS-2").links.single().status)

        // 4. Separate PR closed without merge -> status is closed
        sendPr(
            """{"action":"closed","pull_request":{"number":100,"title":"Abandon DS-1 experiment","body":null,"html_url":"https://github.com/example-org/dittoSPACE/pull/100","state":"closed","draft":false,"merged":false,"head":{"ref":"exp/other"}}}""",
        )
        val ds1After = backlog.getItem("dittospace", "DS-1")
        assertEquals(2, ds1After.links.size)
        assertEquals("closed", ds1After.links[1].status)
        assertEquals("#100", ds1After.links[1].id)
    }

    @Test
    fun projectPrefixValidationBansGenericLongAndMalformedPrefixes() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val backlog = BacklogService(InMemoryBacklogStore())
        application { routing { BacklogRoutes(verifier, backlog).install(this) } }

        // Generic short prefixes like MISC/TEST are allowed for humans to pick freely
        for (ok in listOf("TEST", "UX", "UI", "DEV", "APP", "WEB", "API", "DOC", "DOCS", "MISC", "SHARED", "PUBLIC")) {
            assertEquals(ok, BacklogService.validateProjectPrefix(ok))
            assertEquals(ok, BacklogService.validateProjectPrefix(ok.lowercase()))
        }

        // Overly long, too short, hyphenated, multi-word, or numeric-leading prefixes are rejected
        for (bad in listOf("", "A", "TOOLONGPREFIX", "MY-PRJ", "MY PRJ", "MY_PRJ", "123", "A-1")) {
            assertFailsWith<BacklogException>("Expected '$bad' to be rejected") {
                BacklogService.validateProjectPrefix(bad)
            }
        }

        // Valid short alphanumeric prefixes pass
        assertEquals("DS", BacklogService.validateProjectPrefix("ds"))
        assertEquals("CAD", BacklogService.validateProjectPrefix("CAD"))
        assertEquals("D3D", BacklogService.validateProjectPrefix("d3d"))
        assertEquals("KOTLIN", BacklogService.validateProjectPrefix("kotlin"))

        // HTTP endpoint allows MISC and rejects malformed prefixes with 400 Bad Request
        val miscResp = client.post("/api/projects") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"misc","key":"MISC"}""")
        }
        assertEquals(HttpStatusCode.Created, miscResp.status)

        val badResp = client.post("/api/projects") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Bad Prefix","key":"A-1"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badResp.status)

        val longResp = client.post("/api/projects") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Long Prefix","key":"TOOLONGPREFIX"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, longResp.status)

        // Valid project creation succeeds and reserves #<projectid>
        val okResp = client.post("/api/projects") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"exampleCAD","key":"CAD"}""")
        }
        assertEquals(HttpStatusCode.Created, okResp.status)
        assertEquals("#examplecad", BacklogService.reservedChannelHandle("exampleCAD"))
        assertTrue(backlog.isReservedProjectHandle("#examplecad"))
        assertTrue(backlog.isReservedProjectHandle("examplecad"))
        assertFalse(backlog.isReservedProjectHandle("#unknown"))

        // Duplicate prefix across projects is rejected
        val dupResp = client.post("/api/projects") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Another CAD","key":"CAD"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, dupResp.status)
    }
}
