package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import space.ditto.server.core.auth.AccessConfig
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.Permission
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.BacklogStore
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.RoadmapRoutes
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.gcp.FirestoreClient
import space.ditto.server.core.gcp.TokenProvider
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiRoutes
import space.ditto.server.core.wiki.WikiService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PrivateProjectsAndAccessTest {
    @Test
    fun privateProjectHiddenFromDefaultAndMemberVisibleToOwnerAndGrantedMember() = testApplication {
        val guest = Member(id = "guest1", name = "Guest", role = "default")
        val bob = Member(id = "bob", name = "Bob", role = "member")
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "guest" -> MemberPrincipal(guest)
                "bob" -> MemberPrincipal(bob)
                "remy" -> MemberPrincipal(remy)
                else -> null
            }
        }
        val ac = AccessControl()
        val backing = InMemoryBacklogStore()
        val store = object : BacklogStore by backing {
            override suspend fun getProjectIcon(projectId: String): Pair<ByteArray, String>? =
                if (projectId.equals("stealth", ignoreCase = true)) byteArrayOf(1, 2, 3, 4) to "image/png" else null
        }
        val backlog = BacklogService(store, accessControl = ac)
        val roadmap = RoadmapService()
        val wiki = WikiService(InMemoryWikiStore())

        application {
            routing {
                ac.install(this, verifier)
                BacklogRoutes(verifier, backlog, ac).install(this)
                RoadmapRoutes(verifier, roadmap, backlog, ac).install(this)
                WikiRoutes(verifier, wiki, ac, backlog).install(this)
                OverviewRoutes(verifier, backlog, accessControl = ac, budgetEnv = { null }).install(this)
            }
        }

        // Owner creates public project and private project (via PATCH /api/projects/{id})
        assertEquals(
            HttpStatusCode.Created,
            client.post("/api/projects") {
                cookie("__session", "remy")
                contentType(ContentType.Application.Json)
                setBody("""{"name":"dittoSPACE","key":"DS"}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Created,
            client.post("/api/projects") {
                cookie("__session", "remy")
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Stealth","key":"STL"}""")
            }.status,
        )

        // Non-owner cannot PATCH project visibility
        assertEquals(
            HttpStatusCode.Forbidden,
            client.patch("/api/projects/stealth") {
                cookie("__session", "bob")
                contentType(ContentType.Application.Json)
                setBody("""{"private":true}""")
            }.status,
        )

        // Owner marks stealth private
        val patchPriv = client.patch("/api/projects/stealth") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"private":true}""")
        }
        assertEquals(HttpStatusCode.OK, patchPriv.status)
        assertEquals(true, CoreJson.parseToJsonElement(patchPriv.bodyAsText()).jsonObject["private"]?.jsonPrimitive?.booleanOrNull)

        // GET /api/projects filters private project for default & member, shows for owner
        fun projectIds(raw: String): List<String> =
            CoreJson.parseToJsonElement(raw).jsonObject["projects"]!!.jsonArray
                .map { it.jsonObject["id"]!!.jsonPrimitive.content }

        assertEquals(listOf("dittospace"), projectIds(client.get("/api/projects") { cookie("__session", "guest") }.bodyAsText()))
        assertEquals(listOf("dittospace"), projectIds(client.get("/api/projects") { cookie("__session", "bob") }.bodyAsText()))
        assertEquals(listOf("dittospace", "stealth"), projectIds(client.get("/api/projects") { cookie("__session", "remy") }.bodyAsText()))

        // Icon endpoint blocked for unauthorized actors
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/projects/stealth/icon") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/projects/stealth/icon") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/projects/stealth/icon") { cookie("__session", "remy") }.status)

        // Seed items, wiki pages, and roadmap entries in both projects
        val dsItem = client.post("/api/items") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"dittospace","title":"Public task","state":"ready"}""")
        }
        assertEquals(HttpStatusCode.Created, dsItem.status)
        val stlItem = client.post("/api/items") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"stealth","title":"Secret task","state":"in_progress"}""")
        }
        assertEquals(HttpStatusCode.Created, stlItem.status)
        val stlItemId = CoreJson.parseToJsonElement(stlItem.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content

        wiki.putPage("dittospace", "public/intro", "# Public Intro", "remy")
        wiki.putPage("stealth", "public/overview", "# Stealth Overview", "remy")
        wiki.putPage("stealth", "internal/spec", "# Stealth Secret Spec", "remy")

        assertEquals(
            HttpStatusCode.Created,
            client.post("/api/roadmap/dittospace") {
                cookie("__session", "remy")
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Public Milestone","section":"Now"}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Created,
            client.post("/api/roadmap/stealth") {
                cookie("__session", "remy")
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Secret Milestone","section":"Now"}""")
            }.status,
        )

        // Backlog enforcement for bob (member without stealth grant)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/items?project=stealth") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/items/stealth/$stlItemId") { cookie("__session", "bob") }.status)
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/items") {
                cookie("__session", "bob")
                contentType(ContentType.Application.Json)
                setBody("""{"project":"stealth","title":"Sneaky"}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            client.patch("/api/items/stealth/$stlItemId") {
                cookie("__session", "bob")
                contentType(ContentType.Application.Json)
                setBody("""{"state":"done"}""")
            }.status,
        )
        val bobAllItems = CoreJson.parseToJsonElement(client.get("/api/items") { cookie("__session", "bob") }.bodyAsText()).jsonObject
        assertEquals(1, bobAllItems["total"]?.jsonPrimitive?.intOrNull)
        assertEquals(listOf("dittospace"), bobAllItems["items"]!!.jsonArray.map { it.jsonObject["project"]!!.jsonPrimitive.content })

        // Wiki enforcement for bob & guest on private project
        val bobSpaces = CoreJson.parseToJsonElement(client.get("/api/wiki/spaces") { cookie("__session", "bob") }.bodyAsText())
            .jsonObject["spaces"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertFalse("stealth" in bobSpaces)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/wiki/stealth/tree") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/wiki/stealth/pages/public/overview") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/wiki/stealth/pages/public/overview") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/wiki/stealth/history/public/overview") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/wiki/search?q=Stealth&space=stealth") { cookie("__session", "bob") }.status)
        val bobSearch = CoreJson.parseToJsonElement(client.get("/api/wiki/search?q=Stealth") { cookie("__session", "bob") }.bodyAsText())
            .jsonObject["pages"]!!.jsonArray
        assertEquals(0, bobSearch.size)

        // Roadmap enforcement
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/roadmap/dittospace") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/roadmap/stealth") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/roadmap/dittospace") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/roadmap/stealth") { cookie("__session", "remy") }.status)

        // Overview enforcement: bob sees 1 open item (dittospace only), remy sees 2 (dittospace + stealth)
        val bobOv = CoreJson.parseToJsonElement(client.get("/api/overview") { cookie("__session", "bob") }.bodyAsText()).jsonObject
        assertEquals(1, bobOv["open_total"]?.jsonPrimitive?.intOrNull)
        assertFalse("stealth" in bobOv["by_project"]!!.jsonObject)
        val isyOv = CoreJson.parseToJsonElement(client.get("/api/overview") { cookie("__session", "remy") }.bodyAsText()).jsonObject
        assertEquals(2, isyOv["open_total"]?.jsonPrimitive?.intOrNull)
        assertEquals(1, isyOv["by_project"]!!.jsonObject["stealth"]?.jsonPrimitive?.intOrNull)

        // Owner grants bob explicit project-scoped access to stealth via PUT /api/access
        val grantRes = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"projects":{"stealth":{"bob":["member"]}}}""")
        }
        assertEquals(HttpStatusCode.OK, grantRes.status)

        // Now bob sees stealth across projects, items, wiki, roadmap, and overview!
        assertEquals(listOf("dittospace", "stealth"), projectIds(client.get("/api/projects") { cookie("__session", "bob") }.bodyAsText()))
        assertEquals(HttpStatusCode.OK, client.get("/api/items?project=stealth") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/items/stealth/$stlItemId") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/wiki/stealth/pages/internal/spec") { cookie("__session", "bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/roadmap/stealth") { cookie("__session", "bob") }.status)
        val bobOvAfter = CoreJson.parseToJsonElement(client.get("/api/overview") { cookie("__session", "bob") }.bodyAsText()).jsonObject
        assertEquals(2, bobOvAfter["open_total"]?.jsonPrimitive?.intOrNull)
        assertEquals(1, bobOvAfter["by_project"]!!.jsonObject["stealth"]?.jsonPrimitive?.intOrNull)

        // Guest still CANNOT see stealth anywhere
        assertEquals(listOf("dittospace"), projectIds(client.get("/api/projects") { cookie("__session", "guest") }.bodyAsText()))
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/wiki/stealth/pages/public/overview") { cookie("__session", "guest") }.status)
    }

    @Test
    fun defaultUserRestrictedToPublicWikiPrefixOnly() = testApplication {
        val guest = Member(id = "guest1", name = "Guest", role = "default")
        val verifier = SessionVerifier { if (it == "guest") MemberPrincipal(guest) else null }
        val ac = AccessControl()
        val wiki = WikiService(InMemoryWikiStore())
        wiki.putPage("dittospace", "public", "# Public Root", "remy")
        wiki.putPage("dittospace", "public/guide", "# Public Guide", "remy")
        wiki.putPage("dittospace", "publicish/leak", "# Should Not Leak", "remy")
        wiki.putPage("dittospace", "internal/secret", "# Internal Secret", "remy")

        application {
            routing {
                WikiRoutes(verifier, wiki, ac).install(this)
            }
        }

        // Allowed: /public and /public/...
        assertEquals(HttpStatusCode.OK, client.get("/api/wiki/dittospace/pages/public") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/wiki/dittospace/pages/public/guide") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/wiki/dittospace/history/public/guide") { cookie("__session", "guest") }.status)

        // Denied: root home, internal/*, and prefix-collision publicish/*
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/wiki/dittospace/pages") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/wiki/dittospace/pages/internal/secret") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/wiki/dittospace/pages/publicish/leak") { cookie("__session", "guest") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/wiki/dittospace/history/internal/secret") { cookie("__session", "guest") }.status)

        // Tree and search only return public pages
        val treePaths = CoreJson.parseToJsonElement(
            client.get("/api/wiki/dittospace/tree") { cookie("__session", "guest") }.bodyAsText(),
        ).jsonObject["pages"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }
        assertEquals(listOf("public", "public/guide"), treePaths)

        val searchPaths = CoreJson.parseToJsonElement(
            client.get("/api/wiki/search?q=Public") { cookie("__session", "guest") }.bodyAsText(),
        ).jsonObject["pages"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }.sorted()
        assertEquals(listOf("public", "public/guide"), searchPaths)
    }

    @Test
    fun accessApiPartialUpdateAndPrivateProjectsYamlRoundTrip() = testApplication {
        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val bob = Member(id = "bob", name = "Bob", role = "member")
        val verifier = SessionVerifier { tok ->
            when (tok) {
                "remy" -> MemberPrincipal(remy)
                "bob" -> MemberPrincipal(bob)
                else -> null
            }
        }
        val ac = AccessControl()
        application { routing { ac.install(this, verifier) } }

        // Owner GET /api/access exposes roles, actors, projects, permissions, all_permissions, config
        val ownerRes = CoreJson.parseToJsonElement(client.get("/api/access") { cookie("__session", "remy") }.bodyAsText()).jsonObject
        assertTrue("roles" in ownerRes)
        assertTrue("actors" in ownerRes)
        assertTrue("projects" in ownerRes)
        assertTrue("permissions" in ownerRes)
        assertTrue("all_permissions" in ownerRes)
        assertTrue("config" in ownerRes)

        // Member GET /api/access exposes roles and permissions without config
        val memberRes = CoreJson.parseToJsonElement(client.get("/api/access") { cookie("__session", "bob") }.bodyAsText()).jsonObject
        assertTrue("roles" in memberRes)
        assertTrue("permissions" in memberRes)
        assertFalse("config" in memberRes)

        // Partial PUT /api/access updating only actors preserves default roles
        val putActors = client.put("/api/access") {
            cookie("__session", "remy")
            contentType(ContentType.Application.Json)
            setBody("""{"actors":{"bob":["owner"]}}""")
        }
        assertEquals(HttpStatusCode.OK, putActors.status)
        assertTrue(ac.can("bob", "member", Permission.ADMIN))

        // YAML round-trip for private_projects
        val cfg = AccessConfig(
            roles = AccessConfig.DEFAULT.roles,
            actors = mapOf("bob" to listOf("member")),
            projects = mapOf("stealth" to mapOf("bob" to listOf("member"))),
            privateProjects = setOf("stealth", "alpha"),
        )
        val yaml = AccessControl.renderAccessYaml(cfg)
        val parsed = AccessControl.parseAccessYaml(yaml)
        assertEquals(setOf("stealth", "alpha"), parsed.privateProjects)
        assertEquals(listOf("member"), parsed.projects["stealth"]?.get("bob"))
    }

    @Test
    fun overviewPopulatesSpendGuardFromEnvAndFirestore() = testApplication {
        assertEquals(500.0 to "SEK", OverviewRoutes.parseBudgetSpec("50 USD"))
        assertEquals(120.5 to "USD", OverviewRoutes.parseBudgetSpec("120.5 USD"))
        assertEquals(100.0 to "$", OverviewRoutes.parseBudgetSpec("$100"))

        val remy = Member(id = "remy", name = "Remy", role = "owner")
        val verifier = SessionVerifier { if (it == "remy") MemberPrincipal(remy) else null }
        val backlog = BacklogService(InMemoryBacklogStore())

        val mockFsHttp = HttpClient(MockEngine { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/documents/boards") -> respond(
                    content = """{"documents":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                path.endsWith("/documents/meta/guard") -> {
                    val doc = buildJsonObject {
                        put("name", "projects/proj/databases/(default)/documents/meta/guard")
                        put("fields", FirestoreClient.encodeFields(buildJsonObject {
                            put("spent", 125.5)
                            put("spent_at", "2026-12-20T03:00:00Z")
                        }))
                    }
                    respond(
                        content = CoreJson.encodeToString(doc),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
                else -> respond("{}", HttpStatusCode.NotFound)
            }
        })
        val fs = FirestoreClient(
            http = mockFsHttp,
            tokenProvider = object : TokenProvider { override suspend fun accessToken() = "gcp-tok" },
            projectId = "proj",
        )
        application {
            routing {
                OverviewRoutes(
                    verifier = verifier,
                    backlog = backlog,
                    firestore = fs,
                    budgetEnv = { "50 USD" },
                ).install(this)
            }
        }

        val resp = client.get("/api/overview") { cookie("__session", "remy") }
        assertEquals(HttpStatusCode.OK, resp.status)
        val guard = CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject["guard"]?.jsonObject
        assertNotNull(guard)
        assertEquals("SEK", guard["currency"]?.jsonPrimitive?.content)
        assertEquals(500.0, guard["budget"]?.jsonPrimitive?.doubleOrNull)
        assertEquals(400.0, guard["soft_stop"]?.jsonPrimitive?.doubleOrNull)
        assertEquals(125.5, guard["spent"]?.jsonPrimitive?.doubleOrNull)
        assertEquals("2026-12-20T03:00:00Z", guard["spent_at"]?.jsonPrimitive?.content)
    }
}
