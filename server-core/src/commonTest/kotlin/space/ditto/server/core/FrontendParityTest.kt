package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.core.ProjectDto
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.BacklogStore
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.backlog.ItemLink
import space.ditto.server.core.backlog.RoadmapRoutes
import space.ditto.server.core.backlog.RoadmapService
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatRoutes
import space.ditto.server.core.chat.ChatService
import space.ditto.server.core.chat.InMemoryChatStore
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.ProfileRoutes
import space.ditto.server.core.wiki.InMemoryWikiStore
import space.ditto.server.core.wiki.WikiRoutes
import space.ditto.server.core.wiki.WikiService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FrontendParityTest {
    private val owner = Member(id = "erin", name = "Erin", role = "owner", githubId = 42L)
    private val verifier = SessionVerifier { if (it == "erin") MemberPrincipal(owner) else null }

    @Test
    fun wikiFrontendParitySpacesTreePageSearchPreviewAndHistory() = testApplication {
        val backlog = BacklogService(InMemoryBacklogStore())
        backlog.createProject(name = "dittoSPACE", key = "DS", icon = "🚀")
        val item = backlog.createItem(project = "dittospace", title = "Wiki item", actorId = "erin", actorRole = "owner")
        backlog.addLink("dittospace", item.id, ItemLink(type = "wiki", id = "dittospace/arch/design", label = "Design"))

        val wiki = WikiService(InMemoryWikiStore())
        application {
            routing {
                WikiRoutes(verifier, wiki, backlog = backlog).install(this)
            }
        }

        // PUT page with title, kind, status, tags, body_md
        val put = client.put("/api/wiki/dittospace/pages/arch/design") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Architecture Design","kind":"design","status":"accepted","tags":["core","wiki"],"body_md":"# Architecture Design\n\n## Goals\n\nSee [[arch/notes]]."}""")
        }
        assertEquals(HttpStatusCode.OK, put.status)

        // Put referencing page for backlink
        client.put("/api/wiki/dittospace/pages/arch/notes") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Arch Notes","body_md":"References [[arch/design]]."}""")
        }

        // 1. GET /api/wiki/spaces -> includes project + _shared with frontend fields
        val spacesResp = client.get("/api/wiki/spaces") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, spacesResp.status)
        val spaces = CoreJson.parseToJsonElement(spacesResp.bodyAsText()).jsonObject["spaces"]!!.jsonArray
        val dsSpace = spaces.first { it.jsonObject["id"]?.jsonPrimitive?.content == "dittospace" }.jsonObject
        assertEquals("dittoSPACE", dsSpace["name"]?.jsonPrimitive?.content)
        assertEquals("🚀", dsSpace["icon"]?.jsonPrimitive?.content)
        assertEquals(false, dsSpace["shared"]?.jsonPrimitive?.boolean)
        assertEquals(2, dsSpace["pages"]?.jsonPrimitive?.int)
        val sharedSpace = spaces.first { it.jsonObject["id"]?.jsonPrimitive?.content == "_shared" }.jsonObject
        assertEquals("Shared", sharedSpace["name"]?.jsonPrimitive?.content)
        assertEquals(true, sharedSpace["shared"]?.jsonPrimitive?.boolean)

        // 2. GET /api/wiki/{space}/tree -> folder + entries with updated/kind/children
        val treeResp = client.get("/api/wiki/dittospace/tree") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, treeResp.status)
        val treePages = CoreJson.parseToJsonElement(treeResp.bodyAsText()).jsonObject["pages"]!!.jsonArray
        val archFolder = treePages.first { it.jsonObject["path"]?.jsonPrimitive?.content == "arch" }.jsonObject
        assertEquals(true, archFolder["folder"]?.jsonPrimitive?.boolean)
        assertEquals(2, archFolder["children"]?.jsonPrimitive?.int)

        // 3. GET /api/wiki/{space}/pages/{path...} -> wrapped in "page" with front, html, toc, breadcrumbs, backlinks, item_backlinks
        val pageResp = client.get("/api/wiki/dittospace/pages/arch/design") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, pageResp.status)
        val page = CoreJson.parseToJsonElement(pageResp.bodyAsText()).jsonObject["page"]!!.jsonObject
        assertEquals("dittospace", page["space"]?.jsonPrimitive?.content)
        assertEquals("arch/design", page["path"]?.jsonPrimitive?.content)
        assertEquals("Architecture Design", page["title"]?.jsonPrimitive?.content)
        assertEquals(true, page["exists"]?.jsonPrimitive?.boolean)
        assertEquals("design", page["front"]!!.jsonObject["kind"]?.jsonPrimitive?.content)
        assertTrue(page["html"]!!.jsonPrimitive.content.contains("<h2 id=\"goals\">Goals</h2>"))
        assertEquals(2, page["toc"]!!.jsonArray.size)
        assertEquals(2, page["breadcrumbs"]!!.jsonArray.size)
        assertEquals(1, page["backlinks"]!!.jsonArray.size)
        assertEquals(1, page["item_backlinks"]!!.jsonArray.size)
        assertEquals(item.id, page["item_backlinks"]!!.jsonArray[0].jsonObject["id"]?.jsonPrimitive?.content)

        // 4. GET /api/wiki/search -> hits with snippet
        val searchResp = client.get("/api/wiki/search?q=Goals") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, searchResp.status)
        val searchObj = CoreJson.parseToJsonElement(searchResp.bodyAsText()).jsonObject
        assertEquals(1, searchObj["hits"]!!.jsonArray.size)
        assertTrue(searchObj["hits"]!!.jsonArray[0].jsonObject["snippet"]!!.jsonPrimitive.content.contains("Goals"))

        // 5. POST /api/wiki/preview -> html
        val previewResp = client.post("/api/wiki/preview") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"space":"dittospace","body_md":"**bold** text"}""")
        }
        assertEquals(HttpStatusCode.OK, previewResp.status)
        assertTrue(CoreJson.parseToJsonElement(previewResp.bodyAsText()).jsonObject["html"]!!.jsonPrimitive.content.contains("<strong>bold</strong>"))

        // 6. History & version
        val histResp = client.get("/api/wiki/dittospace/history/arch/design") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, histResp.status)
        val commit = CoreJson.parseToJsonElement(histResp.bodyAsText()).jsonObject["commits"]!!.jsonArray.single().jsonObject["sha"]!!.jsonPrimitive.content

        val verResp = client.get("/api/wiki/dittospace/version/arch/design?commit=$commit") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, verResp.status)
        assertTrue(CoreJson.parseToJsonElement(verResp.bodyAsText()).jsonObject["diff"]!!.jsonArray.isNotEmpty())
    }

    @Test
    fun roadmapAndBacklogItemsFrontendParity() = testApplication {
        val backing = InMemoryBacklogStore()
        val store = object : BacklogStore by backing {
            override suspend fun getProjectIcon(projectId: String): Pair<ByteArray, String>? =
                if (projectId == "dittospace") byteArrayOf(1, 2, 3, 4) to "image/png" else null
        }
        val backlog = BacklogService(store)
        backlog.createProject(name = "dittoSPACE", key = "DS")
        val roadmap = RoadmapService()

        application {
            routing {
                BacklogRoutes(verifier, backlog).install(this)
                RoadmapRoutes(verifier, roadmap, backlog).install(this)
            }
        }

        // Create roadmap entry
        val rmCreate = client.post("/api/roadmap/dittospace") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Kotlin Parity","section":"Now","target":"Q1"}""")
        }
        assertEquals(HttpStatusCode.Created, rmCreate.status)

        // Create item and patch with assign_add, tags_add, enum_tags, roadmap, state=done
        val created = client.post("/api/items") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"dittospace","title":"Fix parity","state":"in_progress"}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        val id = CoreJson.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content

        val patched = client.patch("/api/items/dittospace/$id") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"assign_add":["erin"],"tags_add":["parity"],"enum_tags":{"area":"backend"},"roadmap":"kotlin-parity","state":"done"}""")
        }
        assertEquals(HttpStatusCode.OK, patched.status)
        val pObj = CoreJson.parseToJsonElement(patched.bodyAsText()).jsonObject
        assertEquals("kotlin-parity", pObj["roadmap"]?.jsonPrimitive?.content)
        assertEquals(listOf("erin"), pObj["assignees"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("parity"), pObj["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("backend", pObj["enum_tags"]!!.jsonObject["area"]?.jsonPrimitive?.content)

        // GET /api/items?project=dittospace&state=done&q=sort:updated&limit=200 -> returns items, rows, total
        val itemsResp = client.get("/api/items?project=dittospace&state=done&q=sort:updated&limit=200") {
            cookie("__session", "erin")
        }
        assertEquals(HttpStatusCode.OK, itemsResp.status)
        val itemsObj = CoreJson.parseToJsonElement(itemsResp.bodyAsText()).jsonObject
        assertEquals(1, itemsObj["total"]?.jsonPrimitive?.int)
        assertEquals(1, itemsObj["rows"]!!.jsonArray.size)
        assertEquals(1, itemsObj["items"]!!.jsonArray.size)

        // GET /api/roadmap/dittospace -> includes progress, items, done_links, unlinked, no_entry
        val rmResp = client.get("/api/roadmap/dittospace") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, rmResp.status)
        val rmObj = CoreJson.parseToJsonElement(rmResp.bodyAsText()).jsonObject
        assertEquals(0, rmObj["no_entry"]?.jsonPrimitive?.int)
        assertNotNull(rmObj["unlinked"]?.jsonObject)
        val entry = rmObj["entries"]!!.jsonArray[0].jsonObject
        assertEquals(1, entry["progress"]!!.jsonObject["done"]?.jsonPrimitive?.int)
        assertEquals(1, entry["progress"]!!.jsonObject["total"]?.jsonPrimitive?.int)
        assertEquals(1, entry["items"]!!.jsonArray.size)

        // GET /api/projects/dittospace/icon -> Cache-Control + ETag + 304 NotModified
        val iconResp = client.get("/api/projects/dittospace/icon") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, iconResp.status)
        assertEquals("private, max-age=86400, immutable", iconResp.headers[HttpHeaders.CacheControl])
        val etag = iconResp.headers[HttpHeaders.ETag]
        assertNotNull(etag)
        val cachedResp = client.get("/api/projects/dittospace/icon") {
            cookie("__session", "erin")
            header(HttpHeaders.IfNoneMatch, etag)
        }
        assertEquals(HttpStatusCode.NotModified, cachedResp.status)
    }

    @Test
    fun profileAndChatFrontendParity() = testApplication {
        val profileStore = InMemoryProfileStore()
        val chatStore = InMemoryChatStore()
        val chatService = ChatService(chatStore)
        val chatExt = ChatExtensions(chatService, chatStore)

        application {
            routing {
                ProfileRoutes(verifier, { listOf(owner) }, profileStore).install(this)
                ChatRoutes(verifier, chatService, chatExt).install(this)
            }
        }

        // PATCH /api/me accepts provider alias
        val mePatch = client.patch("/api/me") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Erin C","status":"building","avatar":"provider","provider":"github.com"}""")
        }
        assertEquals(HttpStatusCode.OK, mePatch.status)
        assertEquals("Erin C", CoreJson.parseToJsonElement(mePatch.bodyAsText()).jsonObject["name"]?.jsonPrimitive?.content)

        // Announcements include at and counts
        val annCreate = client.post("/api/announcements") {
            cookie("__session", "erin")
            contentType(ContentType.Application.Json)
            setBody("""{"kind":"info","text":"Shipped parity","recipients":["erin"]}""")
        }
        assertEquals(HttpStatusCode.Created, annCreate.status)
        val annList = client.get("/api/announcements?limit=30") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, annList.status)
        val ann = CoreJson.parseToJsonElement(annList.bodyAsText()).jsonObject["announcements"]!!.jsonArray[0].jsonObject
        assertTrue(ann["at"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals(1, ann["counts"]!!.jsonObject["sent"]?.jsonPrimitive?.int)

        // Chat mentions & threads endpoints
        chatService.createChannel("general", actorId = "erin", actorRole = "owner")
        val root = chatService.postMessage("general", "erin", "Hello @erin", actorRole = "owner")
        chatService.postMessage("general", "erin", "Reply in thread", threadOf = root.seq, actorRole = "owner")

        val mentions = client.get("/api/chat/mentions?limit=50") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, mentions.status)
        assertEquals(1, CoreJson.parseToJsonElement(mentions.bodyAsText()).jsonObject["hits"]!!.jsonArray.size)

        val threads = client.get("/api/chat/threads?limit=50") { cookie("__session", "erin") }
        assertEquals(HttpStatusCode.OK, threads.status)
        val t = CoreJson.parseToJsonElement(threads.bodyAsText()).jsonObject["threads"]!!.jsonArray[0].jsonObject
        assertEquals(1, t["replies"]?.jsonPrimitive?.int)
    }
}
