package space.ditto.server.core

import io.ktor.client.request.cookie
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
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.AccessDeniedException
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogException
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemRecord
import space.ditto.server.core.backlog.RoadmapEntry
import space.ditto.server.core.backlog.RoadmapRoutes
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.git.GitHubBacklogStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EpicPrefixAndAliasTest {

    @Test
    fun projectPrefixValidationAllowsTwoToTwelveCharsAndRejectsMalformedOrBanned() {
        val valid = listOf("DS", "CAD", "CODE", "MS", "MESH", "KEYS", "LIBRARY", "EDITOR", "KILN", "PLAYGROUND")
        for (p in valid) {
            assertEquals(p, BacklogService.validateProjectPrefix(p))
            assertEquals(p, BacklogService.validateProjectPrefix(p.lowercase()))
        }

        val invalid = listOf(
            "",
            "A",
            "TOOLONGPREFIX",
            "CODE-PERF",
            "MY PROJECT",
            "MY_PROJ",
            "123ABC",
            "TEST",
            "UX",
            "UI",
            "DEV",
            "APP",
            "WEB",
            "API",
            "DOC",
            "DOCS",
            "MISC",
            "SHARED",
            "PUBLIC",
        )
        for (bad in invalid) {
            assertFailsWith<BacklogException>("Expected '$bad' to be rejected") {
                BacklogService.validateProjectPrefix(bad)
            }
        }
    }

    @Test
    fun roadmapSubPrefixValidationAndFrontmatterRoundTrip() {
        assertEquals("", RoadmapService.validateSubPrefix(""))
        assertEquals("", RoadmapService.validateSubPrefix("   "))
        for (ok in listOf("PERF", "UX", "DOTA", "CPP", "NATIVE", "v2")) {
            assertEquals(ok.uppercase(), RoadmapService.validateSubPrefix(ok))
        }
        for (bad in listOf("NATIVE-START", "a", "TOOLONGPREFIX", "BAD SUB", "BAD_SUB", "9PERF")) {
            assertFailsWith<BacklogException>("Expected sub_prefix '$bad' to be rejected") {
                RoadmapService.validateSubPrefix(bad)
            }
        }

        val entry = RoadmapEntry(
            slug = "fast-editor",
            project = "alpha",
            title = "Fast Editor",
            section = "Now",
            state = "active",
            rank = 1,
            subPrefix = "PERF",
            bodyMd = "Sub-frame rendering.",
        )
        val md = RoadmapService.renderRoadmapMarkdown(entry)
        assertTrue(md.contains("sub_prefix: PERF"), "Expected sub_prefix in frontmatter:\n$md")
        val parsed = RoadmapService.parseRoadmapMarkdown("alpha", "fast-editor", "sha1", md)
        assertEquals("PERF", parsed.subPrefix)
        assertEquals("Fast Editor", parsed.title)
        assertEquals("Sub-frame rendering.", parsed.bodyMd)
    }

    @Test
    fun epicAutoIdGenerationMigrationAndAliasResolutionWorkSeamlessly() = testApplication {
        val store = InMemoryBacklogStore()
        val roadmap = RoadmapService()
        val ac = AccessControl()
        val backlog = BacklogService(
            store = store,
            accessControl = ac,
            roadmapSubPrefixResolver = { proj, slug -> roadmap.subPrefixFor(proj, slug) },
        )
        backlog.createProject("AlphaCode", "CODE")
        roadmap.create(
            project = "alphacode",
            slug = "perf-epic",
            title = "Performance Epic",
            section = "Now",
            target = "",
            parent = "",
            bodyMd = "Make it fly",
            actorId = "alice",
            subPrefix = "PERF",
        )

        // 1. Without epic -> CODE-1; with epic sub_prefix = PERF -> CODE-PERF-1, CODE-PERF-2
        val i1 = backlog.createItem("alphacode", "Baseline task", "alice")
        assertEquals("CODE-1", i1.id)
        assertEquals("", i1.roadmap)

        val e1 = backlog.createItem("alphacode", "Perf task 1", "alice", roadmap = "perf-epic")
        assertEquals("CODE-PERF-1", e1.id)
        assertEquals("perf-epic", e1.roadmap)

        val e2 = backlog.createItem("alphacode", "Perf task 2", "alice", roadmap = "perf-epic")
        assertEquals("CODE-PERF-2", e2.id)
        assertEquals("perf-epic", e2.roadmap)

        // 2. Migrate CODE-1 -> CODE-PERF-3, recording CODE-1 in aliases
        val (oldId, migrated) = backlog.migrateItemId(
            project = "alphacode",
            id = "CODE-1",
            roadmap = "perf-epic",
            actorId = "alice",
            actorRole = "owner",
        )
        assertEquals("CODE-1", oldId)
        assertEquals("CODE-PERF-3", migrated.id)
        assertEquals(listOf("CODE-1"), migrated.aliases)
        assertEquals("perf-epic", migrated.roadmap)

        // 3. No-op when migrating an item that already matches the target prefix
        val (sameOld, sameItem) = backlog.migrateItemId(
            project = "alphacode",
            id = "CODE-PERF-3",
            roadmap = "perf-epic",
            actorId = "alice",
            actorRole = "owner",
        )
        assertEquals("CODE-PERF-3", sameOld)
        assertEquals("CODE-PERF-3", sameItem.id)

        // 4. getItem, findItemById, updateItem, and addComment via old proxy ID "CODE-1" mutate CODE-PERF-3
        val fetchedViaAlias = backlog.getItem("alphacode", "code-1")
        assertEquals("CODE-PERF-3", fetchedViaAlias.id)

        val foundGlobal = backlog.findItemById("CODE-1")
        assertNotNull(foundGlobal)
        assertEquals("CODE-PERF-3", foundGlobal.id)

        val updatedViaAlias = backlog.updateItem("alphacode", "CODE-1", "alice", state = "in_progress")
        assertEquals("CODE-PERF-3", updatedViaAlias.id)
        assertEquals("in_progress", updatedViaAlias.state)

        val commentedViaAlias = backlog.addComment("alphacode", "CODE-1", "alice", "Still works via alias!")
        assertEquals("CODE-PERF-3", commentedViaAlias.id)
        assertEquals(1, commentedViaAlias.comments.size)
        assertEquals("Still works via alias!", commentedViaAlias.comments.single().textMd)

        // Ensure no duplicate item exists in listItems
        val all = backlog.listItems("alphacode")
        assertEquals(3, all.size)
        assertEquals(setOf("CODE-PERF-1", "CODE-PERF-2", "CODE-PERF-3"), all.map { it.id }.toSet())

        // 5. nextSeqForPrefix respects aliases so CODE-1 is NEVER reused after migration
        val nextPlain = backlog.createItem("alphacode", "Next plain task", "alice")
        assertEquals("CODE-2", nextPlain.id)

        // 6. Direct explicitPrefix migration requires ADMIN permission
        assertFailsWith<AccessDeniedException> {
            backlog.migrateItemId(
                project = "alphacode",
                id = "CODE-2",
                explicitPrefix = "CODE-UX",
                actorId = "bob",
                actorRole = "member",
            )
        }
        val (adminOld, adminMigrated) = backlog.migrateItemId(
            project = "alphacode",
            id = "CODE-2",
            explicitPrefix = "CODE-UX",
            actorId = "alice",
            actorRole = "owner",
        )
        assertEquals("CODE-2", adminOld)
        assertEquals("CODE-UX-1", adminMigrated.id)
        assertEquals(listOf("CODE-2"), adminMigrated.aliases)

        // 7. GitHub markdown frontmatter round-trip preserves aliases
        val renderedMd = GitHubBacklogStore.renderItemMarkdown(migrated)
        assertTrue(renderedMd.contains("aliases: [CODE-1]"), "Expected aliases in frontmatter:\n$renderedMd")
        val parsedMd = GitHubBacklogStore.parseItemMarkdown("alphacode", "CODE-PERF-3", "sha2", renderedMd)
        assertEquals(listOf("CODE-1"), parsedMd.aliases)
    }

    @Test
    fun httpRoutesSupportRoadmapSubPrefixCreationAndMigration() = testApplication {
        val alice = Member(id = "alice", name = "Alice", role = "owner")
        val verifier = SessionVerifier { if (it == "alice") MemberPrincipal(alice) else null }
        val roadmap = RoadmapService()
        val backlog = BacklogService(
            store = InMemoryBacklogStore(),
            roadmapSubPrefixResolver = { proj, slug -> roadmap.subPrefixFor(proj, slug) },
        )
        backlog.createProject("AlphaCode", "CODE")

        application {
            routing {
                BacklogRoutes(verifier, backlog).install(this)
                RoadmapRoutes(verifier, roadmap, backlog).install(this)
            }
        }

        // Create roadmap entry with sub_prefix
        val rmResp = client.post("/api/roadmap/alphacode") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"slug":"ux-polish","title":"UX Polish","section":"Now","sub_prefix":"ux"}""")
        }
        assertEquals(HttpStatusCode.Created, rmResp.status)
        val rmJson = CoreJson.parseToJsonElement(rmResp.bodyAsText()).jsonObject
        assertEquals("UX", rmJson["sub_prefix"]?.jsonPrimitive?.content)

        // List roadmap exposes sub_prefix
        val rmListResp = client.get("/api/roadmap/alphacode") { cookie("__session", "alice") }
        assertEquals(HttpStatusCode.OK, rmListResp.status)
        val entries = CoreJson.parseToJsonElement(rmListResp.bodyAsText()).jsonObject["entries"]!!.jsonArray
        assertEquals("UX", entries.single().jsonObject["sub_prefix"]?.jsonPrimitive?.content)

        // Create item with roadmap via POST /api/items/{project}
        val createEpicItem = client.post("/api/items/alphacode") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Smooth transitions","roadmap":"ux-polish"}""")
        }
        assertEquals(HttpStatusCode.Created, createEpicItem.status)
        val epicItemJson = CoreJson.parseToJsonElement(createEpicItem.bodyAsText()).jsonObject
        assertEquals("CODE-UX-1", epicItemJson["id"]?.jsonPrimitive?.content)
        assertEquals("ux-polish", epicItemJson["roadmap"]?.jsonPrimitive?.content)

        // Create plain item, then migrate it via POST /api/items/{project}/{id}/migrate
        val createPlain = client.post("/api/items") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"alphacode","title":"Plain item"}""")
        }
        assertEquals(HttpStatusCode.Created, createPlain.status)
        assertEquals("CODE-1", CoreJson.parseToJsonElement(createPlain.bodyAsText()).jsonObject["id"]?.jsonPrimitive?.content)

        val migrateResp = client.post("/api/items/alphacode/CODE-1/migrate") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"roadmap":"ux-polish"}""")
        }
        assertEquals(HttpStatusCode.OK, migrateResp.status)
        val migJson = CoreJson.parseToJsonElement(migrateResp.bodyAsText()).jsonObject
        assertEquals("CODE-1", migJson["old_id"]?.jsonPrimitive?.content)
        assertEquals("CODE-UX-2", migJson["id"]?.jsonPrimitive?.content)
        assertEquals("CODE-UX-2", migJson["item"]!!.jsonObject["id"]?.jsonPrimitive?.content)

        // GET and PATCH using old proxy ID CODE-1 transparently resolve to CODE-UX-2
        val getAlias = client.get("/api/items/alphacode/CODE-1") { cookie("__session", "alice") }
        assertEquals(HttpStatusCode.OK, getAlias.status)
        assertEquals("CODE-UX-2", CoreJson.parseToJsonElement(getAlias.bodyAsText()).jsonObject["id"]?.jsonPrimitive?.content)

        val patchAlias = client.patch("/api/items/alphacode/CODE-1") {
            cookie("__session", "alice")
            contentType(ContentType.Application.Json)
            setBody("""{"state":"ready"}""")
        }
        assertEquals(HttpStatusCode.OK, patchAlias.status)
        val patchedJson = CoreJson.parseToJsonElement(patchAlias.bodyAsText()).jsonObject
        assertEquals("CODE-UX-2", patchedJson["id"]?.jsonPrimitive?.content)
        assertEquals("ready", patchedJson["state"]?.jsonPrimitive?.content)
    }
}
