package space.ditto.companion.wake

import kotlinx.coroutines.channels.ReceiveChannel

/** A program started without a window, with its input and output connected. */
interface ChildProcess {
    /** Lines of stdout. Closed when the program closes it. */
    val lines: ReceiveChannel<String>

    fun writeLine(line: String)

    /** Tells the program that no more input comes. Some programs wait for that before they start. */
    fun closeInput()

    /** Waits for the program to end and returns its exit code. */
    suspend fun exitCode(): Int

    /** Ends the program if it still runs, and frees it. Call this exactly when done with it. */
    fun kill()
}

interface ProcessPlatform {
    /** [env] is added to this program's own environment only. */
    fun start(exe: String, args: List<String>, env: Map<String, String> = emptyMap()): ChildProcess

    /** True when [pid] runs [exeName]. Windows reuses process ids, so the id alone proves nothing. */
    fun isRunning(pid: Int, exeName: String): Boolean
}

/** A program that runs in a terminal nobody sees, for programs that refuse to run without one. */
interface TerminalProcess {
    /** What the program writes, escape codes included. Closed when the program ends. */
    val output: ReceiveChannel<ByteArray>

    /** Writes [text] to this program's own terminal only, as if typed there. */
    fun write(text: String)

    /** Ends the program and all it started, without a key press or a closing signal. Call this exactly when done with it. */
    fun kill()
}

fun interface TerminalPlatform {
    /** [dir] is the directory the program starts in. */
    fun startTerminal(exe: String, args: List<String>, dir: String): TerminalProcess
}
