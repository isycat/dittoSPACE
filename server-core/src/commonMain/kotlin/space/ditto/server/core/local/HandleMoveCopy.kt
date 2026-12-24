package space.ditto.server.core.local

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import space.ditto.server.core.CoreJson
import space.ditto.server.core.deleteFile
import space.ditto.server.core.fileExists
import space.ditto.server.core.listFilesRecursive
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes

@Serializable
internal data class HandleMove(val from: String, val to: String)

/**
 * The files of a local vault as they were before its owner's handle last changed, in
 * `<vaultDir>/.dittospace-local/before-handle-change`. Copying them back over the vault while the server is stopped,
 * and deleting the vault's `owner.json` if the copy has none, undoes the change. There is only ever one copy: the next
 * change replaces it.
 *
 * `unfinished.json` in it names a move that has begun and not ended.
 */
internal class HandleMoveCopy(private val vaultDir: String) {
    private val dir = "$vaultDir/$STATE_DIR/before-handle-change"
    private val marker = "$dir/unfinished.json"

    fun unfinished(): HandleMove? =
        readFileBytes(marker)?.let { runCatching { CoreJson.decodeFromString<HandleMove>(it.decodeToString()) }.getOrNull() }

    /** Copies every file that [move] can change. When it throws, the vault itself has not been touched. */
    fun begin(move: HandleMove) {
        val files = STATE_FILES.filter { fileExists("$vaultDir/$it") } +
            listFilesRecursive("$vaultDir/items").map { "items/$it" }
                .filter { it.endsWith(".md", ignoreCase = true) && move.from in read("$vaultDir/$it").decodeToString() }
        clear()
        try {
            for (file in files) {
                val bytes = read("$vaultDir/$file")
                write("$dir/$file", bytes)
                check(read("$dir/$file").contentEquals(bytes)) { "the copy of $file differs" }
            }
            write(marker, CoreJson.encodeToString(move).encodeToByteArray())
        } catch (e: Exception) {
            clear()
            throw e
        }
    }

    fun end() {
        check(deleteFile(marker)) { "could not delete $marker" }
    }

    private fun clear() {
        for (old in listFilesRecursive(dir)) check(deleteFile("$dir/$old")) { "could not delete $dir/$old" }
    }

    private fun read(file: String): ByteArray = checkNotNull(readFileBytes(file)) { "could not read $file" }

    private fun write(file: String, bytes: ByteArray) {
        check(writeFileBytes(file, bytes)) { "could not write $file" }
    }

    private companion object {
        const val STATE_DIR = ".dittospace-local"
        val STATE_FILES = listOf("config/members.yaml") +
            listOf("chat", "owner", "profiles", "subscriptions").map { "$STATE_DIR/$it.json" }
    }
}
