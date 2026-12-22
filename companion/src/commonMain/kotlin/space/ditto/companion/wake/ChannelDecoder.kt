package space.ditto.companion.wake

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson

/** One numbered message of the listen stream. An error the server reports is a payload with an `error` object. */
class ChannelMessage(val id: Int, val payload: JsonArray)

/**
 * Splits the listen stream into messages. Each block is a decimal length, a line break, and that many
 * UTF-16 units of JSON: `[[id, [payload…]], …]`. Blocks may arrive split at any byte.
 */
class ChannelDecoder {
    private var buffer = ByteArray(0)

    fun feed(bytes: ByteArray): List<ChannelMessage> {
        buffer += bytes
        val out = mutableListOf<ChannelMessage>()
        var start = 0
        while (true) {
            val lineEnd = (start until buffer.size).firstOrNull { buffer[it] == NEW_LINE } ?: break
            val units = buffer.decodeToString(start, lineEnd).trim().toIntOrNull()
            require(units != null && units in 0..MAX_UNITS) { "unexpected data in the listen stream" }
            val end = endOf(lineEnd + 1, units) ?: break
            out += messages(CoreJson.parseToJsonElement(buffer.decodeToString(lineEnd + 1, end)))
            start = end
        }
        buffer = buffer.copyOfRange(start, buffer.size)
        return out
    }

    /** The index after [units] UTF-16 units from [from], or null when they have not all arrived. */
    private fun endOf(from: Int, units: Int): Int? {
        var at = from
        var left = units
        while (left > 0) {
            if (at >= buffer.size) return null
            val lead = buffer[at].toInt() and 0xFF
            val size = when {
                lead < 0x80 -> 1
                lead < 0xE0 -> 2
                lead < 0xF0 -> 3
                else -> 4
            }
            at += size
            left -= if (size == 4) 2 else 1
        }
        return at.takeIf { it <= buffer.size }
    }

    private fun messages(block: JsonElement): List<ChannelMessage> = (block as JsonArray).mapNotNull { entry ->
        val pair = entry as? JsonArray ?: return@mapNotNull null
        val payload = when (val body = pair.getOrNull(1)) {
            is JsonArray -> body
            // {"__sm__":{"status":[[{"error":{…}}]]}}
            is JsonObject -> (body.obj("__sm__")?.get("status") as? JsonArray)?.firstOrNull() as? JsonArray
            else -> null
        } ?: return@mapNotNull null
        ChannelMessage(pair[0].jsonPrimitive.int, payload)
    }

    private companion object {
        const val NEW_LINE = '\n'.code.toByte()
        const val MAX_UNITS = 16 * 1024 * 1024
    }
}
