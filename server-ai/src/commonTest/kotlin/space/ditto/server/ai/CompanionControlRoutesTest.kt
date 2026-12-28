package space.ditto.server.ai

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.CoreServerConfig
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.git.GitHubClient
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class CompanionControlRoutesTest {
    private class MockFirestore(var failOnDeliveriesPatch: Boolean = false) {
        val docs = linkedMapOf<String, JsonObject>()

        fun client(): FirestoreClient {
            val rootPrefix = "/v1/projects/proj/databases/(default)/documents/"
            val http = HttpClient(MockEngine { req ->
                val rel = req.url.encodedPath.removePrefix(rootPrefix).trim('/')
                when (req.method) {
                    HttpMethod.Get -> {
                        val exact = docs[rel]
                        if (exact != null) {
                            val body = buildJsonObject {
                                put("name", "projects/proj/databases/(default)/documents/$rel")
                                put("fields", exact)
                            }
                            respond(
                                content = CoreJson.encodeToString(body),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        } else if ('/' !in rel) {
                            val prefix = "$rel/"
                            val matches = docs.entries.filter { (k, _) ->
                                k.startsWith(prefix) && '/' !in k.removePrefix(prefix)
                            }
                            val body = buildJsonObject {
                                put("documents", buildJsonArray {
                                    for ((k, fields) in matches) {
                                        add(buildJsonObject {
                                            put("name", "projects/proj/databases/(default)/documents/$k")
                                            put("fields", fields)
                                        })
                                    }
                                })
                            }
                            respond(
                                content = CoreJson.encodeToString(body),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        } else {
                            respond("{}", HttpStatusCode.NotFound)
                        }
                    }
                    HttpMethod.Patch -> {
                        if (failOnDeliveriesPatch && rel.startsWith("deliveries/")) {
                            respond("""{"error":"unavailable"}""", HttpStatusCode.ServiceUnavailable)
                        } else {
                            val bodyText = req.body.toByteArray().decodeToString()
                            val newFields = CoreJson.parseToJsonElement(bodyText).jsonObject["fields"]!!.jsonObject
                            val merged = docs[rel]?.toMutableMap() ?: linkedMapOf()
                            for ((k, v) in newFields) merged[k] = v
                            docs[rel] = JsonObject(merged)
                            val body = buildJsonObject {
                                put("name", "projects/proj/databases/(default)/documents/$rel")
                                put("fields", docs[rel]!!)
                            }
                            respond(
                                content = CoreJson.encodeToString(body),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    }
                    HttpMethod.Delete -> {
                        val existed = docs.remove(rel) != null
                        if (existed) respond("{}", HttpStatusCode.OK) else respond("{}", HttpStatusCode.NotFound)
                    }
                    else -> respond("", HttpStatusCode.MethodNotAllowed)
                }
            })
            return FirestoreClient(
                http = http,
                tokenProvider = object : TokenProvider {
                    override suspend fun accessToken(): String = "gcp-tok"
                },
                projectId = "proj",
            )
        }
    }

    private fun mockGitHub(files: Map<String, String>): GitHubClient {
        val http = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath.removePrefix("/repos/org/data/contents/")
            val content = files[path]
            if (req.method == HttpMethod.Get && content != null) {
                val body = buildJsonObject {
                    put("path", path)
                    put("sha", "sha-1")
                    put("encoding", "base64")
                    put("content", Base64.encode(content.encodeToByteArray()))
                }
                respond(
                    content = CoreJson.encodeToString(body),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                respond("{}", HttpStatusCode.NotFound)
            }
        })
        return GitHubClient(http = http, owner = "org", repo = "data", tokenProvider = { "gh-tok" })
    }

    private fun testActors(): Pair<AccessControl, SessionVerifier> {
        val ac = AccessControl(
            initialConfig = AccessConfig.DEFAULT.copy(
                actors = mapOf("helper" to listOf("dittospace assistant")),
            ),
        )
        val owner = Member(id = "erin", name = "Erin", role = "owner")
        val member = Member(id = "bob", name = "Bob", role = "contributor")
        val helper = Member(id = "helper", name = "Helper", role = "contributor")
        val guest = Member(id = "guest", name = "Guest", role = "default")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "owner" -> MemberPrincipal(owner)
                "member" -> MemberPrincipal(member)
                "helper" -> MemberPrincipal(helper)
                "guest" -> MemberPrincipal(guest)
                else -> null
            }
        }
        return ac to verifier
    }

    @Test
    fun deviceControlEnforcesPermissionsErrorsWireFormatAndAck() = testApplication {
        val (ac, verifier) = testActors()
        val fsMock = MockFirestore()
        val plugin = AiServerPlugin(
            verifier = verifier,
            companionAuth = CompanionAuthenticator { tok ->
                when (tok) {
                    "tok-desk" -> "pc-desk"
                    "tok-lap" -> "pc-laptop"
                    else -> null
                }
            },
            firestore = fsMock.client(),
            accessControl = ac,
        )
        application {
            configureCoreServer(CoreServerConfig(version = "ctrl-test"), listOf(plugin))
        }
        startApplication()

        // 1. Unauthenticated -> 401
        val unauth = client.post("/api/devices/control") {
            contentType(ContentType.Application.Json)
            setBody("""{"cmd":"quiet_on"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)

        // 2. Member & Guest lack ROBOTS_MANAGE -> 403 with exact error code "owner_only" (no message field overriding it)
        for (cookie in listOf("member", "guest")) {
            val res = client.post("/api/devices/control") {
                cookie("__session", cookie)
                contentType(ContentType.Application.Json)
                setBody("""{"cmd":"quiet_on"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, res.status, "expected 403 for $cookie")
            val obj = CoreJson.parseToJsonElement(res.bodyAsText()).jsonObject
            assertEquals("owner_only", obj["error"]?.jsonPrimitive?.content)
            assertEquals("ROBOTS_MANAGE", obj["permission"]?.jsonPrimitive?.content)
            assertNull(obj["message"], "must omit message so SettingsScreen matches owner_only")
        }

        // 3. Invalid JSON & unknown cmd -> 400
        val badJson = client.post("/api/devices/control") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("{broken")
        }
        assertEquals(HttpStatusCode.BadRequest, badJson.status)
        assertEquals("bad_json", CoreJson.parseToJsonElement(badJson.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content)

        val badCmd = client.post("/api/devices/control") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("""{"cmd":"reboot"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badCmd.status)
        assertEquals("unknown_cmd", CoreJson.parseToJsonElement(badCmd.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content)

        // 4. No paired PCs -> 409 no_paired_pc (when device omitted), 404 unknown_device (when device named)
        val noPc = client.post("/api/devices/control") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("""{"cmd":"connect_apps"}""")
        }
        assertEquals(HttpStatusCode.Conflict, noPc.status)
        val noPcObj = CoreJson.parseToJsonElement(noPc.bodyAsText()).jsonObject
        assertEquals("no_paired_pc", noPcObj["error"]?.jsonPrimitive?.content)
        assertNull(noPcObj["message"])

        val unknownBeforePair = client.post("/api/devices/control") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("""{"cmd":"quiet_on","device":"pc-missing"}""")
        }
        assertEquals(HttpStatusCode.NotFound, unknownBeforePair.status)
        assertEquals("unknown_device", CoreJson.parseToJsonElement(unknownBeforePair.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content)

        // 5. Pair one PC -> omitting device auto-selects it; all 5 commands accepted; dittospace assistant also allowed
        plugin.coordinators.upsertCompanionDevice(CompanionDevice(id = "pc-desk", label = "Desk PC", platform = "windows"))

        val singlePcRes = client.post("/api/devices/control") {
            cookie("__session", "helper") // dittospace assistant holds ROBOTS_MANAGE
            contentType(ContentType.Application.Json)
            setBody("""{"cmd":"connect_apps"}""")
        }
        assertEquals(HttpStatusCode.Accepted, singlePcRes.status)
        val singleBody = CoreJson.parseToJsonElement(singlePcRes.bodyAsText()).jsonObject
        val wakeId = singleBody["wake_id"]!!.jsonPrimitive.content
        assertTrue(wakeId.startsWith("w_ctl_"), wakeId)
        assertEquals("pc-desk", singleBody["device"]?.jsonPrimitive?.content)
        assertEquals("connect_apps", singleBody["cmd"]?.jsonPrimitive?.content)

        // Verify exact Firestore deliveries/{wakeId} schema expected by companion DeliveryListener
        val mirrored = fsMock.docs["deliveries/$wakeId"]
        assertNotNull(mirrored, "control delivery must be written to Firestore deliveries/$wakeId")
        assertEquals("control", mirrored["route"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)
        assertEquals("pc-desk", mirrored["device"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)
        assertEquals("pending", mirrored["state"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)
        assertEquals("connect_apps", mirrored["cmd"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)
        assertNotNull(mirrored["created"]!!.jsonObject["timestampValue"])
        assertNotNull(mirrored["expires"]!!.jsonObject["timestampValue"])

        for (cmd in listOf("quiet_on", "quiet_off", "pause", "resume")) {
            val r = client.post("/api/devices/control") {
                cookie("__session", "owner")
                contentType(ContentType.Application.Json)
                setBody("""{"cmd":"$cmd","device":"pc-desk"}""")
            }
            assertEquals(HttpStatusCode.Accepted, r.status, "expected 202 for $cmd")
            assertEquals(cmd, CoreJson.parseToJsonElement(r.bodyAsText()).jsonObject["cmd"]?.jsonPrimitive?.content)
        }

        // 6. Pair a second PC -> omitting device returns 400 pick_a_device; naming device succeeds
        plugin.coordinators.upsertCompanionDevice(CompanionDevice(id = "pc-laptop", label = "Laptop", platform = "windows"))
        val pickRes = client.post("/api/devices/control") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("""{"cmd":"connect_apps"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, pickRes.status)
        val pickObj = CoreJson.parseToJsonElement(pickRes.bodyAsText()).jsonObject
        assertEquals("pick_a_device", pickObj["error"]?.jsonPrimitive?.content)
        assertNull(pickObj["message"])

        val explicitRes = client.post("/api/devices/control") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("""{"cmd":"pause","device":"pc-laptop"}""")
        }
        assertEquals(HttpStatusCode.Accepted, explicitRes.status)
        assertEquals("pc-laptop", CoreJson.parseToJsonElement(explicitRes.bodyAsText()).jsonObject["device"]?.jsonPrimitive?.content)

        // 7. Companion ack enforces device ownership on control deliveries and updates Firestore state
        val wrongDeviceAck = client.post("/companion/ack") {
            header(HttpHeaders.Authorization, "Bearer tok-lap")
            contentType(ContentType.Application.Json)
            setBody("""{"wake_id":"$wakeId","result":"sent"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, wrongDeviceAck.status)
        assertEquals("not_your_delivery", CoreJson.parseToJsonElement(wrongDeviceAck.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content)

        val rightDeviceAck = client.post("/companion/ack") {
            header(HttpHeaders.Authorization, "Bearer tok-desk")
            contentType(ContentType.Application.Json)
            setBody("""{"wake_id":"$wakeId","result":"sent"}""")
        }
        assertEquals(HttpStatusCode.NoContent, rightDeviceAck.status)
        assertEquals("sent", fsMock.docs["deliveries/$wakeId"]!!["state"]!!.jsonObject["stringValue"]!!.jsonPrimitive.content)

        // 8. Storage failure -> 503 unavailable
        fsMock.failOnDeliveriesPatch = true
        val unavail = client.post("/api/devices/control") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("""{"cmd":"quiet_on","device":"pc-desk"}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, unavail.status)
        val unavailObj = CoreJson.parseToJsonElement(unavail.bodyAsText()).jsonObject
        assertEquals("unavailable", unavailObj["error"]?.jsonPrimitive?.content)
        assertNull(unavailObj["message"])
    }

    @Test
    fun runtimePatchAndDeleteEnforceAdminValidationConflictAndPersistence() = testApplication {
        val (ac, verifier) = testActors()
        val yaml = """
            runtimes:
              - id: claude-1
                kind: claude
                label: Claude account 1
              - id: codex-local
                kind: codex-local
                label: Codex
                device: pc-old
              - id: antigravity
                kind: antigravity
                label: Antigravity
        """.trimIndent()
        val gh = mockGitHub(mapOf("config/runtimes.yaml" to yaml))
        val fsMock = MockFirestore()
        val plugin = AiServerPlugin(
            verifier = verifier,
            github = gh,
            firestore = fsMock.client(),
            accessControl = ac,
        )
        plugin.coordinators.register(
            CoordinatorRecord(id = "demo-claude", project = "demo", runtime = "claude-1"),
        )
        application {
            configureCoreServer(CoreServerConfig(version = "rt-test"), listOf(plugin))
        }
        startApplication()

        // 1. Auth & permission checks (ROBOTS_MANAGE required)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.patch("/api/runtimes/codex-local") {
                contentType(ContentType.Application.Json)
                setBody("""{"label":"Nope"}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.delete("/api/runtimes/codex-local") {
                contentType(ContentType.Application.Json)
            }.status,
        )

        for (cookie in listOf("member", "guest")) {
            val pRes = client.patch("/api/runtimes/codex-local") {
                cookie("__session", cookie)
                contentType(ContentType.Application.Json)
                setBody("""{"label":"Nope"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, pRes.status, "PATCH should be 403 for $cookie")
            assertEquals("ROBOTS_MANAGE", CoreJson.parseToJsonElement(pRes.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)

            val dRes = client.delete("/api/runtimes/codex-local") {
                cookie("__session", cookie)
                contentType(ContentType.Application.Json)
            }
            assertEquals(HttpStatusCode.Forbidden, dRes.status, "DELETE should be 403 for $cookie")
            assertEquals("ROBOTS_MANAGE", CoreJson.parseToJsonElement(dRes.bodyAsText()).jsonObject["permission"]?.jsonPrimitive?.content)
        }

        // Actor with ROBOTS_MANAGE (helper / dittospace assistant) is allowed to PATCH runtimes
        val helperPatch = client.patch("/api/runtimes/codex-local") {
            cookie("__session", "helper")
            contentType(ContentType.Application.Json)
            setBody("""{"label":"Codex (helper)"}""")
        }
        assertEquals(HttpStatusCode.OK, helperPatch.status, "PATCH should succeed for ROBOTS_MANAGE actor")
        assertEquals("Codex (helper)", CoreJson.parseToJsonElement(helperPatch.bodyAsText()).jsonObject["label"]?.jsonPrimitive?.content)

        // 2. PATCH validation errors
        assertEquals(
            HttpStatusCode.BadRequest,
            client.patch("/api/runtimes/codex-local") {
                cookie("__session", "owner")
                contentType(ContentType.Application.Json)
                setBody("{bad")
            }.status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.patch("/api/runtimes/codex-local") {
                cookie("__session", "owner")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }.status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.patch("/api/runtimes/codex-local") {
                cookie("__session", "owner")
                contentType(ContentType.Application.Json)
                setBody("""{"label":"   "}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.NotFound,
            client.patch("/api/runtimes/does-not-exist") {
                cookie("__session", "owner")
                contentType(ContentType.Application.Json)
                setBody("""{"label":"Ghost"}""")
            }.status,
        )

        // 3. PATCH updates label + device and persists
        val editRes = client.patch("/api/runtimes/codex-local") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("""{"label":"Codex (desk)","device":"pc-desk"}""")
        }
        assertEquals(HttpStatusCode.OK, editRes.status)
        val editObj = CoreJson.parseToJsonElement(editRes.bodyAsText()).jsonObject
        assertEquals("codex-local", editObj["id"]?.jsonPrimitive?.content)
        assertEquals("Codex (desk)", editObj["label"]?.jsonPrimitive?.content)
        assertEquals("pc-desk", editObj["device"]?.jsonPrimitive?.content)

        // PATCH clearing device with "" sets device to null while keeping label
        val clearDev = client.patch("/api/runtimes/codex-local") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("""{"device":""}""")
        }
        assertEquals(HttpStatusCode.OK, clearDev.status)
        val clearObj = CoreJson.parseToJsonElement(clearDev.bodyAsText()).jsonObject
        assertEquals("Codex (desk)", clearObj["label"]?.jsonPrimitive?.content)
        assertTrue(clearObj["device"] == null || clearObj["device"] is JsonNull, "device should be cleared: $clearObj")

        // PATCH on cloud runtime updates label and keeps device null
        val cloudEdit = client.patch("/api/runtimes/claude-1") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("""{"label":"Claude Main"}""")
        }
        assertEquals(HttpStatusCode.OK, cloudEdit.status)
        val cloudObj = CoreJson.parseToJsonElement(cloudEdit.bodyAsText()).jsonObject
        assertEquals("Claude Main", cloudObj["label"]?.jsonPrimitive?.content)
        assertTrue(cloudObj["device"] == null || cloudObj["device"] is JsonNull)

        // 4. DELETE refuses with 409 Conflict when coordinators still use the runtime
        val inUseRes = client.delete("/api/runtimes/claude-1") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.Conflict, inUseRes.status)
        val inUseObj = CoreJson.parseToJsonElement(inUseRes.bodyAsText()).jsonObject
        assertEquals("in_use", inUseObj["error"]?.jsonPrimitive?.content)
        assertTrue("demo-claude" in inUseObj["message"]!!.jsonPrimitive.content, inUseObj.toString())

        // 5. DELETE removes an unused runtime -> 200 OK; second DELETE -> 404
        val delRes = client.delete("/api/runtimes/antigravity") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.OK, delRes.status)
        val delObj = CoreJson.parseToJsonElement(delRes.bodyAsText()).jsonObject
        assertTrue(delObj["ok"]!!.jsonPrimitive.boolean)
        assertEquals("antigravity", delObj["id"]?.jsonPrimitive?.content)

        val delAgain = client.delete("/api/runtimes/antigravity") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
        }
        assertEquals(HttpStatusCode.NotFound, delAgain.status)

        // Unknown runtime -> 404
        assertEquals(
            HttpStatusCode.NotFound,
            client.delete("/api/runtimes/nope") {
                cookie("__session", "owner")
                contentType(ContentType.Application.Json)
            }.status,
        )

        // 6. GET /api/runtimes reflects the edits and deletion
        val listAfter = CoreJson.parseToJsonElement(
            client.get("/api/runtimes") { cookie("__session", "owner") }.bodyAsText(),
        ).jsonObject["runtimes"]!!.jsonArray
        val byId = listAfter.associate { it.jsonObject["id"]!!.jsonPrimitive.content to it.jsonObject }
        assertEquals(setOf("claude-1", "codex-local"), byId.keys)
        assertEquals("Claude Main", byId["claude-1"]!!["label"]!!.jsonPrimitive.content)
        assertEquals("Codex (desk)", byId["codex-local"]!!["label"]!!.jsonPrimitive.content)
        assertTrue(byId["codex-local"]!!["device"] == null || byId["codex-local"]!!["device"] is JsonNull)

        // 7. Cold start into a fresh CoordinatorRegistry preserves edits, cleared device, and deletion tombstone
        val coldRegistry = CoordinatorRegistry(github = gh, firestore = fsMock.client(), accessControl = ac)
        val coldRuntimes = coldRegistry.listRuntimes().associateBy { it.id }
        assertEquals(setOf("claude-1", "codex-local"), coldRuntimes.keys)
        assertEquals("Claude Main", coldRuntimes["claude-1"]!!.label)
        assertEquals("Codex (desk)", coldRuntimes["codex-local"]!!.label)
        assertNull(coldRuntimes["codex-local"]!!.device)
        assertFalse("antigravity" in coldRuntimes)

        // 8. After deregistering demo-claude, claude-1 can now be deleted
        assertEquals(
            HttpStatusCode.OK,
            client.delete("/api/coordinators/demo-claude") {
                cookie("__session", "owner")
                contentType(ContentType.Application.Json)
            }.status,
        )
        assertEquals(
            HttpStatusCode.OK,
            client.delete("/api/runtimes/claude-1") {
                cookie("__session", "owner")
                contentType(ContentType.Application.Json)
            }.status,
        )
    }
}
