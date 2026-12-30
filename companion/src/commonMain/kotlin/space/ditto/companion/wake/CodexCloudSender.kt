package space.ditto.companion.wake

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.CoreJson

/**
 * Wakes a robot whose thread runs in Codex cloud, through the owner's own Codex program and the sign-in it has. dittoSPACE
 * neither reads that sign-in nor talks to Codex cloud itself.
 *
 * 1. `codex exec --cloud resume` starts a turn with the text. It refuses at once when a turn is running, and then sends
 *    nothing.
 *    If Codex can't say whether a text arrived, the thread is looked at before anything is sent again.
 * 2. Then `codex resume --cloud` opens the thread in a terminal nobody sees, and the text is written to it like a person's
 *    message, which joins the running turn. The program is ended after that; the turn goes on in the cloud. Given on the
 *    command line instead, the text would wait in the program and be lost.
 *
 * What the program shows is the owner's conversation. It is looked at here and never logged, kept or reported.
 */
class CodexCloudSender(
    private val processes: ProcessPlatform,
    private val terminals: TerminalPlatform,
    private val exe: suspend () -> String?,
    /** An empty directory to start in, so that Codex finds no project there. */
    private val directory: () -> String,
    private val log: (String) -> Unit,
) : WakeSender {
    private val sending = Mutex()

    /** Guards [open]. */
    private val state = Mutex()

    /** Wakes being sent. Completed when the robot has read the wake, the surest sign that it arrived. */
    private val open = mutableMapOf<String, CompletableDeferred<Unit>>()

    override suspend fun send(delivery: Delivery) = sending.withLock {
        if (!THREAD_ID.matches(delivery.session)) throw WakeFailed("${delivery.coordinator} has no Codex cloud thread registered")
        val codex = exe() ?: throw WakeFailed("Codex was not found on this PC")
        val read = CompletableDeferred<Unit>()
        state.withLock { open[delivery.wakeId] = read }
        try {
            // A turn can start or end between the two, so each gets a second try.
            repeat(2) {
                if (startTurn(codex, delivery, read) || joinTurn(codex, delivery, read)) return@withLock
            }
            throw WakeFailed("Codex on this PC could not send the wake to the cloud thread")
        } finally {
            withContext(NonCancellable) { state.withLock { open.remove(delivery.wakeId) } }
        }
    }

    override suspend fun withdraw(delivery: Delivery) {
        state.withLock { open[delivery.wakeId] }?.complete(Unit)
    }

    /**
     * Starts a turn with the text of [d]. False when Codex sent nothing, most often because a turn is running. The turn
     * goes on in the cloud without the program.
     */
    private suspend fun startTurn(codex: String, d: Delivery, read: CompletableDeferred<Unit>): Boolean {
        val process = try {
            processes.start(codex, listOf("exec", "--cloud", "--json", "--skip-git-repo-check", "resume", "--", d.session, d.digest))
        } catch (e: Exception) {
            throw WakeFailed("Codex did not start: ${e.message}")
        }
        // Codex names the thread right before it sends the text.
        var sent = false
        try {
            process.closeInput()
            val started = withTimeoutOrNull(START_MS) {
                for (line in process.lines) when (eventType(line)) {
                    "thread.started" -> sent = true
                    "turn.started" -> return@withTimeoutOrNull true
                }
                false
            }
            if (started == true) return true
            if (started == null && !sent) throw WakeFailed("Codex cloud did not answer in time")
        } finally {
            process.kill()
        }
        // A thread that was idle for hours can refuse its first message, and Codex says only that it doesn't know.
        return sent && hasArrived(codex, d, read)
    }

    /** Looks for the text of [d] in the cloud thread. */
    private suspend fun hasArrived(codex: String, d: Delivery, read: CompletableDeferred<Unit>): Boolean = inTerminal(codex, d, read) { _, watch ->
        when (watch.until(LOAD_MS, SHOWN_MS) { LOADED in it }) {
            Seen.YES -> d.wakeId in watch.screen
            Seen.READ -> true
            else -> d.wakeId in watch.screen || throw WakeFailed(cause(watch.screen) ?: UNSURE)
        }
    }

    /** Opens the cloud thread in a terminal nobody sees, for as long as [use] takes. */
    private suspend fun inTerminal(
        codex: String,
        d: Delivery,
        read: CompletableDeferred<Unit>,
        use: suspend (TerminalProcess, TerminalWatch) -> Boolean,
    ): Boolean {
        val terminal = try {
            terminals.startTerminal(codex, listOf("resume", "--cloud", "--no-alt-screen", d.session), directory())
        } catch (e: Exception) {
            throw WakeFailed("Codex did not start in a hidden terminal: ${e.message}")
        }
        try {
            return use(terminal, TerminalWatch(terminal, read))
        } finally {
            terminal.kill()
        }
    }

    /** Writes the text of [d] into the running turn. False when no turn is running, and then nothing was sent. */
    private suspend fun joinTurn(codex: String, d: Delivery, read: CompletableDeferred<Unit>): Boolean = inTerminal(codex, d, read) { terminal, watch ->
        // The empty text field must be there: a question on the screen would take the text as its answer.
        when (watch.until(LOAD_MS) { WORKING in it && EMPTY_FIELD in it }) {
            Seen.YES -> Unit
            Seen.READ -> return@inTerminal true
            Seen.ENDED -> throw WakeFailed(cause(watch.screen) ?: "Codex closed before it opened the cloud thread")
            Seen.NO -> {
                cause(watch.screen)?.let { throw WakeFailed(it) }
                if (WORKING in watch.screen) throw WakeFailed("Codex shows a question in the cloud thread, so nothing was sent. Answer it in Codex, then resend the wake")
                log("codex cloud: ${d.wakeId}: no turn is running")
                return@inTerminal false
            }
        }
        terminal.write(oneLine(d.digest))
        // Codex takes keys that come right after one another as pasted text, and Enter among them as a new line.
        // The text must be in the field for that long first, or a question that came up now would get the Enter.
        when (watch.until(TYPE_MS, ENTER_MS) { EMPTY_FIELD !in it && (d.wakeId in it || PASTED in it) }) {
            Seen.YES -> Unit
            Seen.READ -> return@inTerminal true
            else -> throw WakeFailed("Codex did not take the text of the wake, so nothing was sent")
        }
        terminal.write("\r")
        var pending = false
        val arrived = watch.until(ACCEPT_MS, STEADY_MS) { screen ->
            if (PENDING in screen) pending = true
            PENDING !in screen && QUEUED.none { it in screen } && EMPTY_FIELD in screen && (pending || d.wakeId in screen)
        }
        if (arrived != Seen.YES && arrived != Seen.READ) throw WakeFailed(UNSURE)
        true
    }

    private fun cause(screen: TerminalScreen) = CAUSES.firstOrNull { (words, _) -> words in screen }?.second

    private fun eventType(line: String): String? =
        runCatching { (CoreJson.parseToJsonElement(line) as JsonObject)["type"]?.jsonPrimitive?.contentOrNull }.getOrNull()

    internal companion object {
        val THREAD_ID = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
        const val START_MS = 60_000L
        const val LOAD_MS = 20_000L
        const val TYPE_MS = 10_000L
        const val ENTER_MS = 600L

        /** How long the open thread must have been still before its messages count as shown. */
        const val SHOWN_MS = 5_000L
        const val ACCEPT_MS = 60_000L

        /** How long the text must look accepted: closing Codex any sooner has lost messages. */
        const val STEADY_MS = 1_000L

        // Words of Codex's own screen, seen with 0.180 and in codex-rs/tui.
        const val WORKING = "Working ("

        /**
         * The start of the thread's directory in the cloud, below the text field once it has loaded. The empty field shows
         * earlier, and the name of the thread only once it has one.
         */
        const val LOADED = "· /"
        const val EMPTY_FIELD = "Ask Codex to do anything"
        const val PENDING = "Messages to be submitted after next tool call"
        val QUEUED = listOf("Messages to be submitted at end of turn", "Queued follow-up inputs")

        /** Stands in the field for a long text. */
        const val PASTED = "[Pasted Content"
        val CAUSES = listOf(
            "Failed to resume session" to "Codex cloud does not know this thread. Register the robot's current cloud thread",
            "is archived" to "This Codex cloud thread is archived. Unarchive it, or register the robot's current cloud thread",
            "Sign in with ChatGPT" to "Codex on this PC is not signed in with ChatGPT, which Codex cloud needs",
        )

        /** It may have arrived all the same, so nothing sends it again by itself. */
        const val UNSURE = "Codex did not confirm the wake. It may have arrived: look in the cloud thread before you resend it"

        /** The text as one line without control characters, each of which would be a key press. */
        fun oneLine(text: String) = text.map { if (it.isISOControl() || it.isWhitespace()) ' ' else it }.joinToString("").replace(Regex(" {2,}"), " ").trim()
    }
}

