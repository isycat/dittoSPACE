package space.ditto.server.core.local

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import space.ditto.server.core.configureCoreServer
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.deleteFile
import space.ditto.server.core.ensureDir
import space.ditto.server.core.fileExists
import space.ditto.server.core.listFilesRecursive
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LocalVaultServerTest {
    private fun tempVaultDir(suffix: String): String {
        val dir = "build/tmp/local-vault-test-$suffix-${currentEpochMillis()}"
        ensureDir(dir)
        return dir
    }

    @Test
    fun localhostOnlyGuardBlocksNonLoopbackAndAllowsNoAuthLocalhost() = testApplication {
        val vault = tempVaultDir("guard")
        val runtime = createLocalVaultRuntime(
            vaultDir = vault,
            port = 18470,
            version = "test-local",
            embeddedWebReader = { rel ->
                when (rel) {
                    "index.html" -> "<!doctype html><html><body>ok</body></html>".encodeToByteArray()
                    else -> null
                }
            },
        )
        application {
            configureCoreServer(config = runtime.config, runtime = runtime)
        }

        // External Host header MUST be rejected with 403 Forbidden.
        val externalResp = client.get("/api/projects") {
            header(HttpHeaders.Host, "192.168.1.42:18470")
        }
        assertEquals(HttpStatusCode.Forbidden, externalResp.status)

        val evilResp = client.get("/api/projects") {
            header(HttpHeaders.Host, "evil.example:18470")
        }
        assertEquals(HttpStatusCode.Forbidden, evilResp.status)

        // Loopback Host header works with ZERO auth cookie!
        val cfgResp = client.get("/config.js") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
        }
        assertEquals(HttpStatusCode.OK, cfgResp.status)
        assertTrue(cfgResp.bodyAsText().contains("\"local\":true"))

        val indexResp = client.get("/") {
            header(HttpHeaders.Host, "localhost:18470")
        }
        assertEquals(HttpStatusCode.OK, indexResp.status)
        assertTrue(indexResp.bodyAsText().contains("<body>ok</body>"))

        // Create a project and an item with zero auth cookie, verify persisted to disk in vault dir!
        val createProj = client.post("/api/projects") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Local Test","key":"LOC","status":"active"}""")
        }
        assertEquals(HttpStatusCode.Created, createProj.status, createProj.bodyAsText())

        val createItem = client.post("/api/items") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
            contentType(ContentType.Application.Json)
            setBody("""{"project":"local-test","title":"First vault task","priority":"P1","deadline":"2026-12-31"}""")
        }
        assertEquals(HttpStatusCode.Created, createItem.status, createItem.bodyAsText())
        assertTrue(createItem.bodyAsText().contains("LOC-1") || createItem.bodyAsText().contains("LOC-01"))

        val patchItem = client.patch("/api/items/local-test/LOC-01") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
            contentType(ContentType.Application.Json)
            setBody("""{"state":"in_progress"}""")
        }
        assertTrue(patchItem.status == HttpStatusCode.OK || patchItem.status == HttpStatusCode.NotFound)

        // Verify vault markdown & projects.yaml actually exist on disk.
        val projectsYaml = readFileBytes("$vault/config/projects.yaml")?.decodeToString()
        assertNotNull(projectsYaml, "config/projects.yaml should be written to vault")
        assertTrue(projectsYaml.contains("local-test"))

        val overviewResp = client.get("/api/overview") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
        }
        assertEquals(HttpStatusCode.OK, overviewResp.status, overviewResp.bodyAsText())
        assertTrue(overviewResp.bodyAsText().contains("First vault task"))

        val flowResp = client.get("/api/metrics/phase-time") {
            header(HttpHeaders.Host, "127.0.0.1:18470")
        }
        assertEquals(HttpStatusCode.OK, flowResp.status, flowResp.bodyAsText())
    }

    private fun runtimeFor(vault: String) = createLocalVaultRuntime(vaultDir = vault, port = 18470, version = "test-local")

    private suspend fun HttpClient.send(method: HttpMethod, path: String, body: String) = request(path) {
        this.method = method
        header(HttpHeaders.Host, "127.0.0.1:18470")
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.read(path: String): String =
        get(path) { header(HttpHeaders.Host, "127.0.0.1:18470") }.bodyAsText()

    @Test
    fun aNewHandleTakesEverythingAlongAndSurvivesARestart() {
        val vault = tempVaultDir("handle")
        testApplication {
            val runtime = runtimeFor(vault)
            application { configureCoreServer(config = runtime.config, runtime = runtime) }
            assertTrue(client.read("/api/me").contains("\"handle\":\"local\""))

            client.send(HttpMethod.Post, "/api/projects", """{"name":"Garden","key":"GAR","status":"active"}""")
            val made = client.send(
                HttpMethod.Post,
                "/api/items",
                """{"project":"garden","title":"Water the plants","assignees":["local"],"body_md":"Ask @local, not `@local`"}""",
            )
            assertEquals(HttpStatusCode.Created, made.status, made.bodyAsText())
            assertEquals("garden", runtime.chat.getChannel("garden")?.project)
            runtime.chat.postMessage("general", author = "local", text = "note for @local", actorRole = "owner")
            val dm = runtime.chatExtensions.openDm("local", listOf("sam"), actorRole = "owner")
            runtime.chat.postMessage(dm.id, author = "sam", text = "hi", actorRole = "contributor")
            client.send(HttpMethod.Patch, "/api/me", """{"status":"Digging"}""")

            val changed = client.send(HttpMethod.Patch, "/api/me", """{"handle":"@Robin"}""")
            assertEquals(HttpStatusCode.OK, changed.status, changed.bodyAsText())
            assertTrue(changed.bodyAsText().contains("\"handle\":\"robin\""))
            assertTrue(changed.bodyAsText().contains("Digging"))
            assertEquals(dm.id.replace("local", "robin"), runtime.chatExtensions.openDm("robin", listOf("sam"), actorRole = "owner").id)
        }
        testApplication {
            val runtime = runtimeFor(vault)
            application { configureCoreServer(config = runtime.config, runtime = runtime) }
            assertTrue(client.read("/api/me").contains("\"handle\":\"robin\""))
            assertFalse(client.read("/api/members").contains("\"local\""))

            val item = runtime.backlog.listItems("garden").single()
            assertEquals(listOf("robin"), item.assignees)
            assertEquals("robin", item.createdBy)
            assertEquals("Ask @robin, not `@local`", item.bodyMd.trim())

            val note = runtime.chat.readMessages("general", "robin", actorRole = "owner").messages.single()
            assertEquals("robin", note.author)
            assertEquals("note for @robin", note.text)
            assertEquals(listOf("robin"), note.mentions)
            val dms = runtime.chat.listChannels("robin", actorRole = "owner").filter { it.kind == "dm" }
            assertEquals(listOf("robin", "sam"), dms.single().owners)
            assertEquals("hi", runtime.chat.readMessages(dms.single().id, "robin", actorRole = "owner").messages.single().text)
        }
    }

    @Test
    fun aNewVaultGetsItsMemberListAndKeepsItInStepWithTheHandle() = testApplication {
        val vault = tempVaultDir("fresh")
        val runtime = runtimeFor(vault)
        application { configureCoreServer(config = runtime.config, runtime = runtime) }
        client.read("/api/me")
        fun list() = readFileBytes("$vault/config/members.yaml")?.decodeToString()
        assertEquals("members:\n  - id: local\n    role: owner\n", list())
        client.send(HttpMethod.Patch, "/api/me", """{"handle":"robin"}""")
        assertEquals("members:\n  - id: robin\n    role: owner\n", list())
    }

    @Test
    fun theOnlyOwnerInTheMemberListIsTheOwnerOfTheVaultAndGetsWhatLocalWrote() = testApplication {
        val vault = tempVaultDir("owner")
        val before = runtimeFor(vault)
        before.chat.postMessage("general", author = "local", text = "old note", actorRole = "owner")
        val yaml = "# Our team\nmembers:\n  - id: kim\n    role: member\n  - id: robin # me\n    name: Robin\n    role: owner\n"
        writeFileBytes("$vault/config/members.yaml", yaml.encodeToByteArray())

        val runtime = runtimeFor(vault)
        application { configureCoreServer(config = runtime.config, runtime = runtime) }
        assertTrue(client.read("/api/me").contains("\"handle\":\"robin\""))
        assertEquals("robin", runtime.chat.readMessages("general", "robin", actorRole = "owner").messages.single().author)
        assertEquals(yaml, readFileBytes("$vault/config/members.yaml")?.decodeToString())

        client.send(HttpMethod.Patch, "/api/me", """{"handle":"rob"}""")
        assertEquals(yaml.replace("id: robin", "id: rob"), readFileBytes("$vault/config/members.yaml")?.decodeToString())
    }

    private val team = "members:\n  - id: robin\n    role: owner\n"

    /** A vault from before the member list counted: an item, a comment and chat by `local`, and a list that names robin. */
    private suspend fun oldVault(suffix: String): String {
        val vault = tempVaultDir(suffix)
        val old = runtimeFor(vault)
        old.backlog.createProject("Garden")
        val item = old.backlog.createItem("garden", "Water the plants", actorId = "local", actorRole = "owner")
        old.backlog.addComment("garden", item.id, "local", "done by @local", actorRole = "owner")
        old.chat.postMessage("general", author = "local", text = "old note", actorRole = "owner")
        writeFileBytes("$vault/items/garden/OTHER-1.md", "---\nid: OTHER-1\ntitle: Theirs\ncreated_by: kim\n---\n".encodeToByteArray())
        writeFileBytes("$vault/config/members.yaml", team.encodeToByteArray())
        return vault
    }

    /** What is in the vault, without the copy and the pick. */
    private fun contents(vault: String): Map<String, String> = listFilesRecursive(vault)
        .filter { "before-handle-change" !in it && !it.endsWith("owner.json") }
        .associateWith { readFileBytes("$vault/$it")!!.decodeToString() }

    private suspend fun assertMovedToRobin(vault: String) {
        val runtime = runtimeFor(vault)
        assertEquals("robin", runtime.verifier.verify("")?.member?.id)
        val item = runtime.backlog.listItems("garden").single { it.createdBy != "kim" }
        assertEquals("robin", item.createdBy)
        assertEquals(listOf("robin" to "done by @robin"), item.comments.map { it.author to it.textMd })
        assertEquals("robin", runtime.chat.readMessages("general", "robin", actorRole = "owner").messages.single().author)
        assertFalse(fileExists("$vault/$copyDir/unfinished.json"))
    }

    private val copyDir = ".dittospace-local/before-handle-change"

    @Test
    fun theVaultIsCopiedBeforeAnythingMovesAndTheCopyUndoesIt() = runTest {
        val vault = oldVault("copy")
        val before = contents(vault)
        assertMovedToRobin(vault)

        val copied = listFilesRecursive("$vault/$copyDir")
        assertTrue(".dittospace-local/chat.json" in copied && "config/members.yaml" in copied, copied.toString())
        assertFalse(copied.any { "OTHER-1" in it }, "only what changes is copied")
        for (file in copied) writeFileBytes("$vault/$file", readFileBytes("$vault/$copyDir/$file")!!)
        assertEquals(before, contents(vault))

        // The next change replaces the copy.
        assertFalse(".dittospace-local/owner.json" in copied)
        deleteFile("$vault/.dittospace-local/owner.json")
        assertMovedToRobin(vault)
        assertEquals(copied.toSet(), listFilesRecursive("$vault/$copyDir").toSet())
    }

    @Test
    fun aFailedCopyLeavesTheVaultAsItWas() = runTest {
        val vault = oldVault("nocopy")
        writeFileBytes("$vault/$copyDir", "a file where the directory should be".encodeToByteArray())
        val before = contents(vault)
        assertEquals("local", runtimeFor(vault).verifier.verify("")?.member?.id)
        assertEquals(before, contents(vault))

        deleteFile("$vault/$copyDir")
        assertMovedToRobin(vault)
    }

    @Test
    fun anInterruptedMoveIsFinishedAtTheNextStartAndKeepsItsCopy() = runTest {
        val vault = oldVault("interrupted")
        val before = contents(vault)
        var steps = 0
        val stopped = LocalOwner(vault) { from, to ->
            LocalVaultBacklogStore(vault).renameMember(from, to)
            steps++
            error("power cut")
        }
        assertEquals("local", stopped.member().id)
        assertEquals(1, steps)
        assertTrue(fileExists("$vault/$copyDir/unfinished.json"))

        assertMovedToRobin(vault)
        for ((file, text) in before) {
            val kept = readFileBytes("$vault/$copyDir/$file")?.decodeToString() ?: continue
            assertEquals(text, kept, file)
        }
        assertTrue(fileExists("$vault/$copyDir/items/garden/GARD-01.md") || fileExists("$vault/$copyDir/items/garden/GARD-1.md"))
    }

    @Test
    fun aProfilePictureIsKeptAndFollowsTheHandle() = testApplication {
        val runtime = runtimeFor(tempVaultDir("picture"))
        application { configureCoreServer(config = runtime.config, runtime = runtime) }
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
        val set = client.send(HttpMethod.Post, "/api/me/avatar", """{"data_url":"data:image/png;base64,$png"}""")
        assertEquals(HttpStatusCode.OK, set.status, set.bodyAsText())
        assertTrue(set.bodyAsText().contains("\"kind\":\"upload\""))
        client.send(HttpMethod.Patch, "/api/me", """{"handle":"robin"}""")
        val picture = client.get("/api/avatars/robin") { header(HttpHeaders.Host, "127.0.0.1:18470") }
        assertEquals(HttpStatusCode.OK, picture.status)
        assertEquals("image/png", picture.headers[HttpHeaders.ContentType])

        val bad = client.send(HttpMethod.Post, "/api/me/avatar", """{"data_url":"data:image/png;base64,aGVsbG8="}""")
        assertEquals(HttpStatusCode.BadRequest, bad.status)
    }

    @Test
    fun takingTheHandleOfAListedMemberLeavesTheirThingsWithThemAfterwards() = testApplication {
        val vault = tempVaultDir("listed")
        writeFileBytes("$vault/config/members.yaml", "members:\n  - id: robin\n    name: Robin\n  - id: kim\n".encodeToByteArray())
        val runtime = runtimeFor(vault)
        application { configureCoreServer(config = runtime.config, runtime = runtime) }

        val robin = client.send(HttpMethod.Patch, "/api/me", """{"handle":"robin"}""").bodyAsText()
        assertTrue(robin.contains("\"name\":\"Robin\"") && robin.contains("\"role\":\"owner\""), robin)
        runtime.chat.postMessage("general", author = "robin", text = "mine", actorRole = "owner")

        assertEquals(HttpStatusCode.OK, client.send(HttpMethod.Patch, "/api/me", """{"handle":"kim"}""").status)
        assertEquals("robin", runtime.chat.readMessages("general", "kim", actorRole = "owner").messages.single().author)
        assertTrue(client.read("/api/members").let { "\"robin\"" in it && "\"kim\"" in it })
    }

    @Test
    fun aRefusedHandleChangesNothing() = testApplication {
        val runtime = runtimeFor(tempVaultDir("refused"))
        application { configureCoreServer(config = runtime.config, runtime = runtime) }
        for (bad in listOf("", "two words", "-dash", "../up", "owners", "system", "a".repeat(41))) {
            val resp = client.send(HttpMethod.Patch, "/api/me", """{"handle":"$bad","status":"new"}""")
            assertEquals(HttpStatusCode.BadRequest, resp.status, bad)
        }
        val badAvatar = client.send(HttpMethod.Patch, "/api/me", """{"handle":"robin","avatar":"nope"}""")
        assertEquals(HttpStatusCode.BadRequest, badAvatar.status)
        val me = client.read("/api/me")
        assertTrue(me.contains("\"handle\":\"local\"") && !me.contains("\"new\""), me)
    }
}
