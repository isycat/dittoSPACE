package space.ditto.companion

import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import space.ditto.companion.wake.TerminalScreen
import space.ditto.companion.wake.WindowsProcesses
import space.ditto.companion.wake.WindowsTerminals
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
    fun aProgramThatReadsAllItsInputEndsOnceItIsClosed() = runBlocking {
        val process = WindowsProcesses.start(POWERSHELL, listOf("-NoProfile", "-NonInteractive", "-Command", "[Console]::In.ReadToEnd().Trim(); 'end'"))
        process.writeLine("hello")
        process.closeInput()
        assertEquals(listOf("hello", "end"), process.lines.toList())
        process.kill()
    }

    @Test
    fun aHiddenTerminalIsOneForTheProgramAndGoesWithAllItStarted() = runBlocking {
        val script = "'in ' + [Console]::IsInputRedirected + ' out ' + [Console]::IsOutputRedirected + ' ' + (Get-Location).Path; " +
            "\"\$PID\" | ForEach-Object { 'pid' + \$_ + 'x' }; 'got ' + [Console]::ReadLine().ToUpper(); Start-Sleep 60"
        val terminal = WindowsTerminals.startTerminal(POWERSHELL, listOf("-NoProfile", "-Command", script), "C:\\Windows")
        val screen = TerminalScreen()
        var pid = 0
        withTimeout(30_000) {
            while (pid == 0) {
                screen.add(terminal.output.receive())
                pid = Regex("pid(\\d+)x").find(screen.toString())?.groupValues?.get(1)?.toInt() ?: 0
            }
        }
        assertTrue("in False out False C:\\Windows" in screen, screen.toString())
        assertTrue(WindowsProcesses.isRunning(pid, "powershell.exe"))
        terminal.write("typed here")
        terminal.write("\r")
        withTimeout(30_000) { while ("got TYPED HERE" !in screen) screen.add(terminal.output.receive()) }
        terminal.kill()
        withTimeout(10_000) {
            for (chunk in terminal.output) Unit // ends with the program
            while (WindowsProcesses.isRunning(pid, "powershell.exe")) delay(50)
        }
        assertFailsWith<IllegalStateException> { WindowsTerminals.startTerminal("C:\\no\\such.exe", emptyList(), "C:\\Windows") }
        Unit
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
