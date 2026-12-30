package space.ditto.companion

/** A value that carries its own type, D-Bus type `v`. */
data class Variant(val signature: String, val value: Any)

enum class MessageType { INVALID, CALL, REPLY, ERROR, SIGNAL }

/**
 * One D-Bus message. https://dbus.freedesktop.org/doc/dbus-specification.html
 *
 * [body] holds one value for each type in [signature]: numbers, Boolean, String, [Variant], ByteArray for `ay`, List for
 * other arrays and for structs, and Map for dictionaries.
 */
data class DBusMessage(
    val type: MessageType,
    val serial: Int = 0,
    val path: String? = null,
    val iface: String? = null,
    val member: String? = null,
    val error: String? = null,
    val replyTo: Int = 0,
    val destination: String? = null,
    val sender: String? = null,
    val signature: String = "",
    val body: List<Any> = emptyList(),
    val wantsReply: Boolean = true,
) {
    fun encode(): ByteArray {
        val content = DBusWriter().apply { writeAll(signature, body) }.toByteArray()
        val fields = buildList {
            path?.let { add(listOf<Any>(1.toUByte(), Variant("o", it))) }
            iface?.let { add(listOf<Any>(2.toUByte(), Variant("s", it))) }
            member?.let { add(listOf<Any>(3.toUByte(), Variant("s", it))) }
            error?.let { add(listOf<Any>(4.toUByte(), Variant("s", it))) }
            if (replyTo != 0) add(listOf<Any>(5.toUByte(), Variant("u", replyTo.toUInt())))
            destination?.let { add(listOf<Any>(6.toUByte(), Variant("s", it))) }
            if (signature.isNotEmpty()) add(listOf<Any>(8.toUByte(), Variant("g", signature)))
        }
        val writer = DBusWriter()
        writer.writeAll(
            "yyyyuua(yv)",
            listOf(
                LITTLE_ENDIAN, type.ordinal.toUByte(), (if (wantsReply) 0 else NO_REPLY).toUByte(), 1.toUByte(),
                content.size.toUInt(), serial.toUInt(), fields,
            ),
        )
        writer.align(8)
        return writer.toByteArray() + content
    }

    companion object {
        /** The part with the lengths, which every message starts with. */
        const val START_BYTES = 16
        private const val MAX_BYTES = 16 * 1024 * 1024
        private const val NO_REPLY = 1
        private val LITTLE_ENDIAN = 'l'.code.toUByte()

        /** The length of the whole message that begins with [start]. */
        fun lengthOf(start: ByteArray): Int {
            require(start[0].toUByte() == LITTLE_ENDIAN) { "a message in another byte order" }
            val reader = DBusReader(start, 4)
            val body = reader.uint().toLong()
            reader.uint()
            val fields = reader.uint().toLong()
            val length = (START_BYTES + fields + 7) / 8 * 8 + body
            require(length <= MAX_BYTES) { "a message of $length bytes" }
            return length.toInt()
        }

        fun decode(bytes: ByteArray): DBusMessage {
            val reader = DBusReader(bytes)
            val start = reader.readAll("yyyyuua(yv)")
            val fields = (start[6] as List<*>).associate { field ->
                val (code, value) = field as List<*>
                (code as UByte).toInt() to (value as Variant).value
            }
            reader.align(8)
            val signature = fields[8] as String? ?: ""
            return DBusMessage(
                type = MessageType.entries.getOrElse((start[1] as UByte).toInt()) { MessageType.INVALID },
                serial = (start[5] as UInt).toInt(),
                path = fields[1] as String?,
                iface = fields[2] as String?,
                member = fields[3] as String?,
                error = fields[4] as String?,
                replyTo = (fields[5] as UInt? ?: 0u).toInt(),
                destination = fields[6] as String?,
                sender = fields[7] as String?,
                signature = signature,
                body = reader.readAll(signature),
                wantsReply = (start[2] as UByte).toInt() and NO_REPLY == 0,
            )
        }
    }
}

/** Where the complete type that starts at [at] ends. */
private fun typeEnd(signature: String, at: Int): Int = when (signature[at]) {
    'a' -> typeEnd(signature, at + 1)
    '(', '{' -> {
        var end = at + 1
        while (signature[end] != ')' && signature[end] != '}') end = typeEnd(signature, end)
        end + 1
    }
    else -> at + 1
}

private fun types(signature: String): List<String> = buildList {
    var at = 0
    while (at < signature.length) {
        val end = typeEnd(signature, at)
        add(signature.substring(at, end))
        at = end
    }
}

private fun alignment(type: Char): Int = when (type) {
    'y', 'g', 'v' -> 1
    'n', 'q' -> 2
    'x', 't', 'd', '(', '{' -> 8
    else -> 4
}

