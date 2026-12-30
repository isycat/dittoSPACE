// Compiled into the Linux and macOS targets (see build.gradle.kts).
package space.ditto.companion

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.serialization.Serializable
import platform.posix.EACCES
import platform.posix.EPERM
import platform.posix.PATH_MAX
import platform.posix.S_IFDIR
import platform.posix.S_IFLNK
import platform.posix.S_IFMT
import platform.posix.closedir
import platform.posix.errno
import platform.posix.lstat
import platform.posix.mkdir
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.readlink
import platform.posix.realpath
import platform.posix.stat

@Serializable
data class DirectoryEntry(
    val name: String,
    val path: String,
    val dir: Boolean,
    val size: Long,
    /** Milliseconds since 1970. */
    val modified: Long,
    /** Where a link leads. */
    val target: String? = null,
    /** The link leads nowhere. */
    val missing: Boolean = false,
)

@Serializable
data class Place(val label: String, val path: String, val icon: String, val section: String)

/** What is in a directory, or why it can't be shown. */
@Serializable
data class DirectoryListing(
    val path: String = "",
    val parent: String? = null,
    val entries: List<DirectoryEntry> = emptyList(),
    val problem: String? = null,
)

/** The directories of this computer, for the dialog that chooses one. */
@OptIn(ExperimentalForeignApi::class)
object Directories {
    fun parentOf(path: String): String? = if (path == "/") null else path.substringBeforeLast('/').ifEmpty { "/" }

    fun join(dir: String, child: String): String = "${dir.trimEnd('/')}/$child"

    private fun clean(path: String): String {
        val typed = path.trim()
        val full = if (typed == "~" || typed.startsWith("~/")) CompanionPaths.homeDir() + typed.drop(1) else typed
        return if (full.startsWith('/')) full.trimEnd('/').ifEmpty { "/" } else full
    }

    fun isDirectory(path: String): Boolean = memScoped {
        val info = alloc<stat>()
        stat(path, info.ptr) == 0 && info.st_mode.toInt() and S_IFMT == S_IFDIR
    }

    private fun realPath(path: String): String? = memScoped { realpath(path, allocArray<ByteVar>(PATH_MAX + 1))?.toKString() }

    private fun linkText(path: String): String = memScoped {
        val text = allocArray<ByteVar>(PATH_MAX + 1) // zeroed, and readlink adds no end
        if (readlink(path, text, PATH_MAX.convert()) <= 0) "" else text.toKString()
    }

    /** The directory at [path], or the one that a link there leads to. */
    fun list(path: String): DirectoryListing {
        val asked = clean(path)
        val dir = when {
            asked.startsWith('/') && isDirectory(asked) -> asked
            asked.startsWith('/') -> aliasTarget(asked)?.takeIf(::isDirectory)
            else -> null
        } ?: return DirectoryListing(problem = "Directory not found: $asked")
        val handle = opendir(dir) ?: return DirectoryListing(
            problem = if (errno == EACCES || errno == EPERM) "No access to this directory: $dir" else "Cannot open this directory: $dir",
        )
        val entries = mutableListOf<DirectoryEntry>()
        try {
            while (true) {
                val name = (readdir(handle) ?: break).pointed.d_name.toKString()
                if (name != "." && name != "..") entry(name, join(dir, name))?.let(entries::add)
            }
        } finally {
            closedir(handle)
        }
        return DirectoryListing(dir, parentOf(dir), entries)
    }

    private fun entry(name: String, path: String): DirectoryEntry? = memScoped {
        val info = alloc<stat>()
        if (lstat(path, info.ptr) != 0) return null // gone since
        val isLink = info.st_mode.toInt() and S_IFMT == S_IFLNK
        if (isLink && stat(path, info.ptr) != 0) {
            return DirectoryEntry(name, path, dir = true, size = 0, modified = 0, target = linkText(path), missing = true)
        }
        val dir = info.st_mode.toInt() and S_IFMT == S_IFDIR
        val modified = modifiedSeconds(info) * 1000
        val alias = if (dir) null else aliasTarget(path)?.takeIf(::isDirectory)
        DirectoryEntry(
            name = name,
            path = path,
            dir = dir || alias != null,
            size = info.st_size.convert(),
            modified = modified,
            target = alias ?: if (isLink && dir) realPath(path) else null,
        )
    }

    /** [path], or the closest directory above it that exists. */
    fun nearest(path: String): String {
        var dir: String? = clean(path).takeIf { it.startsWith('/') }
        while (dir != null && !isDirectory(dir)) dir = parentOf(dir)
        return if (dir == null || dir == "/") CompanionPaths.homeDir() else dir
    }

    /** Makes [name] in [parent] and lists it. */
    fun make(parent: String, name: String): DirectoryListing {
        val new = name.trim()
        if (new.isEmpty()) return DirectoryListing(problem = "Enter a directory name.")
        if ('/' in new || '\u0000' in new || new == "." || new == "..") return DirectoryListing(problem = "Directory name contains invalid characters.")
        val path = join(clean(parent), new)
        if (!isDirectory(path) && mkdir(path, 0x1ED.convert()) != 0) return DirectoryListing(problem = "Could not create directory '$new'.") // 0755
        return list(path)
    }

    /** macOS asks for permission when an app looks into Desktop, Documents or Downloads, so nothing here does that. */
    fun places(): List<Place> {
        val home = CompanionPaths.homeDir()
        val places = listOf("Home" to home, "Desktop" to join(home, "Desktop"), "Documents" to join(home, "Documents"), "Downloads" to join(home, "Downloads"))
            .filter { (_, path) -> isDirectory(path) }
            .map { (label, path) -> Place(label, path, label.lowercase(), "Places") }
        val drives = driveParents().filter(::isDirectory).flatMap { list(it).entries }
            .filter { it.dir && !it.missing && it.target != "/" }
            .map { Place(it.name, it.path, "drive", "Drives") }
        return places + Place("Computer", "/", "drive", "Drives") + drives
    }
}
