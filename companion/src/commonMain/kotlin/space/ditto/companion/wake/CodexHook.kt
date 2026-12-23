package space.ditto.companion.wake

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import space.ditto.server.core.CoreJson
import space.ditto.server.core.deleteFile
import space.ditto.server.core.listFilesRecursive
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes

/**
 * Tells a busy Codex thread about a wake during its running turn. Codex on Windows takes input for a running turn only
 * from its own app, so a wake would otherwise wait on the thread's queue until the turn ends, which can take hours.
 *
 * Codex runs `dittospace-companion.exe codex-hook` after each tool call and adds what it prints to the turn
 * (https://learn.chatgpt.com/docs/hooks). The hook only looks for a file that the companion left in [dir]; it makes no
 * network call. The wake stays on the queue too, until the robot has read it: see [CodexSender.withdraw].
 */
class CodexHook(private val dir: String) {
    private fun path(session: String, wakeId: String) = "$dir\\$session\\$wakeId"

    private fun Delivery.isSafe() = listOf(session, wakeId, coordinator).all(SAFE::matches)

    fun leave(d: Delivery) {
        if (d.isSafe()) writeFileBytes(path(d.session, d.wakeId), d.coordinator.encodeToByteArray())
    }

    fun remove(d: Delivery) {
        if (d.isSafe()) deleteFile(path(d.session, d.wakeId))
    }

    /** Answers one hook call: what to print, or null for nothing. */
    fun answer(input: String): String? {
        val call = runCatching { CoreJson.parseToJsonElement(input) as JsonObject }.getOrNull() ?: return null
        fun text(name: String) = (call[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val session = text("session_id")
        // A subagent has its parent's session id. The wake is for the robot itself.
        if (!SAFE.matches(session) || text("agent_id").isNotEmpty()) return null
        val event = text("hook_event_name")
        if (event == "UserPromptSubmit") {
            // The queue delivered this one first.
            WAKE.find(text("prompt"))?.let { deleteFile(path(session, it.groupValues[1])) }
            return null
        }
        if (event != "PostToolUse") return null
        val wakes = listFilesRecursive("$dir\\$session").filter(SAFE::matches).mapNotNull { wakeId ->
            val coordinator = readFileBytes(path(session, wakeId))?.decodeToString() ?: return@mapNotNull null
            // Parallel tool calls run this at the same time: only the one that deletes the file tells the robot.
            if (deleteFile(path(session, wakeId))) wakeId to coordinator else null
        }
        if (wakes.isEmpty()) return null
        return buildJsonObject {
            putJsonObject("hookSpecificOutput") {
                put("hookEventName", event)
                put("additionalContext", wakes.joinToString("\n") { (wakeId, coordinator) -> notice(wakeId, coordinator) })
            }
        }.toString()
    }

    /** Names the wake only: Codex gives this text more weight than a tool result, and messages are data from others. */
    private fun notice(wakeId: String, coordinator: String) =
        "dittoSPACE wake $wakeId for $coordinator arrived while you are working. Call inbox_read now with coordinator \"$coordinator\" " +
            "and wake_id \"$wakeId\" to confirm it and read its messages, respond where you were addressed, then carry on."

    companion object {
        const val ARGUMENT = "codex-hook"
        private val SAFE = Regex("[A-Za-z0-9_-]{1,80}")
        private val WAKE = Regex("^dittoSPACE wake ([A-Za-z0-9_-]{1,80}) for ")
        private val EVENTS = listOf("PostToolUse", "UserPromptSubmit")

        /**
         * [existing] hooks.json with this app's hooks added, or taken out when [exe] is null. Everything else in it stays.
         * Null when nothing has to change. Codex asks the owner to review a hook before it runs it.
         */
        fun configure(existing: String?, exe: String?): String? {
            val root = if (existing.isNullOrBlank()) JsonObject(emptyMap()) else CoreJson.parseToJsonElement(existing) as JsonObject
            val hooks = root["hooks"]?.let { it as JsonObject } ?: JsonObject(emptyMap())
            val next = hooks.toMutableMap()
            for (event in EVENTS) {
                val groups = (hooks[event] as? JsonArray).orEmpty()
                val wanted = exe?.let { group(event, it) }
                if (wanted != null && groups.count(::isOurs) == 1 && wanted in groups) continue
                val kept = groups.filterNot(::isOurs) + listOfNotNull(wanted)
                if (kept.isEmpty()) next.remove(event) else next[event] = JsonArray(kept)
            }
            if (next == hooks) return null
            return PRETTY.encodeToString(JsonElement.serializer(), JsonObject(root + ("hooks" to JsonObject(next))))
        }

        /**
         * Codex starts a hook through cmd or PowerShell. This form runs in both, also with a space in the path. Starting
         * PowerShell takes a second, so tool calls do not wait for it. A prompt does: its call takes the wake's file away
         * before the first tool call could announce that wake again.
         */
        private fun group(event: String, exe: String) = buildJsonObject {
            putJsonArray("hooks") {
                add(
                    buildJsonObject {
                        put("type", "command")
                        put("command", "cmd.exe /d /c call \"$exe\" $ARGUMENT")
                        put("timeout", 5)
                        if (event == "PostToolUse") put("async", true)
                    },
                )
            }
        }

        private fun isOurs(group: JsonElement): Boolean = ((group as? JsonObject)?.get("hooks") as? JsonArray).orEmpty().any {
            val command = ((it as? JsonObject)?.get("command") as? JsonPrimitive)?.contentOrNull.orEmpty()
            "dittospace-companion" in command && command.endsWith(" $ARGUMENT")
        }

        private val PRETTY = kotlinx.serialization.json.Json { prettyPrint = true }
    }
}
