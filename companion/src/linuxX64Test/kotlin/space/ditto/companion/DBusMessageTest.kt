package space.ditto.companion

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DBusMessageTest {
    private fun roundTrip(message: DBusMessage): DBusMessage {
        val bytes = message.encode()
        assertEquals(bytes.size, DBusMessage.lengthOf(bytes.copyOf(DBusMessage.START_BYTES)))
        return DBusMessage.decode(bytes)
    }

    /** The bytes that libdbus writes for the first call of every program. */
    @Test
    fun aCallHasTheBytesOfTheSpecification() {
        val hello = DBusMessage(MessageType.CALL, 1, "/org/freedesktop/DBus", "org.freedesktop.DBus", "Hello", destination = "org.freedesktop.DBus")
        val expected = "6c010001" + "00000000" + "01000000" + "6d000000" +
            "01016f0015000000" + "/org/freedesktop/DBus".encodeToByteArray().toHexString() + "000000" +
            "0201730014000000" + "org.freedesktop.DBus".encodeToByteArray().toHexString() + "00000000" +
            "0301730005000000" + "Hello".encodeToByteArray().toHexString() + "000000" +
            "0601730014000000" + "org.freedesktop.DBus".encodeToByteArray().toHexString() + "00000000"
        assertEquals(expected, hello.encode().toHexString())
    }

    @Test
    fun aMenuComesBackAsItWas() {
        val row = Variant("(ia{sv}av)", listOf(1, mapOf("label" to Variant("s", "Öppna"), "enabled" to Variant("b", true)), emptyList<Any>()))
        val menu = DBusMessage(
            MessageType.REPLY, 7, replyTo = 3, destination = ":1.5", signature = "u(ia{sv}av)",
            body = listOf(4u, listOf(0, mapOf("children-display" to Variant("s", "submenu")), listOf(row))), wantsReply = false,
        )
        assertEquals(menu, roundTrip(menu))
    }

    @Test
    fun everyKindOfNumberComesBack() {
        val body = listOf(1.toUByte(), true, (-2).toShort(), 3.toUShort(), -4, 5u, -6L, 7uL, 8.5, "/a", "as")
        assertEquals(body, roundTrip(DBusMessage(MessageType.SIGNAL, 1, signature = "ybnqiuxtdog", body = body)).body)
        val bytes = byteArrayOf(1, -1, 0)
        val picture = roundTrip(DBusMessage(MessageType.SIGNAL, 1, signature = "a(iiay)", body = listOf(listOf(listOf(1, 1, bytes))))).body
        assertContentEquals(bytes, ((picture[0] as List<*>)[0] as List<*>)[2] as ByteArray)
    }

    @Test
    fun aMessageThatIsCutOffIsRefused() {
        val bytes = DBusMessage(MessageType.SIGNAL, 1, signature = "as", body = listOf(listOf("one", "two"))).encode()
        assertFailsWith<Exception> { DBusMessage.decode(bytes.copyOf(bytes.size - 6)) }
        assertFailsWith<IllegalArgumentException> { DBusMessage.lengthOf(ByteArray(16) { if (it == 0) 'l'.code.toByte() else -1 }) }
    }

    @Test
    fun theAddressOfTheBusIsRead() {
        assertEquals(listOf("/run/user/1000/bus" to false), DBus.socketNames("unix:path=/run/user/1000/bus,guid=1f"))
        assertEquals(listOf("/tmp/a b" to false, "/tmp/x" to true), DBus.socketNames("tcp:host=a;unix:path=/tmp/a%20b;unix:abstract=/tmp/x"))
    }
}
