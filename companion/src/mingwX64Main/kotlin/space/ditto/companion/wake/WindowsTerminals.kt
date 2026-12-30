package space.ditto.companion.wake

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.free
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import platform.conpty.DsTerminal
import platform.conpty.ds_terminal_end
import platform.conpty.ds_terminal_free
import platform.conpty.ds_terminal_start
import platform.windows.DWORDVar
import platform.windows.ERROR_CALL_NOT_IMPLEMENTED
import platform.windows.GetLastError
import platform.windows.ReadFile
import platform.windows.WriteFile
import kotlin.concurrent.AtomicInt

/** Runs programs in a Windows pseudo console, which has no window. */
@OptIn(ExperimentalForeignApi::class)
object WindowsTerminals : TerminalPlatform {
    override fun startTerminal(exe: String, args: List<String>, dir: String): TerminalProcess {
        val command = WindowsProcesses.commandLine(exe, args)
        val terminal = nativeHeap.alloc<DsTerminal>()
        val error = memScoped { ds_terminal_start(exe.wcstr.ptr, command.wcstr.ptr, dir.wcstr.ptr, TerminalScreen.COLUMNS, TerminalScreen.ROWS, terminal.ptr) }
        if (error != 0u) {
            nativeHeap.free(terminal.ptr)
            error(if (error == ERROR_CALL_NOT_IMPLEMENTED.toUInt()) "it needs Windows 10 version 1809 or newer" else "error $error")
        }
        return WindowsTerminal(terminal)
    }
}

@OptIn(ExperimentalForeignApi::class)
private class WindowsTerminal(private val terminal: DsTerminal) : TerminalProcess {
    private val received = Channel<ByteArray>(Channel.UNLIMITED)
    override val output: ReceiveChannel<ByteArray> = received
    private val killed = AtomicInt(0)
    private val read = CompletableDeferred<Unit>()

    init {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                memScoped {
                    val chunk = allocArray<ByteVar>(CHUNK)
                    val size = alloc<DWORDVar>()
                    while (ReadFile(terminal.output, chunk, CHUNK.toUInt(), size.ptr, null) != 0 && size.value > 0u) {
                        received.trySend(chunk.readBytes(size.value.toInt()))
                    }
                }
            } finally {
                received.close()
                read.complete(Unit)
            }
        }
    }

    override fun write(text: String) = memScoped {
        val bytes = text.encodeToByteArray()
        val written = alloc<DWORDVar>()
        var from = 0
        bytes.usePinned { pinned ->
            while (from < bytes.size) {
                if (WriteFile(terminal.input, pinned.addressOf(from), (bytes.size - from).toUInt(), written.ptr, null) == 0) {
                    error("the program closed its terminal (error ${GetLastError()})")
                }
                from += written.value.toInt()
            }
        }
    }

    override fun kill() {
        if (!killed.compareAndSet(0, 1)) return
        // Closing the console can wait for the reader above, so neither the caller nor the reader does it.
        CoroutineScope(Dispatchers.IO).launch {
            ds_terminal_end(terminal.ptr)
            read.await()
            ds_terminal_free(terminal.ptr)
            nativeHeap.free(terminal.ptr)
        }
    }

    private companion object {
        const val CHUNK = 16 * 1024
    }
}
