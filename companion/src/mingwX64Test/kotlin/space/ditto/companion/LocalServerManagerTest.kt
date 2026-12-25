package space.ditto.companion

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the first-run dialog waits for, with a real local server. */
class LocalServerManagerTest {
    @Test
    fun aNewVaultAnswersOnceItsServerIsUp() = runBlocking {
        val manager = LocalServerManager()
        val vault = ServerProfile(id = "vault", name = "Vault", kind = ServerKind.LOCAL, vaultDir = "build\\tmp\\first-vault", port = 18499)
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
