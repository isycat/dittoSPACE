package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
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
import space.ditto.server.core.chat.ChatReadResponse
import space.ditto.server.core.chat.ChatRoutes
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatRoutesTest {
    @Test
    fun chatSupportsOwnersUnreadCursorsSeqLookupMentionsAndReactions() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "member")
        val verifier = SessionVerifier { token ->
            when (token) {
                "remy" -> MemberPrincipal(remy)
                "bob" -> MemberPrincipal(bob)
                else -> null
            }
        }
        val receivedMentions = mutableListOf<List<String>>()
        val service = ChatService(InMemoryChatStore()).apply {
            addListener { _, _, mentions, _ -> receivedMentions += mentions }
        }
        val routes = ChatRoutes(verifier, service)
        application { routing { routes.install(this) } }

        // Create channel with owners
        val create = client.post("/api/chat/channels") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"dittospace","project":"dittospace","owners":["remy"]}""")
        }
        assertEquals(HttpStatusCode.Created, create.status)

        // Post 3 messages as remy; backtick `@all` must NOT parse as mention, real @owners MUST
        val m1 = client.post("/api/chat/channels/dittospace/messages") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"hello `@all` and @owners"}""")
        }
        assertEquals(HttpStatusCode.Created, m1.status)
        assertEquals(listOf(listOf("owners")), receivedMentions)

        client.post("/api/chat/channels/dittospace/messages") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"second message"}""")
        }
        client.post("/api/chat/channels/dittospace/messages") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"third message"}""")
        }

        // Bob reads unread_only=true -> gets all 3, and advances last_read_seq to 3
        val bobUnread = client.get("/api/chat/channels/dittospace/messages?unread_only=true") {
            cookie("__session", "bob")
        }
        assertEquals(HttpStatusCode.OK, bobUnread.status)
        val parsedUnread = CoreJson.decodeFromString<ChatReadResponse>(bobUnread.bodyAsText())
        assertEquals(3, parsedUnread.messages.size)
        assertEquals(3L, parsedUnread.lastReadSeq)

        // Bob reads unread_only=true again -> 0 messages!
        val bobCaughtUp = client.get("/api/chat/channels/dittospace/messages?unread_only=true") {
            cookie("__session", "bob")
        }
        val parsedCaughtUp = CoreJson.decodeFromString<ChatReadResponse>(bobCaughtUp.bodyAsText())
        assertEquals(0, parsedCaughtUp.messages.size)
        assertEquals(3L, parsedCaughtUp.lastReadSeq)

        // Single-seq lookup with context=1 returns seq 1,2,3
        val seqLookup = client.get("/api/chat/channels/dittospace/messages?seq=2&context=1") {
            cookie("__session", "bob")
        }
        val parsedSeq = CoreJson.decodeFromString<ChatReadResponse>(seqLookup.bodyAsText())
        assertEquals(listOf(1L, 2L, 3L), parsedSeq.messages.map { it.seq })

        // React, edit, delete
        val react = client.post("/api/chat/channels/dittospace/messages/2/reactions") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"emoji":"eyes","add":true}""")
        }
        assertEquals(HttpStatusCode.OK, react.status)
        assertTrue(react.bodyAsText().contains("bob"))

        val editForbidden = client.patch("/api/chat/channels/dittospace/messages/2") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"hijack"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, editForbidden.status)

        val delOk = client.delete("/api/chat/channels/dittospace/messages/3") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delOk.status)
        assertEquals(true, CoreJson.parseToJsonElement(delOk.bodyAsText()).jsonObject["deleted"]?.jsonPrimitive?.content?.toBoolean())

        // Channel list reports unread_count = 0 for bob
        val chans = client.get("/api/chat/channels") { cookie("__session", "bob") }
        val chArr = CoreJson.parseToJsonElement(chans.bodyAsText()).jsonObject["channels"]!!.jsonArray
        assertEquals(1, chArr.size)
        assertEquals(0L, chArr[0].jsonObject["unread_count"]?.jsonPrimitive?.content?.toLong())

        // Delete channel: member forbidden, #general refused, owner succeeds
        service.createChannel("general")
        val delByMember = client.delete("/api/chat/channels/dittospace") {
            cookie("__session", "bob")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, delByMember.status)

        val delGeneral = client.delete("/api/chat/channels/general") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Forbidden, delGeneral.status)

        val delMissing = client.delete("/api/chat/channels/nope") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.NotFound, delMissing.status)

        val delChanOk = client.delete("/api/chat/channels/dittospace") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delChanOk.status)
        assertTrue(delChanOk.bodyAsText().contains("\"deleted\":true"))

        val chansAfter = client.get("/api/chat/channels") { cookie("__session", "remy") }
        val chIdsAfter = CoreJson.parseToJsonElement(chansAfter.bodyAsText())
            .jsonObject["channels"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(listOf("general"), chIdsAfter)
    }
}
