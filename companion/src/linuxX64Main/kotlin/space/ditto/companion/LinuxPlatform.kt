package space.ditto.companion

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import platform.posix.PATH_MAX
import platform.posix.readlink
import platform.spawn.ds_spawn

/** Runs a program without a shell and returns its exit code. With [wait] false it goes on by itself. */
@OptIn(ExperimentalForeignApi::class)
fun runProgram(command: List<String>, wait: Boolean = true): Int = memScoped {
    val argv = allocArray<CPointerVar<ByteVar>>(command.size + 1)
    command.forEachIndexed { i, arg -> argv[i] = arg.cstr.getPointer(this) }
    argv[command.size] = null
    ds_spawn(argv, if (wait) 1 else 0)
}

@OptIn(ExperimentalForeignApi::class)
fun currentExecutablePath(): String = memScoped {
    val path = allocArray<ByteVar>(PATH_MAX + 1) // zeroed, and readlink adds no end
    if (readlink("/proc/self/exe", path, PATH_MAX.toULong()) <= 0) "" else path.toKString()
}

fun installLinuxUpdate(program: String, archive: ByteArray) =
    replaceInstalled(program, "dittospace-companion", archive) { file, dir -> runProgram(listOf("tar", "-xzf", file, "-C", dir)) }
