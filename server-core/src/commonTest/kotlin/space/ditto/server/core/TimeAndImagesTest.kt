package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.core.ChatMessageDto
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemComment
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubBacklogStore
import space.ditto.server.core.images.GcsImageStore
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiService
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TimeAndImagesTest {

    private val validPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    @Test
    fun formatEpochMillisIsoHandlesEpochLeapYearsAnd2026() {
        assertEquals("1970-01-01T00:00:00Z", formatEpochMillisIso(0L))
        // 2000-02-29T23:59:59Z (century leap year)
        assertEquals("2000-02-29T23:59:59Z", formatEpochMillisIso(951_868_799_000L))
        // 2024-02-29T12:34:56Z (leap day)
        assertEquals("2024-02-29T12:34:56Z", formatEpochMillisIso(1_709_210_096_000L))
        assertEquals("2024-03-01T00:00:00Z", formatEpochMillisIso(1_709_251_200_000L))
        // 2026-12-20T04:22:49Z
        assertEquals("2026-12-20T04:22:49Z", formatEpochMillisIso(1_797_740_569_000L))
        // 2026-12-20T03:10:53Z
        assertEquals("2026-12-20T03:10:53Z", formatEpochMillisIso(1_797_736_253_967L))
    }

    @Test
    fun normalizeTimestampHealsEpochMillisAndSeconds() {
        assertEquals("", normalizeTimestamp(""))
        assertEquals("", normalizeTimestamp("   "))
        assertEquals("2026-12-20T03:10:53Z", normalizeTimestamp("1797736253967"))
        assertEquals("2026-12-20T03:10:53Z", normalizeTimestamp("1797736253"))
        assertEquals("2026-12-20T04:22:49Z", normalizeTimestamp("2026-12-20T04:22:49Z"))
        assertEquals("not-a-timestamp", normalizeTimestamp("not-a-timestamp"))
    }

    @Test
    fun coreServicesEmitIsoTimestampsAndHealStoredEpochStrings() = runTest {
        val fixedNow = 1_797_740_569_000L // 2026-12-20T04:22:49Z
        val expectedIso = "2026-12-20T04:22:49Z"

        // BacklogService create/update/comment + healing pre-existing epoch-ms item
        val backlogStore = InMemoryBacklogStore()
        val backlog = BacklogService(backlogStore, nowMillis = { fixedNow })
        backlog.createProject("dittoSPACE", "DS")
        val created = backlog.createItem("dittospace", "Fix timestamps", "erin", actorRole = "owner")
        assertEquals(expectedIso, created.createdAt)
        assertEquals(expectedIso, created.updatedAt)
        val commented = backlog.addComment("dittospace", created.id, "erin", "looks good", actorRole = "owner")
        assertEquals(expectedIso, commented.comments.single().at)

        backlogStore.saveItem(
            ItemRecord(
                id = "DS-99",
                project = "dittospace",
                title = "Legacy epoch item",
                createdAt = "1797736253967",
                updatedAt = "1797736253",
                comments = listOf(ItemComment("c-1", "erin", "old", "1797736253967")),
            ),
        )
        val healedItem = backlog.getItem("dittospace", "DS-99")
        assertEquals("2026-12-20T03:10:53Z", healedItem.createdAt)
        assertEquals("2026-12-20T03:10:53Z", healedItem.updatedAt)
        assertEquals("2026-12-20T03:10:53Z", healedItem.comments.single().at)

        // Markdown parse + render healing
        val legacyMd = """
            ---
            id: DS-100
            project: dittospace
            title: Legacy MD
            created_at: 1797736253967
            updated_at: 1797736253967
            ---

            Body text
        """.trimIndent()
        val parsedMd = GitHubBacklogStore.parseItemMarkdown("dittospace", "DS-100", "sha1", legacyMd)
        assertEquals("2026-12-20T03:10:53Z", parsedMd.createdAt)
        assertEquals("2026-12-20T03:10:53Z", parsedMd.updatedAt)
        val renderedMd = GitHubBacklogStore.renderItemMarkdown(parsedMd.copy(updatedAt = "1797736253967"))
        assertTrue(renderedMd.contains("updated_at: '2026-12-20T03:10:53Z'"))

        // ChatService + ChatExtensions
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore, nowMillis = { fixedNow })
        chat.createChannel("general", actorRole = "owner")
        val msg = chat.postMessage("general", "erin", "hello", actorRole = "owner")
        assertEquals(expectedIso, msg.at)
        val edited = chat.editMessage("general", msg.seq, "erin", "hello edited", actorRole = "owner")
        assertEquals(expectedIso, edited.editedAt)

        chatStore.saveMessage(
            "general",
            ChatMessageDto(seq = 99L, author = "erin", kind = "member", text = "legacy", at = "1797736253967", editedAt = "1797736253"),
        )
        val read = chat.readMessages("general", "erin", actorRole = "owner")
        val legacyMsg = read.messages.first { it.seq == 99L }
        assertEquals("2026-12-20T03:10:53Z", legacyMsg.at)
        assertEquals("2026-12-20T03:10:53Z", legacyMsg.editedAt)

        val ext = ChatExtensions(chat, chatStore, nowMillis = { fixedNow })
        val ann = ext.createAnnouncement("erin", "info", "deploying")
        assertEquals(expectedIso, ann.createdAt)
        assertEquals(expectedIso, ann.at)

        // RoadmapService
        val roadmap = RoadmapService(nowMillis = { fixedNow })
        val rm = roadmap.create("dittospace", "ds-35", "Timestamps", "Now", "", "", "body", "erin")
        assertEquals(expectedIso, rm.created)
        assertEquals(expectedIso, rm.updated)

        // WikiService
        val wiki = WikiService(InMemoryWikiStore(), nowMillis = { fixedNow })
        val page = wiki.putPage("dittospace", "home", "# Home", "erin")
        assertEquals(expectedIso, page.createdAt)
        assertEquals(expectedIso, page.updatedAt)
    }

    @Test
    fun coreRuntimeDerivesImagesBucketFromStateOrChatIndexGcs() {
        assertEquals(
            "explicit-bucket",
            CoreRuntime.resolveImagesBucket("explicit-bucket", "gs://state-bucket/state.json", "gs://chat-bucket/idx.json"),
        )
        assertEquals(
            "example-org-dittospace",
            CoreRuntime.resolveImagesBucket("", "gs://example-org-dittospace/state/state.json", "gs://other/chat.json"),
        )
        assertEquals(
            "example-org-dittospace",
            CoreRuntime.resolveImagesBucket("", "", "gs://example-org-dittospace/chat/index.json"),
        )
        assertEquals(
            "",
            CoreRuntime.resolveImagesBucket("", "", ""),
        )
    }

    @Test
    fun imagesRoutesStoresUnderImgPrefixAndFallsBackToLegacyGcsKeys() = testApplication {
        val erin = Member(id = "erin", name = "Erin", role = "owner")
        val verifier = SessionVerifier { if (it == "erin") MemberPrincipal(erin) else null }
        val store = InMemoryImageStore()
        // Pre-seed legacy GCS key layouts
        store.put("img/2026/abc.png", "image/png", validPng)
        store.put("images/2026-legacy.png", "image/png", validPng)

        val fixedNow = 1_797_740_569_000L // 2026-12-20
        val images = ImagesRoutes(verifier, store, nowMillis = { fixedNow })
        application { routing { images.install(this) } }

        // 1. New upload stores at "img/$id" and serves cleanly
        val up = client.post("/api/images") {
            cookie("__session", "erin")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.Created, up.status)
        val meta = CoreJson.parseToJsonElement(up.bodyAsText()).jsonObject
        val id = meta["id"]!!.jsonPrimitive.content
        assertTrue(id.startsWith("2026-"))
        assertNotNull(store.get("img/$id"), "Upload must persist at img/$id")

        val servedNew = client.get("/img/$id") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, servedNew.status)
        assertContentEquals(validPng, servedNew.bodyAsBytes())
        assertEquals("nosniff", servedNew.headers["X-Content-Type-Options"])
        assertEquals("sandbox; default-src 'none'", servedNew.headers["Content-Security-Policy"])
        assertEquals("DENY", servedNew.headers["X-Frame-Options"])

        // 2. Legacy 2-segment route /img/2026/abc.png -> resolves "img/2026/abc.png"
        val twoSeg = client.get("/img/2026/abc.png") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, twoSeg.status)
        assertContentEquals(validPng, twoSeg.bodyAsBytes())
        assertEquals("nosniff", twoSeg.headers["X-Content-Type-Options"])
        assertEquals("sandbox; default-src 'none'", twoSeg.headers["Content-Security-Policy"])

        // 3. Single-segment dash route /img/2026-abc.png -> falls back to "img/2026/abc.png"
        val dashFallback = client.get("/img/2026-abc.png") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, dashFallback.status)
        assertContentEquals(validPng, dashFallback.bodyAsBytes())

        // 4. Chat image route also falls back to "img/2026/abc.png"
        val chatFallback = client.get("/api/chat/images/2026-abc.png") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, chatFallback.status)
        assertContentEquals(validPng, chatFallback.bodyAsBytes())

        // 5. Fallback to "images/$id"
        val imagesPrefix = client.get("/img/2026-legacy.png") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, imagesPrefix.status)
        assertContentEquals(validPng, imagesPrefix.bodyAsBytes())

        // 6. Security: invalid year segment and traversal rejected with 404
        assertEquals(HttpStatusCode.NotFound, client.get("/img/abcd/abc.png") { cookie("__session", "erin") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/img/2026/..%2fsecret.png") { cookie("__session", "erin") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/img/2026/evil.svg") { cookie("__session", "erin") }.status)
    }

    @Test
    fun gcsImageStoreEncodesNestedPathsCorrectly() = runTest {
        val seenUrls = mutableListOf<String>()
        val mockHttp = HttpClient(MockEngine { req ->
            seenUrls += req.url.toString()
            when (req.method.value) {
                "POST" -> respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                "GET" -> respond(validPng, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                else -> respond("", HttpStatusCode.NotFound)
            }
        })
        val gcs = GcsImageStore(mockHttp, "example-org-dittospace", object : TokenProvider {
            override suspend fun accessToken(): String = "tok"
        })
        gcs.put("img/2026-abc.png", "image/png", validPng)
        val got = gcs.get("img/2026/abc.png")
        assertNotNull(got)
        assertEquals("image/png", got.first)
        assertContentEquals(validPng, got.second)
        assertTrue(seenUrls[0].contains("/b/example-org-dittospace/o"))
        assertTrue(seenUrls[1].contains("/b/example-org-dittospace/o/img%2F2026%2Fabc.png?alt=media"), "Unexpected GCS URL: ${seenUrls[1]}")
    }
}
