package space.ditto.companion.wake

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class AntigravitySetupTest {
    private var exe: String? = "agy.exe"
    private var shown = "Type a message"
    private var windows = 0
    private val killed = mutableListOf<Boolean>()
    private val states = mutableListOf<AntigravityState>()

    private fun TestScope.setup(): AntigravitySetup {
        lateinit var setup: AntigravitySetup
        setup = AntigravitySetup(
            { _, args, dir ->
                assertEquals(listOf("--remote-agent") to "empty", args to dir)
                object : TerminalProcess {
                    override val output = Channel<ByteArray>(Channel.UNLIMITED).also { it.trySend(shown.encodeToByteArray()) }
                    override fun write(text: String) = error("nothing may be typed")
                    override fun kill() { killed += true }
                }
            },
            { exe },
            { "empty" },
            { _, _, _ -> windows++; shown = "Type a message" },
            {},
            this,
            { states += setup.state },
            ready = listOf("Type a message"),
            unfinished = listOf("Welcome"),
        )
        return setup
    }

    @Test
    fun onlyAClearSignCountsAsReady() = runTest {
        val setup = setup()
        setup.refresh()
        advanceUntilIdle()
        assertEquals(listOf(AntigravityState.CHECKING, AntigravityState.READY), states)
        shown = "Something new"
        setup.refresh()
        advanceUntilIdle()
        assertEquals(AntigravityState.UNCLEAR, setup.state)
        exe = null
        setup.refresh()
        advanceUntilIdle()
        assertEquals(AntigravityState.MISSING, setup.state)
        assertEquals(2, killed.size)
        assertEquals(0, windows, "a look opens no window")
    }

    @Test
    fun itLooksAgainWhenThePersonHasClosedTheWindow() = runTest {
        shown = "Welcome"
        val setup = setup()
        setup.refresh()
        advanceUntilIdle()
        assertEquals(AntigravityState.UNFINISHED, setup.state)
        setup.open()
        setup.open()
        advanceUntilIdle()
        assertEquals(1, windows)
        assertEquals(AntigravityState.READY, setup.state)
    }
}
