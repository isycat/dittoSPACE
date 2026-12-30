package space.ditto.companion.wake

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** A wake the server left for this PC in `deliveries/{wakeId}`. */
data class Delivery(
    val wakeId: String,
    val coordinator: String,
    val device: String,
    val route: String,
    val state: String,
    /** The robot's thread or conversation id in its app. */
    val session: String,
    /** The text to send. The server builds it and marks other people's text as untrusted. */
    val digest: String,
    /** Changes when the server sends the same wake again. */
    val created: String,
) {
    companion object {
        /** To hand to the robot's app. */
        const val PENDING = "pending"

        /** The robot has read it: to take off the app's queue if it is still there. */
        const val READ = "read"

        /** Reads one listen response; null when it is not an added or changed delivery. */
        fun from(response: JsonElement): Delivery? {
            val doc = (response as? JsonObject)?.obj("documentChange")?.obj("document") ?: return null
            val fields = doc.obj("fields") ?: return null
            fun text(name: String, type: String = "stringValue") =
                fields.obj(name)?.get(type)?.jsonPrimitive?.contentOrNull.orEmpty()
            return Delivery(
                wakeId = doc["name"]?.jsonPrimitive?.contentOrNull.orEmpty().substringAfterLast('/'),
                coordinator = text("coordinator"),
                device = text("device"),
                route = text("route"),
                state = text("state"),
                session = text("session"),
                digest = text("digest"),
                created = text("created", "timestampValue"),
            ).takeIf { it.wakeId.isNotBlank() }
        }
    }
}

internal fun JsonObject.obj(name: String): JsonObject? = get(name) as? JsonObject

class WakeFailed(message: String) : Exception(message)

fun interface WakeSender {
    /**
     * Hands the wake to the robot's app. Throws [WakeFailed] with a reason the owner can act on. Called for several wakes
     * at once: a sender whose app takes one at a time keeps the order itself.
     */
    suspend fun send(delivery: Delivery)

    /** The robot has read the wake: drops it from the app's queue, or ends what still waits for it. May do nothing. */
    suspend fun withdraw(delivery: Delivery) = Unit
}
