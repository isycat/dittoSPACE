package space.ditto.companion.wake

import kotlinx.coroutines.channels.ReceiveChannel

/** A program started without a window, with its input and output connected. */
interface ChildProcess {
    /** Lines of stdout. Closed when the program closes it. */
    val lines: ReceiveChannel<String>

    fun writeLine(line: String)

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
