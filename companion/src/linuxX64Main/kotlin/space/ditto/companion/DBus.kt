package space.ditto.companion

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import platform.posix.EINTR
import platform.posix.MSG_NOSIGNAL
import platform.posix.close
import platform.posix.errno
import platform.posix.getuid
import platform.posix.recv
import platform.posix.send
import platform.spawn.ds_unix_connect
import space.ditto.server.core.getEnv

class DBusException(val name: String, message: String) : Exception(message)

/** What a call from another program gets back: values for [signature]. */
class DBusReply(val signature: String = "", vararg val values: Any)

/**
 * The session bus, over which programs on a Linux desktop talk to each other. Written out here, because the library for it
 * is missing on some systems and the companion has to start without installing anything.
 */
@OptIn(ExperimentalForeignApi::class)
class DBus private constructor(private val fd: Int, private val scope: CoroutineScope) {
    private val lock = Mutex()
    private val waiting = mutableMapOf<Int, CompletableDeferred<DBusMessage>>()
    private var lastSerial = 0
    private var closed = false

    /** Answers a call to this program, or returns null when there is no such method. */
    var onCall: suspend (DBusMessage) -> DBusReply? = { null }
    var onSignal: suspend (DBusMessage) -> Unit = {}

    suspend fun call(
        destination: String,
        path: String,
        iface: String,
        member: String,
        signature: String = "",
        vararg args: Any,
    ): List<Any> {
        val answer = CompletableDeferred<DBusMessage>()
        val serial = post(
            DBusMessage(MessageType.CALL, 0, path, iface, member, destination = destination, signature = signature, body = args.toList()),
            answer,
        )
        val reply = try {
            withTimeout(CALL_MILLIS) { answer.await() }
        } finally {
            lock.withLock { waiting.remove(serial) }
        }
        if (reply.type == MessageType.ERROR) throw DBusException(reply.error.orEmpty(), "$member: ${reply.error} ${reply.body.firstOrNull() ?: ""}")
        return reply.body
    }

    suspend fun signal(path: String, iface: String, member: String, signature: String = "", vararg args: Any) {
        post(DBusMessage(MessageType.SIGNAL, 0, path, iface, member, signature = signature, body = args.toList(), wantsReply = false))
    }

    private suspend fun post(message: DBusMessage, answer: CompletableDeferred<DBusMessage>? = null): Int = lock.withLock {
        if (closed) throw DBusException("", "the session bus is gone")
        val serial = ++lastSerial
        if (answer != null) waiting[serial] = answer
        write(fd, message.copy(serial = serial).encode())
        serial
    }

    private suspend fun listen() {
        try {
            while (true) {
                val start = read(fd, DBusMessage.START_BYTES) ?: break
                val rest = read(fd, DBusMessage.lengthOf(start) - start.size) ?: break
                val message = DBusMessage.decode(start + rest)
                when (message.type) {
                    MessageType.REPLY, MessageType.ERROR -> lock.withLock { waiting[message.replyTo] }?.complete(message)
                    // Not here, because answering may itself wait for a reply that only this loop can read.
                    MessageType.CALL -> scope.launch { answer(message) }
                    MessageType.SIGNAL -> scope.launch { onSignal(message) }
                    MessageType.INVALID -> {}
                }
            }
        } catch (e: Exception) {
            CompanionLogger.log("session bus: ${e.message}")
        }
        lock.withLock {
            closed = true
            close(fd)
            for (answer in waiting.values) answer.completeExceptionally(DBusException("", "the session bus is gone"))
        }
    }

    private suspend fun answer(call: DBusMessage) {
        val reply = try {
            onCall(call)?.let { DBusMessage(MessageType.REPLY, signature = it.signature, body = it.values.toList()) }
                ?: failed("org.freedesktop.DBus.Error.UnknownMethod", "No ${call.iface}.${call.member} at ${call.path}")
        } catch (e: Exception) {
            failed("org.freedesktop.DBus.Error.Failed", e.message ?: "It failed")
        }
        if (call.wantsReply) {
            runCatching { post(reply.copy(replyTo = call.serial, destination = call.sender, wantsReply = false)) }
        }
    }

    private fun failed(name: String, text: String) = DBusMessage(MessageType.ERROR, error = name, signature = "s", body = listOf(text))

    companion object {
        const val NAME = "org.freedesktop.DBus"
        const val PATH = "/org/freedesktop/DBus"
        private const val CALL_MILLIS = 10_000L

        /** Null when this session has no bus, as on a server without a desktop. */
        suspend fun connect(scope: CoroutineScope, addresses: String = sessionAddress()): DBus? {
            val fd = socketNames(addresses).firstNotNullOfOrNull { (name, isAbstract) ->
                ds_unix_connect(name, if (isAbstract) 1 else 0).takeIf { it >= 0 }
            } ?: return null
            return try {
                write(fd, "\u0000AUTH EXTERNAL ${getuid().toString().encodeToByteArray().toHexString()}\r\n".encodeToByteArray())
                val answer = readLine(fd)
                if (!answer.startsWith("OK ")) throw DBusException("", "it refused this user: $answer")
                write(fd, "BEGIN\r\n".encodeToByteArray())
                DBus(fd, scope).also { bus ->
                    scope.launch(Dispatchers.IO) { bus.listen() }
                    bus.call(NAME, PATH, NAME, "Hello")
                }
            } catch (e: Exception) {
                CompanionLogger.log("session bus: ${e.message}")
                null
            }
        }

        private fun sessionAddress(): String =
            getEnv("DBUS_SESSION_BUS_ADDRESS")?.takeIf { it.isNotBlank() } ?: "unix:path=/run/user/${getuid()}/bus"

        /** The sockets in an address such as `unix:path=/run/user/1000/bus,guid=1f;unix:abstract=/tmp/x`, and whether each is abstract. */
        internal fun socketNames(addresses: String): List<Pair<String, Boolean>> = addresses.split(';').mapNotNull { address ->
            if (!address.startsWith("unix:")) return@mapNotNull null
            val parts = address.removePrefix("unix:").split(',').associate { it.substringBefore('=') to unescape(it.substringAfter('=', "")) }
            parts["path"]?.let { it to false } ?: parts["abstract"]?.let { it to true }
        }

        private fun unescape(value: String): String =
            Regex("(%[0-9a-fA-F]{2})+").replace(value) { it.value.replace("%", "").hexToByteArray().decodeToString() }

        private fun write(fd: Int, bytes: ByteArray) = bytes.usePinned { pinned ->
            var done = 0
            while (done < bytes.size) {
                val count = send(fd, pinned.addressOf(done), (bytes.size - done).convert(), MSG_NOSIGNAL).toInt()
                if (count > 0) done += count else if (errno != EINTR) throw DBusException("", "cannot write: error $errno")
            }
        }

        /** Null when the other end closed the connection. */
        private fun read(fd: Int, count: Int): ByteArray? {
            val bytes = ByteArray(count)
            if (count == 0) return bytes
            bytes.usePinned { pinned ->
                var done = 0
                while (done < count) {
                    val got = recv(fd, pinned.addressOf(done), (count - done).convert(), 0).toInt()
                    if (got > 0) done += got else if (got == 0 || errno != EINTR) return null
                }
            }
            return bytes
        }

        private fun readLine(fd: Int): String {
            val line = StringBuilder()
            while (line.length < 1024) {
                val next = read(fd, 1)?.get(0)?.toInt()?.toChar() ?: throw DBusException("", "it closed the connection")
                if (next == '\n') return line.trimEnd().toString()
                line.append(next)
            }
            throw DBusException("", "its answer is too long")
        }
    }
}
