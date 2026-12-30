package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.chat.ChatException
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatRoutes
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ArchivedChannelTest {
    private val store = InMemoryChatStore()
    private val service = ChatService(store)

    private fun ApplicationTestBuilder.install() {
        val people = listOf("alex" to "owner", "sam" to "contributor", "vera" to "visitor").associate { (id, role) -> id to Member(id = id, name = id, role = role) }
        val verifier = SessionVerifier { token -> people[token]?.let { MemberPrincipal(it) } }
        application { routing { ChatRoutes(verifier, service, ChatExtensions(service, store)).install(this) } }
    }

    private suspend fun ApplicationTestBuilder.send(who: String, path: String, body: String = "{}"): HttpResponse =
        client.post("/api/chat/channels/$path") {
            cookie("__session", who)
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun ApplicationTestBuilder.read(who: String, path: String) =
        CoreJson.parseToJsonElement(client.get("/api/chat/$path") { cookie("__session", who) }.bodyAsText()).jsonObject

    private suspend fun ApplicationTestBuilder.row(who: String, id: String) =
        read(who, "channels")["channels"]!!.jsonArray.map { it.jsonObject }.single { it["id"]!!.jsonPrimitive.content == id }

    @Test
    fun nobodyWritesInAnArchivedChannelAndItsHistoryStays() = testApplication {
        install()
        service.createChannel("launch", topic = "The launch", actorRole = "owner")
        assertEquals(HttpStatusCode.Created, send("sam", "launch/messages", """{"text":"we need balloons"}""").status)
        assertEquals(1L, row("alex", "launch")["unread_count"]!!.jsonPrimitive.long)

        assertEquals(HttpStatusCode.OK, send("alex", "launch/archive").status)
        val archived = row("sam", "launch")
        assertTrue(archived["archived"]!!.jsonPrimitive.boolean)
        assertEquals("The launch", archived["topic"]!!.jsonPrimitive.content)
        assertEquals(0L, row("alex", "launch")["unread_count"]!!.jsonPrimitive.long)

        // Also not for the owner.
        for (who in listOf("sam", "alex")) {
            assertEquals(HttpStatusCode.Forbidden, send(who, "launch/messages", """{"text":"one more"}""").status)
            assertEquals(HttpStatusCode.Forbidden, send(who, "launch/messages", """{"text":"one more","thread_of":1}""").status)
            assertEquals(HttpStatusCode.Forbidden, send(who, "launch/messages/1/reactions", """{"emoji":"+1","add":true}""").status)
            assertEquals(HttpStatusCode.Forbidden, send(who, "launch/pins", """{"seq":1,"pin":true}""").status)
        }
        val edit = client.patch("/api/chat/channels/launch/messages/1") {
            cookie("__session", "sam")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"no balloons"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, edit.status)
        assertFailsWith<ChatException> { service.postAppMessage("launch", "github", "a build failed") }

        assertEquals(listOf("we need balloons"), read("sam", "channels/launch/messages")["messages"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content })
        assertEquals(1, read("sam", "search?q=balloons")["hits"]!!.jsonArray.size)
        val taken = assertFailsWith<ChatException> { service.createChannel("launch", actorId = "alex", actorRole = "owner") }
        assertTrue("archived" in taken.message)

        assertEquals(HttpStatusCode.OK, send("alex", "launch/restore").status)
        assertEquals(HttpStatusCode.Created, send("sam", "launch/messages", """{"text":"back again"}""").status)
        assertEquals(2, read("sam", "channels/launch/messages")["messages"]!!.jsonArray.size)
    }

    @Test
    fun onlyWhoeverMayDeleteChannelsArchivesAndRestoresThem() = testApplication {
        install()
        service.createChannel("launch", actorRole = "owner")
        for (who in listOf("sam", "vera")) assertEquals(HttpStatusCode.Forbidden, send(who, "launch/archive").status)
        assertEquals(false, store.getChannel("launch")?.archived)
        send("alex", "launch/archive")
        for (who in listOf("sam", "vera")) assertEquals(HttpStatusCode.Forbidden, send(who, "launch/restore").status)
        assertEquals(true, store.getChannel("launch")?.archived)
        assertEquals(HttpStatusCode.NotFound, send("alex", "nowhere/archive").status)
    }

    @Test
    fun generalProjectsAndDirectMessagesStayOpen() = testApplication {
        install()
        service.createChannel("general", actorRole = "owner")
        service.ensureProjectChannel("shop")
        val dm = ChatExtensions(service, store).openDm("alex", listOf("sam"), "owner").id
        assertEquals(HttpStatusCode.Forbidden, send("alex", "general/archive").status)
        assertEquals(HttpStatusCode.Forbidden, send("alex", "shop/archive").status)
        assertEquals(HttpStatusCode.BadRequest, send("alex", "$dm/archive").status)
        assertEquals(emptyList(), store.listChannels().filter { it.archived })
    }

    @Test
    fun anArchivedChannelThatBecomesAProjectsOwnIsOpenAgain() = runTest {
        service.createChannel("shop", actorRole = "owner")
        service.setArchived("shop", true, "alex", "owner")
        service.ensureProjectChannel("shop")
        assertEquals(false, store.getChannel("shop")?.archived)
    }
}
