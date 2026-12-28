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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatRoutes
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.git.GitHubBacklogStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CoreExtensionsTest {
    @Test
    fun gitHubItemFrontmatterRoundTripsCleanly() {
        val item = ItemRecord(
            id = "DS-42",
            project = "dittospace",
            title = "Hard core split",
            kind = "feature",
            state = "in_progress",
            priority = "p1",
            assignees = listOf("remy", "bob"),
            tags = listOf("kotlin", "core"),
            bodyMd = "Zero AI in core binary.\n",
        )
        val md = GitHubBacklogStore.renderItemMarkdown(item)
        val parsed = GitHubBacklogStore.parseItemMarkdown("dittospace", "DS-42", "sha1", md)
        assertEquals(item.id, parsed.id)
        assertEquals(item.title, parsed.title)
        assertEquals(item.state, parsed.state)
        assertEquals(item.assignees, parsed.assignees)
        assertEquals(item.tags, parsed.tags)
        assertEquals(item.bodyMd.trim(), parsed.bodyMd.trim())
    }

    @Test
    fun dmsSearchAnnouncementsAndTagsWork() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "contributor")
        val verifier = SessionVerifier { token ->
            when (token) {
                "remy" -> MemberPrincipal(remy)
                "bob" -> MemberPrincipal(bob)
                else -> null
            }
        }
        val chatStore = InMemoryChatStore()
        val chat = ChatService(chatStore)
        val ext = ChatExtensions(chat, chatStore)
        val backlog = BacklogService(InMemoryBacklogStore())

        application {
            routing {
                ChatRoutes(verifier, chat, ext).install(this)
                BacklogRoutes(verifier, backlog).install(this)
            }
        }

        // Open DM
        val dm = client.post("/api/chat/dms") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"users":["bob"]}""")
        }
        assertEquals(HttpStatusCode.OK, dm.status)
        assertTrue(dm.bodyAsText().contains("dm-bob-remy"))

        // Post in DM and search with in: and from: filters
        client.post("/api/chat/channels/dm-bob-remy/messages") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"Kotlin Native migration ready"}""")
        }
        val hits = client.get("/api/chat/search?q=in:dm-bob-remy%20from:remy%20migration") {
            cookie("__session", "bob")
        }
        assertEquals(HttpStatusCode.OK, hits.status)
        assertEquals(1, CoreJson.parseToJsonElement(hits.bodyAsText()).jsonObject["hits"]!!.jsonArray.size)

        // Announcements create + ack
        val ann = client.post("/api/announcements") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"kind":"release","text":"Kotlin core ready","ack_required":true}""")
        }
        assertEquals(HttpStatusCode.Created, ann.status)
        val annJson = CoreJson.parseToJsonElement(ann.bodyAsText()).jsonObject
        val annId = (annJson["announcement"]?.jsonObject ?: annJson)["id"]!!.jsonPrimitive.content
        val acked = client.post("/api/announcements/$annId/ack") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.OK, acked.status)
        assertTrue(acked.bodyAsText().contains("bob"))

        // Backlog tags endpoint
        backlog.createProject("dittoSPACE", "DS")
        backlog.createItem("dittospace", "Tag test", "remy", tags = listOf("kotlin", "parity"), actorRole = "owner")
        val tags = client.get("/api/tags?project=dittospace") { cookie("__session", "remy") }
        assertEquals(HttpStatusCode.OK, tags.status)
        assertEquals(
            listOf("kotlin", "parity"),
            CoreJson.parseToJsonElement(tags.bodyAsText()).jsonObject["tags"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }
}
