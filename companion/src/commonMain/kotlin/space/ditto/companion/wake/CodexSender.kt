package space.ditto.companion.wake

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
 * Wakes a robot in its own Codex thread on this PC, the first way that works:
 * 1. With the Codex app's server reachable, the text joins the running turn or starts one.
 * 2. When nothing has the thread open, `codex exec resume` runs one turn with the text and ends. Codex lets one program
 *    at a time have a thread, so the owner's app cannot open it during that turn, and can right after.
 * 3. Otherwise the text goes on the thread's queue, which the app runs when the turn has ended, and [CodexHook] tells a
 *    turn that is still running.
 *
 * A wake that comes while our own turn runs waits here, not on the queue: `codex exec` takes the next message off the
 * queue when its turn ends and then closes, which would cut that message off. [CodexHook] tells the running turn, and a
 * wake that is still unread when the turn ends starts the next one.
 */
class CodexSender(
    private val processes: ProcessPlatform,
    private val exe: suspend () -> String?,
    private val version: String,
    private val log: (String) -> Unit,
    /** Where a started turn is watched until it ends. */
    private val scope: CoroutineScope,
    /** Reaches a running turn. Null leaves wakes to the queue alone. */
    private val hook: CodexHook? = null,
) : WakeSender {
    /** One wake at a time goes to Codex. */
    private val sending = Mutex()

    /** Guards [turns] and [waiting]. */
    private val state = Mutex()

    /** Threads in which this app runs a turn now. Completed when the turn has ended. */
    private val turns = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** Wakes that wait for one of [turns]. Completed when the robot has read the wake. */
    private val waiting = mutableMapOf<String, CompletableDeferred<Unit>>()

    override suspend fun send(delivery: Delivery) {
        if (delivery.session.isBlank()) throw WakeFailed("${delivery.coordinator} has no Codex thread registered")
        while (true) {
            val turn = sending.withLock {
                state.withLock { turns[delivery.session] } ?: return hand(delivery)
            }
            if (readBefore(turn, delivery)) return
        }
    }

    private suspend fun hand(delivery: Delivery) {
        val codex = exe() ?: throw WakeFailed("Codex was not found on this PC")
        if (connected(codex, listOf("app-server", "proxy"), PROXY_MS) { direct(it, delivery) } == true) return
        val free = connected(codex, listOf("app-server"), START_MS) { queueIsEmpty(it, delivery) } ?: throw WakeFailed("Codex did not start")
        if (free && runTurn(codex, delivery)) return
        connected(codex, listOf("app-server"), START_MS) { enqueue(it, delivery) } ?: throw WakeFailed("Codex did not start")
    }

    /** Waits until the robot has read wake [d] (true) or the running [turn] has ended (false). */
    private suspend fun readBefore(turn: CompletableDeferred<Unit>, d: Delivery): Boolean {
        val read = CompletableDeferred<Unit>()
        state.withLock { waiting[d.wakeId] = read }
        hook?.leave(d)
        try {
            return select {
                read.onAwait { true }
                turn.onAwait { false }
            }
        } finally {
            withContext(NonCancellable) { state.withLock { waiting.remove(d.wakeId) } }
            hook?.remove(d)
        }
    }

    /**
     * Starts one turn with the text of [d], and returns once Codex says that it runs. False when Codex did not start it,
     * most often because the owner's app has the thread open.
     */
    private suspend fun runTurn(codex: String, d: Delivery): Boolean {
        if (!THREAD_ID.matches(d.session)) return false
        val process = try {
            processes.start(codex, listOf("exec", "resume", "--json", "--skip-git-repo-check", "--", d.session, d.digest))
        } catch (e: Exception) {
            log("codex exec: ${e.message}")
            return false
        }
        var started = false
        try {
            process.closeInput()
            started = withTimeoutOrNull(START_MS) {
                for (line in process.lines) if (eventType(line) == "turn.started") return@withTimeoutOrNull true
                false
            } == true
            if (!started) return false
            val ended = CompletableDeferred<Unit>()
            state.withLock { turns[d.session] = ended }
            scope.launch(start = CoroutineStart.ATOMIC) {
                try {
                    // Read to the end, because a full pipe would stop the turn. It holds the robot's words: never log it.
                    var last = ""
                    for (line in process.lines) eventType(line)?.let { last = it }
                    log("wakes: ${d.wakeId} for ${d.coordinator}: its turn ended${if (last == "turn.completed") "" else " early"}")
                } finally {
                    process.kill()
                    withContext(NonCancellable) { state.withLock { turns.remove(d.session) } }
                    ended.complete(Unit)
                }
            }
            return true
        } finally {
            if (!started) {
                process.kill()
                log("codex exec: the thread of ${d.coordinator} is in use; using its queue")
            }
        }
    }

    private fun eventType(line: String): String? =
        runCatching { (CoreJson.parseToJsonElement(line) as JsonObject)["type"]?.jsonPrimitive?.contentOrNull }.getOrNull()

    override suspend fun withdraw(delivery: Delivery) {
        if (delivery.session.isBlank()) return
        hook?.remove(delivery)
        if (state.withLock { waiting[delivery.wakeId] }?.complete(Unit) != null) return
        sending.withLock {
            val codex = exe() ?: throw WakeFailed("Codex was not found on this PC")
            connected(codex, listOf("app-server"), START_MS) { connection ->
                if (dequeue(connection, delivery)) log("wakes: ${delivery.wakeId} for ${delivery.coordinator}: read, taken off the queue")
                true
            } ?: throw WakeFailed("Codex did not start")
        }
    }

    /** Takes wake [d] off the thread's queue. False when it was not on it. */
    private suspend fun dequeue(codex: CodexConnection, d: Delivery): Boolean {
        val id = queued(codex, d) ?: return false
        codex.call("thread/queue/delete") {
            put("threadId", d.session)
            put("queuedSubmissionId", id)
        }
        return true
    }

    /**
     * True when nothing waits on the thread's queue. A copy of [d] from an earlier try is taken off first, so that it
     * cannot run twice.
     */
    private suspend fun queueIsEmpty(codex: CodexConnection, d: Delivery): Boolean = try {
        dequeue(codex, d)
        val page = codex.call("thread/queue/list") {
            put("threadId", d.session)
            put("limit", 1)
        }
        (page["data"] as? JsonArray)?.isEmpty() == true
    } catch (e: CodexError) {
        log("codex: ${e.message}")
        false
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
        val THREAD_ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,79}")
    }
}
