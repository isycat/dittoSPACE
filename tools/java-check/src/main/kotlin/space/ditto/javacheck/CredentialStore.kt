package space.ditto.javacheck

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandle

private const val CRED_TYPE_GENERIC = 1
private const val CRED_PERSIST_SESSION = 1
private const val ERROR_NOT_FOUND = 1168

/** Offsets in the 64-bit CREDENTIALW structure. */
private const val CREDENTIAL_SIZE = 80L
private const val TYPE = 4L
private const val TARGET_NAME = 8L
private const val BLOB_SIZE = 32L
private const val BLOB = 40L
private const val PERSIST = 48L
private const val USER_NAME = 72L

/**
 * Windows Credential Manager, called through Java's own foreign function API, so that no library of ours is needed.
 * Loading this class needs Java 22 or newer.
 */
class CredentialStore : AutoCloseable {
    private val arena = Arena.ofConfined()
    private val linker = Linker.nativeLinker()
    private val advapi32 = SymbolLookup.libraryLookup("advapi32.dll", arena)
    private val lastErrorOption = Linker.Option.captureCallState("GetLastError")
    private val callState = arena.allocate(Linker.Option.captureStateLayout())
    private val lastErrorOffset =
        Linker.Option.captureStateLayout().byteOffset(MemoryLayout.PathElement.groupElement("GetLastError"))

    private val credWrite = function("CredWriteW", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT))
    private val credRead = function("CredReadW", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS))
    private val credDelete = function("CredDeleteW", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT))
    private val credFree =
        linker.downcallHandle(advapi32.find("CredFree").get(), FunctionDescriptor.ofVoid(ADDRESS))

    /** Saves until the user signs out, so that a test that is cut off leaves nothing behind for good. */
    fun write(target: String, secret: String) {
        Arena.ofConfined().use { call ->
            val bytes = secret.toByteArray(Charsets.UTF_8)
            val blob = call.allocate(bytes.size.toLong())
            MemorySegment.copy(bytes, 0, blob, JAVA_BYTE, 0L, bytes.size)
            val credential = call.allocate(CREDENTIAL_SIZE, 8L)
            credential.set(JAVA_INT, TYPE, CRED_TYPE_GENERIC)
            credential.set(ADDRESS, TARGET_NAME, call.wide(target))
            credential.set(JAVA_INT, BLOB_SIZE, bytes.size)
            credential.set(ADDRESS, BLOB, blob)
            credential.set(JAVA_INT, PERSIST, CRED_PERSIST_SESSION)
            credential.set(ADDRESS, USER_NAME, call.wide("test"))
            if (credWrite.invokeWithArguments(callState, credential, 0) == 0) fail("save")
        }
    }

    /** The saved value, or null if there is none. */
    fun read(target: String): String? = Arena.ofConfined().use { call ->
        val result = call.allocate(ADDRESS)
        if (credRead.invokeWithArguments(callState, call.wide(target), CRED_TYPE_GENERIC, 0, result) == 0) {
            if (lastError() == ERROR_NOT_FOUND) return null
            fail("read")
        }
        val credential = result.get(ADDRESS, 0L).reinterpret(CREDENTIAL_SIZE)
        try {
            val size = credential.get(JAVA_INT, BLOB_SIZE).toLong()
            val bytes = credential.get(ADDRESS, BLOB).reinterpret(size).toArray(JAVA_BYTE)
            String(bytes, Charsets.UTF_8)
        } finally {
            credFree.invokeWithArguments(credential)
        }
    }

    fun delete(target: String) {
        Arena.ofConfined().use { call ->
            if (credDelete.invokeWithArguments(callState, call.wide(target), CRED_TYPE_GENERIC, 0) == 0) fail("delete")
        }
    }

    override fun close() = arena.close()

    private fun function(name: String, descriptor: FunctionDescriptor): MethodHandle =
        linker.downcallHandle(advapi32.find(name).get(), descriptor, lastErrorOption)

    private fun lastError(): Int = callState.get(JAVA_INT, lastErrorOffset)

    private fun fail(action: String): Nothing =
        error("Windows could not $action the test credential (error ${lastError()}).")

    private fun Arena.wide(text: String): MemorySegment = allocateFrom(text, Charsets.UTF_16LE)
}
