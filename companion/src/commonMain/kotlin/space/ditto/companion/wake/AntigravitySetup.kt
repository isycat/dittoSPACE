package space.ditto.companion.wake

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

enum class AntigravityState {
    /** Nobody has looked yet. */
    UNKNOWN,
    CHECKING,
    MISSING,
    UNFINISHED,

    /** It started, and showed nothing known. */
    UNCLEAR,
    READY,
}

/**
 * Finds out whether Google's `agy` can open cloud conversations on this PC. Its first start needs a person once, to
 * answer Google's own questions and perhaps to sign in, and it sends nothing before that. Only a sign that it is ready counts as ready,
 * and a screen that says neither is [AntigravityState.UNCLEAR].
 */
class AntigravitySetup(
    private val terminals: TerminalPlatform,
    private val find: suspend () -> String?,
    /** An empty directory to start in: the one that wakes use, because agy asks once per directory whether to trust it. */
    private val directory: () -> String,
    /** Opens agy in a window for the person and returns when that has closed. */
    private val window: suspend (exe: String, args: List<String>, dir: String) -> Unit,
    private val log: (String) -> Unit,
    private val scope: CoroutineScope,
    /** Called after every change of [state]. */
    private val changed: () -> Unit,
    private val ready: List<String> = READY,
    private val unfinished: List<String> = UNFINISHED,
) {
    @Volatile
    var state = AntigravityState.UNKNOWN
        private set(value) {
            field = value
            changed()
        }

    /** Looks whether agy is ready. */
    fun refresh() {
        if (state == AntigravityState.CHECKING) return
        state = AntigravityState.CHECKING
        scope.launch { look() }
    }

    /** Lets the person finish Google's set-up, then looks again. */
    fun open() {
        if (state == AntigravityState.CHECKING) return
        state = AntigravityState.CHECKING
        scope.launch {
            try {
                find()?.let { window(it, listOf(REMOTE), directory()) }
            } catch (e: Exception) {
                log("antigravity set-up: ${e.message}")
            }
            look()
        }
    }

    private suspend fun look() {
        state = try {
            check()
        } catch (e: Exception) {
            log("antigravity set-up: ${e.message}")
            AntigravityState.UNCLEAR
        }
    }

    internal suspend fun check(): AntigravityState {
        val exe = find() ?: return AntigravityState.MISSING
        val terminal = terminals.startTerminal(exe, listOf(REMOTE), directory())
        try {
            val watch = TerminalWatch(terminal, CompletableDeferred())
            watch.until(START_MS, STEADY_MS) { screen -> (ready + unfinished).any { it in screen } }
            return when {
                unfinished.any { it in watch.screen } -> AntigravityState.UNFINISHED
                ready.any { it in watch.screen } -> AntigravityState.READY
                else -> AntigravityState.UNCLEAR
            }
        } finally {
            terminal.kill()
        }
    }

    internal companion object {
        const val REMOTE = "--remote-agent"
        const val START_MS = 30_000L
        const val STEADY_MS = 1_000L

        /** Words of agy's own screen, one of which shows only when it waits for a message. */
        val READY = listOf<String>()

        /** Words of its first-run questions. */
        val UNFINISHED = listOf<String>()
    }
}
