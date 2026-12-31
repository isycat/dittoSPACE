package space.ditto.companion.wake

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKStringFromUtf16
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
import kotlinx.coroutines.withContext
import platform.windows.CREATE_NEW_CONSOLE
import platform.windows.CREATE_NO_WINDOW
import platform.windows.CREATE_UNICODE_ENVIRONMENT
import platform.windows.CloseHandle
import platform.windows.CreateFileW
import platform.windows.CreatePipe
import platform.windows.CreateProcessW
import platform.windows.DWORDVar
import platform.windows.FreeEnvironmentStringsW
import platform.windows.GENERIC_WRITE
import platform.windows.GetEnvironmentStringsW
import platform.windows.GetExitCodeProcess
import platform.windows.GetLastError
import platform.windows.HANDLE
import platform.windows.HANDLEVar
import platform.windows.HANDLE_FLAG_INHERIT
import platform.windows.INFINITE
import platform.windows.OPEN_EXISTING
import platform.windows.OpenProcess
import platform.windows.PROCESS_INFORMATION
import platform.windows.PROCESS_QUERY_LIMITED_INFORMATION
import platform.windows.QueryFullProcessImageNameW
import platform.windows.ReadFile
import platform.windows.SECURITY_ATTRIBUTES
import platform.windows.STARTF_USESTDHANDLES
import platform.windows.STARTUPINFOW
import platform.windows.SetHandleInformation
import platform.windows.TerminateProcess
import platform.windows.WaitForSingleObject
import platform.windows.WriteFile
import kotlin.concurrent.AtomicInt

@OptIn(ExperimentalForeignApi::class)
object WindowsProcesses : ProcessPlatform {
    private const val MAX_COMMAND = 32_000

    internal fun commandLine(exe: String, args: List<String>): String {
        val command = (listOf(exe) + args).joinToString(" ", transform = ::quote)
        require(command.length < MAX_COMMAND) { "the text is too long for a command line" }
        return command
    }

    override fun start(exe: String, args: List<String>, env: Map<String, String>): ChildProcess = memScoped {
        val command = commandLine(exe, args)

        val inherit = alloc<SECURITY_ATTRIBUTES>()
        inherit.nLength = sizeOf<SECURITY_ATTRIBUTES>().toUInt()
        inherit.bInheritHandle = 1
        val childIn = alloc<HANDLEVar>()
        val ourIn = alloc<HANDLEVar>()
        val ourOut = alloc<HANDLEVar>()
        val childOut = alloc<HANDLEVar>()
        check(CreatePipe(childIn.ptr, ourIn.ptr, inherit.ptr, 0u) != 0) { "no pipe (error ${GetLastError()})" }
        if (CreatePipe(ourOut.ptr, childOut.ptr, inherit.ptr, 0u) == 0) {
            val error = GetLastError()
            CloseHandle(childIn.value)
            CloseHandle(ourIn.value)
            error("no pipe (error $error)")
        }
        SetHandleInformation(ourIn.value, HANDLE_FLAG_INHERIT.toUInt(), 0u)
        SetHandleInformation(ourOut.value, HANDLE_FLAG_INHERIT.toUInt(), 0u)
        val nul = CreateFileW("NUL", GENERIC_WRITE.toUInt(), 0u, inherit.ptr, OPEN_EXISTING.toUInt(), 0u, null)

        val startup = alloc<STARTUPINFOW>()
        startup.cb = sizeOf<STARTUPINFOW>().toUInt()
        startup.dwFlags = STARTF_USESTDHANDLES.toUInt()
        startup.hStdInput = childIn.value
        startup.hStdOutput = childOut.value
        startup.hStdError = nul
        val info = alloc<PROCESS_INFORMATION>()

        val block = if (env.isEmpty()) null else environment(env)
        val blockPtr = block?.let { text ->
            allocArray<UShortVar>(text.length + 1).also { p -> text.forEachIndexed { i, c -> p[i] = c.code.toUShort() } }
        }
        val started = CreateProcessW(
            exe,
            command.wcstr.ptr,
            null,
            null,
            1,
            (CREATE_NO_WINDOW or CREATE_UNICODE_ENVIRONMENT).toUInt(),
            blockPtr,
            null,
            startup.ptr,
            info.ptr,
        ) != 0
        val error = GetLastError()
        CloseHandle(childIn.value)
        CloseHandle(childOut.value)
        CloseHandle(nul)
        if (!started) {
            CloseHandle(ourIn.value)
            CloseHandle(ourOut.value)
            error("$exe did not start (error $error)")
        }
        CloseHandle(info.hThread)
        WindowsProcess(info.hProcess, ourIn.value, ourOut.value)
    }

