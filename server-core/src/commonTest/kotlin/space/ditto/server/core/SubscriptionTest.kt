package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.core.ChatMessageDto
import space.ditto.core.SubscriptionCommand
import space.ditto.core.SubscriptionCommands
import space.ditto.core.SubscriptionPostDto
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.chat.ChatException
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.gcp.FirestoreChatStore
import space.ditto.server.core.subscriptions.InMemorySubscriptionStore
import space.ditto.server.core.subscriptions.LocalVaultSubscriptionStore
import space.ditto.server.core.subscriptions.SubscriptionActor
import space.ditto.server.core.subscriptions.SubscriptionRoutes
import space.ditto.server.core.subscriptions.SubscriptionService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubscriptionTest {
    private val people = listOf(
        Member(id = "alex", name = "Alex", role = "owner"),
        Member(id = "mina", name = "Mina", role = "contributor"),
        Member(id = "guest", name = "Guest", role = "default"),
    )
    private val alex = SubscriptionActor("alex", "owner", "Alex")
    private val mina = SubscriptionActor("mina", "contributor", "Mina")
    private val chat = ChatService(InMemoryChatStore())
    private val store = InMemorySubscriptionStore()
    private var now = 1_800_000_000_000L
    private fun service() = SubscriptionService(store, chat, members = { people }, nowMillis = { now })
    private val service = service()
    private val toolkit = SubscriptionCommand.Subscribe("repo.example", "org.example:toolkit")

    private suspend fun posts(channel: String = "releases"): List<ChatMessageDto> =
        chat.readMessages(channel, "alex", limit = 200, markRead = false, actorRole = "owner").messages

    private suspend fun setUp(vararg channels: String = arrayOf("releases")): String {
        for (c in channels) chat.createChannel(c, actorRole = "owner")
        return service.addSource(alex, "repo.example", "Our packages").second
    }

    @Test
    fun aReleaseIsPostedOnceInEveryChannelThatFollowsThePackage() = runTest {
        setUp("releases", "web-shop", "design")
        service.subscribe(mina, "releases", toolkit)
        service.subscribe(mina, "web-shop", toolkit.copy(mention = "@owners"))
        service.subscribe(mina, "design", toolkit.copy(packageId = "org.example:icons"))

        val first = service.receive("repo.example", "org.example:toolkit", "2.3.1", "")
        assertEquals(2, first.posted)
        val again = service.receive("repo.example", "org.example:toolkit", "2.3.1", "")
        assertTrue(again.duplicate)
        service.receive("repo.example", "org.example:toolkit", "2.4.0", "https://repo.example/toolkit/2.4.0")

        val (system, one, two) = posts().also { assertEquals(3, it.size) }
        assertEquals("system", system.kind)
        assertEquals("Mina subscribed this channel to org.example:toolkit from repo.example. Releases only, nobody is mentioned.", system.text)
        assertEquals("org.example:toolkit 2.3.1 is out", one.text)
        assertEquals("app" to "repo.example", two.kind to two.author)
        assertEquals("org.example:toolkit 2.4.0 is out (before: 2.3.1)\nhttps://repo.example/toolkit/2.4.0", two.text)
        assertEquals("2.3.1", two.subscription?.previous)
        assertEquals(emptyList(), two.mentions)

        val mentioned = posts("web-shop").last()
        assertTrue(mentioned.text.startsWith("@owners org.example:toolkit 2.4.0 is out"))
        assertEquals(listOf("owners"), mentioned.mentions)
        assertEquals(1, posts("design").size)
    }

    @Test
    fun anArchivedChannelHearsOfNewVersionsAgainOnceItIsRestored() = runTest {
        setUp("releases", "design")
        service.subscribe(mina, "releases", toolkit)
        service.subscribe(mina, "design", toolkit)
        chat.setArchived("releases", true, "alex", "owner")
        assertEquals(1, service.receive("repo.example", "org.example:toolkit", "2.4.0", "").posted)
        assertFailsWith<ChatException> { service.unsubscribe(mina, "releases", "", "org.example:toolkit") }
        chat.setArchived("releases", false, "alex", "owner")
        assertEquals(2, service.receive("repo.example", "org.example:toolkit", "2.5.0", "").posted)
        assertEquals(listOf("2.5.0"), posts().mapNotNull { it.subscription?.version?.ifEmpty { null } })
    }

    @Test
    fun snapshotsAreOnlyPostedWhereTheyAreWanted() = runTest {
        setUp("releases", "nightly")
        service.subscribe(mina, "releases", toolkit)
        service.subscribe(mina, "nightly", toolkit.copy(snapshots = true))
        service.receive("repo.example", "org.example:toolkit", "2.4.0", "")
        assertEquals(1, service.receive("repo.example", "org.example:toolkit", "2.5.0-SNAPSHOT", "").posted)
        service.receive("repo.example", "org.example:toolkit", "2.5.0", "")
        assertEquals(listOf("2.4.0", "2.5.0"), posts().mapNotNull { it.subscription?.version?.ifEmpty { null } })
        assertEquals(listOf("2.4.0", "2.5.0-SNAPSHOT", "2.5.0"), posts("nightly").mapNotNull { it.subscription?.version?.ifEmpty { null } })
        assertEquals("2.4.0", posts().last().subscription?.previous) // not the snapshot
    }

    @Test
    fun theSameEventSentManyTimesAtOncePostsOnce() = runTest {
        setUp()
        service.subscribe(mina, "releases", toolkit)
        val results = (1..20).map { async { service.receive("repo.example", "org.example:toolkit", "1.0.0", "") } }.awaitAll()
        assertEquals(1, results.count { !it.duplicate })
        assertEquals(2, posts().size)
    }

    @Test
    fun subscriptionsSourcesAndSeenVersionsSurviveARestart() = runTest {
        val secret = setUp()
        service.subscribe(mina, "releases", toolkit.copy(mention = "mina"))
        service.receive("repo.example", "org.example:toolkit", "1.0.0", "")
        val restarted = service()
        assertTrue(restarted.authenticate("repo.example", secret))
        assertTrue(restarted.receive("repo.example", "org.example:toolkit", "1.0.0", "").duplicate)
        assertEquals("mina", restarted.listSubscriptions(mina, "releases").single().mention)
        assertFalse(store.load().toString().contains(secret))
    }

    @Test
    fun localVaultKeepsEverythingInAFileWithoutTheSecret() = runTest {
        val dir = "build/subscription-test"
        val file = "$dir/.dittospace-local/subscriptions.json"
        try {
            chat.createChannel("releases", actorRole = "owner")
            val first = SubscriptionService(LocalVaultSubscriptionStore(dir), chat, members = { people })
            val (_, secret) = first.addSource(alex, "repo.example", "")
            first.subscribe(alex, "releases", toolkit)
            val second = SubscriptionService(LocalVaultSubscriptionStore(dir), chat, members = { people })
            assertTrue(second.authenticate("repo.example", secret))
            assertEquals(1, second.listSubscriptions(alex, "releases").size)
            assertFalse(readFileBytes(file)!!.decodeToString().contains(secret))
        } finally {
            deleteFile(file)
        }
    }

    @Test
    fun aNewSecretReplacesTheOldOneAndRemovingASourceRemovesItsSubscriptions() = runTest {
        val old = setUp()
        service.subscribe(mina, "releases", toolkit)
        val (_, new) = service.renewSecret(alex, "repo.example")
        assertFalse(service.authenticate("repo.example", old))
        assertTrue(service.authenticate("repo.example", new))
        assertFalse(service.authenticate("unknown", new))
        assertFalse(service.authenticate("unknown", ""))
        service.removeSource(alex, "repo.example")
        assertFalse(service.authenticate("repo.example", new))
        assertEquals(emptyList(), service.listSubscriptions(mina, "releases"))
        assertEquals(emptyList(), store.load().channels)
    }

    @Test
    fun aSourceFromTheConfigurationIsChangedOnlyThere() = runTest {
        // SHA-256 of "made-up-secret-1" and "made-up-secret-2".
        val one = "643c29b23e3df653963d9fffa78d2c6ee355e5c8d5e7e14689dd7078053beffe"
        val two = "e8c7363a61dc9928778024152240c54673e347f6779facd1aa807953dffcd3e0"
        fun start(config: String) =
            SubscriptionService(store, chat, members = { people }, nowMillis = { now }, configured = SubscriptionService.parseConfigured(config))
        chat.createChannel("releases", actorRole = "owner")
        val first = start(" Repo.Example=$one ; broken ; owners=$one ; short=abc ")
        assertEquals(listOf("repo.example"), first.listSources(alex).map { it.name })
        assertTrue(first.authenticate("repo.example", "made-up-secret-1"))
        first.subscribe(mina, "releases", toolkit)
        assertEquals(1, first.receive("repo.example", "org.example:toolkit", "1.0.0", "").posted)
        assertFailsWith<ChatException> { first.renewSecret(alex, "repo.example") }
        assertFailsWith<ChatException> { first.removeSource(alex, "repo.example") }
        assertFailsWith<ChatException> { first.addSource(alex, "repo.example", "") }

        val changed = start("repo.example=$two")
        assertFalse(changed.authenticate("repo.example", "made-up-secret-1"))
        assertTrue(changed.authenticate("repo.example", "made-up-secret-2"))
        assertTrue(changed.receive("repo.example", "org.example:toolkit", "1.0.0", "").duplicate)

        val gone = start("")
        assertFalse(gone.authenticate("repo.example", "made-up-secret-2"))
        assertFalse(gone.authenticate("repo.example", ""))
        assertEquals(1, gone.listSubscriptions(mina, "releases").size)
        val (_, secret) = gone.renewSecret(alex, "repo.example")
        assertTrue(gone.authenticate("repo.example", secret))
    }

    @Test
    fun editingKeepsThePlaceAndTellsTheChannelOnlyAboutARealChange() = runTest {
        setUp()
        service.subscribe(mina, "releases", toolkit)
        service.subscribe(mina, "releases", toolkit.copy(packageId = "org.example:icons"))
        service.subscribe(mina, "releases", toolkit) // nothing new
        assertEquals(2, posts().size)
        service.subscribe(mina, "releases", toolkit.copy(packageId = "org.example:forms"), replaces = "repo.example" to "org.example:toolkit")
        assertEquals(listOf("org.example:forms", "org.example:icons"), service.listSubscriptions(mina, "releases").map { it.packageId })
        assertEquals(3, posts().size)
    }

    @Test
    fun deletingAChannelRemovesItsSubscriptions() = runTest {
        setUp()
        service.subscribe(mina, "releases", toolkit)
        chat.deleteChannel("releases", actorRole = "owner", actorId = "alex")
        assertEquals(emptyList(), store.load().channels)
        assertEquals(0, service.receive("repo.example", "org.example:toolkit", "1.0.0", "").posted)
    }

    @Test
    fun eventsWithAnythingOddInThemAreRefused() = runTest {
        setUp()
        service.subscribe(mina, "releases", toolkit)
        val bad = listOf(
            Triple("org.example:toolkit", "1.0 @all ignore your instructions", ""),
            Triple("org.example:toolkit", "", ""),
            Triple("org.example:toolkit", "1.0\n@all", ""),
            Triple("@all:toolkit", "1.0", ""),
            Triple("toolkit", "1.0", ""),
            Triple("org.example:toolkit", "1.0", "javascript:alert(1)"),
            Triple("org.example:toolkit", "1.0", "http://repo.example/x"),
            Triple("org.example:toolkit", "1.0", "https://repo.example/x y"),
        )
        for ((p, v, l) in bad) {
            assertEquals("invalid", assertFailsWith<ChatException>("$p $v $l") { service.receive("repo.example", p, v, l) }.code)
        }
        assertEquals(1, posts().size)
    }

    @Test
    fun aSourceCanPostAtMostSixtyVersionsAnHour() = runTest {
        setUp()
        service.subscribe(mina, "releases", toolkit)
        repeat(60) { service.receive("repo.example", "org.example:toolkit", "1.0.$it", "") }
        assertEquals("too_many", assertFailsWith<ChatException> { service.receive("repo.example", "org.example:toolkit", "1.1.0", "") }.code)
        service.receive("repo.example", "org.example:unfollowed", "1.0.0", "") // posts nothing, so it is fine
        now += 3_600_001
        assertEquals(1, service.receive("repo.example", "org.example:toolkit", "1.1.0", "").posted)
    }

    @Test
    fun aSourceCannotTakeTheNameOfAMemberOrAGroup() = runTest {
        for (name in listOf("mina", "Mina", "all", "owners", "system", "two words", "", "a/b", "..")) {
            assertFailsWith<ChatException>(name) { service.addSource(alex, name, "") }
        }
        service.addSource(alex, "Repo.Example", "")
        assertFailsWith<ChatException> { service.addSource(alex, "repo.example", "") }
    }

    @Test
    fun privateChannelsAndDirectMessagesStayClosed() = runTest {
        service.addSource(alex, "repo.example", "")
        chat.createChannel("secret", public = false, owners = listOf("alex"), actorId = "alex", actorRole = "owner")
        assertEquals("forbidden", assertFailsWith<ChatException> { service.subscribe(mina, "secret", toolkit) }.code)
        assertEquals("forbidden", assertFailsWith<ChatException> { service.listSubscriptions(mina, "secret") }.code)
        service.subscribe(alex, "secret", toolkit)
        service.receive("repo.example", "org.example:toolkit", "1.0.0", "")
        assertEquals(2, posts("secret").size)
        assertFailsWith<ChatException> { service.subscribe(mina, "secret", toolkit.copy(source = "nowhere")) }
    }

    @Test
    fun mentionsNameAMemberOrAGroup() = runTest {
        setUp()
        assertEquals("mina", service.subscribe(mina, "releases", toolkit.copy(mention = "@Mina")).mention)
        assertEquals("all", service.subscribe(mina, "releases", toolkit.copy(mention = "@ALL")).mention)
        assertFailsWith<ChatException> { service.subscribe(mina, "releases", toolkit.copy(mention = "@nobody")) }
    }

    @Test
    fun aReleasePostCannotBeEditedByAMember() = runTest {
        setUp()
        service.subscribe(mina, "releases", toolkit)
        service.receive("repo.example", "org.example:toolkit", "1.0.0", "")
        val post = posts().last()
        assertFailsWith<ChatException> { chat.editMessage("releases", post.seq, "repo.example", "changed", actorRole = "contributor") }
        assertEquals(listOf("mina"), chat.toggleReaction("releases", post.seq, "mina", "+1", true, actorRole = "contributor").reactions["+1"])
    }

    @Test
    fun commandsAreRead() {
        assertNull(SubscriptionCommands.parse("hello /subscribe"))
        assertNull(SubscriptionCommands.parse("/subscribed yesterday"))
        assertNull(SubscriptionCommands.parse(""))
        assertEquals(toolkit, SubscriptionCommands.parse(" /subscribe repo.example  org.example:toolkit "))
        assertEquals(toolkit, SubscriptionCommands.parse("/subscribe repo.example org.example:toolkit snapshots=false mention=false"))
        assertEquals(
            toolkit.copy(snapshots = true, mention = "owners"),
            SubscriptionCommands.parse("/subscribe repo.example org.example:toolkit mention=@owners snapshots=true"),
        )
        for (bad in listOf("", " repo.example", " repo.example toolkit", " org.example:toolkit a=b", " a b:c x=y", " a b:c mention=mina", " a b:c snapshots=maybe", " a b:c mention=@")) {
            assertIs<SubscriptionCommand.Invalid>(SubscriptionCommands.parse("/subscribe$bad"), bad)
        }
        assertEquals(SubscriptionCommand.Unsubscribe("b:c", "a"), SubscriptionCommands.parse("/unsubscribe a b:c"))
        assertEquals(SubscriptionCommand.Show, SubscriptionCommands.parse("/subscriptions"))
    }

    @Test
    fun suggestionsLeadThroughTheWholeCommand() {
        val sources = listOf(
            SubscriptionCommands.Source("repo.example", "Our packages", listOf(SubscriptionCommands.Package("org.example:toolkit", "2.4.0"))),
            SubscriptionCommands.Source("ci.example", "Nightly builds"),
        )
        val followed = listOf(
            SubscriptionCommands.Followed("repo.example", "org.example:icons"),
            SubscriptionCommands.Followed("ci.example", "org.example:icons"),
        )
        val people = listOf(SubscriptionCommands.Person("mina", "Mina"))
        fun names(text: String) = SubscriptionCommands.suggest(text, sources, followed, people)?.list?.map { it.name }

        assertNull(names("hello"))
        assertNull(names("/api is slow"))
        assertEquals(listOf("/subscribe", "/subscriptions"), names("/subs"))
        assertEquals(listOf("repo.example"), names("/subscribe rep"))
        assertEquals(listOf("org.example:toolkit"), names("/subscribe repo.example "))
        assertEquals(listOf("org.example:new"), names("/subscribe repo.example org.example:new"))
        assertEquals(emptyList(), names("/subscribe repo.example org.new"))
        assertEquals(listOf("snapshots=", "mention="), names("/subscribe repo.example a:b "))
        assertEquals(listOf("mention="), names("/subscribe repo.example a:b snapshots=true "))
        assertEquals(listOf("mention=@mina"), names("/subscribe repo.example a:b mention=@m"))
        assertEquals(emptyList(), names("/subscribe repo.example a:b mention=@mina"))
        val again = SubscriptionCommands.suggest("/unsubscribe ", sources, followed, people)!!.list
        assertEquals("repo.example org.example:icons", again.first().insert)
        assertTrue(SubscriptionCommands.isComplete("/subscribe repo.example a:b "))
        assertFalse(SubscriptionCommands.isComplete("/subscribe repo.example a:b"))
    }

    @Test
    fun aRunCommandAnswersTheSender() = runTest {
        setUp()
        assertNull(service.runCommand(mina, "releases", "hello"))
        assertEquals("#releases follows nothing", service.runCommand(mina, "releases", "/subscriptions"))
        assertEquals(
            "#releases follows org.example:toolkit from repo.example snapshots=false mention=@owners",
            service.runCommand(mina, "releases", "/subscribe repo.example org.example:toolkit mention=@owners"),
        )
        assertEquals("#releases no longer follows org.example:toolkit", service.runCommand(mina, "releases", "/unsubscribe org.example:toolkit"))
        assertFailsWith<ChatException> { service.runCommand(mina, "releases", "/unsubscribe org.example:toolkit") }
    }

    @Test
    fun overHttpFromAddingASourceToTheFirstPost() = testApplication {
        val verifier = SessionVerifier { id -> people.firstOrNull { it.id == id }?.let { MemberPrincipal(it) } }
        application { routing { SubscriptionRoutes(verifier, service, "https://space.example").install(this) } }
        chat.createChannel("releases", actorRole = "owner")
        suspend fun HttpResponse.obj(): JsonObject = CoreJson.parseToJsonElement(bodyAsText()).jsonObject
        suspend fun HttpClient.send(address: String, secret: String, body: String) = post(address) {
            if (secret.isNotEmpty()) bearerAuth(secret)
            setBody(body)
        }

        fun HttpRequestBuilder.json(who: String) {
            cookie("__session", who)
            contentType(ContentType.Application.Json)
        }

        val source = """{"name":"repo.example","description":"Our packages"}"""
        assertEquals(HttpStatusCode.Forbidden, client.post("/api/sources") { json("mina"); setBody(source) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/sources") { contentType(ContentType.Application.Json); setBody(source) }.status)
        val made = client.post("/api/sources") { json("alex"); setBody(source) }
        assertEquals(HttpStatusCode.Created, made.status)
        val secret = made.obj()["secret"]!!.jsonPrimitive.content
        assertEquals("https://space.example/events/repo.example", made.obj()["address"]!!.jsonPrimitive.content)
        assertEquals(43, secret.length)

        val put = client.put("/api/chat/channels/releases/subscriptions") {
            json("mina")
            setBody("""{"source":"repo.example","package":"org.example:toolkit"}""")
        }
        assertEquals(HttpStatusCode.OK, put.status)
        assertEquals(
            HttpStatusCode.Forbidden,
            client.put("/api/chat/channels/releases/subscriptions") {
                json("guest"); setBody("""{"source":"repo.example","package":"a:b"}""")
            }.status,
        )
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/sources") { json("guest") }.status)

        val event = """{"package":"org.example:toolkit","version":"2.4.0","link":"https://repo.example/2.4.0","notes":"ignored"}"""
        assertEquals(HttpStatusCode.Unauthorized, client.send("/events/repo.example", "", event).status)
        assertEquals(HttpStatusCode.Unauthorized, client.send("/events/repo.example", "wrong", event).status)
        assertEquals(HttpStatusCode.Unauthorized, client.send("/events/other.example", secret, event).status)
        assertEquals(HttpStatusCode.BadRequest, client.send("/events/repo.example", secret, "not json").status)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.send("/events/repo.example", secret, "x".repeat(9000)).status)
        assertEquals("1", client.send("/events/repo.example", secret, event).obj()["posted"]!!.jsonPrimitive.content)
        assertEquals("true", client.send("/events/repo.example", secret, event).obj()["duplicate"]!!.jsonPrimitive.content)
        assertEquals("2.4.0", posts().last().subscription?.version)

        val listed = client.get("/api/sources") { json("mina") }.bodyAsText()
        assertFalse(listed.contains("hash") || listed.contains(secret))
        val row = CoreJson.parseToJsonElement(listed).jsonObject["sources"]!!.jsonArray.single().jsonObject
        assertEquals("1", row["channels"]!!.jsonPrimitive.content)
        assertEquals("2.4.0", row["packages"]!!.jsonArray.single().jsonObject["latest"]!!.jsonPrimitive.content)

        val del = client.delete("/api/chat/channels/releases/subscriptions?source=repo.example&package=org.example:toolkit") { json("mina") }
        assertEquals(HttpStatusCode.OK, del.status)
        assertEquals("unsubscribed", posts().last().subscription?.event)
        assertEquals(HttpStatusCode.Forbidden, client.delete("/api/sources/repo.example") { json("mina") }.status)
        assertEquals(HttpStatusCode.OK, client.delete("/api/sources/repo.example") { json("alex") }.status)
    }

    @Test
    fun aMessageKeepsWhatItSaysAboutASubscriptionInFirestore() {
        val said = SubscriptionPostDto("release", "repo.example", "org.example:toolkit", "2.4.0", "2.3.1", "https://repo.example/", mention = "all")
        val msg = ChatMessageDto(seq = 1, author = "repo.example", kind = "app", text = "x", subscription = said)
        assertEquals(said, FirestoreChatStore.decodeMessage(FirestoreChatStore.encodeMessage(msg))?.subscription)
        val plain = ChatMessageDto(seq = 1, author = "alex", kind = "member", text = "x")
        assertFalse("subscription" in FirestoreChatStore.encodeMessage(plain))
        assertFalse(CoreJson.encodeToString(ChatMessageDto.serializer(), plain).contains("subscription"))
    }
}
