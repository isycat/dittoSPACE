// Compiled into both the Linux and the macOS target (see build.gradle.kts).
package space.ditto.companion

import kotlinx.coroutines.runBlocking
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.fileExists
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes
import kotlin.test.Test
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
