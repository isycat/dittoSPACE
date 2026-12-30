// Compiled into the Linux and macOS targets (see build.gradle.kts).
package space.ditto.companion

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson
import space.ditto.server.core.createHttpClient
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.ensureDir
import space.ditto.server.core.writeFileBytes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Nothing here changes a setting: these tests run with the home directory of whoever runs them. */
class PreferencesServerTest {
    private val dir = "/tmp/dittospace-preferences-${currentEpochMillis()}"

    private val desktop = object : Desktop {
        override val system = "test"
        override val hasMenu = false
        override fun onMain(block: () -> Unit) = block()
        override fun open(target: String) = Unit
        override fun setStartup(on: Boolean): String? = null
        override fun changed() = Unit
        override suspend fun update() = UpdateOutcome.Failed("test")
        override fun quit(startAgain: Boolean) = Unit
    }

    @Test
    fun onlyThePageThatWasOpenedGetsIn() = runBlocking {
        val server = PreferencesServer(CompanionCore(desktop, CoroutineScope(Dispatchers.Default)), desktop)
        val http = createHttpClient()
        try {
            val (address, key) = server.open("servers").split("/#")
            suspend fun ask(name: String, body: String = "{}", session: String = "", host: String? = null): HttpResponse = http.post("$address/api/$name") {
                header("Authorization", "Bearer $session")
                if (host != null) header("Host", host)
                setBody(body)
            }
            assertContains(http.get("$address/").bodyAsText(), "/preferences.js")
            assertEquals(HttpStatusCode.Forbidden, ask("state").status)
            assertEquals(HttpStatusCode.Forbidden, ask("list", """{"path":"/"}""", session = key).status)
            assertEquals(HttpStatusCode.Forbidden, ask("open", """{"id":"$key"}""", host = "example.com").status, "a page elsewhere whose name leads here")

            val opened = CoreJson.parseToJsonElement(ask("open", """{"id":"$key"}""").bodyAsText()).jsonObject
            assertEquals("servers", opened.getValue("at").jsonPrimitive.content)
            assertEquals(HttpStatusCode.Forbidden, ask("open", """{"id":"$key"}""").status, "a key works once")
            val state = ask("state", session = opened.getValue("session").jsonPrimitive.content)
            assertEquals(HttpStatusCode.OK, state.status)
            assertContains(state.bodyAsText(), CompanionPaths.rootDir())
        } finally {
            http.close()
            server.stop()
        }
    }

    @Test
    fun serversThatCannotWorkAreRefused() {
        val vault = firstVault()
        assertNull(PreferencesServer.problemWith(vault))
        assertNotNull(PreferencesServer.problemWith(vault.copy(vaultDir = "notes")))
        assertNotNull(PreferencesServer.problemWith(vault.copy(port = 80)))
        val remote = ServerProfile(id = "", name = "", url = "https://space.example.com")
        assertNull(PreferencesServer.problemWith(remote))
        for (url in listOf("", "https://", "file:///etc", "javascript:alert(1)")) assertNotNull(PreferencesServer.problemWith(remote.copy(url = url)), url)
    }

    @Test
    fun directoriesAreListedAndLinksAreFollowed() {
        try {
            ensureDir("$dir/one/inside")
            writeFileBytes("$dir/file.txt", "text".encodeToByteArray())
            runProgram(listOf("ln", "-s", "$dir/one", "$dir/link"))
            runProgram(listOf("ln", "-s", "$dir/gone", "$dir/broken"))
            val listing = Directories.list("$dir/")
            assertEquals(dir, listing.path)
            assertEquals("/tmp", listing.parent)
            val entries = listing.entries.associateBy { it.name }
            assertEquals(setOf("one", "file.txt", "link", "broken"), entries.keys)
            assertTrue(!entries.getValue("file.txt").dir && entries.getValue("file.txt").size == 4L)
            assertTrue(entries.getValue("link").dir && entries.getValue("link").target!!.endsWith("/one"))
            assertTrue(entries.getValue("broken").missing)
            assertEquals("Directory not found: $dir/file.txt", Directories.list("$dir/file.txt").problem)
            assertEquals("Directory not found: here", Directories.list("here").problem)
            assertEquals(dir, Directories.nearest("$dir/not/yet"))
            assertEquals("$dir/new", Directories.make(dir, " new ").path)
            assertNotNull(Directories.make(dir, "../up").problem)
        } finally {
            runProgram(listOf("rm", "-rf", dir))
        }
    }
}
