package space.ditto.companion.wake

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import space.ditto.server.core.CoreJson

class CodexError(message: String) : Exception(message)

/**
 * One `codex app-server` connection: a JSON message per line, JSON-RPC without the `jsonrpc` field.
 * https://github.com/openai/codex/tree/main/codex-rs/app-server
 */
class CodexConnection(private val process: ChildProcess) {
    private var nextId = 0L

    suspend fun initialize(version: String) {
        call("initialize") {
            putJsonObject("clientInfo") {
                put("name", "dittospace_companion")
                put("title", "dittoSPACE companion")
                put("version", version)
            }
            putJsonObject("capabilities") { put("experimentalApi", true) } // thread/queue/* needs it
        }
        process.writeLine(buildJsonObject { put("method", "initialized") }.toString())
    }

    suspend fun call(method: String, params: JsonObjectBuilder.() -> Unit): JsonObject {
        val id = ++nextId
        process.writeLine(
            buildJsonObject {
                put("id", id)
                put("method", method)
                putJsonObject("params", params)
            }.toString(),
        )
        for (line in process.lines) {
            val message = runCatching { CoreJson.parseToJsonElement(line) as JsonObject }.getOrNull() ?: continue
            if ("method" in message) {
                message["id"]?.let { refuse(it, message["method"]?.jsonPrimitive?.contentOrNull.orEmpty()) }
                continue
            }
            if (message["id"]?.jsonPrimitive?.longOrNull != id) continue
            message.obj("error")?.let { throw CodexError("$method: ${it["message"]?.jsonPrimitive?.contentOrNull}") }
            return message.obj("result") ?: JsonObject(emptyMap())
        }
        throw CodexError("$method: Codex closed the connection")
    }

    /** Codex asked for something, such as an approval. Nobody is here to answer, so say no. */
    private fun refuse(id: JsonElement, method: String) {
        process.writeLine(
            buildJsonObject {
                put("id", id)
                if (method.endsWith("/requestApproval")) {
                    putJsonObject("result") { put("decision", "decline") }
                } else {
                    putJsonObject("error") {
                        put("code", -32601)
                        put("message", "the dittoSPACE companion does not handle $method")
                    }
                }
            }.toString(),
        )
    }
}

/**
 * Wakes a robot in its own Codex thread. With the Codex app's server reachable, the text joins the running turn or
 * starts one. Otherwise it goes on the thread's queue, which the Codex app runs when that thread is open and its turn
 * has ended, and [CodexHook] tells a turn that is still running. The thread
 * is never loaded here: that would lock the owner's Codex app out of it.
 */
class CodexSender(
    private val processes: ProcessPlatform,
    private val exe: suspend () -> String?,
    private val version: String,
    private val log: (String) -> Unit,
    /** Reaches a running turn. Null leaves wakes to the queue alone. */
    private val hook: CodexHook? = null,
) : WakeSender {
    override suspend fun send(delivery: Delivery) {
        if (delivery.session.isBlank()) throw WakeFailed("${delivery.coordinator} has no Codex thread registered")
        val codex = exe() ?: throw WakeFailed("Codex was not found on this PC")
        connected(codex, listOf("app-server", "proxy"), PROXY_MS) { if (!direct(it, delivery)) enqueue(it, delivery) }
            ?: connected(codex, listOf("app-server"), START_MS) { enqueue(it, delivery) }
            ?: throw WakeFailed("Codex did not start")
    }

    override suspend fun withdraw(delivery: Delivery) {
        if (delivery.session.isBlank()) return
        hook?.remove(delivery)
        val codex = exe() ?: throw WakeFailed("Codex was not found on this PC")
        connected(codex, listOf("app-server"), START_MS) { connection ->
            queued(connection, delivery)?.let { id ->
                connection.call("thread/queue/delete") {
                    put("threadId", delivery.session)
                    put("queuedSubmissionId", id)
                }
                log("wakes: ${delivery.wakeId} for ${delivery.coordinator}: read, taken off the queue")
            }
            true
        } ?: throw WakeFailed("Codex did not start")
    }

    /** Runs [use] on a new connection and closes it. Null when no connection could be made. */
    private suspend fun <T : Any> connected(
        codex: String,
        args: List<String>,
        startMillis: Long,
        use: suspend (CodexConnection) -> T,
    ): T? {
        val process = try {
            processes.start(codex, args)
        } catch (e: Exception) {
            log("codex ${args.joinToString(" ")}: ${e.message}")
            return null
        }
        try {
            val connection = CodexConnection(process)
            try {
                withTimeout(startMillis) { connection.initialize(version) }
            } catch (e: TimeoutCancellationException) {
                log("codex ${args.joinToString(" ")}: no answer")
                return null
            } catch (e: CodexError) {
                log("codex ${args.joinToString(" ")}: ${e.message}")
                return null
            }
            return try {
                withTimeout(CALL_MS) { use(connection) }
            } catch (e: TimeoutCancellationException) {
                throw WakeFailed("Codex did not answer in time")
            } catch (e: CodexError) {
                throw WakeFailed("Codex refused the wake: ${e.message}")
            }
        } finally {
            process.kill()
        }
    }

    /** True when the wake reached the thread. False leaves it to the queue. */
    private suspend fun direct(codex: CodexConnection, d: Delivery): Boolean = try {
        val turn = codex.call("thread/turns/list") {
            put("threadId", d.session)
            put("limit", 1)
            put("itemsView", "notLoaded")
        }.let { it["data"] as? JsonArray }?.firstOrNull() as? JsonObject
        val turnId = turn?.get("id")?.jsonPrimitive?.contentOrNull
        if (turn?.get("status")?.jsonPrimitive?.contentOrNull == "inProgress" && turnId != null) {
            codex.call("turn/steer") {
                put("threadId", d.session)
                put("expectedTurnId", turnId)
                put("clientUserMessageId", d.wakeId)
                text(d.digest)
            }
        } else {
            codex.call("turn/start") {
                put("threadId", d.session)
                text(d.digest)
            }
        }
        true
    } catch (e: CodexError) {
        log("codex: ${e.message}; using the thread's queue")
        false
    }

    /** The queue entry that holds wake [d], or null. */
    private suspend fun queued(codex: CodexConnection, d: Delivery): String? {
        var cursor: String? = null
        do {
            val page = codex.call("thread/queue/list") {
                put("threadId", d.session)
                put("limit", 100)
                cursor?.let { put("cursor", it) }
            }
            val entry = (page["data"] as? JsonArray).orEmpty().map { it as? JsonObject }
                .firstOrNull { it?.get("clientUserMessageId")?.jsonPrimitive?.contentOrNull == d.wakeId }
            entry?.get("id")?.jsonPrimitive?.contentOrNull?.let { return it }
            cursor = page["nextCursor"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
        } while (cursor != null)
        return null
    }

    private suspend fun enqueue(codex: CodexConnection, d: Delivery) {
        if (queued(codex, d) != null) return
        // First, so that an idle thread, which runs the queue at once, removes it again before its first tool call.
        hook?.leave(d)
        try {
            codex.call("thread/queue/add") {
                put("threadId", d.session)
                put("clientUserMessageId", d.wakeId)
                text(d.digest)
            }
        } catch (e: CodexError) {
            hook?.remove(d)
            throw e
        }
    }

    private fun JsonObjectBuilder.text(value: String) {
        putJsonArray("input") {
            addJsonObject {
                put("type", "text")
                put("text", value)
            }
        }
    }

    private companion object {
        const val PROXY_MS = 5_000L
        const val START_MS = 60_000L
        const val CALL_MS = 60_000L
    }
}