private class DBusWriter {
    private var bytes = ByteArray(256)
    private var size = 0

    fun toByteArray(): ByteArray = bytes.copyOf(size)

    fun align(to: Int) {
        while (size % to != 0) byte(0)
    }

    fun writeAll(signature: String, values: List<Any>) {
        val types = types(signature)
        require(types.size == values.size) { "${values.size} values for $signature" }
        types.forEachIndexed { i, type -> write(type, values[i]) }
    }

    private fun write(type: String, value: Any) {
        align(alignment(type[0]))
        when (type[0]) {
            'y' -> byte((value as UByte).toInt())
            'b' -> number(if (value as Boolean) 1 else 0, 4)
            'n' -> number((value as Short).toLong(), 2)
            'q' -> number((value as UShort).toLong(), 2)
            'i' -> number((value as Int).toLong(), 4)
            'u' -> number((value as UInt).toLong(), 4)
            'x' -> number(value as Long, 8)
            't' -> number((value as ULong).toLong(), 8)
            'd' -> number((value as Double).toRawBits(), 8)
            's', 'o' -> (value as String).encodeToByteArray().let {
                number(it.size.toLong(), 4)
                raw(it)
                byte(0)
            }
            'g' -> (value as String).encodeToByteArray().let {
                byte(it.size)
                raw(it)
                byte(0)
            }
            'v' -> (value as Variant).let {
                write("g", it.signature)
                write(it.signature, it.value)
            }
            'a' -> array(type.substring(1), value)
            '(' -> writeAll(type.substring(1, type.length - 1), (value as List<*>).map { it!! })
            else -> throw IllegalArgumentException("type $type")
        }
    }

    private fun array(element: String, value: Any) {
        val lengthAt = size
        number(0, 4)
        align(alignment(element[0]))
        val start = size
        when (value) {
            is ByteArray -> raw(value)
            is Map<*, *> -> {
                val (keyType, valueType) = types(element.substring(1, element.length - 1))
                for ((k, v) in value) {
                    align(8)
                    write(keyType, k!!)
                    write(valueType, v!!)
                }
            }
            else -> for (item in value as List<*>) write(element, item!!)
        }
        val length = size - start
        for (i in 0 until 4) bytes[lengthAt + i] = (length ushr (8 * i)).toByte()
    }

    private fun number(value: Long, count: Int) {
        for (i in 0 until count) byte((value ushr (8 * i)).toInt())
    }

    private fun raw(more: ByteArray) {
        reserve(more.size)
        more.copyInto(bytes, size)
        size += more.size
    }

    private fun byte(value: Int) {
        reserve(1)
        bytes[size++] = value.toByte()
    }

    private fun reserve(count: Int) {
        if (size + count > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + count))
    }
}

private class DBusReader(private val bytes: ByteArray, private var at: Int = 0) {
    fun align(to: Int) {
        at = (at + to - 1) / to * to
    }

    fun uint(): UInt = number(4).toUInt()

    fun readAll(signature: String): List<Any> = types(signature).map(::read)

    private fun read(type: String): Any {
        align(alignment(type[0]))
        return when (type[0]) {
            'y' -> bytes[at++].toUByte()
            'b' -> number(4) != 0L
            'n' -> number(2).toShort()
            'q' -> number(2).toUShort()
            'i' -> number(4).toInt()
            'u' -> uint()
            'x' -> number(8)
            't' -> number(8).toULong()
            'd' -> Double.fromBits(number(8))
            's', 'o' -> text(uint().toInt())
            'g' -> text(bytes[at++].toUByte().toInt())
            'v' -> (read("g") as String).let { Variant(it, read(it)) }
            'a' -> array(type.substring(1))
            '(' -> readAll(type.substring(1, type.length - 1))
            else -> throw IllegalArgumentException("type $type")
        }
    }

    private fun array(element: String): Any {
        val length = uint().toInt()
        align(alignment(element[0]))
        val end = at + length
        require(length >= 0 && end <= bytes.size) { "an array longer than its message" }
        if (element == "y") return bytes.copyOfRange(at, end).also { at = end }
        if (element[0] != '{') return buildList { while (at < end) add(read(element)) }
        val (keyType, valueType) = types(element.substring(1, element.length - 1))
        return buildMap {
            while (at < end) {
                align(8)
                put(read(keyType), read(valueType))
            }
        }
    }

    private fun text(length: Int): String {
        val value = bytes.decodeToString(at, at + length)
        at += length + 1
        return value
    }

    private fun number(count: Int): Long {
        var value = 0L
        for (i in 0 until count) value = value or ((bytes[at + i].toLong() and 0xFF) shl (8 * i))
        at += count
        return value
    }
}
