// Compiled into both the Linux and the macOS target (see build.gradle.kts).
package space.ditto.companion

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.fileExists
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PosixCompanionTest {
    private val dir = "build/tmp/posix-${currentEpochMillis()}"
    private val installed = "$dir/installed/program"

    private fun read(path: String) = readFileBytes(path)?.decodeToString()

    @Test
    fun aDownloadReplacesTheProgram() {
        writeFileBytes(installed, "old".encodeToByteArray())
        writeFileBytes("$dir/pack/program", "new".encodeToByteArray())
        assertEquals(0, runProgram(listOf("tar", "-czf", "$dir/pack.tar.gz", "-C", "$dir/pack", "program")))
        replaceInstalled(installed, "program", readFileBytes("$dir/pack.tar.gz")!!) { file, to ->
            runProgram(listOf("tar", "-xzf", file, "-C", to))
        }
        assertEquals("new", read(installed))
        assertFalse(fileExists("$dir/installed/.dittospace-update/download"))
    }

    @Test
    fun aDownloadThatIsNotWhatItShouldBeLeavesTheOldOne() {
        writeFileBytes(installed, "old".encodeToByteArray())
        val unpackTar = { file: String, to: String -> runProgram(listOf("tar", "-xzf", file, "-C", to)) }
        assertFailsWith<UpdateException> { replaceInstalled(installed, "program", "no archive".encodeToByteArray(), unpackTar) }
        assertFailsWith<UpdateException> { replaceInstalled(installed, "program", "empty".encodeToByteArray()) { _, _ -> 0 } }
        assertEquals("old", read(installed))
    }

    /** The real HTTP client of this system, with redirects like those of GitHub Releases. */
    @Test
    fun aSignedBuildIsDownloadedThroughRedirects() = runBlocking {
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                get("/latest/{asset}") { call.respondRedirect("/cdn/${call.parameters["asset"]}", permanent = false) }
                get("/cdn/{asset}") { call.respondBytes(DummyRelease.files.getValue("/${call.parameters["asset"]}")) }
            }
        }.start(wait = false)
        try {
            val url = "http://127.0.0.1:${server.engine.resolvedConnectors().first().port}/latest"
            var installed: ByteArray? = null
            installNewerBuild(url, build = 200, publicKey = DummyRelease.KEY, platform = "windows-amd64") { installed = it }
            assertNull(installed)
            installNewerBuild(url, build = 199, publicKey = DummyRelease.KEY, platform = "windows-amd64") { installed = it }
            assertContentEquals(DummyRelease.exe, installed)
        } finally {
            server.stop(0, 0)
        }
    }

    @Test
    fun aNewVaultAnswersOnceItsServerIsUp() = runBlocking {
        val manager = LocalServerManager()
        val vault = firstVault().copy(vaultDir = "$dir/vault", port = 18498)
        assertFalse(waitUntilUp(vault.browserUrl(), 300), "nothing listens yet")
        manager.syncWith(vault)
        try {
            assertNull(manager.lastError)
            assertTrue(waitUntilUp(vault.browserUrl(), 20_000))
        } finally {
            manager.stop()
        }
    }
}
