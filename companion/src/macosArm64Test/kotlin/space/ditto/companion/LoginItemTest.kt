package space.ditto.companion

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.system
import space.ditto.server.core.deleteFile
import space.ditto.server.core.fileExists
import kotlinx.cinterop.toKString
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalForeignApi::class)
class LoginItemTest {
    private val path = "${getenv("TMPDIR")?.toKString()?.trimEnd('/') ?: "/tmp"}/dittospace-login-${getpid()}.plist"
    private val item = LoginItem(path)

    @AfterTest
    fun cleanUp() {
        deleteFile(path)
    }

    @Test
    fun macOsCanReadTheFile() {
        assertNull(item.set(true, "/Applications/Work & <play>/dittoSPACE.app"))
        assertEquals(0, system("plutil -lint -s '$path'"))
        val program = "/Applications/Work & <play>/dittoSPACE.app/Contents/MacOS/dittospace-companion"
        assertEquals(0, system("test \"$(plutil -extract ProgramArguments.0 raw '$path')\" = '$program'"))
        assertEquals(0, system("test \"$(plutil -extract ProgramArguments.1 raw '$path')\" = '$BACKGROUND'"))
        assertNull(item.set(false, null))
        assertFalse(fileExists(path))
        assertNull(item.set(false, null), "Off when it is off already")
    }

    @Test
    fun anAppThatWasNeverMovedIsRefused() {
        assertNotNull(item.set(true, "/private/var/folders/x/AppTranslocation/1/d/dittoSPACE.app"))
        assertNotNull(item.set(true, null))
        assertFalse(fileExists(path))
    }
}