internal enum class Seen { YES, NO, ENDED, READ }

/** Follows the screen of [terminal], until the robot has read the wake at the latest. */
internal class TerminalWatch(private val terminal: TerminalProcess, private val read: CompletableDeferred<Unit>) {
    val screen = TerminalScreen()

    /** Waits up to [millis] until [shown] holds, without a break for [steadyMillis]. */
    suspend fun until(millis: Long, steadyMillis: Long = 0, shown: (TerminalScreen) -> Boolean): Seen = withTimeoutOrNull(millis) {
        while (true) {
            if (shown(screen)) {
                val change = if (steadyMillis == 0L) null else withTimeoutOrNull(steadyMillis) {
                    var end: Seen? = null
                    while (end == null && shown(screen)) end = next()
                    end ?: Seen.NO
                }
                if (change == null) return@withTimeoutOrNull Seen.YES
                if (change != Seen.NO) return@withTimeoutOrNull change
            } else {
                next()?.let { return@withTimeoutOrNull it }
            }
        }
        @Suppress("UNREACHABLE_CODE") Seen.NO
    } ?: Seen.NO

    /** Takes the next piece of output. Not null when there is no more to wait for. */
    private suspend fun next(): Seen? = select {
        read.onAwait { Seen.READ }
        terminal.output.onReceiveCatching { piece ->
            piece.getOrNull()?.let { screen.add(it); null } ?: if (piece.isClosed) Seen.ENDED else null
        }
    }
}
