package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import space.ditto.core.ChatMessageDto
import space.ditto.server.core.chat.ChannelRecord
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.ReadCursorRecord
import space.ditto.server.core.gcp.FirestoreChatStore
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirestoreChatStoreTest {
    private class FakeFirestoreServer(
        private val projectId: String = "test-proj",
    ) {
        val docs = linkedMapOf<String, JsonObject>() // docPath -> decoded plain JSON fields
        var failCommits = false
        var getCount = 0
        var patchCount = 0
        var deleteCount = 0
        val requestedPaths = mutableListOf<String>()

        private val rootPrefix = "/v1/projects/$projectId/databases/(default)/documents/"

        fun seed(path: String, fields: JsonObject) {
            docs[path.trimStart('/')] = fields
        }

        private fun encodeDocResponse(path: String, fields: JsonObject): String = CoreJson.encodeToString(
            buildJsonObject {
                put("name", "projects/$projectId/databases/(default)/documents/$path")
                put("fields", FirestoreClient.encodeFields(fields))
            },
        )

        fun client(): FirestoreClient {
            val http = HttpClient(MockEngine { req ->
                val rel = req.url.encodedPath.removePrefix(rootPrefix).trimStart('/')
                requestedPaths += "${req.method.value} $rel"
                val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                when (req.method) {
                    HttpMethod.Get -> {
                        getCount++
                        val direct = docs[rel]
                        if (direct != null) {
                            respond(encodeDocResponse(rel, direct), HttpStatusCode.OK, jsonHeaders)
                        } else {
                            // Collection listing: direct children under `rel/`
                            val prefix = "$rel/"
                            val children = docs.entries.filter { (k, _) ->
                                k.startsWith(prefix) && '/' !in k.removePrefix(prefix)
                            }
                            if (children.isNotEmpty() || rel == "channels") {
                                val body = CoreJson.encodeToString(
                                    buildJsonObject {
                                        put("documents", buildJsonArray {
                                            for ((path, f) in children) {
                                                add(buildJsonObject {
                                                    put("name", "projects/$projectId/databases/(default)/documents/$path")
                                                    put("fields", FirestoreClient.encodeFields(f))
                                                })
                                            }
                                        })
                                    },
                                )
                                respond(body, HttpStatusCode.OK, jsonHeaders)
                            } else {
                                respond("{}", HttpStatusCode.NotFound, jsonHeaders)
                            }
                        }
                    }

                    HttpMethod.Patch -> {
                        patchCount++
                        val rawBody = req.body.toByteArray().decodeToString()
                        val parsed = CoreJson.parseToJsonElement(rawBody).jsonObject
                        val rawFields = parsed["fields"]?.jsonObject ?: JsonObject(emptyMap())
                        val incoming = FirestoreClient.decodeFields(rawFields)
                        val mask = req.url.parameters.getAll("updateMask.fieldPaths").orEmpty()
                        val merged = if (mask.isNotEmpty() && rel in docs) {
                            val existing = docs[rel]!!.toMutableMap()
                            for (field in mask) {
                                incoming[field]?.let { existing[field] = it }
                            }
                            JsonObject(existing)
                        } else {
                            incoming
                        }
                        docs[rel] = merged
                        respond(encodeDocResponse(rel, merged), HttpStatusCode.OK, jsonHeaders)
                    }

                    HttpMethod.Post -> {
                        assertTrue(req.url.encodedPath.endsWith("/documents:commit"))
                        if (failCommits) return@MockEngine respond("{}", HttpStatusCode.ServiceUnavailable, jsonHeaders)
                        val writes = CoreJson.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject["writes"]!!.jsonArray
                        for (w in writes.map { it.jsonObject }) {
                            val update = w["update"]!!.jsonObject
                            val path = update["name"]!!.jsonPrimitive.content.substringAfter("/documents/")
                            val incoming = FirestoreClient.decodeFields(update["fields"]!!.jsonObject)
                            docs[path] = if ("updateMask" in w) JsonObject(docs[path].orEmpty() + incoming) else incoming
                        }
                        respond("{}", HttpStatusCode.OK, jsonHeaders)
                    }

                    HttpMethod.Delete -> {
                        deleteCount++
                        val existed = docs.remove(rel) != null
                        if (existed) {
                            respond("{}", HttpStatusCode.OK, jsonHeaders)
                        } else {
                            respond("{}", HttpStatusCode.NotFound, jsonHeaders)
                        }
                    }

                    else -> respond("{}", HttpStatusCode.MethodNotAllowed, jsonHeaders)
                }
            })
            return FirestoreClient(
                http = http,
                tokenProvider = object : TokenProvider {
                    override suspend fun accessToken(): String = "fake-tok"
                },
                projectId = projectId,
            )
        }
    }

    @Test
    fun readsWritesCachesAndDeletesLiveChannelDocsWithLegacyHeadSeqFallback() = runTest {
        val server = FakeFirestoreServer()
        server.seed(
            "channels/general",
            buildJsonObject {
                put("kind", "channel")
                put("name", "general")
                put("project", "")
                put("topic", "Company wide")
                put("members", JsonArray(emptyList()))
                put("owners", JsonArray(listOf(JsonPrimitive("remy"))))
                put("pins", JsonArray(listOf(JsonPrimitive(3L))))
                put("seq", 12L)
                put("chunks", buildJsonArray {
                    add(buildJsonObject {
                        put("n", 0)
                        put("first_seq", 1L)
                        put("count", 12)
                    })
                })
                put("wake_on", "mentions")
                put("coordinators", JsonArray(listOf(JsonPrimitive("ds-ag"))))
            },
        )
        server.seed(
            "channels/legacy",
            buildJsonObject {
                put("kind", "channel")
                put("name", "legacy")
                put("head_seq", 7L)
            },
        )

        val store = FirestoreChatStore(server.client())
        val first = store.listChannels()
        assertEquals(2, first.size)
        val general = first.first { it.id == "general" }
        assertEquals(12L, general.headSeq)
        assertEquals(listOf("remy"), general.owners)
        assertEquals(listOf(3L), general.pins)
        val legacy = first.first { it.id == "legacy" }
        assertEquals(7L, legacy.headSeq)

        // Second listChannels hits in-memory cache (no additional GETs).
        val getsBefore = server.getCount
        val cached = store.listChannels()
        assertEquals(2, cached.size)
        assertEquals(getsBefore, server.getCount)
        assertTrue(server.requestedPaths.none { it.contains("chat_channels") })

        // Saving channel writes live `channels/{id}` schema with `seq` and preserves `chunks`.
        store.saveChannel(general.copy(topic = "Updated topic"))
        val savedDoc = server.docs["channels/general"]!!
        assertEquals("Updated topic", savedDoc["topic"]?.jsonPrimitive?.content)
        assertEquals(12L, savedDoc["seq"]?.jsonPrimitive?.longOrNull)
        assertEquals(1, savedDoc["chunks"]?.jsonArray?.size)
        assertEquals("Updated topic", store.getChannel("general")?.topic)

        // Archived is kept in the document, so it survives a restart. A document without it is open.
        store.saveChannel(general.copy(archived = true))
        assertEquals("true", server.docs["channels/general"]!!["archived"]?.jsonPrimitive?.content)
        val restarted = FirestoreChatStore(server.client())
        assertEquals(listOf(true, false), listOf("general", "legacy").map { restarted.getChannel(it)?.archived })

        // Deleting a channel deletes `channels/{id}` and evicts cache.
        assertTrue(store.deleteChannel("legacy"))
        assertNull(server.docs["channels/legacy"])
        assertNull(store.getChannel("legacy"))
        assertEquals(1, store.listChannels().size)
    }

    @Test
    fun chunksRollOverAt200MessagesAndSupportInPlaceEditsDeletesAndReactions() = runTest {
        val server = FakeFirestoreServer()
        val store = FirestoreChatStore(server.client())
        store.saveChannel(ChannelRecord(id = "dittospace", name = "dittospace", project = "dittospace"))

        // Write 205 messages: 1..200 -> chunks/000000, 201..205 -> chunks/000001
        for (i in 1L..205L) {
            store.saveMessage(
                "dittospace",
                ChatMessageDto(
                    seq = i,
                    author = if (i % 2L == 0L) "ds-ag" else "remy",
                    kind = "member",
                    text = "msg #$i",
                    threadOf = if (i == 5L) 1L else 0L,
                    at = "2026-12-20T00:00:${i.toString().padStart(2, '0')}Z",
                ),
            )
        }

        val chunk0 = server.docs["channels/dittospace/chunks/000000"]
        val chunk1 = server.docs["channels/dittospace/chunks/000001"]
        assertNotNull(chunk0)
        assertNotNull(chunk1)
        assertEquals(200, chunk0["msgs"]?.jsonArray?.size)
        assertEquals(5, chunk1["msgs"]?.jsonArray?.size)

        // Verify in_channel flag on top-level vs thread reply
        val msg1Obj = chunk0["msgs"]!!.jsonArray[0].jsonObject
        val msg5Obj = chunk0["msgs"]!!.jsonArray[4].jsonObject
        assertEquals(true, msg1Obj["in_channel"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, msg5Obj["in_channel"]?.jsonPrimitive?.booleanOrNull)

        // Verify channel doc tracks seq=205 and both chunk refs
        val chanDoc = server.docs["channels/dittospace"]!!
        assertEquals(205L, chanDoc["seq"]?.jsonPrimitive?.longOrNull)
        val chunkRefs = chanDoc["chunks"]!!.jsonArray
        assertEquals(2, chunkRefs.size)
        assertEquals(0, chunkRefs[0].jsonObject["n"]?.jsonPrimitive?.intOrNull)
        assertEquals(200, chunkRefs[0].jsonObject["count"]?.jsonPrimitive?.intOrNull)
        assertEquals(1, chunkRefs[1].jsonObject["n"]?.jsonPrimitive?.intOrNull)
        assertEquals(5, chunkRefs[1].jsonObject["count"]?.jsonPrimitive?.intOrNull)

        // In-place edit of msg #50 in chunk 000000 must NOT regress channel seq or duplicate msg!
        store.saveMessage(
            "dittospace",
            ChatMessageDto(
                seq = 50L,
                author = "ds-ag",
                kind = "member",
                text = "msg #50 edited",
                editedAt = "2026-12-20T01:00:00Z",
                at = "2026-12-20T00:00:50Z",
            ),
        )
        // In-place reaction + delete on chunk 000001
        store.saveMessage(
            "dittospace",
            ChatMessageDto(
                seq = 203L,
                author = "remy",
                kind = "member",
                text = "msg #203",
                reactions = mapOf("eyes" to listOf("ds-ag")),
                at = "2026-12-20T00:03:23Z",
            ),
        )

        assertEquals(205L, server.docs["channels/dittospace"]!!["seq"]?.jsonPrimitive?.longOrNull)
        val all = store.listMessages("dittospace")
        assertEquals(205, all.size)
        assertEquals("msg #50 edited", all.first { it.seq == 50L }.text)
        assertEquals("2026-12-20T01:00:00Z", all.first { it.seq == 50L }.editedAt)
        assertEquals(mapOf("eyes" to listOf("ds-ag")), all.first { it.seq == 203L }.reactions)
    }

    /** On 2026-12-22 a post stored its message but not the channel's new head; the next post would have replaced it. */
    @Test
    fun aHeadBehindTheStoredMessagesNeverMakesAPostReplaceOne() = runTest {
        val server = FakeFirestoreServer()
        val before = FirestoreChatStore(server.client())
        before.saveChannel(ChannelRecord(id = "examplecad", name = "examplecad"))
        val chatBefore = ChatService(before)
        for (n in 1..3) chatBefore.postMessage("examplecad", "erin", "message $n", actorRole = "owner")
        val stale = server.docs["channels/examplecad"]!!
        server.seed("channels/examplecad", JsonObject(stale + ("seq" to JsonPrimitive(2L))))

        // A new server instance reads the stale head.
        val chat = ChatService(FirestoreChatStore(server.client()))
        assertEquals(3L, chat.readMessages("examplecad", "erin", actorRole = "owner").headSeq)
        assertEquals(4L, chat.postMessage("examplecad", "erin", "message 4", actorRole = "owner").seq)
        assertEquals(listOf("message 1", "message 2", "message 3", "message 4"), chat.readMessages("examplecad", "erin", actorRole = "owner").messages.map { it.text })
        assertEquals(4L, server.docs["channels/examplecad"]!!["seq"]?.jsonPrimitive?.longOrNull)
    }

    @Test
    fun aPostThatFailsStoresNothingAndTheNextOneWorks() = runTest {
        val server = FakeFirestoreServer()
        val store = FirestoreChatStore(server.client())
        store.saveChannel(ChannelRecord(id = "general", name = "general"))
        val chat = ChatService(store)
        server.failCommits = true
        assertFails { chat.postMessage("general", "erin", "lost", actorRole = "owner") }
        server.failCommits = false
        assertEquals(1L, chat.postMessage("general", "erin", "kept", actorRole = "owner").seq)
        assertEquals(listOf("kept"), chat.readMessages("general", "erin", actorRole = "owner").messages.map { it.text })
    }

    @Test
    fun listMessagesFallsBackToChunk000000WhenChannelChunksArrayIsEmpty() = runTest {
        val server = FakeFirestoreServer()
        server.seed(
            "channels/fallback",
            buildJsonObject {
                put("kind", "channel")
                put("name", "fallback")
                put("seq", 1L)
                put("chunks", JsonArray(emptyList()))
            },
        )
        server.seed(
            "channels/fallback/chunks/000000",
            buildJsonObject {
                put("n", 0)
                put("msgs", buildJsonArray {
                    add(buildJsonObject {
                        put("seq", 1L)
                        put("author", "remy")
                        put("kind", "member")
                        put("text", "seeded in chunk 0")
                        put("at", "2026-12-20T00:00:00Z")
                    })
                })
            },
        )

        val store = FirestoreChatStore(server.client())
        val msgs = store.listMessages("fallback")
        assertEquals(1, msgs.size)
        assertEquals("seeded in chunk 0", msgs[0].text)
    }

    @Test
    fun chatStateCursorsReadAndPreserveOtherChannels() = runTest {
        val server = FakeFirestoreServer()
        server.seed(
            "chat_state/remy",
            buildJsonObject {
                put("channels", buildJsonObject {
                    put("general", buildJsonObject {
                        put("last_read_seq", 10L)
                        put("muted", false)
                        put("starred", true)
                        put("mentions", 2)
                    })
                    put("dittospace", buildJsonObject {
                        put("last_read_seq", 5L)
                        put("muted", false)
                        put("starred", false)
                        put("mentions", 1)
                    })
                })
                put("last_mention", buildJsonObject { put("channel", "general") })
            },
        )

        val store = FirestoreChatStore(server.client())
        val curGen = store.getCursor("general", "remy")
        assertEquals(10L, curGen.lastReadSeq)
        assertFalse(curGen.muted)
        assertTrue(curGen.starred)

        // Update dittospace cursor — must preserve general AND last_mention on chat_state/remy
        store.saveCursor("dittospace", "remy", ReadCursorRecord(lastReadSeq = 14L, muted = true, starred = false))
        val doc = server.docs["chat_state/remy"]!!
        val chans = doc["channels"]!!.jsonObject
        assertEquals(10L, chans["general"]!!.jsonObject["last_read_seq"]?.jsonPrimitive?.longOrNull)
        assertEquals(true, chans["general"]!!.jsonObject["starred"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(2, chans["general"]!!.jsonObject["mentions"]?.jsonPrimitive?.intOrNull)

        assertEquals(14L, chans["dittospace"]!!.jsonObject["last_read_seq"]?.jsonPrimitive?.longOrNull)
        assertEquals(true, chans["dittospace"]!!.jsonObject["muted"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(0, chans["dittospace"]!!.jsonObject["mentions"]?.jsonPrimitive?.intOrNull)
        assertNotNull(doc["last_mention"])
    }

    @Test
    fun channelCacheExpiresSoOtherInstancesDropDeletedChannels() = runTest {
        val server = FakeFirestoreServer()
        server.seed(
            "channels/general",
            buildJsonObject {
                put("kind", "channel")
                put("name", "general")
                put("public", true)
                put("public_visible", true)
                put("seq", 1L)
            },
        )
        server.seed(
            "channels/temp",
            buildJsonObject {
                put("kind", "channel")
                put("name", "temp")
                put("public", true)
                put("public_visible", true)
                put("seq", 2L)
            },
        )

        var now = 1_000L
        val instanceA = FirestoreChatStore(server.client(), channelCacheTtlMillis = 15_000L, nowMillis = { now })
        val instanceB = FirestoreChatStore(server.client(), channelCacheTtlMillis = 15_000L, nowMillis = { now })
        val instanceC = FirestoreChatStore(server.client(), channelCacheTtlMillis = 15_000L, nowMillis = { now })

        // All instances warm their caches.
        assertEquals(setOf("general", "temp"), instanceA.listChannels().map { it.id }.toSet())
        assertEquals(setOf("general", "temp"), instanceB.listChannels().map { it.id }.toSet())
        assertEquals(setOf("general", "temp"), instanceC.listChannels().map { it.id }.toSet())

        // Instance A deletes #temp.
        assertTrue(instanceA.deleteChannel("temp"))
        assertEquals(listOf("general"), instanceA.listChannels().map { it.id })
        assertNull(instanceA.getChannel("temp"))

        // Within TTL, instance B hits its cache without extra Firestore GETs.
        now += 5_000L
        val getsBefore = server.getCount
        assertEquals(2, instanceB.listChannels().size)
        assertEquals(getsBefore, server.getCount)

        // Once TTL expires, instance B refreshes from Firestore and evicts the deleted channel.
        now += 15_000L
        assertEquals(listOf("general"), instanceB.listChannels().map { it.id })
        assertNull(instanceB.getChannel("temp"))

        // Instance C calling getChannel directly after TTL expiry also verifies against Firestore and evicts it.
        assertNull(instanceC.getChannel("temp"))
        assertEquals(listOf("general"), instanceC.listChannels().map { it.id })
    }
}
