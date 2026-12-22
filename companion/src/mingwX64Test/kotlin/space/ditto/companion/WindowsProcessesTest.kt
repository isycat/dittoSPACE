package space.ditto.companion

import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.runBlocking
import space.ditto.companion.wake.WindowsProcesses
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

private const val POWERSHELL = "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"

class WindowsProcessesTest {
    @Test
    fun aProgramGetsInputAndEnvironmentAndItsOutputAndExitCodeComeBack() = runBlocking {
        val process = WindowsProcesses.start(
            POWERSHELL,
            listOf("-NoProfile", "-NonInteractive", "-Command", "\$l = [Console]::In.ReadLine(); \"\$l \$env:DS_TEST\"; \"\$env:SystemRoot\"; exit 3"),
            mapOf("DS_TEST" to "from env"),
        )
        process.writeLine("hello")
        assertEquals("hello from env", process.lines.receive())
        assertEquals("c:\\windows", process.lines.toList().single().lowercase())
        assertEquals(3, process.exitCode())
        process.kill()
    }

    @Test
    fun argumentsAreQuotedAsWindowsProgramsReadThem() {
        assertEquals("plain", WindowsProcesses.quote("plain"))
        assertEquals("\"\"", WindowsProcesses.quote(""))
        assertEquals("\"a b\\\\\"", WindowsProcesses.quote("a b\\"))
        assertEquals("\"say \\\"hi\\\" \\\\\\\"\"", WindowsProcesses.quote("say \"hi\" \\\""))
    }

    @Test
    fun aMissingProgramIsAnErrorAndAReusedIdIsNotTheProgram() {
        assertFailsWith<IllegalStateException> { WindowsProcesses.start("C:\\no\\such.exe", emptyList()) }
        assertFalse(WindowsProcesses.isRunning(4, "language_server.exe"))
    }
}
