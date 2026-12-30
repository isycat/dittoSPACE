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
import platform.posix.stat
import platform.spawn.ds_spawn
import space.ditto.server.core.getEnv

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

/** The directories in which this system shows the drives that are connected. */
fun driveParents(): List<String> {
    val user = getEnv("USER").orEmpty()
    return if (user.isEmpty()) listOf("/mnt") else listOf("/media/$user", "/run/media/$user", "/mnt")
}

/** Only macOS has files that stand for another one. Links are seen everywhere. */
fun aliasTarget(@Suppress("UNUSED_PARAMETER") path: String): String? = null

@OptIn(ExperimentalForeignApi::class)
fun modifiedSeconds(info: stat): Long = info.st_mtim.tv_sec
