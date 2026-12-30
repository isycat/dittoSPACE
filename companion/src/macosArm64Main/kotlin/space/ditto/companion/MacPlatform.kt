package space.ditto.companion

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSBundle
import platform.Foundation.NSTask
import platform.Foundation.NSURL
import platform.Foundation.NSURLBookmarkResolutionWithoutMounting
import platform.Foundation.NSURLBookmarkResolutionWithoutUI
import platform.Foundation.NSURLIsAliasFileKey
import platform.Foundation.waitUntilExit
import platform.posix.stat

/** Runs a program without a shell and returns its exit code. With [wait] false it goes on by itself. */
@OptIn(ExperimentalForeignApi::class)
fun runProgram(command: List<String>, wait: Boolean = true): Int {
    val task = NSTask()
    task.setExecutableURL(NSURL.fileURLWithPath("/usr/bin/env")) // finds the program, like a shell would
    task.setArguments(command)
    if (!task.launchAndReturnError(null)) return -1
    if (!wait) return 0
    task.waitUntilExit()
    return task.terminationStatus
}

/** The `.app` directory that this program runs from, or null when it was started by itself. */
fun currentApp(): String? = NSBundle.mainBundle.bundlePath.takeIf { it.endsWith(".app") }

fun installMacUpdate(app: String, archive: ByteArray) =
    replaceInstalled(app, "dittoSPACE.app", archive) { file, dir -> runProgram(listOf("ditto", "-x", "-k", file, dir)) }

/** The directories in which this system shows the drives that are connected. */
fun driveParents(): List<String> = listOf("/Volumes")

/** Where a Finder alias leads. Looking never mounts a drive or asks anything. */
@OptIn(ExperimentalForeignApi::class)
fun aliasTarget(path: String): String? {
    val file = NSURL.fileURLWithPath(path)
    if (file.resourceValuesForKeys(listOf(NSURLIsAliasFileKey), null)?.get(NSURLIsAliasFileKey) != true) return null
    val options = NSURLBookmarkResolutionWithoutUI or NSURLBookmarkResolutionWithoutMounting
    return NSURL.URLByResolvingAliasFileAtURL(file, options, null)?.path
}

@OptIn(ExperimentalForeignApi::class)
fun modifiedSeconds(info: stat): Long = info.st_mtimespec.tv_sec