    /** Opens [exe] in a console window for the person at the PC. Returns when the program has ended. */
    suspend fun runInWindow(exe: String, args: List<String>, dir: String) {
        val process = memScoped {
            val startup = alloc<STARTUPINFOW>()
            startup.cb = sizeOf<STARTUPINFOW>().toUInt()
            val info = alloc<PROCESS_INFORMATION>()
            if (CreateProcessW(exe, commandLine(exe, args).wcstr.ptr, null, null, 0, CREATE_NEW_CONSOLE.toUInt(), null, dir, startup.ptr, info.ptr) == 0) {
                error("$exe did not start (error ${GetLastError()})")
            }
            CloseHandle(info.hThread)
            info.hProcess
        }
        withContext(Dispatchers.IO) {
            WaitForSingleObject(process, INFINITE)
            CloseHandle(process)
        }
    }

    override fun isRunning(pid: Int, exeName: String): Boolean = memScoped {
        val process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION.toUInt(), 0, pid.toUInt()) ?: return false
        try {
            val size = alloc<DWORDVar>()
            size.value = 1024u
            val path = allocArray<UShortVar>(1024)
            if (QueryFullProcessImageNameW(process, 0u, path, size.ptr) == 0) return false
            path.toKStringFromUtf16().substringAfterLast('\\').equals(exeName, ignoreCase = true)
        } finally {
            CloseHandle(process)
        }
    }

    /** This program's environment with [extra] added: `name=value` entries, each ended by a zero. */
    private fun environment(extra: Map<String, String>): String {
        val entries = mutableListOf<String>()
        GetEnvironmentStringsW()?.let { start ->
            var at = start
            while (at.pointed.value.toInt() != 0) {
                val entry = at.toKStringFromUtf16()
                if (extra.keys.none { entry.startsWith("$it=", ignoreCase = true) }) entries += entry
                at = (at + entry.length + 1)!!
            }
            FreeEnvironmentStringsW(start)
        }
        extra.forEach { (name, value) -> entries += "$name=$value" }
        return entries.joinToString("") { "$it\u0000" }
    }

    /** Quotes one argument the way CommandLineToArgvW and the C runtime read it. */
    internal fun quote(arg: String): String {
        if (arg.isNotEmpty() && arg.none { it.isWhitespace() || it == '"' }) return arg
        return buildString {
            append('"')
            var slashes = 0
            for (c in arg) {
                when (c) {
                    '\\' -> slashes++
                    '"' -> {
                        repeat(slashes * 2 + 1) { append('\\') }
                        slashes = 0
                    }
                    else -> {
                        repeat(slashes) { append('\\') }
                        slashes = 0
                    }
                }
                if (c != '\\') append(c)
            }
            repeat(slashes * 2) { append('\\') }
            append('"')
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private class WindowsProcess(
    private val process: HANDLE?,
    private val input: HANDLE?,
    private val output: HANDLE?,
) : ChildProcess {
    private val received = Channel<String>(Channel.UNLIMITED)
    override val lines: ReceiveChannel<String> = received
    private val killed = AtomicInt(0)
    private val inputClosed = AtomicInt(0)
    private val exit = CompletableDeferred<Int>()

    /** Completed by [kill], the last use of the process handle. */
    private val released = CompletableDeferred<Unit>()

    init {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                readLines()
            } finally {
                received.close()
                CloseHandle(output)
                WaitForSingleObject(process, INFINITE)
                exit.complete(readExitCode())
                released.await()
                CloseHandle(process)
            }
        }
    }

    private fun readLines() = memScoped {
        val size = 16 * 1024
        val chunk = allocArray<ByteVar>(size)
        val read = alloc<DWORDVar>()
        var pending = ByteArray(0)
        while (ReadFile(output, chunk, size.toUInt(), read.ptr, null) != 0 && read.value > 0u) {
            pending += ByteArray(read.value.toInt()) { chunk[it] }
            while (true) {
                val end = pending.indexOf('\n'.code.toByte())
                if (end < 0) break
                received.trySend(pending.decodeToString(0, end).trimEnd('\r'))
                pending = pending.copyOfRange(end + 1, pending.size)
            }
        }
        if (pending.isNotEmpty()) received.trySend(pending.decodeToString())
    }

    override fun writeLine(line: String) = memScoped {
        val bytes = (line + "\n").encodeToByteArray()
        val written = alloc<DWORDVar>()
        var from = 0
        bytes.usePinned { pinned ->
            while (from < bytes.size) {
                if (WriteFile(input, pinned.addressOf(from), (bytes.size - from).toUInt(), written.ptr, null) == 0) {
                    error("the program closed its input (error ${GetLastError()})")
                }
                from += written.value.toInt()
            }
        }
    }

    private fun readExitCode(): Int = memScoped {
        val code = alloc<DWORDVar>()
        GetExitCodeProcess(process, code.ptr)
        code.value.toInt()
    }

    override suspend fun exitCode(): Int = exit.await()

    override fun closeInput() {
        if (inputClosed.compareAndSet(0, 1)) CloseHandle(input)
    }

    override fun kill() {
        if (!killed.compareAndSet(0, 1)) return
        closeInput()
        TerminateProcess(process, 1u)
        released.complete(Unit)
    }
}
